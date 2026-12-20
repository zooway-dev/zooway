# End-to-End Smokes, Guardrails & Capacity Benchmarks

[Project README](../README.md) · [中文首页](../README.zh-CN.md)

Module unit tests live alongside each application (`*/src/test/` for Kotlin/Java backend modules, `portal-fe/test/` and `control-fe/test/` for the Vue 3 frontends).

This root `tests/` directory holds **cross-process integration, guardrail and benchmark suites**:

| Suite | Entrypoints | Purpose |
| --- | --- | --- |
| **CI guardrail tests** | `service_boundaries_test.py`, `architecture_guard_test.py`, `capacity_bench_test.py`, `public_tree_test.py` | Checks service boundaries, embedded startup, architecture, capacity CLI invariants and public references. |
| **Language and screenshots** | `i18n_guard_test.py`, `ui_i18n_test.mjs`, `ui_layout_test.py` | Checks UI copy, screenshot pairs and rendered layouts in both languages. |
| **Installation and image release** | `release_install_test.py`, `release_images_test.py`, `release_compose_test.py` | Checks installation, three rendered Compose configurations and simulated GHCR tag changes. Only Compose configuration rendering uses the Docker CLI. |
| **End-to-end smoke runner** | `run_smokes.py`, `*_smoke.py` | Launches real Gateway / Protocol / Control processes against PostgreSQL and mock upstreams to verify routing, prepaid billing, media/realtime/batch, auth and observability. |
| **Capacity benchmark suite** | `capacity_bench.py`, `run_sustained_billing.sh`, `benchmarks/` | Reproducible Linux/JDK 25 capacity sweep and ledger reconciliation harness. |

## Quick commands

```bash
# Guardrail & CLI unit tests (no running stack required)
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

---

## 目录说明（中文）

后端各模块单元测试位于各自模块的 `src/test/` 下，双端前端单测位于 `portal-fe/test/` 与 `control-fe/test/`。

根目录 `tests/` 专门存放**跨进程端到端冒烟测试、CI 架构/边界护栏自测与生产容量压测复现套件**：

- **CI 护栏自测**覆盖服务边界与嵌入启动、架构、容量入口和公开文件引用。运行上方命令还会检查公开文档链接、冒烟脚本导入与发布计划。
- **中英文回归**沿用上方命令。分别在两端安装依赖并运行单测，检查词典、硬编码文案和中英文截图引用。
- **静态手册与在线演示**运行上方 `site` 三条命令。浏览器只从本地构建产物读取文件，检查手册链接、双语搜索和演示深链接。
- **安装与发版**在 Linux 或 WSL 上运行上方 `release_*_test.py` 命令。需要 Bash 和支持 `config --environment` 的 Compose 插件。测试在临时目录执行，使用真实 Compose 解析配置，在内存模拟镜像发布，不启动容器或访问 GHCR。
- **端到端冒烟回归**：`run_smokes.py` 与 `*_smoke.py`（按 `daily` / `core` / `release` 分层启动真实 JAR 与 PostgreSQL 验收路由、账务、多模态、实时语音与认证链路）
- Linux 原生 PostgreSQL 提示套接字路径超过 107 字节时，可在冒烟命令末尾加 `--output-root "$(mktemp -d /tmp/zw.XXXXXX)"`。日志和临时文件都在该目录下，核对现场后再清理。
- **容量压测套件**：`capacity_bench.py`、`run_sustained_billing.sh` 及 `benchmarks/`，用于独立复现吞吐与满账核销测试
