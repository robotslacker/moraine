#!/usr/bin/env bash
# SlackerDB 对 moraine fork 的回归检查（fork 专用，不提交上游）。说明见 slackerdb/README.md。
#
# 何时运行：fork 同步上游之后；DuckDB 或 extension-ci-tools 子模块更新之后；给 SlackerDB 发布新扩展之前。
#
# 环境变量（都可选）：
#   SLACKERDB_DIR   SlackerDB 仓库（poc/cluster 或含集群代码的分支）；默认 <本仓库>/../slackerdb
#   SKIP_BUILD=1    不重新编译扩展（Windows 上按 WINDOWS-BUILD.md 编好后用）
#   FULL=1          另跑上游自己的 cargo xtask e2e（约 15 分钟）
#   CONTRACT_S3_ENDPOINT / CONTRACT_S3_BUCKET / AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY
#                   用已有的 S3 兼容存储跑 S3 契约；不设时若有 cargo xtask s3 下载的 RustFS，就临时起一个
set -u
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "${ROOT}"
SLACKERDB_DIR=${SLACKERDB_DIR:-${ROOT}/../slackerdb}
export SLACKERDB_DIR
FAILED=()
fail() { echo "FAIL: $*"; FAILED+=("$*"); }
ok() { echo "ok:   $*"; }
step() { echo; echo "== $*"; }

# ---------------------------------------------------------------- 1. 版本对齐
step "1. 版本对齐（DuckDB / extension-ci-tools / SlackerDB 的 duckdb_jdbc）"
PRIMARY=$(grep -v '^#' .github/duckdb-versions | grep -m1 .)
DUCKDB_VERSION=${PRIMARY%% *}
pin() { echo "${PRIMARY}" | tr ' ' '\n' | sed -n "s/^$1=//p"; }
for sub in duckdb extension-ci-tools; do
    want=$(pin "${sub}")
    line=$(git submodule status "${sub}" 2>/dev/null)
    have=$(echo "${line}" | sed 's/^[-+ U]//' | cut -d' ' -f1)
    if [ "${line:0:1}" = "-" ]; then
        fail "子模块 ${sub} 未初始化：git submodule update --init --depth 1 duckdb extension-ci-tools"
    elif [ "${have}" != "${want}" ]; then
        fail "子模块 ${sub} 在 ${have}，.github/duckdb-versions 钉的是 ${want}"
    else
        ok "子模块 ${sub} = ${want}"
    fi
done
JDBC_POM="${SLACKERDB_DIR}/dbserver/pom.xml"
if [ -f "${JDBC_POM}" ]; then
    JDBC_VERSION=$(grep -A1 '<artifactId>duckdb_jdbc</artifactId>' "${JDBC_POM}" | sed -n 's:.*<version>\(.*\)</version>.*:\1:p' | head -1)
    ok "SlackerDB duckdb_jdbc = ${JDBC_VERSION}（${JDBC_POM}）"
else
    JDBC_VERSION=$(sed -n 's:.*<duckdb.jdbc.version>\(.*\)</duckdb.jdbc.version>.*:\1:p' slackerdb/contract/pom.xml)
    echo "warn: 没找到 SlackerDB 仓库（SLACKERDB_DIR=${SLACKERDB_DIR}），用 contract/pom.xml 里的 duckdb_jdbc ${JDBC_VERSION}"
fi
if [ "v${JDBC_VERSION%.*}" = "${DUCKDB_VERSION}" ]; then
    ok "扩展的 DuckDB ${DUCKDB_VERSION} 与 duckdb_jdbc ${JDBC_VERSION} 一致"
else
    fail "扩展为 DuckDB ${DUCKDB_VERSION} 构建，SlackerDB 用 duckdb_jdbc ${JDBC_VERSION}：SlackerDB 加载不了。要么 SlackerDB 升级 duckdb_jdbc，要么 fork 不跟这次 DuckDB 升级"
fi
if cargo xtask check-pins >/tmp/moraine-check-pins.log 2>&1; then ok "cargo xtask check-pins"; else fail "cargo xtask check-pins（见 /tmp/moraine-check-pins.log）"; fi

# ---------------------------------------------------------------- 2. 编译
step "2. 编译扩展"
if [ "${SKIP_BUILD:-}" = "1" ]; then
    echo "skip: SKIP_BUILD=1"
elif cargo xtask build-extension >/tmp/moraine-build-extension.log 2>&1; then
    ok "cargo xtask build-extension"
else
    fail "cargo xtask build-extension（见 /tmp/moraine-build-extension.log）"
fi
CLI=build/release/duckdb; [ -f "${CLI}.exe" ] && CLI="${CLI}.exe"
if [ -x "${CLI}" ]; then
    v=$("${CLI}" -noheader -list -c "SELECT version()" 2>/dev/null)
    [ "${v}" = "${DUCKDB_VERSION}" ] && ok "构建出的 CLI 为 ${v}" || fail "构建出的 CLI 为 '${v}'，应为 ${DUCKDB_VERSION}"
