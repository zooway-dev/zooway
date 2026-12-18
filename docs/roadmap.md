# Product roadmap

English · [简体中文](roadmap.zh-CN.md)

These are proposed improvements. Priorities may change, and there are no committed release dates.

| Who benefits | What we want to improve |
| --- | --- |
| Site operators | Turn launch checks into a resumable path from signup to the first successful paid request. Distinguish saved payment settings, working checkout and verified receipt of funds. Restore drafts after checkout. |
| Finance teams | Look up uncertain payment results by reference, show credit changes before confirmation and match collections to billing periods. Flag missing costs before applying a markup. |
| Model suppliers and enterprise customers | Export matching monthly statements while keeping purchase prices private. Give suppliers a customer-level view of margin, service quality and capacity commitments. |
| Internal platform teams | Preview directory changes in plain language. Separate budget, rate, concurrency and upstream failures during diagnosis. Include optional key notes in usage and cost exports. |
| Infrastructure teams | Reduce memory pressure under sustained traffic, add official `linux/arm64` container images with Netty AArch64 native `epoll` transport, and publish deployment guidance backed by repeatable measurements. Check billing accuracy alongside throughput. |

For measured results today, see [capacity benchmarks](benchmarks.md). To propose a change, describe the workflow and the outcome you need in a [GitHub issue](https://github.com/zooway-dev/zooway/issues). Please [report security concerns privately](../SECURITY.md).

[Guides](README.md) · [Deployment](deployment.md) · [Capacity Benchmarks](benchmarks.md) · [Security](../SECURITY.md)
