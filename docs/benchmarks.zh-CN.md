# 容量实测报告

[English](benchmarks.md) · 简体中文 · [使用手册](README.zh-CN.md)

> [!NOTE]
> 这组历史测试的扣款场次使用 **`full` 计费、`leased` 预付租约和全量诊断**。微服务拆分部署通过 3,300 TPS，单机一体部署通过 2,700 TPS。两个最高通过窗口的 **720,000 笔实扣全部使用租约**，逐笔预扣（`strict`）为 0 笔。采用[默认的 `strict` 模式](configuration.zh-CN.md#billing-and-media)时，需单独测定容量。

本组数据测于 2026 年 12 月 17 日，使用预发布构建与返回 501 字节 Chat SSE 正文的本地模拟上游，不包含大模型推理耗时、公网延迟、TLS 卸载与外部反向代理。规划线上限额前，请用你自己的真实流量和磁盘条件跑更长窗口验证。

## 六组实测闭合边界

TPS 为每秒请求数。每行同时公布最高通过档、相邻上一档失败速率，以及通过档的**完整 SSE 端到端耗时**（从客户端发起到流结束，数据库异步入账另行核对）。

| 部署形态 | 场景 | 上下文传递 | 通过 TPS | 相邻失败 TPS | P95 / P99 (ms) |
| --- | --- | --- | ---: | ---: | ---: |
| A · 单机一体 | 纯转发 | `limited` | 11,250 | 11,500 | 82.2 / 125.4 |
| C · 微服务拆分 | 纯转发 | `limited` | 13,250 | 13,500 | 140.6 / 439.9 |
| A · 单机一体 | 纯转发 | `auto` | 9,000 | 9,250 | 174.5 / 256.3 |
| C · 微服务拆分 | 纯转发 | `auto` | 10,750 | 11,000 | 149.5 / 286.1 |
| A · 单机一体 | 预付实扣（`leased`） | `auto` | 2,700 | 2,800 | 80.8 / 205.5 |
| C · 微服务拆分 | 预付实扣（`leased`） | `auto` | 3,300 | 3,400 | 10.8 / 35.8 |

测试环境为阿里云杭州可用区 J 单台 `ecs.c9a.8xlarge`（AMD EPYC 9T25，Debian 12.15）。JDK 21 构建产物运行于 Azul Zulu JDK 25，开启 G1GC、Leyden AOT 缓存、Netty epoll 与 HTTP/1.1。全部 24 个正式计分窗口均使用全新 JVM 与全新 PostgreSQL，统一采用 80 秒三级预热 + 120 秒正式计分窗口。

- **A（单机一体）** 将 Gateway、Protocol 与 Control 跑在同一个 JVM 内；**C（微服务拆分）** 拆成三个独立 JVM，应用侧总 CPU 预算为 A 的 3 倍。每个服务 JVM 与 PostgreSQL 15.20 各自严格隔离 **2 个物理核 + 4 GiB 内存**，发压端与模拟上游另占独立核心。
- **纯转发** 关闭计费与全量诊断，Gateway 与独立 Protocol 各自固定 2.5 GiB 堆。Zooway 默认开启 `auto` 上下文传递；切为 `limited` 时部分文本日志不再自动携带 MDC 字段，但业务显式追踪与账务标识不受影响。
- **预付实扣** 每场由一个预付团队用一把 Key 重复发送相同的短对话（`max_tokens=16`），未设 Key 金额预算或 TPM 限制。Gateway 从 Control 已冻结的租约中逐笔分配额度，按模拟上游返回的用量在 PostgreSQL 逐笔实扣。每笔预留 0.000640 元，实扣 0.000168 元。
- **扣款场的资源与诊断** 每个 JVM 最大堆为 1 GiB，记录拼合回答和完整链路，账务分 4 路上报。PostgreSQL、运行文件与结果目录共用一块独立 100 GiB ESSD AutoPL 云盘（预配置 30,000 IOPS，关闭突发）。

## 通过门槛与逐笔核账

通过一档须完整交付所有 SSE 响应，全窗口与后段 HTTP 吞吐均达到目标值的 95% 以上，写盘积压增幅低于写入字节的 5%。预付实扣还要求最后 80 秒 PostgreSQL 实际入账速率达到目标值的 95% 以上，且每一笔请求、扣款流水、三份账务凭证与诊断事件全部逐笔对平。

两个最高通过的租约扣款窗口均无死锁或 Full GC，停机后冻结余额归零。

- **A（2,700 TPS）**：逐笔核销 324,000 笔，后段 80 秒实扣均值 `2,701.85 TPS`。升至 2,800 TPS 时本地账务写入触发背压繁忙，仅完成 305,911 / 336,000 笔。
- **C（3,300 TPS）**：逐笔核销 396,000 笔，后段 80 秒实扣均值 `3,198.63 TPS`。升至 3,400 TPS 时全部 408,000 笔最终依然完整对平，但后段实扣降至 `2,736 TPS`，积压增幅达 `8.71%` 超过 5% 门槛。

## 同速 JFR 内存分配对照

通过 Java Flight Recorder（JFR）定位到日志上下文传播路径的重复对象分配后，我们在 C 纯转发 `10,250 TPS`（`auto` 模式，各完成 1,230,000 笔 SSE）下做了优化前后同速对照：

| Gateway + Protocol，120 秒窗口 | 优化前 | 优化后 |
| --- | ---: | ---: |
| 估算总内存分配量 | 358.06 GB | 311.74 GB |
| 旧 MDC 读取路径分配 | 46.41 GB | 0 GB |
| 累计 GC 暂停耗时 | 6,990 ms | 2,147 ms |
| 客户端 P95 / P99 耗时 | 616 / 1,608 ms | 129 / 443 ms |

加权 JFR 采样显示总分配量下降 **12.94%**，GC 日志显示两个 JVM 累计暂停耗时下降 **69%**。同速诊断场使用独立实例，不计入正式容量表；不同时间与实例本身亦存在一定延迟波动。

## 自行复跑压测

请准备专用 Linux 机器（支持 cgroup v2、网络命名空间、Python 3.11 与含 `pg_stat_statements` 的 PostgreSQL 15），至少预留 5 个物理核（A）或 9 个物理核（C），文件描述符上限设为 `131072`，并以具备免密 `sudo` 权限的非 root 账号 `bench` 执行。

使用 JDK 21 构建产物，将 `JDK25` 指向完整 JDK 25 目录、`BENCH` 指向仓库外可写目录。以下示例对 C 做预付实扣探顶。压测脚本在 `all` 档主动设置 `CONTROL_PREPAID_RESERVE_MODE=leased`。

```bash
./mvnw -Dmaven.build.cache.enabled=false clean package -DskipTests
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

复跑 A 纯转发改为 `A:off:epoll:11000` 并移除两条 `protocol:` 参数；复跑默认 `auto` 模式去掉 `SPRING_REACTOR_CONTEXT_PROPAGATION` 覆盖，分别从 `A:off:epoll:8250` 或 `C:off:epoll:10250` 起步，每组配置使用新的结果目录。

[使用手册](README.zh-CN.md) · [部署指南](deployment.zh-CN.md) · [环境变量参考](configuration.zh-CN.md) · [产品路线图](roadmap.zh-CN.md)
