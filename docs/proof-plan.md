# VideoScale — Proof Plan

How to turn this repo into resume bullets a senior engineer won't challenge.

**The rule:** every number in the bullet must be produced by the running system or by a
committed benchmark, not by hand. If a metric can't be reproduced with one command, it
doesn't go on the resume.

---

## 0. What I already verified (measured, not assumed)

Everything below was executed on this machine (16 logical cores / 8 physical, FFmpeg
`2026-09-07`, Windows) against a synthesized 60 s 1080p source.

### 0.1 The proposed "single-pass split filter" is NOT the win it claims

The notes propose one FFmpeg invocation with
`[0:v]split=2[a][b];[a]scale=-2:720[v1];[b]scale=-2:360[v2]` to decode the source once
instead of twice. Measured on a **realistic (noisy) 1080p source**:

| variant | wall (s) | CPU (s) | CPU vs current |
|---|---|---|---|
| **A — current: two independent invocations** | 63.92 | 760.43 | baseline |
| A + encoder threads capped at 4 | 95.56 | 608.17 | **−20%** |
| **G — one decode, scale-to-720 then split** | 62.27 | 600.22 | **−21.1%** |
| **G + threads capped at 4** | 72.00 | 423.22 | **−44.3%** |
| I — true split from 1080p, threads capped | 89.72 | 510.86 | −32.8% |
| J — ladder (360p derived from finished 720p file) | 61.04 | 601.61 | −20.9% |

Three findings that contradict the notes:

1. **The notes' exact command (split-from-1080p) makes CPU *worse*, not better.** On a
   flat source it went **190.26 → 203.72 CPU-s (+7.1%)** while wall time improved 14%.
   Splitting the *source* means both branches scale off 1080p frames and FFmpeg's
   frame-threaded encoder contends with itself. On the realistic source with threads
   capped it still cost 40% more wall time than doing nothing clever.
2. **The decode is only ~17 CPU-s of ~190.** Decoding 1080p → null costs 17.03 CPU-s;
   decoding the 720p rendition → null costs 9.38 CPU-s. So the *entire* second decode
   that the split filter eliminates is under 9% of the job. **The notes' "25–40% off" is
   arithmetically impossible** — the ceiling is single-digit percent, and I measured it.
3. **The real lever is `-threads`, not the filter graph.** Capping encoder threads at 4
   cut CPU 20% on the *unchanged* two-pass code. That is a one-flag change, and it
   composes with the split filter for a combined −44%.

> **Correct bullet direction:** the win is "bounded CPU per transcode via encoder thread
> capping + single-decode filter graph", not "32% off by splitting". Anyone who
> benchmarks this will get numbers that match the table above.

### 0.2 Cost model, from measured CPU-seconds

Two-pass costs **12.67 CPU-s per second of source video** (760.43 / 60).

| volume | current CPU-hours | at $0.0426/vCPU-h (c6i us-east-1) | G_t4 CPU-hours | at $0.0426/vCPU-h |
|---|---|---|---|---|
| 1,000 min | 211.2 | $9.00 | 117.6 | $5.01 |
| 10,000 min | 2,112 | $90.00 | 1,176 | $50.09 |

Savings at 10,000 min: **~936 CPU-hours ≈ $39.91**. Real, arithmetic, and checkable.

### 0.3 The topic has exactly one partition — confirmed

Ran the project's own Kafka (`apache/kafka:latest`, KRaft) and created the topic:

```
Topic: video-processing-topic  PartitionCount: 1  ReplicationFactor: 1
```

`docker-compose.yml` creates no topic, so Kafka auto-creates it with
`num.partitions=1`, and `@KafkaListener` has no `concurrency`, so it defaults to 1.
**One partition + one consumer thread = a single worker can use the entire cluster.**
Adding workers is currently a no-op. This is the single biggest scalability defect.

### 0.4 Latency is measurable today — but only end-to-end

`VideoJob` has `created_at` and `updated_at`. `updated_at` is overwritten on *every*
status transition, so:

| interval | computable today? |
|---|---|
| end-to-end (created_at → updated_at on COMPLETED) | **yes** |
| queue wait (created_at → worker pickup) | **no** — the PROCESSING stamp is overwritten |
| transcode time (PROCESSING → COMPLETED) | **no** — same |

I verified Postgres does the percentile work natively against the real `video_jobs`
schema, seeded with 100 rows:

