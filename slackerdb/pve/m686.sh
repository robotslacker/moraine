#!/usr/bin/env bash
# moraine #686（定时维护失败后重跑、合并上传不回收）的 PVE 复测辅助脚本。
# 放进 SlackerDB 的 tools/cluster-poc/e24/，在 driver 上运行；沿用同目录的 e24.env、hosts、e24.sh，
# S3 凭据同样只从环境变量 AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY 读取。步骤见 RUNBOOK-686.md。
#
#   m686.sh conf <issue|fixed>          打印该配置档对应的 lake.moraine.* 行
#   m686.sh start <issue|fixed>         以该配置档启动 3 节点集群（要先打上 e24-moraine-conf.patch）
#   m686.sh snapshot <名字>             停集群和 silo，把当前 PREFIX 在 silo 上整份复制成快照，再启动 silo
#   m686.sh restore <名字>              停集群和 silo，用快照覆盖当前 PREFIX，再启动 silo（两次对照从同一份数据开始）
#   m686.sh sample <分钟> <标记>        每 SAMPLE_SECS（默认 30）秒采样一次，写 results/m686/<标记>.tsv
#   m686.sh summary <标记>              汇总一份采样
#   m686.sh passes <标记>               把主节点上 merge / 孤儿清理的最近记录写到 results/m686/<标记>-passes.txt
#   m686.sh kill-primary [--when-writing]  kill -9 当前主节点；带参数时等到 silo 上的数据目录正在增长再杀
#   m686.sh fill-disk [剩余MB]          在 silo 上占满磁盘，只留剩余MB（默认 1500），用来模拟写满
#   m686.sh unfill-disk                 释放 fill-disk 占的空间
set -u

HERE=$(cd "$(dirname "$0")" && pwd)
[ -f "$HERE/e24.env" ] || { echo "missing $HERE/e24.env (见 RUNBOOK-PVE.md 第 5 节)"; exit 2; }
# shellcheck disable=SC1091
. "$HERE/e24.env"
HOSTS_FILE=${HOSTS_FILE:-$HERE/hosts}
RESULTS=${RESULTS:-$HERE/results}
REMOTE_DIR=${REMOTE_DIR:-/opt/e24}
JAVA=${JAVA:-java}
BUCKET=${BUCKET:?BUCKET}
PREFIX=${PREFIX:-e24}
SILO_DIR=${SILO_DIR:-/data/silo}
SSH_OPTS=${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=5 -o ServerAliveInterval=30}
OUT=$RESULTS/m686
SILO_HOST=$(awk '$1=="s3"{split($2,a,":"); print a[1]}' "$HOSTS_FILE")

log() { echo "$(date '+%F %T') $*"; }
silo() { ssh $SSH_OPTS "root@$SILO_HOST" "$@"; }
event() { mkdir -p "$OUT"; log "$*" | tee -a "$OUT/events.log"; }

# 两个配置档。issue：SlackerDB 的默认维护选项，与 #686 里的那组相同。
# fixed：同一组，再加孤儿清理（宽限 1 小时）；合并按 group 逐个提交是新构建的默认行为，不用配。
conf_for() {
    case "$1" in
        issue)
            echo "lake.moraine.maintenance=true" ;;
        fixed)
            cat <<'EOF'
lake.moraine.option.MAINTENANCE_INTERVAL=INTERVAL '10 minutes'
lake.moraine.option.MAINTENANCE_KIND='routine'
lake.moraine.option.MAINTENANCE_AFTER_SNAPSHOTS=20000
lake.moraine.option.MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN=INTERVAL '1 hour'
lake.moraine.option.MAINTENANCE_FLUSH_INLINED_DATA=true
lake.moraine.option.MAINTENANCE_MERGE_ADJACENT_FILES=true
lake.moraine.option.MAINTENANCE_CLEANUP_OLD_FILES_OLDER_THAN=INTERVAL '1 hour'
lake.moraine.option.MAINTENANCE_DELETE_ORPHANED_FILES_OLDER_THAN=INTERVAL '1 hour'
EOF
            ;;
        *) echo "unknown profile '$1' (issue|fixed)" >&2; return 1 ;;
    esac
}

