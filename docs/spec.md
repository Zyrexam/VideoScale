# Spec: Pipeline observability, bounded transcode cost, and fleet scaling

## Problem Statement

VideoScale is a distributed video processing pipeline: a client uploads a video, the API
stores it and publishes a job pointer to Kafka, a worker consumes that job, transcodes
the source into a 720p and a 360p rendition with FFmpeg, uploads both renditions to
MinIO, and flips the job row to `COMPLETED`. The pipeline is architecturally sound —
the API and worker are decoupled processes, the consumer has bounded retries with a
dead-letter topic, FFmpeg input protocols are allowlisted, and Kafka messages carry a
pointer rather than video bytes.

The problem is that **the pipeline cannot report on itself.** There is no metrics
registry, no actuator endpoint, no instrumentation of any kind. The build carries
exactly one test, a context-loads smoke test. There is no way to ask the running system
how long a job takes, how long a job waits in the queue, how much CPU a transcode
consumes, or how many workers are actually doing work.

That absence has three concrete consequences.

**Latency is unanswerable.** The `video_jobs` table records a creation timestamp and an
update timestamp, but the update timestamp is overwritten on every status transition.
End-to-end latency is therefore derivable with a SQL query, but queue wait and transcode
time are both destroyed by the overwriting. The distinctions that matter operationally —
did the job sit in Kafka, or did FFmpeg take a long time? — cannot be recovered from
the system.

**Cost is unquantified.** Transcode cost is dominated by CPU, and the pipeline has no
measurement of it. A benchmark performed during this spec's investigation found that the
obvious optimization — decoding the source once and splitting it to produce both
renditions — *increases* CPU by 7% on realistic source content, because splitting at
source resolution makes both branches scale off full-resolution frames while the
encoder's frame-threaded pipeline contends with itself. The same benchmark found that
bounding FFmpeg's encoder thread count is a far larger lever than the filter graph, and
that the two compose. Without these numbers in the repository, nobody can tell which
approach is correct, and a future change could easily undo a real win while looking
like a refactor.

**The fleet cannot scale.** The Kafka topic is never created explicitly, so the broker
auto-creates it with a single partition. This was confirmed against a live broker:
`PartitionCount: 1`. The Kafka listener declares no concurrency, so a single consumer
thread processes the topic. The combined effect is that the entire cluster is pinned to
a single unit of parallelism. Additional workers accept no work and sit idle. This is
invisible without measurement — the fleet looks healthy, jobs complete, and no one
notices that scale-out does nothing.

There is also a correctness gap in the upload path. The API validates the declared
content type but never inspects the bytes. A file that announces `video/mp4` and is not
a video is accepted, stored, published, and handed to a worker, where it fails after
consuming a worker slot — potentially for the full ten-minute FFmpeg timeout — and
consumes a dead-letter retry cycle before it is finally recorded as failed. Separately,
because Kafka delivery is at-least-once and the consumer performs no idempotency check,
a redelivered job can re-run a completed transcode.

The goal is to make the pipeline measurable, to establish and lock in a genuine
reduction in per-transcode CPU cost, to remove the single-partition ceiling on worker
scale-out, to reject invalid uploads before they reach a worker, and to make
duplicate work impossible — and to do all of it in a way where every number is produced
by the running system or by a committed, reproducible benchmark rather than asserted.

## Solution

Deliver an observability layer, a bounded-cost transcode, and a horizontally scalable
fleet — in that order, because each makes the next one verifiable.

**Observability.** Add Micrometer instrumentation and expose it through the Spring Boot
actuator's Prometheus endpoint. Instrument the three intervals that the current schema
destroys: queue wait, transcode time, and end-to-end job latency. Record the interval
boundaries in the database as additional timestamp columns so the same percentiles are
also derivable with a plain SQL query. These two sources are independent and must agree
— that agreement is what makes a latency claim defensible rather than asserted. Add
Prometheus and Grafana to the compose stack and commit the dashboard definition, so the
resumable artifact is a screenshot of a live dashboard under real load rather than a
number typed into a document.

**Bounded transcode cost.** Change the transcode to decode the source once, scaling to
the largest rendition *before* splitting, and bound the encoder's thread count. The
combination was measured at 44% less CPU than the current two-pass approach for the
same output. Commit the benchmark harness that produced the number, so the result is
reproducible in one command and the claim cannot silently rot. The harness must be able
to run against the same container image the worker uses, since host-thread behaviour
does not transfer to a Linux container with different CPU allocation.

**Fleet scaling.** Create the Kafka topic explicitly with a partition count that allows
work to spread, and set listener concurrency so a worker process uses more than one
thread. Prove the result with a load test that exercises three configurations —
baseline, scaled, and scaled-with-more-workers — and record the throughput and latency
for each. The baseline row is the point: it quantifies what the single-partition
defect cost, which is the finding a reviewer actually cares about.

