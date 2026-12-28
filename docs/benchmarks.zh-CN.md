# 容量实测报告

[English](benchmarks.md) · 简体中文 · [使用手册](README.zh-CN.md)

[v0.0.4 内存分配实测](#allocations)和 [Messages → Chat 延迟对照](#messages-chat)分别测量特定操作。下方容量数据来自更早的 Chat SSE 测试。

> [!NOTE]
> 这组历史测试的扣款场次使用 **`full` 计费、`leased` 预付租约和全量诊断**。微服务拆分部署通过 3,300 TPS，单机一体部署通过 2,700 TPS。两个最高通过窗口的 **720,000 笔实扣全部使用租约**，逐笔预扣（`strict`）为 0 笔。采用[默认的 `strict` 模式](configuration.zh-CN.md#billing-and-media)时，需单独测定容量。

本组数据测于 2026 年 12 月 17 日，使用 Zooway 当时的构建与返回 501 字节 Chat SSE 正文的本地模拟上游，不包含大模型推理耗时、公网延迟、TLS 卸载与外部反向代理。规划线上限额前，请用你自己的真实流量和磁盘条件跑更长窗口验证。

## Chat SSE 历史容量

TPS 为每秒请求数。每行列出通过测试的最高目标、再提高一档后未通过的目标，以及通过档的**完整 SSE 端到端耗时**。计时从客户端发起请求到流结束，数据库异步入账另行核对。

| 部署形态 | 场景 | 上下文传递 | 通过 TPS | 相邻失败 TPS | P95 / P99 (ms) |
| --- | --- | --- | ---: | ---: | ---: |
| A · 单机一体 | 纯转发 | `limited` | 11,250 | 11,500 | 82.2 / 125.4 |
| C · 微服务拆分 | 纯转发 | `limited` | 13,250 | 13,500 | 140.6 / 439.9 |
| A · 单机一体 | 纯转发 | `auto` | 9,000 | 9,250 | 174.5 / 256.3 |
| C · 微服务拆分 | 纯转发 | `auto` | 10,750 | 11,000 | 149.5 / 286.1 |
| A · 单机一体 | 预付实扣（`leased`） | `auto` | 2,700 | 2,800 | 80.8 / 205.5 |
| C · 微服务拆分 | 预付实扣（`leased`） | `auto` | 3,300 | 3,400 | 10.8 / 35.8 |

测试环境为阿里云杭州可用区 J 单台 `ecs.c9a.8xlarge`（AMD EPYC 9T25，Debian 12.15）。JDK 21 构建产物运行于 Azul Zulu JDK 25，开启 G1GC、Leyden AOT 缓存、Netty epoll 与 HTTP/1.1。全部 24 个正式计分窗口均使用全新 JVM 与全新 PostgreSQL，统一采用 80 秒三级预热 + 120 秒正式计分窗口。

- **A（单机一体）** 将 Gateway、Protocol 与 Control 放在同一个 JVM 内。**C（微服务拆分）** 使用三个独立 JVM，应用侧总 CPU 预算为 A 的 3 倍。每个服务 JVM 与 PostgreSQL 15.20 各自独占 **2 个物理核、4 GiB 内存**，发压端与模拟上游另占独立核心。
- **纯转发** 关闭计费与诊断，Gateway 与独立 Protocol 各自固定 2.5 GiB 堆。Zooway 默认开启 `auto` 上下文传递。切为 `limited` 时部分文本日志不再自动携带 MDC 字段，业务显式追踪与账务标识不受影响。
- **预付实扣** 每场由一个预付团队用一把 Key 重复发送相同的短对话（`max_tokens=16`），未设 Key 金额预算或 TPM 限制。Gateway 从 Control 已冻结的租约中逐笔分配额度，按模拟上游返回的用量在 PostgreSQL 逐笔实扣。每笔预留 0.000640 元，实扣 0.000168 元。
- **扣款场的资源与诊断** 每个 JVM 最大堆为 1 GiB，记录拼合回答和完整链路，账务分 4 路上报。PostgreSQL、运行文件与结果目录共用一块独立 100 GiB ESSD AutoPL 云盘（预配置 30,000 IOPS，关闭突发）。

## 通过门槛与逐笔核账

通过一档须完整交付所有 SSE 响应，全窗口与后段 HTTP 吞吐均至少达到目标值的 95%，写盘积压增幅低于写入字节的 5%。发生死锁或停机后仍有冻结余额均判失败。

预付实扣还要求最后 80 秒 PostgreSQL 实际入账速率至少达到目标值的 95%。每笔请求须与一笔扣款流水、三份账务凭证和九类诊断事件全部对平。

两个最高通过的租约扣款窗口合计 **720,000 笔请求、2,160,000 份账务凭证**，均无 Full GC。

- **A 在 2,700 TPS 目标档**逐笔核销 324,000 笔，最后 80 秒平均每秒实扣 2,701.85 笔。升至 2,800 TPS 时本地账务写入过载，336,000 笔请求中只交付了 305,911 笔。
- **C 在 3,300 TPS 目标档**逐笔核销 396,000 笔，最后 80 秒平均每秒实扣 3,198.63 笔。升至 3,400 TPS 后，408,000 笔最终全部对平，但后段平均每秒实扣降至 2,736 笔，积压增幅达 8.71%，超过 5% 门槛。

## 同速 JFR 内存分配对照

通过 Java Flight Recorder（JFR）定位到日志上下文传递时的重复对象分配后，我们在 C 纯转发、`auto` 模式下对比旧实现与 `AttemptMdcAccessor`。两场目标均为 10,250 TPS，各完成 1,230,000 笔 SSE。

| Gateway + Protocol，120 秒窗口 | 优化前 | 优化后 |
| --- | ---: | ---: |
| 估算总内存分配量 | 358.06 GB | 311.74 GB |
| 旧 MDC 读取路径分配 | 46.41 GB | 0 GB |
| 累计 GC 暂停耗时 | 6,990 ms | 2,147 ms |
| 客户端 P95 / P99 耗时 | 616 / 1,608 ms | 129 / 443 ms |

加权 JFR 采样显示总分配量下降 **12.94%**，GC 日志显示两个 JVM 累计暂停耗时下降 **69%**。两个 JVM 的暂停时段可能重叠。同速诊断场使用独立实例，不计入正式容量表。不同场次本身也有延迟波动。

<a id="allocations"></a>
## v0.0.4 · 构建请求与上报日志的内存分配

Gateway 构建内部对话请求时只读取需要转发的客户端请求头。上报日志时，发送端只发送指定字节范围，接收端按声明长度直接读入缓冲区。透传规则、长度与偏移校验、断点续传行为保持不变。

同一台机器依次启动四个独立的 JDK 21 JVM，顺序为优化前、优化后、优化后、优化前。每种负载、每个版本各取 10 轮中位数。表中计量的是操作期间分配的字节数，不能据此估算峰值内存。各行只做同一操作的前后对照。

| 单次操作 | 优化前（字节/次） | 优化后（字节/次） | 分配降幅 | 优化前 → 优化后（次/秒） |
| --- | ---: | ---: | ---: | ---: |
| 构建请求，8 个客户端头 | 4,908 | 2,576 | 47.5% | 871,229 → 1,775,221 |
| 构建请求，32 个客户端头 | 13,420 | 2,576 | 80.8% | 305,254 → 1,718,049 |
| 上报 1 MiB 文件段，一次 PUT | 4,394,011 | 2,281,289.5 | 48.1% | 97.85 → 95.75 |
| 上报 1 MiB + 1 KiB 文件段，按换行拆为两次 PUT | 5,544,167.5 | 2,351,720.5 | 57.6% | 71.85 → 74.50 |

- 请求组每轮用 Spring 模拟请求构建 100,000 次内部请求。统计当前线程在筛选头部、写入内部标识等操作中的分配量。表中速率仅代表构建请求。
- 日志组每轮处理 64 个文件段，统计同一 JVM 全部线程的分配量。发送端从文件读取日志，通过回环 HTTP 测试适配器交给 Control 接收端，在 PostgreSQL 15 记录确认游标。每个 JVM 含预热核对 1,056 批。

计入 I/O 后，两种日志上报速率分别变化 −2.1% 和 +3.7%。这组数据表明上述操作的内存分配减少，不能推断网关整体吞吐提升。

<a id="messages-chat"></a>
## 500 TPS 下的 Messages → Chat 延迟

2026 年 12 月 27 日使用[同一个模拟 Chat 上游](../tests/benchmarks/capacity_conversation.py)对比两个公开入口。原生 Chat（A）走 `/gateway/v1/chat/completions`，Messages（B）走 `/gateway/v1/messages` 并转换为 Chat。两组均经过网关，关闭计费、诊断、重试和渠道亲和。

JSON 和 SSE 分别按 **ABBA** 顺序执行，即 A1、B1、B2、A2。各场独立计算分位数，再用同编号的转换场减去原生场。表中单位均为**微秒**，差值为正表示转换场耗时更长。

| 客户端指标 | 配对 | 原生 P50 | 转换 P50 | Δ P50 | Δ P95 | Δ P99 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| JSON 完整响应 | B1 − A1 | 719 | 786 | +67 | +104 | −988 |
| JSON 完整响应 | B2 − A2 | 699 | 710 | +11 | +4 | +804 |
| SSE 首段文本 | B1 − A1 | 788 | 820 | +32 | +30 | −2,204 |
| SSE 首段文本 | B2 − A2 | 741 | 754 | +13 | +5 | −1,456 |
| SSE 完整响应 | B1 − A1 | 916 | 972 | +56 | +53 | −2,325 |
| SSE 完整响应 | B2 − A2 | 865 | 902 | +37 | +17 | −1,647 |

- **计时**从客户端实际发起调用开始，发压器排队另计。[首段文本耗时（TTFT）](../tests/benchmarks/capacity_events.py)取首次读齐非空文本事件的时间。完整响应计时到 HTTP 正文读完，HTTP 200 后截断也计失败。
- **逐笔核验**覆盖每场 60,000 笔，合计 **480,000 / 480,000** 成功。每笔恰好调用一次上游 `/v1/chat/completions`，模型、文本、停止原因、用量和流结束标记均通过校验。[九张账务与报告表](../tests/benchmarks/capacity_ledger.py)无写入。训练和预热不计入结果。
- **测试环境**为 i7-12700KF 上的 WSL2、Zulu JDK 25、G1 最大堆 1 GiB、PostgreSQL 15.19。拓扑 B 的嵌入 JVM 与数据库共用两个逻辑 CPU 和 4 GiB 内存。每场新建 JVM 和数据库，预热 80 秒后开环计分 120 秒。

转换场的中位数分别高 **11–67 微秒（JSON 完整响应）、13–32 微秒（SSE 首段文本）、37–56 微秒（SSE 完整响应）**。两次 JSON 转换场的中位数本身就相差 76 微秒，JSON P99 的两次差值方向相反。模拟站一次写出所有帧，各场的回包大小、事件数量和 GC 暂停也有差异。这组短文本结果无法推导固定转换开销、长流等待时间或生产容量。

另用原有 501 字节 Chat SSE 负载、预付租约和全量诊断做了一场兼容性复核。100 TPS 计分 120 秒，12,000 笔全部对平，计分实扣合计 2.016000 元。该场不计入延迟对照和历史容量表。

## 复跑容量与延迟测试

请准备支持 cgroup v2、网络命名空间、Python 3.11 与含 `pg_stat_statements` 的 PostgreSQL 15 的专用 Linux 机器。A 至少预留 5 核，B 至少 3 核，C 至少 9 核。文件描述符上限设为 `131072`，以具备免密 `sudo` 权限的非 root 账号 `bench` 在可信源码目录中执行。

使用 JDK 21 构建产物，将 `JDK25` 指向完整 JDK 25 目录，`BENCH` 指向仓库外已存在的 Linux 可写目录，至少保留 18 GiB 空间。以下命令均在仓库根目录用 Bash 执行。

```bash
./mvnw -Dmaven.build.cache.enabled=false clean package -DskipTests
```

### 容量探顶

以下示例对 C 做预付实扣探顶。压测脚本在 `all` 档主动设置 `CONTROL_PREPAID_RESERVE_MODE=leased`。

```bash
run_dir=$(mktemp -d "${BENCH:?}/zooway.XXXXXXXX")
sudo -n bash tests/run_sustained_billing.sh bench sweep \
  --jdk25 "${JDK25:?}" --pg-bin /usr/lib/postgresql/15/bin --artifacts "$PWD" \
  --work "$run_dir/cache" --pg-work-dir "$run_dir/pg" --output "$run_dir/results" \
  --warmup ramp80 --spec C:all:epoll:3300 --step 100 --prune-failed-raw
python3 tests/capacity_bench.py summarize "$run_dir/results" --format both
```

[隔离壳脚本](../tests/run_sustained_billing.sh)会在独立网络命名空间中调用[容量压测入口](../tests/capacity_bench.py)，按需自动训练 AOT 缓存并输出 `boundary.json` 与每场 `result.json`。如需保留失败档原始明细，去掉 `--prune-failed-raw`。

测默认逐笔预扣时，新建运行目录，在上面的 `sweep` 命令末尾追加 `--env CONTROL_PREPAID_RESERVE_MODE=strict`。复跑 A 预付实扣时将 `--spec` 改为 `A:all:epoll:2400`。复跑 C 纯转发 `limited` 模式时，用下列参数替换从 `--warmup` 开始的部分。

```bash
  --warmup ramp80 --spec C:off:epoll:13250 --step 250 --prune-failed-raw \
  --env 'gateway:_JAVA_OPTIONS=-Xms2560m -Xmx2560m' --env gateway:SERVER_HTTP2_ENABLED=false \
  --env 'protocol:_JAVA_OPTIONS=-Xms2560m -Xmx2560m' \
  --env gateway:SPRING_REACTOR_CONTEXT_PROPAGATION=limited \
  --env protocol:SPRING_REACTOR_CONTEXT_PROPAGATION=limited
```

复跑 A 纯转发改为 `A:off:epoll:11000` 并移除两条 `protocol:` 参数。复跑默认 `auto` 模式时，去掉 `SPRING_REACTOR_CONTEXT_PROPAGATION` 覆盖，分别从 `A:off:epoll:8250` 或 `C:off:epoll:10250` 起步，每组配置使用新的结果目录。

### 延迟对照

完成上方构建后，为每种负载分别训练 AOT 缓存。训练与计分使用相同的 `--workload`。四种对照负载都要求 `--diagnostics off`，只支持经网关的 `train` 和 `run`。省略 `--workload` 时沿用历史 501 字节 Chat SSE 测试。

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

[使用手册](README.zh-CN.md) · [部署指南](deployment.zh-CN.md) · [环境变量参考](configuration.zh-CN.md) · [产品路线图](roadmap.zh-CN.md)
