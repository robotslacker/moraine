# moraine #686 复测手册（PVE）

验证 moraine 上游 #688–#693 是否解决 morainedb/moraine#686：定时维护失败后每 30 秒重跑，大表合并反复压垮对象存储、主节点租约超时、桶被未提交的上传占满。

沿用 SlackerDB 的 E24 环境（`tools/cluster-poc/e24/RUNBOOK-PVE.md`）：driver、n1–n3、silo。#686 当时的集群就是这个形态：三节点、一台带单块 SSD 的 4 vCPU 对象存储。本手册只写和 E24 不同的部分；机器、免密、软件、SILO、`e24.env`、`hosts` 都按 E24 手册第 1–5 节准备好。

## 0. 怎么判断修好了

做一次 A/B：同一份数据、同样的维护选项，只换扩展。

| | 旧：`31dcab18`（上游修复前，含 #668/#669） | 新：fork `slackerdb` 分支 `4432d7db`（含 #688–#693） |
| --- | --- | --- |
| 预期 | 复现 #686：租约任期快速增长，数据目录远大于活文件 | 合并逐个 group 提交，失败后按 1、2、4、8、10 分钟退避，最终收敛 |

通过标准（新构建）：

1. **合并收敛：** `live_files` 单调下降，直到合并完成（`merge_adjacent_files` 的 detail 里出现 `merged N files into M in K commits`），之后不再变化。
2. **重试间隔：** `merge_adjacent_files` 连续两次失败的开始时间间隔不小于 1、2、4、8、10 分钟（`passes` 输出里看 `started_at`）。
3. **任期稳定：** 合并完成后至少 30 分钟任期不再增长。合并过程中允许丢租约，这一点见第 8 节。
4. **空间：** 启用孤儿清理的配置下，合并完成且过了 1 小时宽限后再有一次成功的 pass，`data / live` 回到约 1.0（silo 上 `du` 含元数据，允许到约 1.1）。

旧构建不复现也是结果，但那样这次对照就证明不了修复，要加大数据量再试（第 3 节）。

## 1. 准备

**脚本（driver 上，一次）：**

```bash
cd /root/slackerdb && git pull
cp <本目录>/m686.sh tools/cluster-poc/e24/ && chmod +x tools/cluster-poc/e24/m686.sh
git apply <本目录>/e24-moraine-conf.patch      # 只改 e24.sh 一行：让节点配置能带 lake.moraine.option.*，没设时行为不变
cd tools/cluster-poc/e24
export AWS_ACCESS_KEY_ID='<S3用户>' AWS_SECRET_ACCESS_KEY='<S3密码>'
```

**两份扩展**：用 fork 的手动 CI（工作流只在你点的时候运行）。在能用 `gh` 的机器上：

```bash
# 旧：上游修复前的最后一个提交
gh workflow run "Fork Linux x86-64" --repo robotslacker/moraine --ref main -f ref=31dcab18
# 新：slackerdb 分支当前提交（4432d7db）
gh workflow run "Fork Linux x86-64" --repo robotslacker/moraine --ref slackerdb
gh run list --repo robotslacker/moraine --workflow "Fork Linux x86-64" --limit 4
gh run download <run-id> --repo robotslacker/moraine -n moraine-v2.0.1-extension-linux_amd64
```

产物名我是照 E24 手册第 4 节写的，下载前先在 `gh run view <run-id>` 里核对一下。把两份分别放成 `/root/e24/moraine.old.duckdb_extension` 和 `/root/e24/moraine.new.duckdb_extension`，记下各自的 `sha256sum`，交回结果时一并附上。

切换扩展：

```bash
cp /root/e24/moraine.old.duckdb_extension /root/e24/moraine.duckdb_extension     # 或 .new.
./e24.sh deploy        # 日志里会打印扩展的 sha256，核对是想要的那一份
```

`e24.env` 里 `MORAINE_EXT` 指向 `/root/e24/moraine.duckdb_extension`；`PREFIX` 用一个新的，如 `m686`。

## 2. 磁盘余量