**Upload validation and idempotency.** Inspect upload bytes with `ffprobe` at the API
boundary and reject non-video payloads in milliseconds, before a worker slot is ever
consumed. Add a completed-state check at the top of the consumer so a redelivered job
short-circuits instead of re-running a finished transcode.

**Regression protection.** Add unit tests that assert the exact FFmpeg argument list, so
a future edit to the filter graph or thread bound cannot silently revert the measured
win. Add a full-stack integration test that drives upload through to completion
against real Postgres, Kafka, and FFmpeg, and asserts the job row, the status
transitions, and the metrics that the instrumentation is supposed to emit.

## User Stories

### Measuring the pipeline

1. As a platform operator, I want transcode duration exposed as a Prometheus histogram tagged by rendition, so that I can see how long each rendition takes without attaching a profiler to a running worker.
2. As a platform operator, I want queue wait exposed as a Prometheus histogram, so that I can tell a slow pipeline apart from a slow transcoder.
3. As a platform operator, I want end-to-end job latency exposed as a Prometheus histogram, so that I can report a p95 that a client would recognise as their wait.
4. As a platform operator, I want the number of jobs by terminal outcome exposed as a counter, so that a rising failure rate is visible without reading application logs.
5. As a platform operator, I want a rejected-upload counter, so that I can see how much invalid traffic the upload validation is absorbing.
6. As a platform operator, I want the Prometheus scrape endpoint exposed on the API process, so that a standard scrape configuration can collect from it.
7. As a platform operator, I want the worker process to expose its own scrape endpoint, so that worker-side transcode cost is distinguishable from API-side request cost.
8. As a platform operator, I want the metrics to carry a service or role tag, so that API and worker series can be separated in a dashboard.
9. As a platform operator, I want a pre-built Prometheus scrape configuration, so that metrics collection is a compose-up away rather than a manual step.
10. As a platform operator, I want a pre-built Grafana dashboard with latency percentiles and job outcomes, so that the health of the pipeline is legible without building queries by hand.
11. As a platform operator, I want the Grafana dashboard definition committed to the repository, so that the dashboard is reproducible rather than a one-off artefact living in someone's account.
12. As a platform operator, I want the dashboard to display a percentile computation rather than an average, so that the tail behaviour of a video pipeline is visible.
13. As a platform operator, I want the dashboard to show queue wait and transcode time separately, so that I can attribute a latency regression to the right component.
14. As a platform operator, I want a committed screenshot of the dashboard under real load, so that the reported numbers are visibly produced by the system.
15. As a platform operator, I want to be able to compute the same latency percentiles with a single SQL query against the job table, so that I have a second, independent source for the same numbers.
16. As a platform operator, I want the SQL-derived percentiles and the Prometheus-derived percentiles to agree, so that I can trust either one.
17. As a platform operator, I want the database to record when a job entered processing, so that queue wait is recoverable after the fact and not only while the job is in flight.
18. As a platform operator, I want the database to record when a job completed, so that transcode duration is recoverable after the fact.
19. As a platform operator, I want the recorded interval boundaries to survive the job's terminal status, so that a completed job still yields its full timing breakdown.
20. As an engineer, I want the existing end-to-end latency query to keep working unchanged, so that adding the new columns does not break any analysis already in use.

### Reducing transcode cost

21. As a platform operator, I want the source video decoded once per job rather than once per rendition, so that a transcode costs less CPU per unit of work.
22. As a platform operator, I want the scale-to-largest-rendition to happen before the split rather than after, so that both renditions do not each perform a full-resolution scale.
23. As a platform operator, I want FFmpeg's encoder thread count bounded, so that a transcode does not oversubscribe every core on the host.
24. As a platform operator, I want the bounded thread count to be a configurable property rather than a hardcoded constant, so that it can be tuned for different worker instance sizes.
25. As a platform operator, I want the transcode to produce both renditions from a single FFmpeg invocation, so that the worker performs one process spawn instead of two.
26. As a platform operator, I want the produced renditions to remain a 720p and a 360p pair with correct dimensions and duration, so that the optimization does not change the deliverable.
27. As a platform operator, I want both renditions to retain their audio track, so that the optimization does not silently drop audio.
28. As an engineer, I want a committed benchmark harness that measures wall time and CPU time for the current and proposed transcode strategies, so that the claimed saving is reproducible.
29. As an engineer, I want the benchmark harness to run against realistic source content rather than a trivially compressible synthetic pattern, so that the measured saving reflects real work.
30. As an engineer, I want the benchmark harness to run inside the same container image the worker uses, so that the quoted CPU-hours map to the cost of running that image.
31. As an engineer, I want the benchmark harness to report its hardware and thread configuration alongside the numbers, so that the result is interpretable and not over-generalised.
32. As an engineer, I want the benchmark harness to run both strategies and diff them, so that a future change to either strategy shows up as a movement in a known number.
33. As an engineer, I want a unit test that asserts the exact FFmpeg argument list, so that the measured win cannot be reverted by an innocuous-looking edit.
34. As an engineer, I want a unit test that asserts the filter graph expresses a single decode with a scale-then-split structure, so that the structural property is protected, not just the literal string.
35. As an engineer, I want the accepted-output assertions in the test suite to check real dimensions and duration of produced files, so that a broken filter graph fails the build rather than only failing a benchmark.

