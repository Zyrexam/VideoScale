<!-- Suggested tags: springboot, kafka, distributedsystems, java, docker -->
# Building VideoScale: What a 39MB Video Taught Me About Distributed Systems

### Twelve failures, one working pipeline.

VideoScale is a video transcoding pipeline I built because I wanted to know how
async systems actually behave. Not how the diagrams say they behave. You upload
a video, you get a job ID, a worker transcodes it in the background, you poll
until it's done. Simple on a whiteboard.

Nothing about the week that followed was simple.

**Stack:** Spring Boot 4, Java 17, Kafka 4.2 in KRaft mode, MinIO, Postgres 15,
FFmpeg, Next.js 16. One repo, `docker compose up` for the infra.

What follows is every failure in the order I hit it. I'm writing it down
mostly so future me stops relearning it.

## Why it's built like this

```
Browser (Next.js :3000) → API (Spring :8080) → MinIO (bytes) + Postgres (job row)
                                               → Kafka (pointer message)
                                               → Worker consumes → FFmpeg → MinIO (outputs)
                                               → Postgres (COMPLETED)
```

Kafka sits between the API and the worker because uploads return in
milliseconds and transcoding takes minutes. The queue absorbs that difference.
Messages carry a pointer, object name plus job ID. Never video bytes. I decided
that on day one and it's one of maybe two things I never had to revisit.

MinIO instead of disk because the API and the worker are separate processes
and will eventually be separate machines. Postgres holds the job row because
both sides need to read status, and the UI just polls
`GET /api/videos/status/{jobId}` every few seconds. Kafka offsets get committed
by hand, only after the outputs are stored and the status flips. Crash before
that and the message comes back. At-least-once, on purpose.

That last decision caused failure 8. Still the right call.

## 1. Spring said no to a 39MB upload

First real upload, first exception: `MaxUploadSizeExceededException`.

Spring Boot's default multipart limits are 1KB per file and 10KB per request.
One kilobyte. I stared at that number for a while. It's "uploads disabled"
with extra steps, and nothing anywhere tells you.

```properties
spring.servlet.multipart.max-file-size=50MB
spring.servlet.multipart.max-request-size=50MB
```

Two lines. Frameworks ship demo-safe defaults and your first real payload
finds every one of them. I keep relearning this in every new stack and honestly
I'd like to stop.

## 2. The bucket that never existed

Limits fixed. Upload again: `Failed: The specified bucket does not exist`.

Nothing in my code ever created the `videos` bucket. Fresh MinIO, fresh
failure, every single time. 100% reproducible, which after failure 1 felt like
a gift. One curl against the backend proved the UI had nothing to do with it,
and the fix went into the `MinioClient` bean itself: create the bucket on
startup if it's missing. One place. Every caller covered.

## 3. The proxy that ate 10MB

So Spring accepted the file and curl worked. But the UI upload still died:
`Failed to proxy, socket hang up`.

This one took me longer than I'd like to admit, because I kept rechecking
Spring config that was already correct. Twice. The problem was a hop I'd
stopped thinking about entirely. Next.js dev mode proxies `/api/*` to Spring,
and that proxy quietly truncates anything over 10MB.

Ten megabytes. No error, just a dead socket.

My two endpoints both allowed 50MB with a 10MB proxy sitting between them.
Which is to say I had a 10MB system and didn't know it. I deleted the
middleman: the UI now calls `:8080` directly through `NEXT_PUBLIC_API_URL`,
CORS opened for `localhost:3000`.

## 4. The Kafka starter that didn't exist

App wouldn't start at all: `No qualifying bean of type KafkaTemplate`.