# 从 e24.sh status 的输出里找主节点：打印「节点id 地址 任期」。取不到时什么都不打印。
primary_of() { # 读 status 文本
    awk '/is primary for term/ { id = $1; host = $2; sub(/:$/, "", host)
            if (match($0, /term [0-9]+/)) { t = substr($0, RSTART + 5, RLENGTH - 5); print id, host, t } }' | tail -1
}
max_term_of() {
    grep -oE 'term [0-9]+' | awk '{ if ($2 + 0 > m) m = $2 + 0 } END { print m + 0 }'
}
pg_port_of() { awk -v h="$1" '$1=="node" && $3==h { print ($4 != "" ? $4 : 5432) }' "$HOSTS_FILE" | head -1; }
# 节点上的 dbserver 工作目录，与 e24.sh 的 node_dir 一致
node_dir() { echo "$REMOTE_DIR/nodes/$1"; }

# 在主节点上执行若干条语句；每条语句的结果行依次打印（制表符分隔）。有语句出错就整体返回 1。
query_primary() { # 参数：语句...
    local status prim id host term port f
    status=$("$HERE/e24.sh" status 2>/dev/null) || return 1
    prim=$(primary_of <<<"$status")
    [ -n "$prim" ] || return 1
    read -r id host term <<<"$prim"
    port=$(pg_port_of "$host")
    f=$(mktemp)
    [ -f "$RESULTS/driver.cp" ] || { echo "先在 driver 上跑 e24.sh deploy" >&2; return 1; }
    "$JAVA" -cp "$(cat "$RESULTS/driver.cp")" "$HERE/E24Load.java" sql "$host:$port" "$f" "$@" >/dev/null 2>&1
    if grep -q '^error:' "$f" 2>/dev/null || [ ! -s "$f" ]; then rm -f "$f"; return 1; fi
    grep -v '^--' "$f" | grep -v '^$'
    rm -f "$f"
}

do_sample() {
    local minutes=${1:?分钟} tag=${2:?标记} every=${SAMPLE_SECS:-30} end f status prim id host term data rows
    mkdir -p "$OUT"
    f=$OUT/$tag.tsv
    printf 'ts\tprimary\tterm\tdata_bytes\tlive_bytes\tlive_files\tsnapshots\tmerge_passes\tmerge_failed\tlast_merge_start\n' > "$f"
    end=$(( $(date +%s) + minutes * 60 ))
    log "sampling $minutes min every ${every}s -> $f"
    while [ "$(date +%s)" -lt "$end" ]; do
        status=$("$HERE/e24.sh" status 2>/dev/null)
        prim=$(primary_of <<<"$status")
        id=""; term=$(max_term_of <<<"$status")
        [ -n "$prim" ] && read -r id host _ <<<"$prim"
        data=$(silo "du -sb $SILO_DIR/$BUCKET/$PREFIX/data 2>/dev/null | cut -f1")
        rows=$(query_primary \
            "SELECT coalesce(sum(file_size_bytes),0), coalesce(sum(file_count),0) FROM ducklake_table_info('lake')" \
            "SELECT count(*) FROM ducklake_snapshots('lake')" \
            "SELECT count(*), count(*) FILTER (WHERE status = 'failed'), coalesce(max(started_at)::VARCHAR, '') FROM moraine_maintenance_status('lake') WHERE step = 'merge_adjacent_files'") || rows=""
        if [ "$(wc -l <<<"$rows")" -eq 3 ] && [ -n "$rows" ]; then
            local l1 l2 l3 lb lf sn mp mf ml
            l1=$(sed -n 1p <<<"$rows"); l2=$(sed -n 2p <<<"$rows"); l3=$(sed -n 3p <<<"$rows")
            IFS=$'\t' read -r lb lf <<<"$l1"; sn=$l2; IFS=$'\t' read -r mp mf ml <<<"$l3"
            printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$(date +%s)" "$id" "$term" "${data:-}" "$lb" "$lf" "$sn" "$mp" "$mf" "$ml" >> "$f"
        else
            printf '%s\t%s\t%s\t%s\t\t\t\t\t\t\n' "$(date +%s)" "$id" "$term" "${data:-}" >> "$f"
        fi
        sleep "$every"
    done
    log "done: $f"
}

do_summary() {
    local f=$OUT/${1:?标记}.tsv
    [ -f "$f" ] || { echo "no $f"; return 1; }
    awk -F'\t' '
        NR == 1 { next }
        { n++
          if (n == 1) { t0 = $1; term0 = $3; data0 = $4 }
          t1 = $1; term1 = $3
          if ($4 != "" && $4 + 0 > dmax) dmax = $4 + 0
          if ($4 != "") dlast = $4
          if ($5 != "") { live = $5; files = $6; snaps = $7; passes = $8; failed = $9 }
          if ($2 != "" && $2 != lastp) { if (lastp != "") changes++; lastp = $2 }
          if ($5 == "") blind++
        }
        END {
          if (n == 0) { print "no samples"; exit 1 }
          printf "samples            %d over %.1f min (%d without a primary or query)\n", n, (t1 - t0) / 60, blind
          printf "lease term         %s -> %s (+%d)\n", term0, term1, term1 - term0
          printf "primary changes    %d (seen by id)\n", changes
          printf "data prefix bytes  first %s, max %.0f, last %s\n", data0, dmax, dlast
          printf "live bytes (last)  %s in %s files\n", live, files
          if (live + 0 > 0 && dlast != "") printf "data / live        %.2f\n", dlast / live
          printf "snapshots (last)   %s\n", snaps
          printf "merge passes       %s recorded, %s failed\n", passes, failed
        }' "$f"
}