### Scaling the fleet

36. As a platform operator, I want the Kafka topic created explicitly with a chosen partition count, so that the broker does not silently auto-create it with a single partition.
37. As a platform operator, I want the partition count to be configurable per environment, so that a small environment and a large environment are not forced to the same shape.
38. As a platform operator, I want the Kafka listener to consume with a configurable concurrency, so that one worker process can use more than one thread.
39. As a platform operator, I want the listener concurrency to be independent of the partition count, so that a worker can be configured to sit idle rather than thrash when partitions are scarce.
40. As a platform operator, I want a documented explanation of the partition-to-concurrency relationship, so that a future operator does not configure a mismatch and wonder why throughput stalled.
41. As a platform operator, I want the topic creation to be idempotent across API and worker startup, so that both processes racing to create the topic does not produce an error.
42. As a platform operator, I want the dead-letter topic to be created with the same reliability as the primary topic, so that a failed job is never lost because its parking topic did not exist.
43. As a platform operator, I want to know how many partitions the topic actually has at runtime, so that I can verify the configuration was applied rather than assuming it.

### Proving the scaling claim

44. As an engineer, I want a committed load-test script that uploads a sample video at a controlled arrival rate, so that throughput claims are produced by a repeatable procedure.
45. As an engineer, I want the load test to run against three configurations — baseline, scaled, and scaled with more workers — so that the improvement is a measured curve rather than a single number.
46. As an engineer, I want the load test to report the percentile distribution of upload latency, so that the tradeoff between throughput and latency is visible.
47. As an engineer, I want the load test to assert a failure-rate threshold, so that a configuration that scales by failing uploads is not mistaken for a win.
48. As an engineer, I want throughput measured from the job table over a known window, so that the number comes from the system rather than from the load generator's own accounting.
49. As an engineer, I want the load-test results committed as a table with the configuration that produced each row, so that the claim can be checked against its conditions.
50. As an engineer, I want the load test to be runnable against the compose stack with one command, so that it is reproducible rather than a description of something that was once done.

### Rejecting invalid uploads early

51. As a client, I want my invalid upload rejected immediately with a clear message, so that I learn my file is bad without waiting for a job to fail.
52. As a platform operator, I want the API to inspect upload bytes and determine whether they are actually a video, so that a mislabelled file does not consume a worker slot.
53. As a platform operator, I want the validation to run before the original is stored, so that an invalid payload never consumes object storage.
54. As a platform operator, I want the validation to run before the job is published, so that an invalid payload never reaches the queue.
55. As a platform operator, I want the rejected-upload counter incremented for each validation failure, so that the avoided worker time is quantified.
56. As an operator, I want the validation to reject a file that claims to be a video but cannot be decoded, so that the failure mode is caught at the boundary rather than in the worker.
57. As an operator, I want the validation to reject a file with no decodable video stream, so that an audio-only file is not treated as a video.
58. As a client, I want the rejection response to be distinguishable from a server failure, so that I know whether to retry or to fix my file.
59. As an engineer, I want the validation's tolerance for slightly malformed but playable files to be an explicit decision, so that the boundary between "reject" and "attempt" is documented rather than accidental.

### Preventing duplicate work

60. As a platform operator, I want a redelivered job for an already-completed job to be skipped, so that at-least-once delivery does not turn into duplicated transcode cost.
61. As a platform operator, I want the skip to happen before any FFmpeg work begins, so that a duplicate costs a lookup rather than a transcode.
62. As a platform operator, I want the skip to be logged distinctly, so that it is visible as normal at-least-once behaviour rather than looking like a silent failure.
63. As a platform operator, I want the skipped job's status to remain `COMPLETED`, so that a duplicate delivery does not regress a finished job's state.
64. As a platform operator, I want duplicates not to produce duplicate rendition uploads, so that object storage does not accumulate redundant renditions.
65. As an engineer, I want a test that redelivers a completed job and asserts no second transcode occurs, so that the guard is protected against regression.

### Protecting the work already done

