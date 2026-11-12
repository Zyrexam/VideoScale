<!-- Suggested tags: spring, springboot, java, coding -->
# My IDE Yelled at My `@Autowired` — It Was Right

### Eight yellow squiggles, zero broken builds, and the afternoon I finally listened to them.

Something small happened while I was building VideoScale that stuck with me way longer than any of the bigger bugs.

VideoScale is a video transcoding pipeline I put together to learn how async systems actually behave. Spring Boot, Kafka, MinIO, Postgres, FFmpeg, Next.js. Upload a video, get a job ID, a worker does the heavy work, you poll for status. Nothing fancy on paper.

I was deep in that project when I noticed my IDE had painted yellow lines all over my controllers. Eight of them. Across five classes. Every single marker sat on top of the same thing — a field with `@Autowired` on it.

Nothing was broken. Uploads worked. Jobs processed. Tests passed. That is exactly why I almost ignored them. Code that runs feels like code that's correct. This time it wasn't.

## The code I had learned by copying

This is my actual `VideoController` before I touched anything. If you have written Spring, you have written this:

```java
@RestController
@RequestMapping("/api/videos")
public class VideoController {
    @Autowired
    private VideoStorageService storageService;

    @Autowired
    private KafkaProducerService kafkaProducerService;

    @Autowired
    private VideoJobRepository videoJobRepository;
    // ...
}
```

I didn't design this. I copied it. Every tutorial I opened when I was learning Spring did it this way, so I did it this way. No one stops to explain the choice when there are three dependencies and the app boots. It looks clean. Two lines per dependency, no constructor to keep updated. It works, so you move on.

That is the trap. It works *right now*, in a running Spring container, where the framework does a bunch of reflection for you behind the scenes. Step outside that container for one second and the shape of it falls apart.

I only understood that when I tried to write a simple unit test.

## Why this feels right until you test it

With field injection, Spring uses reflection to set private fields after it constructs the object. On the surface nothing changes for you — the dependency is just there. But look at what you have made:

There is no public contract that says what this class needs. No constructor signature. No setter that matters. A new person reading `VideoController` has to scan the field list to figure out its dependencies, and even then they are guessing at which ones are actually required and which ones just happened to be there.

More practically, you cannot build the object yourself anymore.

This compiles:

```java
var controller = new VideoController();
```

And then anything you call on it that touches storage or Kafka or the repository blows up with a `NullPointerException`. Three null fields, zero warnings from the compiler. The only way to fill them is to start a Spring application context or reach for reflection utilities to jam values into private fields. Which means a unit test for a plain class suddenly needs a framework to exist. That is backwards, and it took me an embarrassingly long time to see it as a design problem instead of a testing annoyance.

There is a third thing that matters more than it sounds. None of those fields can be `final`. They are assigned after construction, so reassignment is always possible. Your object is never provably fully initialized. It is fully initialized *by convention* — Spring will have done its thing by the time a request arrives. Conventions break at 2 AM.

## What a little thought experiment showed me

I kept asking myself why constructor injection kept coming up in every article that criticized field injection. It sounded like a style preference. It isn't. It is a guarantee.

If the constructor says I need these three things, the compiler enforces it. You literally cannot call `new VideoController()` without them anymore. The object either exists in a working state or it does not exist at all. That is the whole idea.

People frame this through SOLID sometimes — dependency inversion, single responsibility. Those words felt abstract to me until this project. The single responsibility part clicked when I realized what happens as you keep adding field-injected dependencies to a class. It gets quietly larger. No signal. With constructor injection, the signal is impossible to miss. The constructor keeps growing. Four parameters, five, six. At some point you look at that parameter list and think, this class is doing too much. That discomfort is valuable. Field injection hides it. Constructor injection surfaces it, which is exactly what clean code is supposed to do.

The other piece is circular dependencies. Two classes depending on each other through field injection can even start, and when they fail the error is confusing because instantiation order is hidden from you. With constructors, a cycle fails fast and obviously. That is not a downside. That is the framework telling you the design is wrong while you can still fix it cheaply.

## What it looks like now

I changed all five classes the same way. This is that `VideoController` now:

```java
public class VideoController {
    private final VideoStorageService storageService;
    private final KafkaProducerService kafkaProducerService;
    private final VideoJobRepository videoJobRepository;

    public VideoController(VideoStorageService storageService,
                           KafkaProducerService kafkaProducerService,
                           VideoJobRepository videoJobRepository) {
        this.storageService = storageService;
        this.kafkaProducerService = kafkaProducerService;
        this.videoJobRepository = videoJobRepository;
    }
    // ...
}
```

No annotation at all. Since Spring 4.3, if there is a single constructor, Spring uses it for injection automatically. Putting `@Autowired` on it would just be noise. Some people still add it for explicitness and I get the instinct, but I have come to prefer without. The constructor itself is the statement.

Three parameters, three `final` fields, impossible to build a half-working object. And the test that was impossible before is one line now:

```java
var controller = new VideoController(mockStorage, mockProducer, mockRepo);
```

No context. No reflection. No Spring. Just Java. I can pass mocks, I can pass fakes, I can test the one method I care about without booting anything. That alone was worth the whole change.

I did the same thing for the other four classes — the status controller, the two services around Kafka and storage, and the consumer that does the actual work. Same shape, same result. The warnings went away not because I suppressed them, but because the reason for them went away.

A quick note on the setter variant that sometimes comes up. Setter injection sits between the two. At least there is a public method, so tests are easier than with field injection. But you still get optional dependencies that might be null, and an object that can exist in a half-built state if someone forgets a setter. If a dependency is truly optional and has a sensible default, a setter can be the right tool. For everything my VideoScale controllers and services need, it isn't optional. Constructor is the honest choice.

Same story with the tiny `@Repository` warning I fixed in the same session. Spring Data repository interfaces extending `JpaRepository` are found by a dedicated scanner, not by component scanning, and the exception translation the annotation is supposed to enable is already wired into the proxy Spring Data builds. The annotation was doing nothing except suggesting it was. I deleted it. Code that lies politely is still lying.

## What I actually changed my mind about

I used to treat yellow squiggles as judgment. Now I treat them differently. The compiler proves syntax. The IDE, when it is configured with something like the Red Hat language support I use, hints at design — things the compiler cannot see because they are about how the code will be lived with, not whether it compiles.

If you have a codebase with field injection everywhere, you do not need a grand rewrite. Pick one class. The one you are about to change anyway. Convert it to constructor injection, make the fields final, delete the annotation, fix the test that suddenly becomes easy to write. Do that four or five times and the pattern in your codebase shifts without any dramatic plan.

I didn't fix a bug on the day I fixed those eight warnings. I fixed the eight bugs that would have shown up in three months, when I added a fourth dependency to one of those classes and wrote a test that blew up with a null, and spent an afternoon wondering why a class Spring could build I could not.

If something in your codebase is underlined right now and the build is still green, don't dismiss it. Read it. It might be the only place the tooling is allowed to tell you that your object can exist in a state where it doesn't work.

That is what mine was trying to say. It was right.
