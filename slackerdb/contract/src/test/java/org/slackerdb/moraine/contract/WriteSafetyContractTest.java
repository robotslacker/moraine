package org.slackerdb.moraine.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 零写错依赖的 moraine 行为，以及 SlackerDB 据以判断的错误文本。
 *
 * <p>SlackerDB 的 {@code SqlStateMapper} 把小写化后的错误文本里含 {@code writer fenced} 映射为
 * {@code 25006}（并让本节点降级），含 {@code commit outcome unknown} 映射为 {@code 40003}。
 * 文本一变，换主时的写入判定就错了，所以这里按原文检查。</p>
 */
class WriteSafetyContractTest {

    private static String lower(SQLException e) {
        return String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
    }

    @Test
    @DisplayName("A second writer fences the first; the old writer's commit fails with 'writer fenced' and lands nothing")
    void secondWriterFencesTheFirst() throws Exception {
        Path dir = Lake.tempDir("fence");
        try (Connection old = Lake.open(); Connection fresh = Lake.open()) {
            Lake.attach(old, dir, "lake", List.of());
            Lake.exec(old, "CREATE TABLE lake.t(i INT)");
            Lake.exec(old, "INSERT INTO lake.t VALUES (1)");

            Lake.attach(fresh, dir, "lake", List.of());
            Lake.exec(fresh, "INSERT INTO lake.t VALUES (2)");

            SQLException e = assertThrows(SQLException.class, () -> Lake.exec(old, "INSERT INTO lake.t VALUES (99)"));
            assertTrue(lower(e).contains("writer fenced"), "SlackerDB maps this text to 25006: " + e.getMessage());

            // 被 fence 后旧写者再提交也不能生效
            assertThrows(SQLException.class, () -> Lake.exec(old, "INSERT INTO lake.t VALUES (100)"));

            Lake.exec(fresh, "INSERT INTO lake.t VALUES (3)");
            assertEquals("1,2,3", Lake.text(fresh, "SELECT string_agg(i::VARCHAR, ',' ORDER BY i) FROM lake.t"));
        }
    }

    @Test
    @DisplayName("A commit whose acknowledgement is lost reports 'commit outcome unknown' and has landed")
    void lostAcknowledgementIsUnknownOutcome() throws Exception {
        Path dir = Lake.tempDir("unknown-outcome");
        try (Connection c = Lake.open()) {
            Lake.attach(c, dir, "lake", List.of());
            Lake.exec(c, "CREATE TABLE lake.t(i INT)");
            Lake.exec(c, "CALL moraine_fault_drop_next_commit_ack()");
            c.setAutoCommit(false);
            Lake.exec(c, "INSERT INTO lake.t VALUES (7)");
            SQLException e = assertThrows(SQLException.class, c::commit);
            assertTrue(lower(e).contains("commit outcome unknown"), "SlackerDB maps this text to 40003: " + e.getMessage());
        }
        // SlackerDB 对 40003 的约定是「可能已生效」：这里的提交确实已落地
        try (Connection c = Lake.open()) {
            Lake.attach(c, dir, "lake", List.of());
            assertEquals(1, Lake.scalar(c, "SELECT count(*) FROM lake.t WHERE i = 7"));
        }
    }

    @Test
    @DisplayName("Explicit BEGIN/INSERT/COMMIT with several DuckDB threads does not overflow a worker's stack")
    void explicitCommitsOnWorkerThreads() throws Exception {
        // 修复前（moraine #579）在 macOS 上通常前 30 次提交内进程崩溃；崩溃会让本测试类的 JVM 退出而失败
        Path dir = Lake.tempDir("explicit-commit");
        try (Connection c = Lake.open()) {
            Lake.exec(c, "SET threads = 4");
            Lake.attach(c, dir, "lake", List.of());
            Lake.exec(c, "CREATE TABLE lake.t(i INT)");
            c.setAutoCommit(false);
            for (int i = 0; i < 200; i++) {
                Lake.exec(c, "INSERT INTO lake.t VALUES (" + i + ")");
                c.commit();
            }
            c.setAutoCommit(true);
            assertEquals(200, Lake.scalar(c, "SELECT count(*) FROM lake.t"));
        }
    }
}