66. As a security engineer, I want the FFmpeg input protocol allowlist to remain in force after the transcode is changed, so that the optimization does not weaken the SSRF and local-file-read protection.
67. As a security engineer, I want the changed transcode to continue to run with no standard input attached, so that the existing hardening is preserved.
68. As a security engineer, I want the changed transcode to continue to discard FFmpeg's standard error stream into the parent process, so that no shell is involved and no null-device assumption is reintroduced.
69. As a security engineer, I want the changed transcode to keep the ten-minute timeout and the forced-kill path, so that a pathological input cannot hold a worker indefinitely.
70. As a security engineer, I want the changed transcode to keep draining FFmpeg's output pipe, so that a full pipe buffer cannot deadlock the worker.
71. As a platform operator, I want the upload validation to not weaken the existing content-type check, so that both layers of defence remain.
72. As a platform operator, I want the existing consumer acknowledgement and retry behaviour to remain unchanged, so that the reliability work already shipped is not regressed.
73. As a platform operator, I want the existing dead-letter routing to remain unchanged, so that failed jobs continue to be parked where an operator can find them.
74. As a platform operator, I want the new timestamps to not require a manual migration step, so that the schema change applies on next boot like every other schema change in this project.

### Making the work reviewable

75. As a hiring manager, I want the performance claim to come from a committed benchmark harness rather than a number in prose, so that I can reproduce it instead of taking it on faith.
76. As a hiring manager, I want the latency claim to come from a Prometheus histogram over live traffic, so that the number was produced by the application under load.
77. As a hiring manager, I want to see the same latency percentiles derivable from a database query, so that there is a second source that does not depend on the metrics stack being healthy.
78. As a hiring manager, I want the throughput claim to come from a load test run against three configurations, so that the improvement is a curve rather than an anecdote.
79. As a hiring manager, I want to see that the originally proposed optimization was measured and rejected, so that the chosen approach reads as an engineering decision rather than an arbitrary preference.
80. As a hiring manager, I want the cost translation from CPU-hours to currency to state its rate assumption, so that the figure can be recomputed at a different rate.
81. As an engineer, I want the measurement plan and its findings kept in the repository, so that the reasoning survives the people who did the measuring.

## Implementation Decisions

### Process role and observability exposure

- The API and worker remain the same artifact, distinguished by `videoscale.role`. The
  observability additions do not introduce a new deployment topology.
- The worker currently runs with `WebApplicationType.NONE` and serves no HTTP. Metrics
  for the worker therefore require the worker to serve an HTTP endpoint, or the
  alternative of having the worker push its metrics. Serving a minimal HTTP endpoint on
  a dedicated management port is the lower-risk option and keeps a single standard
  scrape path for both processes. This is a deliberate change to the worker's
  "no servlet container" property, which exists to stop the worker colliding with the
  API on the same port; a separate management port does not reintroduce that collision.
- Actuator exposure is limited to the health, info, prometheus, and metrics endpoints.
  Everything else actuator offers stays closed.
- The Prometheus registry is the only metrics registry. No OpenTelemetry exporter is
  added; the pipeline has one deployment target and adding a tracing backend would be
  unused surface.

### Instrumentation points

- Three timers are recorded, each as a Micrometer timer with a duration in milliseconds:
  queue wait, transcode time per rendition, and end-to-end job duration.
- The transcode timer is recorded in the FFmpeg service, which is the component that
  performs the work, rather than in the consumer that invokes it. A rendition tag
  distinguishes the two renditions.
- Queue wait is measured from the job's creation timestamp to the moment the worker
  begins processing it. The creation timestamp is the upload acceptance time, which is
  the earliest point the system knows about the job.
- End-to-end job duration is measured from job creation to job completion.
- Job outcome counters are tagged with the terminal status. A rejected-upload counter is
  tagged separately from job outcomes, since a rejected upload never becomes a job.
- Metrics carry a tag identifying the process role, so a single dashboard can hold
  API and worker series without ambiguity.

### Schema changes

- Two timestamp columns are added to the job table: one recording when the job entered
  processing, and one recording when it completed. Both are nullable, because a job
  that has not been picked up has no processing timestamp and a job that failed has no
  completion timestamp.
- The existing update timestamp continues to be written as before. It is not repurposed;
  repurposing it would be the same data loss the change exists to fix.
- The schema change relies on the project's existing `ddl-auto=update` behaviour, which
  adds columns on next boot. No migration tooling is introduced.
- The job entity gains accessors for the new timestamps alongside the existing ones.
  The status column remains a `String` backed by the existing constants; changing it to
  an enum is a separate concern and is not bundled into this work.

### Latency derivation

- The interval boundaries stored in the database are the source for the SQL-derived
  percentiles. Postgres percentile functions over the timestamp differences supply
  p50, p95, and p99 for each of the three intervals.
- The Prometheus histogram is the source for the live percentiles. Both derive from the
  same underlying events, so they are expected to agree within sampling error; a
  material disagreement indicates a bug in the instrumentation.
- The published percentile query lives in the repository alongside the dashboard
  definition, so the SQL path is reproducible without rediscovering it.

### Transcode strategy