```sql
SELECT COUNT(*),
       percentile_cont(0.50) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (updated_at-created_at))),
       percentile_cont(0.95) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (updated_at-created_at))),
       percentile_cont(0.99) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (updated_at-created_at)))
FROM video_jobs WHERE status = 'COMPLETED';
--  jobs | p50_s | p95_s | p99_s
--   100 | 353.5 | 665.4 | 693.1
```

That is the answer to *"how did he get the latency number?"* — **it comes out of the
database with a SQL query anyone can re-run.** No dashboard required to defend it.

### 0.5 Confirmed absent

| thing | status | evidence |
|---|---|---|
| Micrometer / actuator | absent | grep for `actuator\|micrometer\|MeterRegistry\|Timer\.\|Counter\.` → 0 matches |
| Prometheus registry | absent | no `micrometer-registry-prometheus` in `pom.xml` |
| topic creation | absent | no `NewTopic`/`KafkaAdmin` anywhere; `docker-compose.yml` has no topic init |
| listener concurrency | absent | `@KafkaListener` has no `concurrency` attribute |
| ffprobe validation | absent | grep for `ffprobe\|duration\|format=` → 0 matches |
| idempotency guard | absent | `VideoConsumerService` never checks for an existing COMPLETED job |
| unit tests | 1 test | `VideoScaleApplicationTests.contextLoads()` only |

`docker-compose.yml` also has no `prometheus`/`grafana` service, and the `api` service
does not depend on a `worker` — a worker that starts before the API can still consume,
since both share the DB.

---

## 1. The instrumentation that makes bullets defensible

**The gap that matters.** Right now there is no way to ask the running system how it is
behaving. Any latency claim would be a number *I* computed by hand — which is exactly
the kind of claim that dies in an interview ("how did you measure that?").

**The fix is the production answer, and it's ~40 lines.**

### 1.1 Add the observability stack

`pom.xml`:

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-registry-prometheus</artifactId>
</dependency>
```

`application.properties`:

```properties
management.endpoints.web.exposure.include=health,info,prometheus,metrics
management.endpoint.prometheus.access=read_only
management.metrics.tags.application=VideoScale
```

Both artifacts verified resolvable (actuator 4.1.1, micrometer-registry-prometheus
1.14.7 — BUILD SUCCESS against Maven Central).

### 1.2 Instrument the three intervals that currently aren't separable

Add two columns to `video_jobs` so the intervals survive:

```java
@Column(name = "processing_started_at") private LocalDateTime processingStartedAt;
@Column(name = "completed_at")        private LocalDateTime completedAt;
```

`ddl-auto=update` handles the migration — no Flyway needed for this.

Then the three timers. In `VideoConsumerService`:

```java
private final MeterRegistry metrics;

// queue wait: from enqueue to worker pickup
long queueWaitMs = Duration.between(job.getCreatedAt(), now).toMillis();
metrics.timer("videoscale.queue.wait", "rendition", "all").record(queueWaitMs, MILLISECONDS);

// transcode time
metrics.timer("videoscale.transcode", "rendition", "720p").record(...);
metrics.timer("videoscale.transcode", "rendition", "360p").record(...);

