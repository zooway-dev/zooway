# End-to-End Smokes, Guardrails & Capacity Benchmarks

[Project README](../README.md) · [中文首页](../README.zh-CN.md)

Module unit tests live alongside each application (`*/src/test/` for Kotlin/Java backend modules, `portal-fe/test/` and `control-fe/test/` for the Vue 3 frontends).

This root `tests/` directory holds **cross-process integration, guardrail and benchmark suites**:

| Suite | Entrypoints | Purpose |
| --- | --- | --- |
| **CI guardrail tests** | `service_boundaries_test.py`, `architecture_guard_test.py`, `capacity_bench_test.py` | Verifies module service boundaries, architecture rules and capacity CLI invariants. |
| **Installation and image release** | `release_install_test.py`, `release_images_test.py` | Tests installation in temporary directories and simulates GHCR tag changes. Only Compose configuration rendering uses the Docker CLI. |
| **End-to-end smoke runner** | `run_smokes.py`, `*_smoke.py` | Launches real Gateway / Protocol / Control processes against PostgreSQL and mock upstreams to verify routing, prepaid billing, media/realtime/batch, auth and observability. |
| **Capacity benchmark suite** | `capacity_bench.py`, `run_sustained_billing.sh`, `benchmarks/` | Reproducible Linux/JDK 25 capacity sweep and ledger reconciliation harness. |

## Quick commands

```bash
# Guardrail & CLI unit tests (no running stack required)
python3 -B -m unittest discover -s tests -p service_boundaries_test.py
python3 -B -m unittest discover -s tests -p architecture_guard_test.py
python3 -B -m unittest discover -s tests -p capacity_bench_test.py

# Linux/WSL with Bash and a Compose plugin supporting config --environment
python3 -B -m unittest discover -s tests -p 'release_*_test.py'

# Core end-to-end smoke tier (requires packaged JARs and test PostgreSQL)
python3 -B tests/run_smokes.py --tier core --workers 2

# Capacity benchmark CLI help
python3 -B tests/capacity_bench.py --help
```

---

## 目录说明（中文）

后端各模块单元测试位于各自模块的 `src/test/` 下，双端前端单测位于 `portal-fe/test/` 与 `control-fe/test/`。

根目录 `tests/` 专门存放**跨进程端到端冒烟测试、CI 架构/边界护栏自测与生产容量压测复现套件**：

- **CI 护栏自测**：`service_boundaries_test.py`、`architecture_guard_test.py`、`capacity_bench_test.py`
- **安装与发版**在 Linux 或 WSL 上运行上方 `release_*_test.py` 命令。需要 Bash 和支持 `config --environment` 的 Compose 插件。测试在临时目录执行，使用真实 Compose 解析配置，在内存模拟镜像发布，不启动容器或访问 GHCR。
- **端到端冒烟回归**：`run_smokes.py` 与 `*_smoke.py`（按 `daily` / `core` / `release` 分层启动真实 JAR 与 PostgreSQL 验收路由、账务、多模态、实时语音与认证链路）
- **容量压测套件**：`capacity_bench.py`、`run_sustained_billing.sh` 及 `benchmarks/`，用于独立复现吞吐与满账核销测试