silo 的数据盘要有空间放：当前数据、一份快照、以及旧构建复现时产生的残留。数据约 5 GB 时至少留 40 GB：

```bash
ssh root@192.168.6.17 'df -h /data'
```

## 3. 造数据（用旧扩展）

#686 是三张表、每张 5000 万行、约 104 个 13 MB 的文件。E24 的 `load` 只造一张 `facts`，等价的做法是一张表、每批 50 万行：

```bash
cp /root/e24/moraine.old.duckdb_extension /root/e24/moraine.duckdb_extension && ./e24.sh deploy
./e24.sh load 150000000 500000          # 1.5 亿行，约 300 个文件；load 期间维护是关的
```

写完看一下文件大小和个数：

```bash
./e24.sh start rest 1
java -cp "$(cat results/driver.cp)" E24Load.java sql 192.168.6.11:5432 /tmp/t.txt "SELECT file_count, file_size_bytes, file_size_bytes / file_count AS avg_bytes FROM ducklake_table_info('lake') WHERE table_name = 'facts'"
cat /tmp/t.txt; ./e24.sh stop
```

平均文件大小要接近 13 MB；差得多就调 `load` 的第二个参数重造。**如果后面的旧构建没复现，就把行数加大（如 3 亿行）。**

做一份快照，两次对照从同一份数据开始：

```bash
./m686.sh snapshot base       # 停集群和 silo，在 silo 上整份复制 PREFIX，再启动 silo
```

## 4. S1：A/B 对照（核心场景）

### 4a 旧构建

```bash
./m686.sh restore base
cp /root/e24/moraine.old.duckdb_extension /root/e24/moraine.duckdb_extension && ./e24.sh deploy
./m686.sh start issue                    # SlackerDB 默认维护选项，与 #686 相同；n1 先成为主节点
nohup ./m686.sh sample 90 old > sample-old.log 2>&1 &
```

约 90 分钟。第一次定时 pass 在挂载后约 10 分钟。中途可以看：

```bash
tail -3 results/m686/old.tsv; ./e24.sh status
```

结束后：

```bash
./m686.sh summary old
./m686.sh passes old        # results/m686/old-passes.txt
./e24.sh stop
```

复现的特征（#686）：`lease term` 增长很快（#686 里一小时内几十个）、`data / live` 远大于 1、`merge failed` 在涨。

### 4b 新构建

```bash
./m686.sh restore base
cp /root/e24/moraine.new.duckdb_extension /root/e24/moraine.duckdb_extension && ./e24.sh deploy
./m686.sh start fixed                    # 同一组选项，再加 DELETE_ORPHANED_FILES_OLDER_THAN 1 小时
nohup ./m686.sh sample 90 new > sample-new.log 2>&1 &
# 90 分钟后
./m686.sh summary new; ./m686.sh passes new
```

对照 `old` 和 `new` 的 `summary`，并按第 0 节的四条标准看 `new.tsv` 和 `new-passes.txt`。`passes` 输出每行是 `started_at, trigger, step, status, detail`，要找的是：

- `merge_adjacent_files` 的 `merged N files into M in K commits`；
- 失败行之间的间隔；
- 合并完成后 `delete_orphaned_files` 是 `ran`。

## 5. S2：合并中途杀主节点（新构建）

验证"进程死在合并里，已提交的 group 不丢、不重做"。用 4b 同样的起点：

```bash
./m686.sh restore base && ./m686.sh start fixed
nohup ./m686.sh sample 60 kill > sample-kill.log 2>&1 &
./m686.sh kill-primary --when-writing    # 等 silo 上数据目录出现写入高峰（默认 3 秒内涨 50 MB），再 kill -9 主节点
```

写入高峰最多等 30 分钟（`WAIT_MIN`），门槛可用 `GROW_MB` 调。杀完后 n2/n3 会在租约到期后接任。看：

- `live_files` 在杀之前已经下降的部分不回升（已提交的 group 保留）；
- 接任后的第一次 `merge_adjacent_files` 开始时间，距离杀之前最后一次开始不少于 1 分钟（退避记录在目录里，换主节点也有效）；
- `data_bytes` 多出的部分不超过一次调用的上传量。