do_passes() {
    local tag=${1:?标记} f=$OUT/$1-passes.txt
    mkdir -p "$OUT"
    query_primary "SELECT started_at, trigger, step, status, left(detail, 140) FROM moraine_maintenance_status('lake') WHERE step IN ('merge_adjacent_files','delete_orphaned_files','cleanup_old_files') ORDER BY started_at DESC LIMIT 80" > "$f" \
        || { echo "query failed (no primary?)"; return 1; }
    log "wrote $f ($(wc -l < "$f") rows)"
}

do_kill() {
    local status prim id host term prev cur waited=0 limit=${WAIT_MIN:-30}
    status=$("$HERE/e24.sh" status 2>/dev/null)
    prim=$(primary_of <<<"$status")
    [ -n "$prim" ] || { echo "no primary found"; return 1; }
    read -r id host term <<<"$prim"
    if [ "${1:-}" = "--when-writing" ]; then
        event "waiting for $id ($host) to write: data prefix growing > ${GROW_MB:-50} MB in 3 s (up to $limit min)"
        prev=$(silo "du -sb $SILO_DIR/$BUCKET/$PREFIX/data | cut -f1")
        while [ "$waited" -lt $((limit * 60)) ]; do
            sleep 3; waited=$((waited + 3))
            cur=$(silo "du -sb $SILO_DIR/$BUCKET/$PREFIX/data | cut -f1")
            if [ $((cur - prev)) -gt $(( ${GROW_MB:-50} * 1024 * 1024 )) ]; then break; fi
            prev=$cur
        done
        [ "$waited" -lt $((limit * 60)) ] || { event "no write burst seen in $limit min; not killing"; return 1; }
    fi
    ssh $SSH_OPTS "$host" "kill -9 \$(cat $(node_dir "$id")/pid)" \
        && event "kill -9 primary $id ($host) at term $term" \
        || { event "kill of $id failed"; return 1; }
}

silo_cycle() { # 停集群和 silo → 执行 $1 → 启动 silo
    "$HERE/e24.sh" stop >/dev/null 2>&1
    silo "systemctl stop silo" || return 1
    silo "$1" || { silo "systemctl start silo"; return 1; }
    silo "systemctl start silo" && sleep 5
    silo "curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:9000/minio/health/live"
}

case "${1:-}" in
    conf)     conf_for "${2:?issue|fixed}" ;;
    start)    conf=$(conf_for "${2:?issue|fixed}") || exit 1
              MORAINE_CONF="$conf" "$HERE/e24.sh" start rest 3 ;;
    snapshot) b=$SILO_DIR/$BUCKET
              silo_cycle "rm -rf $b/$PREFIX.${2:?名字} && cp -a $b/$PREFIX $b/$PREFIX.$2 && du -sh $b/$PREFIX.$2" ;;
    restore)  b=$SILO_DIR/$BUCKET
              silo_cycle "[ -d $b/$PREFIX.${2:?名字} ] && rm -rf $b/$PREFIX && cp -a $b/$PREFIX.$2 $b/$PREFIX && du -sh $b/$PREFIX" ;;
    sample)   do_sample "${2:?分钟}" "${3:?标记}" ;;
    summary)  do_summary "${2:?标记}" ;;
    passes)   do_passes "${2:?标记}" ;;
    kill-primary) do_kill "${2:-}" ;;
    fill-disk)
        silo "avail=\$(df -B1 --output=avail /data | tail -1); keep=$(( ${2:-1500} * 1024 * 1024 )); [ \$avail -gt \$keep ] && fallocate -l \$((avail - keep)) /data/FILLER.m686; df -h /data | tail -1"
        event "fill-disk leaving ${2:-1500} MB" ;;
    unfill-disk) silo "rm -f /data/FILLER.m686; df -h /data | tail -1"; event "unfill-disk" ;;
    *) sed -n '2,18p' "$0"; exit 2 ;;
esac