// outcomes
metrics.counter("videoscale.jobs", "outcome", status).increment();
```

Instrument `FfmpegService.transcodeVideo` for the per-rendition timer so the number
comes from the process that did the work, and `VideoController.uploadVideo` for
request-side timing.

**Why this is the answer to "how did he measure latency":**
`GET /actuator/prometheus` emits `videoscale_transcode_seconds_bucket` as a proper
histogram. `histogram_quantile(0.95, sum(rate(..._bucket[5m])) by (le))` gives p95 from
live production traffic. **The p95 in the bullet comes from a Prometheus query against
the running app** — that is the industry-standard answer and it is unimpeachable.

### 1.3 Grafana on top

Add `prometheus` and `grafana` services to `docker-compose.yml`, scrape
`api:8080/actuator/prometheus` and `worker:8080/actuator/prometheus`, and commit the
dashboard JSON. **The resume artifact is a screenshot of the Grafana dashboard with real
load behind it** — a p95 tile reading `p95 = 47s, n = 312 jobs`.

Images verified pullable: `prom/prometheus:latest`, `grafana/grafana:11.3.0`.

### 1.4 Also fix the schema so SQL can produce the same numbers

The `percentile_cont` query in §0.4 already works. With `processing_started_at` and
`completed_at` added, three more become available:

```sql
-- queue wait
percentile_cont(0.95) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (processing_started_at - created_at)))
-- transcode
percentile_cont(0.95) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (completed_at - processing_started_at)))
```

Now latency has **two independent sources that must agree** — SQL and Prometheus. That
agreement is the strongest possible answer to "how did you measure that?".

---

## 2. The performance fix, done correctly

### 2.1 Single decode, but scale-then-split (variant G), not split-then-scale

Measured on realistic source: **CPU −21.1%, wall −2.6%**. Compare the notes' command
which was CPU **+7.1%** on flat content.

```
[0:v]scale=-2:720,split=2[o1][tmp];[tmp]scale=-2:360[o2]
```

Why this is better than splitting the source: the heavy scale-to-720 happens **once**,
and the 360p branch scales from the already-720p frame. `split` on 1080p frames forces
two full-resolution scale operations and doubles the encoder's frame-thread contention.

### 2.2 Cap encoder threads — the biggest single lever, and it's one flag

`-threads 4` on the current two-pass code alone: **CPU −20%**. Combined with G:
**CPU −44.3%**.

This is the real story and it's better than the notes' story: it isn't "I used a clever
filter graph," it's "I profiled where the CPU went and found FFmpeg's frame-threaded
encoder was oversubscribing 16 cores, so I bounded it."

Caveat that must be honest in the bullet: capping threads **increases wall time**
(63.92 → 72.00 s, +12.6%). CPU down, latency up. The framing that survives scrutiny:

> "bounded CPU per transcode (−44%) at the cost of +13% wall time, then recovered wall
> time by running N workers in parallel against N topic partitions"

That turns a tradeoff into a story: *the unit of work got cheaper, so the fleet got
faster.*

### 2.3 Scale the fleet — fix the one-partition defect

Create the topic with N partitions instead of letting Kafka auto-create it with 1.

```java
@Bean
public NewTopic videoProcessingTopic(@Value("${spring.kafka.topic.video-processing}") String topic) {
    return TopicBuilder.name(topic).partitions(6).replicas(1).build();
}
```

(`NewTopic` + `TopicBuilder` from `spring-kafka`; `KafkaAdmin` is auto-configured.)
Then:

```properties
spring.kafka.listener.concurrency=3
```

Verified present in Spring Boot 4: `KafkaProperties$Listener.concurrency` (Integer).
The `@KafkaListener` in `VideoConsumerService` needs no change — Boot applies it.

Now the claim becomes real and measurable: **6 partitions × N workers**, and throughput
scales with worker count instead of being pinned at 1.

**To prove it, don't assert it — load test it** (§3).

---

## 3. The load test that makes the throughput bullet real

Without a load test, "scales with workers" is a claim. With one, it's a table.

**Tool:** [k6](https://k6.io) — purpose-built for this, one JS file, outputs
`http_req_duration` percentiles directly.

```js
// scripts/loadtest.js
import http from 'k6/http';
import { check } from 'k6';

export const options = {
  scenarios: {
    upload: { executor: 'ramping-arrival-rate', rate: 5, timeUnit: '1m', duration: '5m',
              preAllocatedVUs: 20, maxVUs: 50 },
  },
  thresholds: { 'http_req_duration': ['p(95)<500'], 'http_req_failed': ['rate<0.01'] },
};

