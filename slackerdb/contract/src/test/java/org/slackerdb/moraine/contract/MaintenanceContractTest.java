package org.slackerdb.moraine.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SlackerDB 的 {@code lake.moraine.*} 自动维护：内置默认选项要被 moraine 接受，
 * {@code MAINTENANCE_KIND 'routine'} 的维护要真的执行并把进度存进湖里（换主后新主据此接着做）。
 */
class MaintenanceContractTest {

    @Test
    @DisplayName("SlackerDB's default maintenance options are accepted on both lakes")
    void defaultOptionsAreAccepted() throws Exception {
        Path dir = Lake.tempDir("maintenance-defaults");
        List<String> options = Lake.metaOptions(Lake.slackerdbDefaultMaintenance());
        try (Connection c = Lake.open()) {
            Lake.attach(c, dir.resolve("lake"), "lake", options);
            Lake.attach(c, dir.resolve("lake_sys"), "sys", options);
            Lake.exec(c, "CREATE TABLE lake.t(i INT)");
            Lake.exec(c, "INSERT INTO lake.t VALUES (1)");
            assertEquals(1, Lake.scalar(c, "SELECT count(*) FROM lake.t"));
            // SlackerDB 的文档让用户用这两个函数查看维护结果
            Lake.scalar(c, "SELECT count(*) FROM moraine_maintenance_status('lake')");
            Lake.scalar(c, "SELECT count(*) FROM moraine_maintenance_progress('lake')");
        }
    }

    @Test
    @DisplayName("A routine pass runs on schedule, expires snapshots, records progress in the lake, and keeps the data")
    void routinePassRunsAndRecordsProgress() throws Exception {
        Path dir = Lake.tempDir("maintenance-run");
        // 与默认选项同一形态，只把间隔与保留时间缩短到测试能等的长度
        Map<String, String> opts = new LinkedHashMap<>(Lake.slackerdbDefaultMaintenance());
        opts.put("MAINTENANCE_INTERVAL", "INTERVAL '2 seconds'");
        opts.put("MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN", "INTERVAL '1 second'");
        opts.put("MAINTENANCE_CLEANUP_OLD_FILES_OLDER_THAN", "INTERVAL '1 second'");
        try (Connection c = Lake.open()) {
            Lake.attach(c, dir, "lake", Lake.metaOptions(opts));
            Lake.exec(c, "CREATE TABLE lake.t(i INT)");
            for (int i = 0; i < 20; i++) {
                Lake.exec(c, "INSERT INTO lake.t VALUES (" + i + ")");
            }
            long before = Lake.scalar(c, "SELECT count(*) FROM ducklake_snapshots('lake')");

            boolean done = false;
            long deadline = System.currentTimeMillis() + 90_000;
            while (!done && System.currentTimeMillis() < deadline) {
                Thread.sleep(1000);
                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT kind, completed_at FROM moraine_maintenance_progress('lake')")) {
                    while (rs.next()) {
                        if ("routine".equals(rs.getString(1)) && rs.getObject(2) != null) {
                            done = true;
                        }
                    }
                }
            }
            assertTrue(done, "a routine pass completed within 90 s");
            long after = Lake.scalar(c, "SELECT count(*) FROM ducklake_snapshots('lake')");
            assertTrue(after < before, "snapshots expired: " + before + " -> " + after);
            assertEquals(20, Lake.scalar(c, "SELECT count(*) FROM lake.t"));
        }
        // 进度存在湖里，不在进程内：新进程（新主）挂载后能读到
        try (Connection c = Lake.open()) {
            Lake.attach(c, dir, "lake", List.of());
            assertFalse(Lake.text(c, "SELECT kind FROM moraine_maintenance_progress('lake') WHERE kind = 'routine'") == null,
                    "a new process sees the routine progress");
        }
    }
}