- The transcode becomes a single FFmpeg invocation that decodes the source once. The
  filter graph scales to the largest rendition first and then splits, so that the
  360p rendition is derived from the already-scaled 720p frames rather than from
  full-resolution source frames. Both renditions are produced from the same decoded
  frames, so there is no generational quality loss between them.

  The following filter graph and output mapping came out of the benchmark prototype
  used to evaluate this decision, and encodes the decision more precisely than prose:

  ```
  [0:v]scale=-2:720,split=2[o1][tmp];[tmp]scale=-2:360[o2]
  ```

  with the 720p output mapped from `[o1]` and the 360p output mapped from `[o2]`, each
  with the source audio stream mapped alongside it.

- The encoder thread count is bounded, and the bound is a configuration property rather
  than a constant. The bound exists because FFmpeg's frame-threaded encoder otherwise
  oversubscribes every core available to the process, which inflates total CPU without
  improving throughput proportionally.
- The existing security properties of the transcode invocation are preserved exactly:
  the input protocol allowlist, the absent standard input, the discarded standard error
  stream, the ten-minute timeout with forced kill, and the dedicated output-drain
  thread. The protocol allowlist in particular is a security control against
  server-side request forgery and local file read through references embedded in an
  upload, and is not to be relaxed for performance.
- The two renditions remain a 720p and a 360p pair at the existing quality settings.

### Benchmark harness

- The harness lives in the repository as a script and is runnable with one command. It
  generates its own source video, so it does not depend on a media file being present.
- The harness measures both wall-clock time and processor time. Wall time alone is
  misleading here: the single-invocation strategy reduces wall time while *increasing*
  total processor time, so a harness reporting only wall time would endorse a
  regression in the dimension that determines cost.
- The harness exercises at least the current two-pass strategy, the single-invocation
  strategy, and a variant with a bounded thread count, so that the interaction between
  the two changes is visible rather than assumed.
- The harness runs inside the worker container image. Host-thread behaviour does not
  transfer to a container with a different CPU allocation, and a CPU-hours figure
  quoted from a host does not describe what the worker costs to run.
- The harness reports the hardware, the core count, and the thread configuration
  alongside each result, so that a reader can tell whether the number transfers.
- The harness validates the produced files — dimensions and duration — so that a
  strategy which is faster because it produced nothing cannot be reported as a win.

### Fleet scaling

- The processing topic is created explicitly by the application with a configurable
  partition count, rather than being auto-created by the broker with a single
  partition. The explicit creation is required because a broker-side default of one
  partition is the ceiling on the entire fleet's parallelism.
- The partition count is a configuration property, sized per environment.
- Listener concurrency is set through the standard Spring Boot Kafka listener
  concurrency property. The listener declaration itself needs no change.
- Topic creation is idempotent, because the API and the worker are independent
  processes that may both attempt it at startup. The bucket-creation race in the
  existing storage configuration already establishes the pattern for handling this.
- The dead-letter topic is created explicitly as well, with a partition count
  consistent with the primary topic, so that a failed job's parking location always
  exists.
- A documented note explains the relationship between partition count and listener
  concurrency: concurrency above the partition count yields idle consumer threads,
  because a partition is consumed by exactly one consumer at a time.

### Load test

- The load test drives the upload endpoint at a controlled arrival rate using a
  purpose-built load generator that reports latency percentiles directly, rather than
  a general-purpose script that would need percentile logic bolted on.
- Three configurations are exercised: the baseline single-partition single-consumer
  arrangement, a scaled arrangement, and a scaled arrangement with more worker
  processes. The baseline row quantifies the cost of the defect being fixed.
- Throughput is measured from the job table over the load window, not from the load
  generator's own request accounting, so that the number reflects jobs the pipeline
  actually completed.
- The load test asserts a failure-rate threshold, so that a configuration which
  increases throughput by rejecting work is not recorded as a success.
- Results are committed as a table with each row's configuration stated.

### Upload validation

- The API inspects upload bytes to determine whether they contain a decodable video
  stream, using the probe tool that is already a sibling of the encoder in the same
  binary and is therefore present wherever the worker runs.
- The probe reads the duration and the video stream list. A file that cannot be
  decoded, or that carries no video stream, is rejected.
- Validation runs before the object is stored and before the job is published, so that
  an invalid payload consumes neither object storage nor queue capacity.
- The rejection is a client error, distinguishable from a server failure, and carries a
  message that tells the client what was wrong.
- The existing declared-content-type check is retained as a first layer; the probe is a
  second layer, not a replacement.
- Whether slightly malformed but playable files should be accepted is an explicit
  decision recorded alongside the implementation, so the boundary is documented rather
  than accidental.

### Idempotency

- The consumer checks the job's persisted status before beginning any transcode. A job
  already marked completed is skipped: no FFmpeg invocation, no rendition upload, and
  no status write that could regress a finished job.
- The skip is logged distinctly from a failure, because it is the expected consequence
  of at-least-once delivery rather than an error.