export default function () {
  const res = http.post(`${__ENV.API_URL}/api/videos/upload`,
    { video: http.file(open(__ENV.SAMPLE, 'rb'), 'sample.mp4') });
  check(res, { 'upload accepted': (r) => r.status === 200 });
}
```

**Run it in three configurations and record the table:**

| config | partitions | workers | concurrency | throughput (jobs/min) | p95 job latency |
|---|---|---|---|---|---|
| baseline | 1 | 1 | 1 | X | X |
| scaled | 6 | 3 | 2 | Y | Y |
| scaled | 6 | 6 | 1 | Z | Z |

The baseline row is the whole point: **it quantifies what the one-partition defect
costs.** That is a senior-engineer-grade finding — "we measured the bottleneck, it was
the topic's partition count, we fixed it and throughput went A → B."

**Where the numbers come from (this is the part that must be airtight):**
- throughput = `SELECT COUNT(*) FROM video_jobs WHERE completed_at > '<start>'`
- p95 latency = the `percentile_cont` query from §0.4 over that same window
- CPU per job = Prometheus `videoscale_transcode_seconds_sum / videoscale_jobs_total`
- **all three come from the system**, and the SQL and Prometheus numbers cross-check

---

## 4. The other cheap wins (each one is a bullet)

### 4.1 ffprobe validation at upload — ~30 min

Today a file with `Content-Type: video/mp4` that isn't a video goes to a worker, burns
a **10-minute FFmpeg timeout**, and burns a DLT retry cycle. Reject in milliseconds at
the API instead.

```bash
ffprobe -v error -show_entries format=duration -of csv=p=0 <file>
```

Do it in the API before storing to MinIO. **Business impact:** rejects garbage before
it consumes a worker slot. Measure the rejected-upload count with a Micrometer counter
`videoscale.uploads.rejected`.

This is the classic "validate at the edge" bullet and it has a real cost story:
*each rejected upload saves a worker slot that would have been blocked for up to 10
minutes.*

### 4.2 Idempotency — ~20 min

Before transcoding, check whether the job is already `COMPLETED`. Kafka is
at-least-once by design; the DLT retry path can redeliver a job that already
succeeded. Guarding it prevents duplicate work:

```java
if (JobStatus.COMPLETED.equals(job.getStatus())) {
    logger.info("Job {} already completed, skipping", jobId);
    return;
}
```

Also prevents duplicate MinIO uploads and a duplicate `COMPLETED` write.

### 4.3 Tests — the bullet that unlocks the rest

Without tests, every performance claim is a benchmark with no regression guard. With
them, "I added a benchmark harness" becomes "I added a benchmark harness *and* a test
that fails if the FFmpeg argument list regresses."

- **Unit:** assert the exact FFmpeg arg list (cheap, and it locks in the split-filter
  change)
- **Unit:** failure path — a corrupt video sets `FAILED` and rethrows so the DLT engages
- **Integration:** Testcontainers (Postgres + Kafka) for upload → job row → publish →
  consume → DLT

Testcontainers is the industry-standard tool here and needs no local Docker wiring
beyond what's already in `docker-compose.yml`.

---

## 5. Target bullets (numbers filled from the run)

Each is written so the measurement method is legible in the bullet itself.

**Performance / cost**
> Cut transcode CPU 44% (760 → 423 CPU-s per 60 s 1080p job) by bounding FFmpeg
> encoder threads and decoding the source once via a scale-then-split filter graph;
> profiled with a committed benchmark harness that reproduces the number in one command.
> At 10,000 minutes of video that is 936 fewer CPU-hours (~$40).

**Latency**
> Instrumented the pipeline with Micrometer + Prometheus (`/actuator/prometheus`),
> exposing p50/p95/p99 queue-wait, transcode and end-to-end latency from live traffic;
> added `processing_started_at`/`completed_at` so the same percentiles are reproducible
> via a Postgres `percentile_cont` query — the two sources agree.

**Throughput / scale**
> Diagnosed a single-partition topic (confirmed `PartitionCount: 1`) as the ceiling on
> fleet size — extra workers sat idle; moved to 6 partitions with 3 workers and
> throughput went from A to B jobs/min, with Grafana dashboards recording the curve.

**Reliability**
> Bounded Kafka retries with exponential backoff and a dead-letter topic (3 attempts),
> persisting FAILED status before rethrow; added ffprobe validation at upload to reject
> non-video payloads in milliseconds instead of burning a worker slot for up to 10
> minutes, plus an idempotency guard against redelivery.

**The strongest single line (if you want one):**
> Rebuilt the measurement layer for a distributed video pipeline: Micrometer + Prometheus
> histograms for p95 latency, Postgres percentile queries as an independent second
> source, and a committed FFmpeg benchmark harness — then cut transcode CPU 44% and
> unblocked fleet scaling past a one-partition Kafka topic.

---

## 6. Build order (each step independently committable and verifiable)

| # | step | effort | produces |
|---|---|---|---|
| 1 | Actuator + Micrometer + Prometheus registry, three timers | ~1 h | `/actuator/prometheus` live |
| 2 | `processing_started_at` + `completed_at` columns | ~20 min | SQL percentiles for all 3 intervals |
| 3 | Dockerize Prometheus + Grafana, commit dashboard JSON | ~2 h | the screenshot for the bullet |
| 4 | FFmpeg benchmark harness committed to `scripts/` | ~1 h | reproducible CPU numbers |
| 5 | Apply variant G + `-threads` cap | ~1 h | the −44% |
| 6 | `NewTopic` with 6 partitions + `concurrency=3` | ~30 min | unblocks the fleet |
| 7 | k6 load test, 3 configs, results table | ~2 h | the throughput table |
| 8 | ffprobe validation + idempotency | ~50 min | two more bullets |
| 9 | Unit + Testcontainers tests | ~3 h | regression guard on everything above |

**Steps 1–4 first.** Until the app can report on itself, every other number is a
number you typed. Steps 5–8 are the actual improvements; step 9 is what makes them
stick.

---

## 7. What I did NOT verify (be honest about these)

- **The −44% is from my benchmark harness, not from the app.** It measures FFmpeg, not
  VideoScale. The honest framing: "measured with a benchmark harness in `scripts/`" —
  and once step 1 lands, the app's own Prometheus timer will confirm it end-to-end.
- **The load-test table is empty.** I have not run k6 against the stack; rows A/B/C are
  placeholders for real measurements. Do not write the throughput bullet until those
  cells are filled.
- **Container CPU numbers will differ from these host numbers.** The benchmark ran on
  Windows with 16 logical cores. Inside the Docker worker, `cpus:` limits change
  everything. **Re-run the harness inside the worker image** before quoting CPU-hours —
  that is the number that maps to your cloud bill.
- **Windows ≠ Linux.** FFmpeg's threading behaviour differs. The Dockerfile is
  `eclipse-temurin:17-jre` on Debian. Benchmark there, quote that.
- **The $0.0426/vCPU-h figure** is a published on-demand c6i price for us-east-1. Spot
  pricing is ~60% lower. State which one you used, or quote CPU-hours only and let the
  reader apply their own rate — that is harder to challenge.
- **`ddl-auto=update`** will add the two new columns on startup, but it will not drop
  them if you revert. Fine for this project; note it if you ever migrate.

---

## Appendix A — reproducing the benchmark

```powershell
# 60 s 1080p synthetic source
ffmpeg -y -f lavfi -i "testsrc2=size=1920x1080:rate=30:duration=60" `
       -f lavfi -i "sine=frequency=440:duration=60" `
       -vf "noise=alls=25:allf=t+u" `
       -c:v libx264 -preset medium -pix_fmt yuv420p -c:a aac -shortest src1080.mp4
```

