package org.slackerdb.moraine.contract;

import org.duckdb.DuckDBConnection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import java.sql.Connection;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 大量积压的快照要能在持续写入下过期（moraine #609）：一个连接背靠背提交小的内联插入，
 * 同一进程里的另一个连接对积压调用 {@code ducklake_expire_snapshots}。
 *
 * <p>默认跳过（建积压很慢），设置 {@code EXPIRY_BACKLOG} 或 {@code EXPIRY_BACKLOG_DIR} 才运行。过期失败的表现是 {@code the commit lost the head race 10 times}。
 * 积压大小和写入间隔可用环境变量调整：{@code EXPIRY_BACKLOG}（要新建的快照数，默认 60000；在复制来的积压上是追加的数目）、
 * {@code EXPIRY_WRITER_SLEEP_MS}（默认 0，即背靠背）。</p>
 *
 * <p>建积压很慢：设 {@code EXPIRY_BACKLOG_SAVE=<目录>} 把建好的湖存下来，之后设
 * {@code EXPIRY_BACKLOG_DIR=<目录>} 复制它来跑，不必每次重建。{@code EXPIRY_THREADS}（默认 1）
 * 是 DuckDB 的线程数；多线程下 DuckLake 的 catalog 缓存自身就会竞争，和 moraine 无关。</p>
 */
class ExpiryUnderWriterContractTest {

    private static long env(String name, long fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : Long.parseLong(v.trim());
    }

    /** 官方 DuckLake 扩展加 DuckDB 文件 catalog，不加载 moraine：用来判断问题属于谁。 */
    private static Connection stockOpen() throws java.sql.SQLException {
        // EXPIRY_STOCK_EXT 指向自己编的 DuckLake 扩展（例如 main 分支），否则用扩展仓库里发布的
        String ext = System.getenv("EXPIRY_STOCK_EXT");
        java.util.Properties props = new java.util.Properties();
        props.setProperty("allow_unsigned_extensions", "true");
        Connection c = java.sql.DriverManager.getConnection("jdbc:duckdb:", props);
        if (ext != null && !ext.isBlank()) {
            Lake.exec(c, "LOAD '" + Lake.literal(ext) + "'");
        } else {
            Lake.exec(c, "INSTALL ducklake");
            Lake.exec(c, "LOAD ducklake");
        }
        return c;
    }