I had added `spring-kafka`. What I needed was `spring-boot-starter-kafka`.
The library gives you the client classes. The starter wires them into the
application context so there's actually a bean to inject. I know the difference
now the way you only know things after they've cost you an evening.

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-kafka</artifactId>
</dependency>
```

## 5. The property that didn't exist

Another startup failure, different flavor: `Could not resolve placeholder
'spring.kafka.topic.video-processing'`.

The `@Value` in my producer asked for one name. My properties file had
another. One prefix. The app wouldn't boot, the message told me exactly what
was wrong, and I still spent a while staring at Java code before looking at
the properties file. Read the message as written. It's usually telling the
truth and I'm usually skimming.

## 6. Postgres rejected my timezone

`mvn clean install` died with `FATAL: invalid value for parameter "TimeZone":
"Asia/Calcutta"`. Same machine, same database, `mvn spring-boot:run` worked
fine. That contradiction annoyed me more than the error itself.

Here's what it was. The JDBC driver sends the JVM's timezone when it connects.
My machine reports the old `Asia/Calcutta` alias. Postgres dropped that alias
years ago. The run plugin forces `-Duser.timezone=UTC`, but Surefire forks a
separate JVM that never got the flag. Two JVMs, two flags, two outcomes.

One `argLine` block. Build went green. When "works on run, fails on build"
happens, compare the launch. Not the code. The launch.

## 7. Docker made Kafka's volume unreadable

Kafka's container started and instantly fell over:
`AccessDeniedException: /tmp/kraft-combined-logs/bootstrap.checkpoint.tmp`.

The container runs as `appuser`, uid 1000. Docker made the named volume owned
by root. So Kafka couldn't write to its own data directory. A thing that
sounds like it shouldn't be possible and absolutely is, on Docker Desktop
especially. For local dev I just removed the volume mount. Data lives in the
container layer now. Gone on `down -v`, and I don't care, it's dev data.

## 8. Kafka kicked my worker out mid-transcode

The big one.

A 39MB transcode ran past five minutes. Five minutes is Kafka's default
`max.poll.interval.ms`. So the coordinator decided my consumer was dead and
removed it from the group. The log said transcoding started at 11:50:51 and
the eviction fired at 11:55:50. Almost exactly five minutes. You don't forget
numbers like that.

And here's the part that turned an incident into a loop. Offsets only commit
at the very end, so the message got redelivered. A second transcode started
while the first was still running. The database sat at PENDING forever. Left
alone, the job retries itself to death and never finishes.

```properties
spring.kafka.consumer.properties.max.poll.interval.ms=1800000
spring.kafka.consumer.properties.max.poll.records=1
```

Thirty minutes of leash. One message per poll. The honest fix at real scale is
getting the work off the poll thread entirely, and I know that. For one worker
on my machine, this holds. Also: at-least-once means duplicates *will* show
up. Not might. Will. Build like it.

## 9. Spring wouldn't hand me the acknowledgment

Consumer crashed on every single message: `No Acknowledgment available as an
argument, the listener container must have a MANUAL AckMode`.

My listener method asked for an `Acknowledgment` parameter. The container was
running in BATCH mode and had nothing to give it. Asking in the signature is
not enough. The container has to be configured to provide it. Two halves of
one contract, and the error only makes sense once you've seen both.

```java
@KafkaListener(
    topics = "...",
    groupId = "...",
    ackMode = "MANUAL_IMMEDIATE"
)
```

## 10. FFmpeg hung and said nothing

Even with the longer leash, some transcodes never finished. No error. No
output. Nothing in the logs.

Silence is the worst symptom there is, because there's nothing to search for.
I chased slowness for a while before I understood it wasn't slowness at all.
My code merged FFmpeg's stderr into stdout and never read the pipe. Progress
output filled the OS buffer. FFmpeg blocked writing to it. Everything stopped,
forever, quietly.

The rewrite drains the stream on a background thread, points stdin at NUL,
passes `-y`, checks the input file first. Then I ran the service's exact
command by hand on a generated 10-second clip and watched it work before I
believed any of it.

If you shell out to anything, you own all three streams. An undrained pipe is
a hang waiting for a large enough input. Mine waited for a 39MB one.

## 11. Failed jobs leaked files until the disk filled

This one didn't throw. That's why I missed it for a while.

In `VideoConsumerService.consume()` the cleanup — delete the downloaded input,
the two partial outputs, the temp directory — lived only on the happy path.
Catch block? It set the job to FAILED and stopped. No cleanup. Every failed
job left its files sitting under `/tmp/videoscale/<jobId>/`. Every single one.
And because the job was poison, Kafka redelivered it and it leaked again.
And again. On a small machine that fills up faster than you think.

The fix was moving cleanup into a `finally` that can actually see the paths.
That sounds trivial until you remember `inputPath` and the rest were declared
inside the `try`. `finally` couldn't see them. So they have to be declared
before it, assigned inside, and deleted in `finally` with null checks, last
one being the directory itself. Each delete wrapped so a cleanup failure
doesn't swallow the real exception. That detail matters. Without it you trade
one kind of silence for another.

I verified it the boring way. Uploaded a corrupt clip, watched it go FAILED,
listed the temp dir. Before, something was there. After, nothing. Good.

## 12. The upload that pretended to succeed

This one bothers me more than the others because it lies to the user.

`VideoController` saved the file to MinIO, wrote a PENDING row, and then
called `kafkaTemplate.send()` without waiting for anything. That call returns
a future. I ignored it. So if Kafka was down — which it was when I tested
with the container stopped — the API happily returned 200 with a job ID for a
job that would never exist. The UI showed PENDING on a ghost.

New behavior: wait on the send future, fail fast. `max.block.ms` is 5 seconds
now instead of the default minute, so the user isn't hanging. If the publish
fails, the handler flips that same row to FAILED with `Failed to queue job`,
returns 503, and the UI can show a real error instead of a job ID to nowhere.

I tested it both ways, live. Kafka down, upload a small clip, get a 503 in
under ten seconds and the status endpoint agrees it's FAILED. Kafka back up,
same clip, 200 PENDING and then COMPLETED half a minute later. The contract
is finally honest.

## What I'd do differently, honestly

**Smaller test file.** I debugged the entire pipeline with a 39MB video. A
200KB generated clip would have split "pipeline broken" from "transcode slow"
on day one. At least four of these stories wouldn't exist.

**Curl before UI.** Eleven of these twelve never involved the browser. Every hour I
spent suspecting the frontend of a backend bug was an hour I chose to waste.
Curl first. Always.

**Read the defaults.** The 1KB upload cap. The 5-minute poll interval. The
10MB proxy cap. Root-owned volumes. All documented. I found every one by
tripping over it instead of reading, which is also a way to learn things.
Just the slowest one.

**Read error messages literally.** "Cannot resolve placeholder" names the
property. "No Acknowledgment available" names the mode. They're instructions,
not riddles. I kept interpreting when I should have been reading.

Distributed systems aren't hard because the pieces are complicated. They're
hard because every piece has opinions, and the system you built is the overlap
of all of them. Limits, timeouts, defaults, permissions, an alias some
database dropped years ago.

That was my week. What was the failure that taught you the most about your
stack?