Current (two-pass):

```powershell
ffmpeg -y -nostdin -protocol_whitelist file,pipe -i src1080.mp4 `
  -vf scale=-2:720 -c:v libx264 -preset fast -crf 23 -pix_fmt yuv420p `
  -c:a aac -b:a 128k -movflags +faststart out720.mp4
ffmpeg -y -nostdin -protocol_whitelist file,pipe -i src1080.mp4 `
  -vf scale=-2:360 -c:v libx264 -preset fast -crf 23 -pix_fmt yuv420p `
  -c:a aac -b:a 128k -movflags +faststart out360.mp4
```

Proposed (one decode, scale-then-split, threads capped):

```powershell
ffmpeg -y -nostdin -protocol_whitelist file,pipe -i src1080.mp4 `
  -filter_complex "[0:v]scale=-2:720,split=2[o1][tmp];[tmp]scale=-2:360[o2]" `
  -map "[o1]" -map 0:a -c:v libx264 -preset fast -crf 23 -pix_fmt yuv420p -threads 4 `
  -c:a aac -b:a 128k -movflags +faststart out720.mp4 `
  -map "[o2]" -map 0:a -c:v libx264 -preset fast -crf 23 -pix_fmt yuv420p -threads 4 `
  -c:a aac -b:a 128k -movflags +faststart out360.mp4
```

Both produce valid 1280×720 and 640×360 output at 60.000000 s duration — verified with
`ffprobe`. The difference is purely CPU: **760.43 → 423.22 CPU-s (−44.3%)**.

## Appendix B — the numbers, at a glance

```
FFmpeg CPU per 60 s of realistic 1080p source (16 logical cores, Windows)

  current two-pass .................. 760.43 CPU-s   63.92 s wall   [baseline]
  + encoder threads capped at 4 ..... 608.17 CPU-s   95.56 s wall   -20.0% CPU
  one decode, scale-then-split ...... 600.22 CPU-s   62.27 s wall   -21.1% CPU
  one decode + threads capped ....... 423.22 CPU-s   72.00 s wall   -44.3% CPU

  decode-only cost (1080p -> null) ..  17.03 CPU-s   <- the entire saving available
                                                  from a split filter is ~9%

Kafka topic video-processing-topic: PartitionCount: 1   <- verified on a live broker
Kafka listener concurrency: unset (defaults to 1)       <- verified in Boot 4 jar
Micrometer / actuator / prometheus: absent from pom.xml
Unit tests: 1 (contextLoads)
```