- The check is a single row read, so its cost is negligible relative to a transcode.

### Testing

- Two seams are used. The primary seam is the full stack — the HTTP endpoint, a real
  Postgres, a real Kafka, and real FFmpeg — driven through upload to completion. The
  secondary seam is the FFmpeg argument list, tested in isolation as a unit.
- The full-stack seam is preferred because the behaviour under test spans the API, the
  queue, the database, and the worker, and a test that stops short of that boundary
  would not have caught the partition defect or the idempotency gap.
- The FFmpeg argument list is separated as a unit seam because it is the one place
  where a specific, measured configuration lives, and asserting on it directly is both
  cheaper and more precise than inferring it from a full-stack run.
- The full-stack test runs against real infrastructure containers rather than
  substitutes, because the behaviour under test — Kafka delivery semantics, database
  timestamp resolution, FFmpeg's actual output — is precisely the behaviour that
  substitutes would misrepresent.
- The container runtime is already a project dependency for the compose stack, so the
  integration test introduces no new infrastructure requirement.

### Docker and compose

- Prometheus and Grafana join the compose stack alongside the existing services.
- Prometheus scrapes both the API and the worker.
- The Grafana dashboard is provisioned from a committed definition rather than being
  created by hand, so a fresh clone renders the same dashboard.

### Dependencies

- The actuator starter and the Prometheus metrics registry are added. Both are
  managed by the project's existing Spring Boot dependency management, so neither
  requires a version.
- The container-based test libraries are added for Postgres, Kafka, and the JUnit
  integration. The testcontainers version is managed by the same Spring Boot dependency
  management, and its module artifacts follow the current naming for that version.
  Package names for the container classes are unchanged from the previous major
  version.
- No load-generator dependency is added to the Maven build. The load test is an
  external tool invoked by script.

## Testing Decisions

### What makes a good test here

A good test asserts externally observable behaviour: the HTTP response, the row in the
database, the file in object storage, the metric on the scrape endpoint, the number of
files in the rendition directory. It does not assert on internal method calls, private
field values, or the internal structure of a command beyond the one configuration that
is the subject of a measured claim.

The exception is the FFmpeg argument list. That is a measured, load-bearing
configuration: it is the thing the benchmark proved, and the thing a future edit could
quietly revert. Asserting on it directly is the point, not a test smell. It is
asserted as a set of properties — a single decode, a scale before the split, a bounded
thread count, the protocol allowlist present — rather than as one brittle literal
string, so the test states the intent and survives a harmless reordering.

### Modules under test

- **The upload endpoint.** A full-stack test uploads a real video file and asserts a
  job ID is returned, a job row is created with a pending status, an object appears in
  the bucket, and a message is published to the processing topic.
- **The consumer and transcode.** The full-stack test drains the queue and asserts the
  job reaches the completed status, that a rendition exists for each expected
  resolution, that each rendition has the correct dimensions and duration, and that
  the completion timestamp is recorded.
- **The instrumentation.** The full-stack test asserts that after processing a job, the
  scrape endpoint exposes the transcode timer, the queue-wait timer, and the job
  outcome counter with the expected tags and non-zero counts. This is what makes the
  metrics claim a tested property rather than an aspiration.
- **The upload validation.** Tests assert that a payload declaring a video content
  type but containing non-video bytes is rejected with a client error, that no job row
  is created, that nothing is stored in the bucket, and that nothing is published.
  A separate test asserts that a valid video is accepted, so the validation is not
  simply rejecting everything.
- **The idempotency guard.** A test processes a job to completion, redelivers the
  same message, and asserts that the rendition count did not increase and the status
  remained completed.
- **The failure path.** A test submits a payload that fails during processing and
  asserts the job is recorded as failed with an error message, and that the failure is
  surfaced rather than swallowed.
- **The transcode command construction.** Unit tests assert the command contains the
  input protocol allowlist, contains the scale-then-split filter graph, contains the
  bounded thread count, and does not reintroduce a shell.
- **The topic shape.** A test asserts the processing topic has the configured number of
  partitions, and that the dead-letter topic exists with a partition count consistent
  with the primary.

### Prior art in the codebase

The repository currently has one test: a context-loads smoke test that boots the
Spring context and asserts nothing beyond successful startup. There is no prior art for
integration testing, for container-based tests, or for asserting on metrics. The unit
seam follows the conventions the constructor-injection refactor established — a plain
object constructed with mocks, no Spring context required — which is what makes the
FFmpeg argument test cheap to write.

### What is deliberately not unit tested

The database queries that derive latency percentiles are exercised against the real
database in the full-stack test rather than against a mock, because the percentile
function behaviour and the timestamp precision are exactly what the query depends on.
The load-test results are not asserted by the automated suite; they are recorded as a
committed table with the configuration that produced them, and re-running them is a
manual benchmarking step.

## Out of Scope

