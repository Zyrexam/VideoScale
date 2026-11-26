# VideoScale improvement roadmap

One file for everything: what exists, what to add, what to remove, and the order to do it.
The goal is not more features. The goal is a backend project where every claim is backed by
a number the repo can reproduce.

---

## 1. Business frame

Every metric needs a business question behind it. Use this model consistently in the README,
the dashboard, and interviews.

| Dimension | Model |
|---|---|
| Product | UGC clip platform: creators upload clips, platform produces 720p + 360p renditions for playback |
| Volume | 10,000 source-minutes/day (~7 uploads/min at 1 minute average) |
| SLA | 95% of uploads playable within 3 minutes; 99.5% job success |
| Cost target | < $0.01 per source-minute of compute |
| Failure budget | < 0.5% lost jobs; zero duplicate renditions; zero cross-tenant access |
| Operator | One on-call engineer; must detect a stuck queue before users complain |

**Honesty rule:** this is a modeled workload, not production traffic. Say "measured under a
modeled 10k minutes/day load", never "in production". Interviewers probe invented claims.

### KPIs that matter

| KPI | Why it matters | Source |
|---|---|---|
| p95 upload-to-playable | What the user feels | Micrometer timer + DB timestamps |
| Throughput (jobs/min) | Capacity per worker | Job table over a load window |
| Queue wait | Is the backlog Kafka or FFmpeg? | `queue.wait` timer |
| Transcode CPU per source-minute | What it costs | Benchmark harness |
| Failure rate | Reliability | `videoscale.jobs{outcome}` counter |
| Duplicate rate | Wasted money | Rendition count per job |
| Consumer lag | Is the fleet keeping up? | Kafka client metrics |

---

## 2. Where the project stands

### Done

- API / worker split from one artifact (`videoscale.role`), connected only by Kafka.
- Kafka at-least-once consumption with manual acknowledgement, bounded retries, and a DLT.
- Idempotency guard: a redelivered `COMPLETED` job is skipped before any FFmpeg work.
- Upload validation: `ffprobe` inspects bytes before storage or publish; invalid uploads
  return a client error and increment a rejected counter.
- Security: FFmpeg input protocol allowlist, server-generated object keys, presigned
  downloads, no shell invocation, bounded FFmpeg timeout with forced kill.
- Performance: two FFmpeg invocations collapsed into one decode with a scale-then-split
  graph and bounded encoder threads. Measured 44% less processor time on a host.
- Observability: Micrometer timers for queue wait, transcode, and end-to-end latency; job
  outcome and rejected-upload counters; `/actuator/prometheus` on API and worker.
- Schema: `processing_started_at` and `completed_at` recorded alongside `updated_at`.
- Fleet: topics created explicitly with 6 partitions; listener concurrency 3.
- Tests: FFmpeg argument construction and upload probing (4 unit tests) plus the context
  smoke test.
- Podman-based run instructions; Prometheus scrape config for API and worker.

Commit: `f905ae5` (pushed to `main`).

### Open

- Full boot verification was blocked: `minio/minio:latest` is no longer pullable from Docker
  Hub (`requested access to the resource is denied`). Fix the image reference, then re-run
  the context test and the stack.
- No load test, no results table, no dashboard screenshot.
- Benchmark number was measured on a Windows host, not inside the worker image.
- No CI, no integration tests, no auth, no outbox, no presigned upload, no cost model.

---

## 3. Target outcome

At the end, the project should produce three headline numbers without hand-waving:

1. **Cost:** CPU-seconds per source-minute, measured in the worker image, with $/1k minutes
   at a stated rate.
2. **Throughput:** jobs/min for three configurations, measured from the job table.
3. **Reliability:** lost/duplicate job count under injected failures, ideally zero.

If those three exist and are reproducible, the rest of the resume story writes itself.

---

## 4. What to add

### Phase 0 — Framing and honesty (0.5 day)

