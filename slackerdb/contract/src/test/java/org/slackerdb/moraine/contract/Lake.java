package org.slackerdb.moraine.contract;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 契约测试的公共部分：按 SlackerDB 的方式打开 DuckDB、加载扩展、挂载 moraine 湖。
 *
 * <p>每次 {@link #open()} 得到一个独立的 DuckDB 实例（{@code jdbc:duckdb:} 内存库），
 * 相当于一个 SlackerDB 进程。</p>
 */
final class Lake {

    private Lake() {
    }

    /** 本仓库根目录。 */
    static Path root() {
        return Path.of(System.getProperty("moraine.root", "../..")).toAbsolutePath().normalize();
    }

    /** 被测扩展：{@code MORAINE_EXT}，缺省为本仓库的构建产物。 */
    static Path extension() {
        String env = System.getenv("MORAINE_EXT");
        Path p = env != null && !env.isBlank() ? Path.of(env)
                : root().resolve("build/release/extension/moraine/moraine.duckdb_extension");
        if (!Files.isRegularFile(p)) {
            throw new IllegalStateException("moraine extension not found: " + p
                    + "（先 cargo xtask build-extension，或设置 MORAINE_EXT）");
        }
        return p;
    }

    /** 与 SlackerDB 相同：允许加载未签名扩展，然后加载 moraine。 */
    static Connection open() throws SQLException {
        Properties props = new Properties();
        props.setProperty("allow_unsigned_extensions", "true");
        Connection c = DriverManager.getConnection("jdbc:duckdb:", props);
        exec(c, "LOAD '" + literal(extension().toString()) + "'");
        return c;
    }

    /** SlackerDB 的挂载语句形式：{@code ATTACH 'ducklake:moraine:<catalog>' AS "<alias>" (DATA_PATH '...', 选项...)}。 */
    static String attachSql(Path dir, String alias, List<String> options) {
        List<String> all = new ArrayList<>();
        all.add("DATA_PATH '" + literal(dir.resolve("data").toString() + "/") + "'");
        all.addAll(options);
        return "ATTACH 'ducklake:moraine:" + literal(dir.resolve("catalog").toString()) + "' AS \"" + alias
                + "\" (" + String.join(", ", all) + ")";
    }

    static void attach(Connection c, Path dir, String alias, List<String> options) throws SQLException {
        exec(c, attachSql(dir, alias, options));
    }

    static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    static long scalar(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            if (!rs.next()) {
                throw new SQLException("no row: " + sql);
            }
            return rs.getLong(1);
        }
    }

    static String text(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    static String literal(String s) {
        return s.replace("'", "''");
    }

    static Path tempDir(String prefix) throws IOException {
        return Files.createTempDirectory("moraine-contract-" + prefix + "-");
    }

    /**
     * SlackerDB 内置的默认维护选项（{@code MoraineLakeOptions.DEFAULT_MAINTENANCE}）。
     *
     * <p>设了 {@code SLACKERDB_DIR} 且能找到该源文件时，直接从 SlackerDB 源码读取，保证与 SlackerDB 一致；
     * 否则用下面的副本（与 SlackerDB {@code poc-restapi} 的 {@code 4d8b7758} 一致）。
     * 源文件在 {@code poc-restapi} 上位于 {@code dbmoraine} 模块，旧分支在 {@code dbserver}，两处都找。</p>
     */
    static Map<String, String> slackerdbDefaultMaintenance() throws IOException {
        String dir = System.getenv("SLACKERDB_DIR");
        if (dir != null && !dir.isBlank()) {
            Path src = Stream.of(
                            "dbmoraine/src/main/java/org/slackerdb/dbmoraine/MoraineLakeOptions.java",
                            "dbserver/src/main/java/org/slackerdb/dbserver/server/MoraineLakeOptions.java")
                    .map(relative -> Path.of(dir, relative))
                    .filter(Files::isRegularFile)
                    .findFirst()
                    .orElse(null);
            if (src != null) {
                Map<String, String> m = new LinkedHashMap<>();
                Matcher matcher = Pattern.compile("m\\.put\\(\"([A-Z0-9_]+)\",\\s*\"(.*)\"\\);")
                        .matcher(Files.readString(src));
                while (matcher.find()) {
                    m.put(matcher.group(1), matcher.group(2));
                }
                if (m.isEmpty()) {
                    throw new IllegalStateException("no default maintenance options parsed from " + src);
                }
                return m;
            }
        }
        Map<String, String> m = new LinkedHashMap<>();
        m.put("MAINTENANCE_INTERVAL", "INTERVAL '10 minutes'");
        m.put("MAINTENANCE_KIND", "'routine'");
        m.put("MAINTENANCE_AFTER_SNAPSHOTS", "20000");
        m.put("MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN", "INTERVAL '1 hour'");
        m.put("MAINTENANCE_FLUSH_INLINED_DATA", "true");
        m.put("MAINTENANCE_MERGE_ADJACENT_FILES", "true");
        m.put("MAINTENANCE_CLEANUP_OLD_FILES_OLDER_THAN", "INTERVAL '1 hour'");
        return m;
    }

    /** 选项表渲染成 SlackerDB 拼进 ATTACH 的形式：{@code META_<NAME> <值>}。 */
    static List<String> metaOptions(Map<String, String> options) {
        List<String> out = new ArrayList<>();
        options.forEach((k, v) -> out.add("META_" + k + " " + v));
        return out;
    }
}