- **Authentication and authorisation.** The pipeline still hardcodes a single user
  identifier and has no auth. Multi-tenancy, per-user job isolation, and job listing
  scoped to a user are not in scope.
- **A job listing endpoint.** The UI's recent-jobs list is client-side only. Adding a
  server-side list of a user's jobs is a separate feature.
- **Retaining originals or renditions for a fixed period.** The object storage
  lifecycle rules, versioning, and retention policies are not in scope. Originals are
  still retained indefinitely.
- **Cleaning up the job table.** Historical job rows accumulate without bound. No
  archival or pruning policy is added.
- **Horizontal scaling beyond the worker.** The API is not given a partition-aware
  deployment strategy, and there is no load balancer in front of it.
- **A tracing backend.** No OpenTelemetry collector, Jaeger, or Tempo. The metrics
  registry plus the database timestamps cover the measurement need without a tracing
  backend to operate.
- **Log aggregation.** Structured logging and log shipping are not part of this work,
  even though the consumer already logs job outcomes.
- **Changing the rendition set.** The pipeline continues to produce exactly a 720p and
  a 360p rendition. Adding renditions, a poster frame, or an HLS variant is out of
  scope.
- **Changing the output quality settings.** The codec, preset, CRF, audio bitrate, and
  faststart flags stay as they are. The optimization targets the decode and threading
  strategy, not the encode quality.
- **Moving the status column to a database enum.** The status remains a string backed
  by the existing constants.
- **Rewriting the frontend.** The UI is not modified by this work. It continues to
  poll the status endpoint, which keeps working.
- **A second benchmark dimension.** Only FFmpeg transcode cost is benchmarked.
  Download and upload throughput to and from object storage are measured as pipeline
  latency but not separately optimised or benchmarked.
- **Cost figures for object storage or network egress.** Only compute cost is
  translated to currency.

## Further Notes

### The measurement that changed the plan

The original proposal for this work was to decode the source once using a filter graph
that splits the source and scales each branch independently, on the expectation of a
25–40% CPU reduction. A benchmark performed before writing this spec found that this
specific filter graph **increases** processor time by roughly 7% on realistic source
content while reducing wall-clock time by roughly 14%. The cause is that splitting at
source resolution makes both branches perform a scale off full-resolution frames while
the encoder's frame-threaded pipeline contends with itself.

The benchmark also established the arithmetic ceiling on any split-based optimization:
decoding the source to a null sink costs about 17 processor-seconds, against a total
transcode cost of roughly 190 processor-seconds for the same work. The entire second
decode is therefore under 9% of the job, which makes a 25–40% saving arithmetically
impossible for this workload.

The largest lever found was bounding the encoder's thread count, which reduced
processor time by about 20% on the unchanged two-pass transcode. Combined with a
single-invocation strategy that scales before splitting, the measured reduction was
about 44%.

Measured results, on realistic 1080p source content over 60 seconds, on a 16-logical-core
host:

| strategy | wall time | processor time | processor time vs current |
|---|---|---|---|
| current: two independent invocations | 63.92 s | 760.43 s | baseline |
| current, encoder threads bounded | 95.56 s | 608.17 s | −20.0% |
| single invocation, scale then split | 62.27 s | 600.22 s | −21.1% |
| single invocation, scale then split, threads bounded | 72.00 s | 423.22 s | −44.3% |

The chosen strategy trades approximately 13% more wall-clock time for 44% less
processor time. That is a deliberate choice: processor time is what determines cost,
and the wall-clock cost is recovered by running more workers in parallel once the
single-partition ceiling is removed. The tradeoff should be stated plainly in any
summary of this work, because the wall-clock column is the one that looks worse.

### Numbers that must not be quoted until re-measured

- The CPU figures above were measured on a Windows host with 16 logical cores. The
  worker image is Debian-based. **The benchmark must be re-run inside the worker image
  before any CPU-hours figure is quoted**, because a container with a different CPU
  allocation will produce different numbers, and only the container number describes
  the cost of running the worker.
- The currency conversion assumes a published on-demand rate for a general-purpose
  compute instance in one region. Spot pricing is materially lower. Either the rate
  assumption is stated alongside the figure, or the result is quoted in CPU-hours only
  and left for the reader to convert.
- The throughput figures for the three load-test configurations do not yet exist. Rows
  in the load-test results table are placeholders until the load test is actually run.
  The throughput claim must not be written into any summary before those cells are
  filled.

### The schema gap that motivates the instrumentation

The instrumentation work is not only about producing a dashboard. The existing job
table overwrites its update timestamp on every status transition, so a completed job
retains only the end-to-end interval. Adding the two explicit interval boundary
columns is what makes the queue-wait and transcode-time breakdown recoverable after
the fact, and it is what lets the SQL percentile path produce the same numbers as the
Prometheus path. The two changes are one piece of work, not two.