- [ ] Add the business frame from section 1 to `README.md`.
- [ ] Add a `Problem → Solution → Impact` paragraph with the three headline numbers (fill
      them after Phase 1; use `TBD` until measured).
- [ ] Add a "What this does not do" section: no auth yet, no retention policy, no HA.
- [ ] Keep the modeled-workload disclaimer.

**Unlocks:** HR can understand the project in 20 seconds. Senior devs see no inflated claims.

---

### Phase 1 — Measurement (1 week) — do this first

- [ ] Fix the MinIO image in `docker-compose.yml` (`quay.io/minio/minio:latest` or a pinned
      mirror) and re-run the stack.
- [ ] Add consumer-lag / queue-depth metrics (Micrometer Kafka client metrics or the Kafka
      exporter).
- [ ] Add Grafana to the compose stack, provisioned from a committed JSON dashboard:
      - throughput (jobs/min)
      - queue wait p50/p95/p99
      - transcode p50/p95/p99
      - end-to-end latency p50/p95/p99
      - failure rate and rejected uploads
      - consumer lag
- [ ] Write a k6 load test:
      - ramping arrival rate, mixed file sizes (e.g. 10s, 60s, 3min)
      - assert failure rate below a threshold
      - report upload latency percentiles
- [ ] Run three configurations and commit the results table:
      1. 1 partition / 1 consumer (baseline — quantifies the defect)
      2. 6 partitions / 1 worker
      3. 6 partitions / 3 workers
- [ ] Measure throughput from the `video_jobs` table over the load window, not from k6.
- [ ] Add the SQL percentile query to `docs/` and confirm it agrees with Prometheus.
- [ ] Re-run the transcode benchmark inside the worker image; commit the harness and results.
- [ ] Capture a dashboard screenshot under load into `docs/screenshots/`.

**Evidence target:**
> "Raised throughput from X to Y jobs/min (N×) by partitioning Kafka and scaling consumers,
> proven by a committed k6 load test across three configurations."
>
> "Cut compute cost 44% (760 → 423 CPU-seconds per 60s of 1080p) and verified it inside the
> worker image."

---

### Phase 2 — Correctness under failure (4–5 days)

- [ ] Add a transactional outbox:
      - `outbox` table written in the same transaction as the job row
      - poller publishes with `FOR UPDATE SKIP LOCKED`, marks sent
      - removes the crash window between DB commit and Kafka publish
- [ ] Add a status-transition guard: only `PENDING → PROCESSING → COMPLETED/FAILED`; reject
      regressions.
- [ ] Add graceful shutdown:
      - stop accepting new records on SIGTERM
      - finish or safely abandon the in-flight transcode
      - commit the offset only when the outcome is persisted
- [ ] Add DLT replay tooling (script or endpoint) so parked jobs can be re-driven.
- [ ] Add a chaos suite:
      - kill Kafka during upload
      - kill the worker mid-transcode
      - stop MinIO during upload/download
      - use Toxiproxy for network faults if useful
      - assert 0 lost jobs, 0 duplicate renditions, and record recovery time
- [ ] Test redelivery of a `PROCESSING` job after a crash (attempt counter or lease).

**Evidence target:**
> "Eliminated lost jobs under broker outages with a transactional outbox; chaos suite kills
> Kafka and the worker mid-flight and asserts 0 lost and 0 duplicate jobs."

---

### Phase 3 — Product-shaped API (1 week)

- [ ] Presigned upload flow:
      - `POST /api/uploads` → presigned PUT + jobId
      - client uploads directly to MinIO
      - `POST /api/uploads/{id}/complete` verifies the object, probes it, publishes the job
      - orphan cleanup for uploads that never complete
- [ ] Auth: Spring Security + JWT; `userId` comes from the token, never the request body.
- [ ] Multi-tenancy: every status/download/listing query is scoped to the caller.
- [ ] `GET /api/jobs` with cursor pagination and status filter (replaces the client-side
      recent-jobs list).
