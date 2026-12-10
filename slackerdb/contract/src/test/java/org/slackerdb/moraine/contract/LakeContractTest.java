package org.slackerdb.moraine.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * SlackerDB 挂载湖的方式：业务湖与系统湖同进程两个 moraine catalog、本地 {@code DATA_PATH}、
 * 换主后新进程重新挂载读到全部数据、只读挂载。
 */
class LakeContractTest {

    @Test
    @DisplayName("Inlined and Parquet writes survive a re-attach from a new process")
    void writesSurviveReattach() throws Exception {
        Path dir = Lake.tempDir("roundtrip");
        try (Connection c = Lake.open()) {
            Lake.attach(c, dir, "lake", List.of());
            Lake.exec(c, "CREATE TABLE lake.t(id BIGINT, v VARCHAR)");
            Lake.exec(c, "INSERT INTO lake.t VALUES (1, 'a'), (2, 'b')");                     // 内联
            Lake.exec(c, "INSERT INTO lake.t SELECT 100 + range, 'bulk' FROM range(20000)");  // Parquet
            Lake.exec(c, "UPDATE lake.t SET v = 'z' WHERE id = 1");
            Lake.exec(c, "DELETE FROM lake.t WHERE id = 2");
        }
        try (Connection c = Lake.open()) {
            Lake.attach(c, dir, "lake", List.of());
            assertEquals(20001, Lake.scalar(c, "SELECT count(*) FROM lake.t"));
            assertEquals("z", Lake.text(c, "SELECT v FROM lake.t WHERE id = 1"));
            assertEquals(0, Lake.scalar(c, "SELECT count(*) FROM lake.t WHERE id = 2"));
        }
    }

    @Test
    @DisplayName("Two moraine catalogs (instance lake and system lake) attach read-write in one process")
    void instanceAndSystemLakeInOneProcess() throws Exception {
        Path dir = Lake.tempDir("two-lakes");
        try (Connection c = Lake.open()) {
            Lake.attach(c, dir.resolve("lake"), "lake", List.of());
            Lake.attach(c, dir.resolve("lake_sys"), "sys", List.of());
            Lake.exec(c, "CREATE TABLE lake.t(i INT)");
            Lake.exec(c, "CREATE TABLE sys.audit(i INT)");
            Lake.exec(c, "INSERT INTO lake.t VALUES (1)");
            Lake.exec(c, "INSERT INTO sys.audit VALUES (2), (3)");
            assertEquals(1, Lake.scalar(c, "SELECT count(*) FROM lake.t"));
            assertEquals(2, Lake.scalar(c, "SELECT count(*) FROM sys.audit"));
        }
    }

    @Test
    @DisplayName("A READ_ONLY attach reads the lake and refuses writes")
    void readOnlyAttach() throws Exception {
        Path dir = Lake.tempDir("read-only");
        try (Connection c = Lake.open()) {
            Lake.attach(c, dir, "lake", List.of());
            Lake.exec(c, "CREATE TABLE lake.t(i INT)");
            Lake.exec(c, "INSERT INTO lake.t VALUES (1), (2)");
        }
        try (Connection c = Lake.open()) {
            Lake.attach(c, dir, "lake", List.of("READ_ONLY"));
            assertEquals(2, Lake.scalar(c, "SELECT count(*) FROM lake.t"));
            assertThrows(SQLException.class, () -> Lake.exec(c, "INSERT INTO lake.t VALUES (3)"));
        }
    }
}
