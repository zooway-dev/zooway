# Capacity benchmarks

English · [简体中文](benchmarks.zh-CN.md) · [Documentation](README.md)

> [!NOTE]
> The historical billing trials used **`full` billing, `leased` prepaid reservations and full diagnostics**. The three-process deployment passed at 3,300 requests/s and the embedded deployment at 2,700 requests/s. **All 720,000 debits** across the two highest passing windows used leases. Zero used per-request holds (`strict`). Measure capacity separately for the [default `strict` mode](configuration.md#billing-and-media).

The 17 December 2026 measurements used a pre-release build and a local simulator returning a 501-byte Chat SSE body. They exclude model generation, internet latency, TLS and ingress. Test longer with your own traffic and storage before setting production limits.

## Six measured boundaries

TPS counts requests per second. Each row shows the highest passing load, the next step up and the **complete SSE latency** at the passing load. The timer starts when the client sends the request. Database commits are measured separately.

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

Every stream must complete. HTTP throughput by the deadline and late in the window must each reach 95% of target. Backlog growth must stay below 5% of bytes written. Full billing also requires at least 95% of target in PostgreSQL debits over the final 80 seconds and reconciliation of every request, debit, receipt and diagnostic event.

Both peak passing windows with prepaid leases had zero deadlocks, zero outstanding holds after shutdown and zero Full GCs.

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

## Run a sweep

Use a dedicated Linux host with cgroup v2, network namespaces, Python 3.11 and PostgreSQL 15 with `pg_stat_statements`. Allow at least five physical cores for A or nine for C, and a file descriptor limit of 131,072. Run from a trusted checkout as the non-root user `bench` with sudo access.

Build with JDK 21. Point `JDK25` to a full JDK 25 and `BENCH` to an existing writable Linux directory outside the checkout. This example runs C with prepaid debits. The benchmark harness explicitly sets `CONTROL_PREPAID_RESERVE_MODE=leased` for the `all` workload.

```bash
./mvnw -Dmaven.build.cache.enabled=false clean package -DskipTests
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

[Guides](README.md) · [Deployment](deployment.md) · [Environment Variables](configuration.md) · [Roadmap](roadmap.md)