- [ ] Per-user upload quota and rate limit (Bucket4j + Redis).
- [ ] Completion webhook or SSE as an alternative to polling.
- [ ] `POST /api/jobs/{id}/retry` for failed jobs.

**Evidence target:**
> "Removed video bytes from the API path with presigned uploads, cutting API p95 response
> time from seconds to tens of milliseconds."
>
> "Built multi-tenant job APIs with JWT auth, cursor pagination, and Redis-backed per-user
> rate limits, enforcing ownership on every job and download endpoint."

---

### Phase 4 — Engineering credibility (3–4 days, then continuous)

- [ ] GitHub Actions: `mvn verify`, frontend lint/build, Maven cache; badge in README.
- [ ] Testcontainers full-stack test:
      - upload → completed
      - renditions exist with correct dimensions and duration
      - metrics are exposed
      - invalid upload is rejected
      - redelivered completed job does not transcode twice
- [ ] Replace `ddl-auto=update` with Flyway migrations.
- [ ] OpenAPI/Swagger UI and a versioned API path (`/api/v1/...`).
- [ ] Structured logs with a job/correlation ID.
- [ ] ADRs in `docs/adr/` for: single-pass transcode, outbox, presigned upload, partition
      sizing.
- [ ] Add indexes for the query patterns (`(status, created_at)`, `(user_id, created_at)`).

**Evidence target:**
> "Added a Testcontainers full-stack suite and GitHub Actions CI covering upload, transcode,
> completion, metrics, and idempotency."

---

### Phase 5 — Scale, cost, and deployment (optional, 1 week)

- [ ] Cost model: CPU-seconds per source-minute, $/1k minutes at a stated rate.
- [ ] Autoscaling demo: KEDA on Kafka lag (Kubernetes) or a measured compose-scale curve.
- [ ] Spot/interruption handling: fast retry or job lease.
- [ ] Prometheus alert rules for p95 latency, failure rate, and consumer lag.
- [ ] Deploy the stack to a small cloud VM; publish a live demo URL and a runbook.
- [ ] Record a short demo GIF for the README.

**Evidence target:**
> "Reduced compute cost per source-minute by 44% and validated the figure inside the worker
> image; added SLO alerts on p95 latency and consumer lag."

---

## 5. What to remove or replace

| Item | Why | Replace with | Effort |
|---|---|---|---|
| `minio/minio:latest` in compose | Docker Hub denies the pull; the stack does not start | `quay.io/minio/minio:latest` or a pinned mirror | 5 min |
| `spring.jpa.hibernate.ddl-auto=update` | Auto-DDL is not production-shaped; schema changes are invisible in review | Flyway migrations | 2 h |
| Hardcoded `minioadmin` credentials | Looks like a tutorial; leaks into the repo | Env vars + `application-local.properties`; secrets never committed | 1 h |
| Next.js as a focus area | For a backend resume it consumes time without adding depth | Keep as a thin demo; spend the time on backend evidence | — |
| Client-side recent-jobs list | Not real persistence; hides pagination and tenancy problems | Server-side `GET /api/jobs` with cursor pagination | Phase 3 |
| Unused `storeVideo(MultipartFile)` overload | Dead code after the InputStream refactor | Delete it (or keep only if a caller needs it) | 10 min |
| `docker` references in docs | The project runs on podman here | `podman compose` / `podman-compose` | done |
| Duplicate transcode timer in the consumer | Contradicted the spec and double-counted | Timer lives in `FfmpegService`, tagged | done |
| Unbounded FFmpeg encoder threads | Inflated CPU cost | Configurable `videoscale.ffmpeg.encoder-threads` | done |

### Deliberately out of scope

