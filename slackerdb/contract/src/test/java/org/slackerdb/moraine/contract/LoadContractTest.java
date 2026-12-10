package org.slackerdb.moraine.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 扩展能被 SlackerDB 用的 DuckDB JDBC 加载。
 *
 * <p>DuckDB 只加载 footer 里版本字符串完全相同的扩展（补丁版本也不行）。上游升级 DuckDB 或
 * extension-ci-tools 后，这一项最先失败：要么 SlackerDB 同步升级 duckdb_jdbc，要么 fork 留在旧版本。</p>
 */
class LoadContractTest {

    @Test
    @DisplayName("The extension loads into SlackerDB's DuckDB JDBC and both report the same DuckDB release")
    void loadsIntoSlackerdbsJdbc() throws Exception {
        String jdbc = System.getProperty("duckdb.jdbc.version");
        // duckdb_jdbc 2.0.1.0 对应 DuckDB v2.0.1
        String expected = "v" + jdbc.substring(0, jdbc.lastIndexOf('.'));
        try (Connection c = Lake.open()) {
            assertEquals(expected, Lake.text(c, "SELECT version()"),
                    "DuckDB inside duckdb_jdbc " + jdbc);
            String loaded = Lake.text(c,
                    "SELECT extension_version FROM duckdb_extensions() WHERE extension_name = 'moraine' AND loaded");
            assertTrue(loaded != null && !loaded.isBlank(), "moraine is loaded");
        }
    }

    @Test
    @DisplayName("The SQL functions SlackerDB documents or calls exist")
    void functionsSlackerdbUsesExist() throws Exception {
        try (Connection c = Lake.open()) {
            for (String fn : new String[] {
                    "moraine_maintenance_status", "moraine_maintenance_progress",
                    "moraine_fault_drop_next_commit_ack"}) {
                long n = Lake.scalar(c, "SELECT count(*) FROM duckdb_functions() WHERE function_name = '" + fn + "'");
                assertTrue(n > 0, fn + " exists");
            }
        }
    }
}
