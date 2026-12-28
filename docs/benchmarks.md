# Capacity benchmarks

English · [简体中文](benchmarks.zh-CN.md) · [Documentation](README.md)

The [v0.0.4 allocation tests](#allocations) and [Messages → Chat latency comparison](#messages-chat) measure specific operations. The capacity results below come from an earlier Chat SSE test.

> [!NOTE]
> The historical billing trials used **`full` billing, `leased` prepaid reservations and full diagnostics**. The three-process deployment passed at 3,300 requests/s and the embedded deployment at 2,700 requests/s. **All 720,000 debits** across the two highest passing windows used leases. Zero used per-request holds (`strict`). Measure capacity separately for the [default `strict` mode](configuration.md#billing-and-media).

The 17 December 2026 measurements used an earlier build of Zooway and a local simulator returning a 501-byte Chat SSE body. They exclude model generation, internet latency, TLS and ingress. Test longer with your own traffic and storage before setting production limits.

## Historical Chat SSE capacity

TPS counts requests per second. Each row shows the highest passing target, the next target that failed and the **complete SSE latency** at the passing load. The timer starts when the client sends the request. Database commits are measured separately.

| Deployment | Workload | Reactor context | Pass TPS | Next failure TPS | P95 / P99 (ms) |
| --- | --- | --- | ---: | ---: | ---: |
| A · Embedded | Forwarding | `limited` | 11,250 | 11,500 | 82.2 / 125.4 |
| C · Separate | Forwarding | `limited` | 13,250 | 13,500 | 140.6 / 439.9 |
| A · Embedded | Forwarding | `auto` | 9,000 | 9,250 | 174.5 / 256.3 |
| C · Separate | Forwarding | `auto` | 10,750 | 11,000 | 149.5 / 286.1 |
| A · Embedded | Prepaid debits (`leased`) | `auto` | 2,700 | 2,800 | 80.8 / 205.5 |
| C · Separate | Prepaid debits (`leased`) | `auto` | 3,300 | 3,400 | 10.8 / 35.8 |

One Alibaba Cloud `ecs.c9a.8xlarge` in Hangzhou Zone J ran Debian 12.15 on AMD EPYC 9T25. The JDK 21 build ran on Zulu JDK 25 with G1, Leyden AOT caches, epoll and HTTP/1.1. All 24 scored trials used fresh JVMs and PostgreSQL, an 80-second warmup and a 120-second scoring window.

- **A** ran Gateway, Protocol and Control in one JVM. **C** used three JVMs, tripling the application CPU budget. Each JVM and PostgreSQL 15.20 had its own two physical cores and 4 GiB. The driver and simulator used other cores.
- **Forwarding** disabled billing and diagnostics. Gateway and any separate Protocol process used a fixed 2.5 GiB heap each. Zooway defaults to `auto` context propagation. With `limited`, some text logs can omit request identifiers.
- **Prepaid debits** used one prepaid team and one key per trial, repeating the same short chat (`max_tokens=16`) with no key spending budget or tokens-per-minute limit. Gateway allocated CNY 0.000640 per request from funds reserved by Control. Each request generated a separate PostgreSQL debit of CNY 0.000168 based on the simulator's reported usage.
- **Billing resources and diagnostics** included a 1 GiB maximum heap per JVM, assembled answers, full traces and four billing shards. PostgreSQL, working files and results shared a separate 100 GiB ESSD AutoPL volume with 30,000 provisioned IOPS and burst disabled.

## What a pass means

Every stream must complete. HTTP throughput by the deadline and late in the window must each reach 95% of target. Backlog growth must stay below 5% of bytes written. Deadlocks or outstanding holds at shutdown fail the run.

In the full billing trials, PostgreSQL debits must also reach 95% of target over the final 80 seconds. Each request must match one debit, three billing receipts and all nine diagnostic event types.

The two highest passing prepaid lease windows produced **2,160,000 billing receipts for 720,000 requests**. Neither had a Full GC.

- **A** reconciled 324,000 requests and averaged 2,701.85 debits/s over the final 80 seconds. At 2,800 TPS, billing writers reported overload and only 305,911 of 336,000 streams completed.
- **C** reconciled 396,000 requests and averaged 3,198.63 debits/s over the final 80 seconds. At 3,400 TPS, all 408,000 requests eventually reconciled, but the late debit rate fell to 2,736/s and backlog growth reached 8.71%.

## Matched-rate JFR comparison

Java Flight Recorder (JFR) identified repeated allocations while propagating logging context. We compared the old accessor with `AttemptMdcAccessor` in separate C forwarding runs at 10,250 TPS with `auto`. Each delivered 1,230,000 streams.

| Gateway and Protocol, 120 seconds | Before | After |
| --- | ---: | ---: |
| Estimated total allocation | 358.06 GB | 311.74 GB |
| Allocation attributed to the old MDC read path | 46.41 GB | 0 GB |
| Cumulative GC pauses | 6,990 ms | 2,147 ms |
| Client P95 / P99 | 616 / 1,608 ms | 129 / 443 ms |

Weighted JFR samples showed 12.94% lower total allocation. GC logs showed 69% less cumulative pause time across both JVMs, whose pauses can overlap. These diagnostic runs used different instances and did not count toward capacity. Run-to-run variation can also affect latency.

<a id="allocations"></a>
## v0.0.4 · Request and log allocations

Gateway now reads only the client headers it needs to forward when building an internal chat request. The log sender publishes the required byte range and the receiver reads directly into a buffer of the declared size. The forwarding rules, length and offset checks, and upload recovery behavior are unchanged.

On one host, four fresh JDK 21 JVMs ran in baseline, updated, updated, baseline order. The table compares medians from ten rounds per version and workload. Compare values within a row. Allocation counters measure bytes allocated during the operation. Peak memory was outside the test.

| Operation | Before (bytes/op) | After (bytes/op) | Reduction | Before → after (ops/s) |
| --- | ---: | ---: | ---: | ---: |
| Build request, 8 client headers | 4,908 | 2,576 | 47.5% | 871,229 → 1,775,221 |
| Build request, 32 client headers | 13,420 | 2,576 | 80.8% | 305,254 → 1,718,049 |
| Upload one 1 MiB segment, one PUT | 4,394,011 | 2,281,289.5 | 48.1% | 97.85 → 95.75 |
| Upload one 1 MiB + 1 KiB segment, two PUTs split at a newline | 5,544,167.5 | 2,351,720.5 | 57.6% | 71.85 → 74.50 |

- Each request round built 100,000 internal requests from a Spring mock request. The calling thread's counter includes header selection and writing internal IDs. These rates cover request construction alone.
- Each upload round processed 64 file segments. Counters included all threads of the JVM running the sender, a loopback HTTP test adapter and the Control receiver with a PostgreSQL 15 cursor. Each JVM verified 1,056 batches including warmup.

The two upload rates changed by −2.1% and +3.7% including I/O. The results support lower allocation in these operations. They do not establish a gateway throughput increase.

<a id="messages-chat"></a>
## Messages → Chat latency at 500 requests/s

On 27 December 2026 we compared two public entry points using the [same simulated Chat upstream](../tests/benchmarks/capacity_conversation.py). Native Chat (A) used `/gateway/v1/chat/completions`. Messages (B) used `/gateway/v1/messages` with conversion to Chat. Both went through the gateway with billing, diagnostics, retries and endpoint affinity disabled.

JSON and SSE each followed an **ABBA** sequence of A1, B1, B2, A2. Each row compares the percentiles from two runs with the same number. All values are in **microseconds**. Positive differences mean higher latency with conversion. Samples were kept separate by run.

| Client measurement | Pair | Native P50 | Converted P50 | Δ P50 | Δ P95 | Δ P99 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Complete JSON | B1 − A1 | 719 | 786 | +67 | +104 | −988 |
| Complete JSON | B2 − A2 | 699 | 710 | +11 | +4 | +804 |
| First SSE text | B1 − A1 | 788 | 820 | +32 | +30 | −2,204 |
| First SSE text | B2 − A2 | 741 | 754 | +13 | +5 | −1,456 |
| Complete SSE | B1 − A1 | 916 | 972 | +56 | +53 | −2,325 |
| Complete SSE | B2 − A2 | 865 | 902 | +37 | +17 | −1,647 |

- **Timing** started when the client began the call, excluding driver queue time. [Time to first text (TTFT)](../tests/benchmarks/capacity_events.py) ends when the first nonempty text event has arrived in full. Completion requires the entire HTTP body. Truncated streams fail even with HTTP 200.
- **Checks** passed for **480,000 of 480,000** scored requests, 60,000 per run. Each made exactly one upstream call to `/v1/chat/completions`. Checks covered the model, text, stop reason, usage and stream ending. [Nine billing and reporting tables](../tests/benchmarks/capacity_ledger.py) showed no writes. Training and warmup were excluded.
- **Environment** ran on an i7-12700KF under WSL2, with Zulu JDK 25, a 1 GiB G1 heap limit and PostgreSQL 15.19. In topology B the embedded JVM and database shared two logical CPUs and 4 GiB. Each run used a fresh JVM and database, 80 seconds of warmup and 120 seconds of open-loop traffic.

Median latency was **11–67 µs higher for JSON, 13–32 µs higher for first SSE text and 37–56 µs higher for complete SSE**. The two converted JSON medians themselves differed by 76 µs. JSON P99 moved in opposite directions across pairs. The simulator sent all frames at once. Response sizes, event counts and GC pauses also varied. These short replies cannot establish a fixed conversion cost, long-stream latency or production capacity.

A separate compatibility check used the original 501-byte Chat SSE workload with prepaid leases and full diagnostics. At 100 requests/s for 120 seconds, all 12,000 scored requests reconciled for CNY 2.016000. This check is excluded from both the latency comparison and the historical capacity table.

## Reproduce the capacity and latency tests

Use a dedicated Linux host with cgroup v2, network namespaces, Python 3.11 and PostgreSQL 15 with `pg_stat_statements`. Allow at least five cores for A, three for B or nine for C, and a file descriptor limit of 131,072. Run from a trusted checkout as the non-root user `bench` with sudo access.

Build with JDK 21. Point `JDK25` to a full JDK 25 and `BENCH` to an existing writable Linux directory outside the checkout with at least 18 GiB free. Run the examples in Bash from the repository root.

```bash
./mvnw -Dmaven.build.cache.enabled=false clean package -DskipTests
```

### Run a capacity sweep

This example runs C with prepaid debits. The benchmark harness explicitly sets `CONTROL_PREPAID_RESERVE_MODE=leased` for the `all` workload.

```bash
run_dir=$(mktemp -d "${BENCH:?}/zooway.XXXXXXXX")
sudo -n bash tests/run_sustained_billing.sh bench sweep \
  --jdk25 "${JDK25:?}" --pg-bin /usr/lib/postgresql/15/bin --artifacts "$PWD" \
  --work "$run_dir/cache" --pg-work-dir "$run_dir/pg" --output "$run_dir/results" \
  --warmup ramp80 --spec C:all:epoll:3300 --step 100 --prune-failed-raw
python3 tests/capacity_bench.py summarize "$run_dir/results" --format both
```

The [isolation wrapper](../tests/run_sustained_billing.sh) runs the [capacity CLI](../tests/capacity_bench.py) in a private network namespace. The sweep trains AOT caches on demand and writes `boundary.json` plus each trial's `result.json`. Omit `--prune-failed-raw` to keep failed trials' raw data.

To measure the default per-request holds, use a fresh run directory and append `--env CONTROL_PREPAID_RESERVE_MODE=strict` to the `sweep` command above. For A with billing, substitute `A:all:epoll:2400`. For C forwarding in `limited` mode, replace the line starting with `--warmup` with the following options.

```bash
  --warmup ramp80 --spec C:off:epoll:13250 --step 250 --prune-failed-raw \
  --env 'gateway:_JAVA_OPTIONS=-Xms2560m -Xmx2560m' --env gateway:SERVER_HTTP2_ENABLED=false \
  --env 'protocol:_JAVA_OPTIONS=-Xms2560m -Xmx2560m' \
  --env gateway:SPRING_REACTOR_CONTEXT_PROPAGATION=limited \
  --env protocol:SPRING_REACTOR_CONTEXT_PROPAGATION=limited
```

For A, use `A:off:epoll:11000` and omit the two `protocol:` options. For default `auto`, drop all propagation overrides and start at `A:off:epoll:8250` or `C:off:epoll:10250`. Use a new run directory for each configuration.

### Run the latency comparison

After the build above, train a separate AOT cache for each workload. Use the same `--workload` for training and measurement. The four comparison workloads require `--diagnostics off` and support only `train` and `run` through the gateway. Omitting `--workload` retains the historical 501-byte Chat SSE test.

```bash
set -euo pipefail
umask 077
run_dir=$(mktemp -d "${BENCH:?}/zooway.XXXXXXXX")
bench=(sudo -n bash tests/run_sustained_billing.sh "$(id -un)")
paths=(--work "$run_dir/cache" --pg-work-dir "$run_dir/pg" --artifacts "$PWD"
       --jdk25 "${JDK25:?}" --pg-bin /usr/lib/postgresql/15/bin)
profile=(--topology B --transport epoll --diagnostics off)
for workload in messages-chat-sse chat-sse chat-json messages-chat-json
do
  "${bench[@]}" train "${paths[@]}" "${profile[@]}" --workload "$workload" \
    --output "$run_dir/train-$workload"
done
for kind in json sse
do
  for pair in a1:chat b1:messages-chat b2:messages-chat a2:chat
  do
    "${bench[@]}" run "${paths[@]}" "${profile[@]}" --workload "${pair#*:}-$kind" \
      --output "$run_dir/$kind-${pair%:*}" --workers 4 --inflight 16384 \
      --tps 500 --warmup ramp80 --seconds 120
  done
done
python3 -B tests/capacity_bench.py summarize "$run_dir"/{json,sse}-{a1,b1,b2,a2} --format markdown
```

[Guides](README.md) · [Deployment](deployment.md) · [Environment Variables](configuration.md) · [Roadmap](roadmap.md)