    private static void copyTree(Path from, Path to) throws IOException {
        Files.createDirectories(to);
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(p, target);
                }
            }
        }
    }

    @Test
    @DisplayName("A large snapshot backlog expires while a writer keeps committing")
    void backlogExpiresUnderASteadyWriter() throws Exception {
        // 建 6 万个快照约要 12 分钟，默认跳过；显式设置 EXPIRY_BACKLOG 或 EXPIRY_BACKLOG_DIR 才跑
        assumeTrue(System.getenv("EXPIRY_BACKLOG") != null || System.getenv("EXPIRY_BACKLOG_DIR") != null,
                "set EXPIRY_BACKLOG (e.g. 60000) or EXPIRY_BACKLOG_DIR to run");
        long backlog = env("EXPIRY_BACKLOG", 60_000);
        long sleepMs = env("EXPIRY_WRITER_SLEEP_MS", 0);
        Path dir = Lake.tempDir("expiry-under-writer");
        String prebuilt = System.getenv("EXPIRY_BACKLOG_DIR");
        String save = System.getenv("EXPIRY_BACKLOG_SAVE");

        boolean stock = env("EXPIRY_STOCK", 0) == 1;
        try (Connection setup = stock ? stockOpen() : Lake.open()) {
            Lake.exec(setup, "SET threads=" + env("EXPIRY_THREADS", 1));
            long built = System.nanoTime();
            if (prebuilt != null && !prebuilt.isBlank()) {
                copyTree(Path.of(prebuilt), dir);
                Files.deleteIfExists(dir.resolve("DATA_PATH"));
                // 湖里记着建它时的 DATA_PATH，复制后要沿用；积压只有内联数据，没有数据文件
                String dataPath = Files.readString(Path.of(prebuilt, "DATA_PATH")).trim();
                Lake.exec(setup, "ATTACH 'ducklake:moraine:" + Lake.literal(dir.resolve("catalog").toString())
                        + "' AS \"lake\" (DATA_PATH '" + Lake.literal(dataPath) + "')");
            } else {
                if (stock) {
                    Lake.exec(setup, "ATTACH 'ducklake:" + Lake.literal(dir.resolve("meta.ducklake").toString())
                            + "' AS lake (DATA_PATH '" + Lake.literal(dir.resolve("data").toString()) + "/')");
                } else {
                    Lake.attach(setup, dir, "lake", List.of());
                }
                Lake.exec(setup, "CREATE TABLE lake.t(a BIGINT, b BIGINT, c BIGINT, d BIGINT)");
            }
            try (java.sql.Statement statement = setup.createStatement()) {
                for (long i = 0; i < backlog; i++) {
                    statement.execute("INSERT INTO lake.t VALUES (" + i + ", 1, 2, 3), (" + i + ", 4, 5, 6), ("
                            + i + ", 7, 8, 9), (" + i + ", 10, 11, 12)");
                }
            }
            long snapshots = Lake.scalar(setup, "SELECT count(*) FROM ducklake_snapshots('lake')");
            System.out.printf("backlog: %d snapshots built in %.1f s%n", snapshots, (System.nanoTime() - built) / 1e9);

            if (save != null && !save.isBlank()) {
                Lake.exec(setup, "DETACH lake");
                copyTree(dir, Path.of(save));
                Files.writeString(Path.of(save, "DATA_PATH"), dir.resolve("data").toString() + "/");
                Lake.attach(setup, dir, "lake", List.of());
                System.out.println("backlog saved to " + save);
            }

            Connection writerConnection = ((DuckDBConnection) setup).duplicate();
            Connection expiryConnection = ((DuckDBConnection) setup).duplicate();

            AtomicBoolean stop = new AtomicBoolean();
            AtomicLong committed = new AtomicLong();
            AtomicReference<Throwable> writerFailure = new AtomicReference<>();
            Thread writer = new Thread(() -> {
                try (java.sql.Statement statement = writerConnection.createStatement();
                     java.sql.PreparedStatement prepared = writerConnection.prepareStatement(
                             "INSERT INTO lake.t VALUES (?, ?, ?, ?), (?, ?, ?, ?), (?, ?, ?, ?), (?, ?, ?, ?)")) {
                    boolean usePrepared = env("EXPIRY_PREPARED", 0) == 1;
                    long n = 0;
                    while (!stop.get()) {
                        if (usePrepared) {
                            for (int k = 1; k <= 16; k++) {
                                prepared.setLong(k, n);
                            }
                            prepared.executeUpdate();
                        } else {
                            statement.execute("INSERT INTO lake.t VALUES (" + n + ", 1, 2, 3), (" + n + ", 4, 5, 6), ("
                                    + n + ", 7, 8, 9), (" + n + ", 10, 11, 12)");
                        }
                        committed.incrementAndGet();
                        n++;
                        if (sleepMs > 0) {
                            Thread.sleep(sleepMs);
                        }
                    }
                } catch (Throwable t) {
                    writerFailure.set(t);
                }
            }, "contract-writer");
            writer.start();

            // 等写入者进入稳态再开始过期
            long ramp = System.currentTimeMillis() + 5_000;
            while (committed.get() < 20 && System.currentTimeMillis() < ramp) {
                Thread.sleep(20);
            }
            long committedBefore = committed.get();
            long started = System.nanoTime();
            Throwable expiryFailure = null;
            try {
                String action = System.getenv("EXPIRY_ACTION");
                Lake.exec(expiryConnection, action != null && !action.isBlank() ? action
                        : "CALL ducklake_expire_snapshots('lake', older_than => now())");
            } catch (Throwable t) {
                expiryFailure = t;
            }
            double seconds = (System.nanoTime() - started) / 1e9;
            long committedDuring = committed.get() - committedBefore;
            stop.set(true);
            writer.join(30_000);
            long after = Lake.scalar(setup, "SELECT count(*) FROM ducklake_snapshots('lake')");

            System.out.printf("expiry: %s in %.2f s while the writer landed %d commits; snapshots %d -> %d%n",
                    expiryFailure == null ? "landed" : "FAILED (" + expiryFailure.getMessage() + ")",
                    seconds, committedDuring, snapshots, after);

            assertNull(writerFailure.get(), "the writer must not fail while expiry runs");
            assertNull(expiryFailure, "expiry must land under a steady writer");
            assertTrue(after < snapshots / 2, "expiry should collapse the backlog: " + snapshots + " -> " + after);
            writerConnection.close();
            expiryConnection.close();
        }
    }
}