最多杀两次（三个节点）；杀完要继续跑，用 `./m686.sh start fixed` 重启全部（数据在 S3，不丢）。

## 6. S3：孤儿回收

接着 S2 的数据，不重启，等宽限期过去：

```bash
nohup ./m686.sh sample 120 orphan > sample-orphan.log 2>&1 &
```

杀进程留下的未提交上传在 1 小时后才够老。合并全部完成、且下一次成功 pass 里 `delete_orphaned_files` 为 `ran` 之后，`data / live` 应回到约 1.0。`passes` 里能看到 `delete_orphaned_files` 的记录。

**对照：** 把 `fixed` 换成 `issue`（没有孤儿清理）再重复 S2，空间不会回落。这一步不是必须的。

## 7. S4（可选）：存储写满

模拟 #686 里的 `HTTP 507`。有风险：租约和目录写入也要空间，剩得太少会让整个集群起不来。

```bash
./m686.sh restore base && ./m686.sh start fixed
nohup ./m686.sh sample 40 full > sample-full.log 2>&1 &
./m686.sh fill-disk 1500       # silo 上只留约 1.5 GB
# 观察 merge 失败和退避间隔
./m686.sh unfill-disk          # 恢复；之后 pass 应成功
```

预期：失败行之间按 1、2、4 分钟拉开，不是每 30 秒一次；释放空间后合并继续。`fill-disk` 和 `unfill-disk` 只动 `/data/FILLER.m686` 一个文件。

## 8. 已知的剩余风险

- **丢租约仍可能发生。** 新构建把一次调用缩成一个 group，但没有限速；一个 group 默认可到 512 MiB，按 #686 的数据，merge 的写入是 40–55 MB/s，超过那块盘的拐点（约 40 MB/s）时 PUT 延迟会上升到秒级。上游的建议是调小 `target_file_size`（对大表）。若 4b 里合并期间还在丢租约，可以试：

  ```bash
  ./m686.sh start fixed
  java -cp "$(cat results/driver.cp)" E24Load.java sql 192.168.6.11:5432 /tmp/o.txt \
      "CALL lake.set_option('target_file_size', '128MB', table_name => 'facts')"
  cat /tmp/o.txt
  ```

  这条语句我没有在 SlackerDB 上试过；`set_option` 的写法取自上游文档。`target_file_size` 同时决定插入时的文件大小，只对大表设。
- **完整的"上传前先登记、失败后立即回收"没有做**，回收要等 `OLDER_THAN`（本手册配 1 小时，上游默认是 2 天）之后的下一次成功 pass。
- 孤儿清理要在 attach 时启用才会运行；SlackerDB 默认的维护选项里没有它（`fixed` 配置档加了）。

## 9. 交回

```bash
tar -czf /root/m686-results-$(date +%Y%m%d).tgz results/m686 sample-*.log
```

附上两份扩展的 sha256、`./e24.sh status` 的最后输出，以及每个场景有没有按预期。原始结果不提交仓库。

## 10. 脚本里没有在真机上验证的部分

我用桩（假的 `e24.sh`、`java`、`ssh`）验证了脚本逻辑：解析主节点、采样列、汇总、`kill-primary`、`fill-disk`/`snapshot` 发出的命令文本，以及补丁生成的节点配置（设与不设 `MORAINE_CONF` 两种）。下面这些只有上机才知道：

- `e24.sh load` 造出的文件大小是否接近 13 MB（第 3 节有检查）。
- silo 的数据布局：`du -sb /data/silo/<bucket>/<prefix>/data` 作为"数据目录大小"，以及 `snapshot`/`restore` 直接复制目录后 SILO 是否正常读取。若 `restore` 后读不到，改成每次重新 `load`。
- `fill-disk` 在 silo 上的 `fallocate` 和 `df --output` 要 GNU 工具，Rocky 9 上有。
- `ducklake_table_info`、`moraine_maintenance_status` 经 SlackerDB 的 PG 连接执行：`E24Load` 里已经用过前者，后者在 `chaos/MaintCheck.java` 里用过。
