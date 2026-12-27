# End-to-End Smokes, Guardrails & Capacity Benchmarks

[Project README](../README.md) · [中文首页](../README.zh-CN.md)

Module unit tests live alongside each application (`*/src/test/` for Kotlin/Java backend modules, `portal-fe/test/` and `control-fe/test/` for the Vue 3 frontends).

This root `tests/` directory holds **cross-process integration, guardrail and benchmark suites**:

| Suite | Entrypoints | Purpose |
| --- | --- | --- |
| **CI guardrail tests** | `backend_ci_test.py`, `ci_evidence_test.py`, `service_boundaries_test.py`, `architecture_guard_test.py`, `capacity_bench_test.py`, `public_tree_test.py` | Checks sharding, coverage, reuse of main results, service boundaries, embedded startup, architecture, capacity CLI invariants and public references. |
| **Language and screenshots** | `i18n_guard_test.py`, `ui_i18n_test.mjs`, `ui_layout_test.py` | Checks UI copy, screenshot pairs and rendered layouts in both languages. |
| **Installation and image release** | `release_install_test.py`, `release_images_test.py`, `release_compose_test.py` | Checks installation, three rendered Compose configurations and simulated GHCR tag changes. Only Compose configuration rendering uses the Docker CLI. |
| **End-to-end smoke runner** | `run_smokes.py`, `*_smoke.py` | Launches real Gateway / Protocol / Control processes against PostgreSQL and mock upstreams to verify routing, prepaid billing, media/realtime/batch, auth and observability. |
| **Capacity benchmark suite** | `capacity_bench.py`, `run_sustained_billing.sh`, `benchmarks/` | Reproducible Linux/JDK 25 capacity sweep and ledger reconciliation harness. |

## Quick commands

```bash
# Guardrail & CLI unit tests (no running stack required)
python3 -B -m unittest discover -s tests -p backend_ci_test.py
python3 -B -m unittest discover -s tests -p ci_evidence_test.py
python3 -B -m unittest discover -s tests -p service_boundaries_test.py
python3 -B -m unittest discover -s tests -p architecture_guard_test.py
python3 -B -m unittest discover -s tests -p capacity_bench_test.py
python3 -B -m unittest discover -s tests -p public_tree_test.py
python3 -B tools/check_public_tree.py
python3 -B -m unittest discover -s tests -p i18n_guard_test.py
python3 -B tools/check_i18n.py
python3 -B tools/check_screenshots.py

# Run after npm ci in each frontend (Node 22)
(cd portal-fe && node --test test/*.test.mjs ../tests/ui_i18n_test.mjs)
(cd control-fe && node --test test/*.test.mjs ../tests/ui_i18n_test.mjs)

# In a Python virtual environment, use CHROMIUM_BIN for an existing Chrome installation
# or run python3 -m playwright install chromium. Only the local Demo bundles are served.
python3 -m pip install playwright==1.60.0
for app in portal-fe control-fe; do
  (cd "$app" && VITE_ENABLE_DEMO_MODE=true npm run build -- --outDir dist-demo)
  python3 -B tests/ui_layout_test.py "$app" "$app/dist-demo"
done

# Linux/WSL with Bash and a Compose plugin supporting config --environment
python3 -B -m unittest discover -s tests -p 'release_*_test.py'

# Offline Pages verification after installing the two frontend dependencies above
npm --prefix site ci
npm --prefix site run build
python3 -B site/check.py

# Core end-to-end smoke tier (requires packaged JARs and test PostgreSQL)
python3 -B tests/run_smokes.py --tier core --workers 2

# Capacity benchmark CLI help
python3 -B tests/capacity_bench.py --help
```

If native PostgreSQL reports a Unix socket path longer than 107 bytes on Linux, add `--output-root "$(mktemp -d /tmp/zw.XXXXXX)"` to the smoke command. Each run keeps its logs and temporary files under that directory. Check the evidence before removing it.

## Parallel backend CI

The build compiles production and test classes once. Two Control jobs run whole classes against separate PostgreSQL instances. The remaining modules run together. All three jobs invoke Surefire directly with the same build's Maven artifacts. Four smoke jobs and the bytecode checks run alongside them.

Use `PostgresFixture.open()` for migrations, DDL, partition maintenance and session-specific tests. Tests that change only data can use `PostgresFixture.dml()`, which restores seed rows and sequences before reuse in the same fork. Set `CONTROL_TEST_TIMINGS_DIR` to an existing empty directory to record fixture timings locally. CI sums each stage across forks, so the totals can exceed elapsed time.

