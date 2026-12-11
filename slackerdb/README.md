# SlackerDB 回归检查（fork 专用）

本目录只存在于 fork [robotslacker/moraine](https://github.com/robotslacker/moraine) 的 `poc-restapi` 分支，**不提交上游**。
fork 的 `main` 是上游加 fork 专用的 CI workflow，只靠 Sync fork 更新。给上游的 PR 一律从 `upstream/main` 拉分支，不要从 `poc-restapi` 拉，这样本目录不会混进去。`poc-restapi` 是 `main` 加本目录，再加需要验证、尚未被上游合并的 PR 分支（例如 #646）；PR 合并后，下次同步时重建这个分支，不再带它们。

## 防的是什么

SlackerDB 的集群模式依赖 moraine 的一组具体行为。以下两类变化都可能悄悄破坏它们：

1. **fork 同步上游**：上游改了这些行为，或改了错误文本，或在合并我们的 PR 时改了写法；
2. **DuckDB 或 extension-ci-tools 更新**：扩展换了 DuckDB 版本后，SlackerDB 的 `duckdb_jdbc` 就加载不了；构建工具链变化也可能让行为不同。

`check.sh` 一次查完，任何一项失败就退出码非零：

| 步骤 | 检查 | 防的是 |
| --- | --- | --- |
| 1 版本对齐 | 子模块与 `.github/duckdb-versions` 的钉住版本一致；扩展的 DuckDB 版本与 SlackerDB `dbserver/pom.xml` 的 `duckdb_jdbc` 一致；上游的 `cargo xtask check-pins` | DuckDB / extension-ci-tools 更新 |
| 2 编译 | `cargo xtask build-extension`；构建出的 CLI 版本正确 | 工具链更新 |
| 3 Rust 回归测试 | `rust-tests.txt` 里每条恰好 1 个通过；测试消失也算失败 | 同步上游后我们的修复（#557–#560、#581、#583）丢失或被改坏 |
| 4 契约测试 | 用 SlackerDB 同版本的 `duckdb_jdbc` 加载本次构建的扩展，按 SlackerDB 的方式使用（见下表） | 两类变化都覆盖 |
| 5 上游 e2e（`FULL=1`） | `cargo xtask e2e` | 上游自身的回归 |

契约测试（`contract/`，JUnit；每个测试类在独立 JVM 中运行，进程崩溃只让该类失败）：

| 测试 | 对应 SlackerDB 的依赖 |
| --- | --- |
| `LoadContractTest` | SlackerDB 的 `duckdb_jdbc` 能加载扩展且 DuckDB 版本相同；SlackerDB 调用或文档提到的 SQL 函数存在 |
| `LakeContractTest` | `ATTACH 'ducklake:moraine:…' (DATA_PATH …)`；内联与 Parquet 写入在新进程重新挂载后完整（换主）；业务湖与系统湖两个 catalog 同进程读写；`READ_ONLY` 挂载 |
| `WriteSafetyContractTest` | 第二个写者 fence 第一个，旧写者报含 `writer fenced` 的错误且写入不生效（SlackerDB 映射为 `25006` 并降级）；确认丢失的提交报含 `commit outcome unknown` 的错误且已生效（映射为 `40003`）；`threads=4` 下 200 次显式 `COMMIT` 不栈溢出 |
| `MaintenanceContractTest` | SlackerDB 内置的默认维护选项被接受（设了 `SLACKERDB_DIR` 时直接读 SlackerDB 源码里的那组）；`routine` 维护按时执行、过期快照、数据不丢，进度存在湖里，新进程能读到 |
| `S3ContractTest` | 与 SlackerDB `ClusterConfig` 相同写法的 S3 secret（不带协议的 ENDPOINT）能挂载 `s3://` 湖；被拒的凭据 30 秒内报错而不是一直挂起 |
| `ExpiryUnderWriterContractTest` | 大量积压的快照要能在持续写入下过期（moraine #609）。单独运行时默认跳过，因为建 6 万快照约 12 分钟；`check.sh` 会以 `EXPIRY_BACKLOG=100 EXPIRY_PREPARED=1`（预编译 INSERT 的写入者，覆盖 moraine #627 的崩溃）运行它；设 `EXPIRY_BACKLOG=60000` 跑完整场景，`EXPIRY_BACKLOG_SAVE=<目录>` 保存积压，`EXPIRY_BACKLOG_DIR=<目录>` 复用，`EXPIRY_BACKLOG=0` 表示不追加 |

## 运行

```bash
# Mac / Linux：第一次先下载 RustFS，之后 check.sh 会自动起一个临时 S3
cargo xtask s3
SLACKERDB_DIR=~/work/slackerdb slackerdb/check.sh
```

Windows（Git Bash）：先按 SlackerDB 仓库的 `docs/moraine/WINDOWS-BUILD.md` 编好扩展，再跳过编译运行。`cargo xtask s3` 在 Windows 上不可用，S3 契约要指向已运行的 SILO：

```bash
export CONTRACT_S3_ENDPOINT=http://127.0.0.1:9000 CONTRACT_S3_BUCKET=m0-probe
export AWS_ACCESS_KEY_ID=<SILO 用户> AWS_SECRET_ACCESS_KEY=<SILO 密码>
SKIP_BUILD=1 SLACKERDB_DIR=C:/src/slackerdb slackerdb/check.sh
```

需要 JDK 21 与 Maven 3.9；SlackerDB 仓库要切到含集群代码的分支（`poc/cluster`），否则维护选项用本目录里的副本。

## 同步上游的流程

```bash
git fetch upstream origin
git switch main && git merge --ff-only origin/main   # main 先用 Sync fork 同步；需要时再合入新的 DuckDB 版本
git switch poc-restapi && git rebase main            # 需要验证的 PR 分支，先合入这里
slackerdb/check.sh                                   # 全过才推送
git push --force-with-lease origin poc-restapi
```

失败时的处理：

- **版本对齐失败**：上游换了 DuckDB 版本。SlackerDB 先把 `duckdb_jdbc` 升到同一版本并通过自己的测试，fork 再跟进；在此之前不要把 `poc-restapi` 作为可用版本发布。
- **Rust 测试消失**：上游合并我们的 PR 时可能改了测试名。确认修复仍在后，把 `rust-tests.txt` 改成新名字。例如 2026-12-08 同步时，#583 的测试改名为 `large_futures_complete_on_worker_sized_stacks`，#560 被上游重写后的测试在集成测试 `crates/moraine/tests/attach_auth.rs` 里（写作 `moraine:attach_auth`）。
- **契约失败**：说明上游行为变了。先判断是上游有意为之（SlackerDB 跟着改，例如错误文本变了就改 `SqlStateMapper`），还是回归（给上游提 issue，fork 里保留修复）。

上游合并了某个 PR 后，`rust-tests.txt` 和契约测试照旧保留：它们防的是将来再被改坏。