- Kubernetes for its own sake (only if the autoscaling demo needs it).
- Splitting into microservices; one deployable and one queue is the right shape.
- GraphQL, event sourcing, blockchain, multi-region.
- A tracing backend unless it will actually be operated.
- A second rendition set, HLS, poster frames.

---

## 6. How this maps to the three resume phases

### ATS

Keywords the project should legitimately carry after this roadmap:

`Java` `Spring Boot` `Kafka` `PostgreSQL` `Redis` `Docker` `Podman` `Kubernetes` (only if
used) `CI/CD` `GitHub Actions` `Prometheus` `Grafana` `Micrometer` `load testing` `k6`
`Testcontainers` `Flyway` `OpenAPI` `OAuth2` `JWT` `distributed systems` `event-driven`
`observability` `latency` `throughput` `scalability` `fault tolerance` `idempotency`

Do not add a tool only to add a keyword. Every keyword above has a phase that earns it.

### HR

What they need to see in the first three lines:

1. What it is: "A distributed video-processing platform that ingests creator uploads and
   produces playback renditions."
2. Scope: "Designed and built the API, worker, queue, storage, schema, and observability."
3. Impact: three numbers (cost, throughput, reliability).

The README's first paragraph must contain those three numbers once Phase 1 is done.

### Senior developer

They will open the repo and check, in order:

1. README: does it explain the why and the tradeoffs?
2. Tests: is there a full-stack test, or only a smoke test?
3. Failure handling: what happens on crash, duplicate, poison message?
4. Measurement: is the performance claim reproducible?
5. Code: constructor injection, no dead code, no secrets, no auto-DDL.
6. CI: does the build run on push?
7. History: do the commits tell a story?

The phases above are ordered to make each of those checks pass.

---

## 7. Definition of done

The project is resume-ready when all of these are true:

- [ ] `podman compose up -d` starts the full stack including Prometheus and Grafana.
- [ ] A committed k6 script reproduces the three-row throughput table.
- [ ] The dashboard screenshot in `docs/` shows live percentiles under load.
- [ ] The benchmark harness runs in the worker image and prints CPU-seconds per minute.
- [ ] Chaos tests demonstrate 0 lost and 0 duplicate jobs under injected failures.
- [ ] `mvn verify` passes in CI, including a Testcontainers full-stack test.
- [ ] No secrets, no `ddl-auto=update`, no dead endpoints.
- [ ] README states the modeled workload, the three headline numbers, and the limitations.
- [ ] Every performance claim links to the script or query that produced it.

---

## 8. Interview questions this project must answer

- What happens if the worker dies mid-transcode?
- What happens if Kafka publish fails after the DB commit?
- Why 6 partitions, and how did you size listener concurrency?
- What is your p95 upload-to-playable latency, and how do you know?
- How do you prevent duplicate renditions on redelivery?
- What breaks first at 10× traffic?
- What does one source-minute cost, and what dominates it?
- How do you detect a stuck queue before users complain?
- How do you keep tenants isolated?
- Why one FFmpeg invocation instead of two, and what did it cost in wall time?

---

## 9. Execution order

| Week | Work | Deliverable |
|---|---|---|
| 1 | Fix MinIO; load test; consumer lag; Grafana; benchmark in image | Results table, dashboard screenshot, first real numbers |
| 2 | Outbox; state guard; graceful shutdown; chaos suite | 0 lost / 0 duplicate evidence |
| 3 | Presigned upload; auth; listing/pagination; rate limit | Product-shaped API |
| 4 | CI; Testcontainers; Flyway; OpenAPI; cost model | Green build, reproducible benchmark |

Start with Week 1. It converts work already done into the numbers that make the project
legible to ATS, HR, and a senior developer at the same time.

---

## 10. Immediate next actions

1. Fix the MinIO image reference and verify the full stack boots.
2. Add consumer-lag metrics and the Grafana dashboard.
3. Write the k6 script and run the baseline configuration.
4. Fill the three headline numbers into the README.
5. Only then start Phase 2.