The Realtime concurrency, Kimi Batch billing and specialized inference tests start the embedded Gateway and Protocol in parallel after Control is ready. The remote Gateway waits for Protocol. Each process keeps its own logs and shutdown checks.

The final check compares individual Surefire results with the [compiled test inventory](../tools/CompiledTests.java). It counts each `@ValueSource` invocation separately. When introducing a new parameter source or test style, extend discovery so the inventory matches a full unsharded run. The [coverage check](../tools/backend_ci.py) rejects missing, duplicate or unexpected tests, empty shards, unapproved skips and reduced smoke coverage. Timing hints affect placement only.

### When CI can reuse results

The [scope check](../tools/ci_evidence.py) compares Git trees for single-commit pushes to `main`. Only edits to the two root READMEs qualify. It checks up to four preceding commits for a complete, successful main run and verifies each intervening README run. The current links, screenshots, distribution and static checks still run. Open the `boundaries`, `portal-fe` or `control-fe` summary for links to the original results.

New stable release tags in the public repository require full main results at the exact tagged commit, including successful Pages deployment. Tag checks and image publication still run. Pull requests, other changes and missing, partial, failed or ambiguous evidence trigger the full suite. When renaming a required job or step, update the scope check and its tests together.

---

## 目录说明（中文）

后端各模块单元测试位于各自模块的 `src/test/` 下，双端前端单测位于 `portal-fe/test/` 与 `control-fe/test/`。

根目录 `tests/` 专门存放**跨进程端到端冒烟测试、CI 架构/边界护栏自测与生产容量压测复现套件**：

- **CI 护栏自测**覆盖分片与汇总、服务边界与嵌入启动、架构、容量入口和公开文件引用。运行上方命令还会检查公开文档链接、冒烟脚本导入与发布计划。
- **复用主线结果**。单次向 `main` 推送一笔提交且仅改根目录中英文 README 时，最多向前核对四笔提交，要求最近的完整检查和中间每轮都通过。本轮仍检查文档链接、截图、公开文件树和静态规则。`boundaries`、`portal-fe` 和 `control-fe` 的摘要会列出来源。公开仓新建正式版本标签只接受同仓同一提交实际跑完的全套主线检查，含 Pages 部署。标签校验和镜像发布照常执行。拉取请求、其他改动、证据不足或上轮未通过时全跑。
- **后端并行验证**只编译打包一次。Control 按测试类拆成两片，各用独立 PostgreSQL，另三个模块合跑。三路 Surefire 与四路冒烟、字节码检查并行。汇总逐条核对编译清单与实跑结果，拒绝漏跑、重复、空分片、额外跳过和冒烟覆盖缩减。增加参数来源或新的测试写法时，用未分片的全量结果校准清单。耗时权重只影响分配。
- **PostgreSQL 测试隔离**。迁移、DDL、分区维护和会话相关用例用 `PostgresFixture.open()` 新建独立 schema。只有纯数据用例可选 `PostgresFixture.dml()`，在同一测试进程中复用前恢复出厂数据与序列。将 `CONTROL_TEST_TIMINGS_DIR` 指向已创建的空目录即可在本地记录分段耗时。CI 按阶段累加各进程用时，合计可能超过实际等待时间。
- **冒烟进程启动顺序**。Realtime 并发、Kimi Batch 账务和多模态专项用例在 Control 就绪后并行启动内嵌 Gateway 和 Protocol。远端 Gateway 等 Protocol 就绪后再启动。各进程保留独立日志和停机检查。
- **中英文回归**沿用上方命令。分别在两端安装依赖并运行单测，检查词典、硬编码文案和中英文截图引用。
- **静态手册与在线演示**运行上方 `site` 三条命令。浏览器只从本地构建产物读取文件，检查手册链接、双语搜索和演示深链接。
- **安装与发版**在 Linux 或 WSL 上运行上方 `release_*_test.py` 命令。需要 Bash 和支持 `config --environment` 的 Compose 插件。测试在临时目录执行，使用真实 Compose 解析配置，在内存模拟镜像发布，不启动容器或访问 GHCR。
- **端到端冒烟回归**：`run_smokes.py` 与 `*_smoke.py`（按 `daily` / `core` / `release` 分层启动真实 JAR 与 PostgreSQL 验收路由、账务、多模态、实时语音与认证链路）
- Linux 原生 PostgreSQL 提示套接字路径超过 107 字节时，可在冒烟命令末尾加 `--output-root "$(mktemp -d /tmp/zw.XXXXXX)"`。日志和临时文件都在该目录下，核对现场后再清理。
- **容量压测套件**：`capacity_bench.py`、`run_sustained_billing.sh` 及 `benchmarks/`，用于独立复现吞吐与满账核销测试