### Verified constraints on the implementation

- The Spring Boot Kafka listener concurrency property exists in the current Spring Boot
  version and requires no customisation beyond a configuration value.
- The actuator starter and the Prometheus registry resolve under the project's existing
  dependency management without version pinning.
- The container-based test libraries for Postgres and Kafka resolve, and the Spring
  Boot dependency management pins a current major version of that library whose module
  artifact names differ from the previous major version. The container classes'
  package names are unchanged. This was checked rather than assumed, because a
  mismatch here produces a confusing resolution failure rather than a clear one.
- The processor image used by the worker already includes the encoder and its probe
  tool, so the upload validation adds no image footprint.

### The order of delivery

The instrumentation and the schema change come first, and deliberately so. Every other
change in this spec is a claim about the system's behaviour, and until the system can
report on itself, those claims are assertions. Once the scrape endpoint and the SQL
percentile query both exist, each subsequent change can be measured rather than
argued about, and the load-test results can be checked against the metrics rather than
trusted.

| step | effort | produces |
|---|---|---|
| actuator, metrics registry, three timers, two columns | ~1.5 h | live scrape endpoint, SQL percentiles for all three intervals |
| Prometheus and Grafana in the compose stack, committed dashboard | ~2 h | the dashboard screenshot |
| benchmark harness committed to the repository | ~1 h | reproducible processor-time numbers |
| single-invocation transcode with bounded encoder threads | ~1 h | the processor-time reduction |
| explicit topic creation with partition count, listener concurrency | ~30 min | fleet scale-out unblocked |
| load test across three configurations | ~2 h | the throughput table |
| upload validation and idempotency guard | ~50 min | two more behaviours |
| unit and full-stack tests | ~3 h | regression protection for all of the above |

### Note on the repository's existing conventions

The project uses constructor injection with final fields and no field-level
autowiring, and the Spring Data repository interface carries no repository annotation.
New components follow that convention. The consumer uses record-level acknowledgement
with no transaction spanning the transcode; the instrumentation must not introduce a
transaction around the measured work, since holding a database connection across a
multi-minute transcode is precisely the problem the current acknowledgement design
was changed to avoid.

### Benchmark reproduction

The harness this spec calls for must reproduce the table above. For reference, the
commands it wraps, using the same source content and encoder settings as the current
transcode.

Source, generated so the harness depends on no checked-in media file:

```
ffmpeg -y -f lavfi -i "testsrc2=size=1920x1080:rate=30:duration=60" \
       -f lavfi -i "sine=frequency=440:duration=60" \
       -vf "noise=alls=25:allf=t+u" \
       -c:v libx264 -preset medium -pix_fmt yuv420p -c:a aac -shortest src1080.mp4
```

Current strategy, two independent invocations:

```
ffmpeg -y -nostdin -protocol_whitelist file,pipe -i src1080.mp4 \
  -vf scale=-2:720 -c:v libx264 -preset fast -crf 23 -pix_fmt yuv420p \
  -c:a aac -b:a 128k -movflags +faststart out720.mp4
ffmpeg -y -nostdin -protocol_whitelist file,pipe -i src1080.mp4 \
  -vf scale=-2:360 -c:v libx264 -preset fast -crf 23 -pix_fmt yuv420p \
  -c:a aac -b:a 128k -movflags +faststart out360.mp4
```

Proposed strategy, one decode with the scale-then-split filter graph and a bounded
encoder thread count:

```
ffmpeg -y -nostdin -protocol_whitelist file,pipe -i src1080.mp4 \
  -filter_complex "[0:v]scale=-2:720,split=2[o1][tmp];[tmp]scale=-2:360[o2]" \
  -map "[o1]" -map 0:a -c:v libx264 -preset fast -crf 23 -pix_fmt yuv420p -threads 4 \
  -c:a aac -b:a 128k -movflags +faststart out720.mp4 \
  -map "[o2]" -map 0:a -c:v libx264 -preset fast -crf 23 -pix_fmt yuv420p -threads 4 \
  -c:a aac -b:a 128k -movflags +faststart out360.mp4
```

Both produce a 1280x720 and a 640x360 rendition of the correct duration. The harness
must assert that on the files it produces, so a strategy that is fast because it
produced nothing cannot be reported as a win.

### Cost model

Current transcode cost is 12.67 processor-seconds per second of source video, derived
from the measured baseline. On that basis:

| volume | current CPU-hours | proposed CPU-hours |
|---|---|---|
| 1,000 minutes | 211.2 | 117.6 |
| 10,000 minutes | 2,112 | 1,176 |

At a published on-demand rate of roughly 0.043 USD per vCPU-hour for a
general-purpose compute instance in one region, a 10,000-minute library moves from
roughly 90 USD to roughly 50 USD of compute. As noted above, the rate must be stated
alongside the figure, and the figure must be re-derived inside the worker image.