fi

# ---------------------------------------------------------------- 3. Rust 回归测试
step "3. SlackerDB 依赖的修复：Rust 回归测试（slackerdb/rust-tests.txt）"
while read -r crate name rest; do
    case "${crate}" in ''|'#'*) continue ;; esac
    # <crate> 测 lib 单元测试；<crate>:<file> 测 tests/<file>.rs 集成测试。
    target="--lib"
    case "${crate}" in *:*) target="--test=${crate#*:}"; crate="${crate%%:*}" ;; esac
    out=$(cargo test -q -p "${crate}" "${target}" -- --exact "${name}" 2>&1)
    if echo "${out}" | grep -q "test result: ok. 1 passed"; then
        ok "${name}  ${rest}"
    elif echo "${out}" | grep -q "0 passed; 0 failed"; then
        fail "${name} 不存在了（${rest}）：确认修复仍在后更新 rust-tests.txt"
    else
        fail "${name}（${rest}）"; echo "${out}" | tail -15
    fi
done < slackerdb/rust-tests.txt

# ---------------------------------------------------------------- 4. Java 契约测试
step "4. 契约测试：SlackerDB 的 duckdb_jdbc ${JDBC_VERSION} 加载本次构建的扩展"
RUSTFS_PID=""
if [ -z "${CONTRACT_S3_ENDPOINT:-}" ]; then
    RUSTFS=$(ls target/rustfs/bin/rustfs.* 2>/dev/null | grep -v SHA256 | head -1)
    if [ -n "${RUSTFS}" ] && command -v curl >/dev/null; then
        S3DIR=$(mktemp -d)
        "${RUSTFS}" server --address 127.0.0.1:9126 --access-key contractkey --secret-key contractsecret "${S3DIR}" \
            >"${S3DIR}.log" 2>&1 &
        RUSTFS_PID=$!
        for _ in $(seq 1 100); do
            code=$(curl -s -o /dev/null -w '%{http_code}' --aws-sigv4 "aws:amz:us-east-1:s3" \
                --user contractkey:contractsecret -X PUT http://127.0.0.1:9126/contract 2>/dev/null)
            [ "${code}" = "200" ] && break; sleep 0.2
        done
        export CONTRACT_S3_ENDPOINT=http://127.0.0.1:9126 CONTRACT_S3_BUCKET=contract \
            AWS_ACCESS_KEY_ID=contractkey AWS_SECRET_ACCESS_KEY=contractsecret
        ok "临时 RustFS 于 127.0.0.1:9126（bucket contract）"
    else
        echo "warn: 没有 S3，S3 契约将被跳过。Mac/Linux 先运行一次 cargo xtask s3 下载 RustFS；Windows 设 CONTRACT_S3_* 指向 SILO"
    fi
fi
# 过期契约默认带 100 个积压快照并用预编译 INSERT 的写入者：覆盖预编译计划在过期重载 schema 后崩溃（moraine #627）。
# 要跑 6 万快照的 #609 场景，自行导出 EXPIRY_BACKLOG。
export EXPIRY_BACKLOG="${EXPIRY_BACKLOG:-100}" EXPIRY_PREPARED="${EXPIRY_PREPARED:-1}"
(cd slackerdb/contract && mvn -q test -Dduckdb.jdbc.version="${JDBC_VERSION}") >/tmp/moraine-contract.log 2>&1
MVN_RC=$?
[ -n "${RUSTFS_PID}" ] && kill "${RUSTFS_PID}" 2>/dev/null
for f in slackerdb/contract/target/surefire-reports/*.txt; do
    [ -f "${f}" ] && sed -n 4p "${f}"
done
if [ ${MVN_RC} -eq 0 ]; then
    grep -h "Skipped: [1-9]" slackerdb/contract/target/surefire-reports/*.txt >/dev/null 2>&1 \
        && echo "warn: 有契约被跳过（通常是 S3），见上" || true
    ok "契约测试"
else
    fail "契约测试（见 /tmp/moraine-contract.log 与 slackerdb/contract/target/surefire-reports/）"
fi

# ---------------------------------------------------------------- 5. 上游自己的端到端
if [ "${FULL:-}" = "1" ]; then
    step "5. 上游 cargo xtask e2e"
    if cargo xtask e2e >/tmp/moraine-e2e.log 2>&1; then ok "cargo xtask e2e"; else fail "cargo xtask e2e（见 /tmp/moraine-e2e.log）"; fi
fi

echo
if [ ${#FAILED[@]} -eq 0 ]; then
    echo "全部通过：这次构建可以给 SlackerDB 用。"
    exit 0
fi
echo "失败 ${#FAILED[@]} 项："
printf '  - %s\n' "${FAILED[@]}"
exit 1
