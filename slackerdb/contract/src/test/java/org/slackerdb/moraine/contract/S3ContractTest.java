package org.slackerdb.moraine.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 集群模式的 S3 用法，需要一个 S3 兼容存储（SILO、RustFS 等）：
 * {@code CONTRACT_S3_ENDPOINT}（如 {@code http://127.0.0.1:9000}）、{@code CONTRACT_S3_BUCKET}（须已存在）、
 * {@code AWS_ACCESS_KEY_ID}、{@code AWS_SECRET_ACCESS_KEY}。未设置时跳过。
 *
 * <p>secret 的写法与 SlackerDB 的 {@code ClusterConfig.preAttachSql()} 相同：ENDPOINT 不带协议，
 * {@code URL_STYLE 'path'}，{@code USE_SSL} 由协议决定。</p>
 */
@EnabledIfEnvironmentVariable(named = "CONTRACT_S3_ENDPOINT", matches = ".+")
class S3ContractTest {

    private static String secretSql(String key, String secret) {
        URI endpoint = URI.create(System.getenv("CONTRACT_S3_ENDPOINT"));
        return "CREATE OR REPLACE SECRET slackerdb_cluster_s3 (TYPE s3"
                + ", KEY_ID '" + Lake.literal(key) + "'"
                + ", SECRET '" + Lake.literal(secret) + "'"
                + ", REGION 'us-east-1'"
                + ", ENDPOINT '" + Lake.literal(endpoint.getAuthority()) + "'"
                + ", URL_STYLE 'path'"
                + ", USE_SSL " + "https".equalsIgnoreCase(endpoint.getScheme()) + ")";
    }

    private static String attachSql(String prefix) {
        String base = "s3://" + System.getenv("CONTRACT_S3_BUCKET") + "/" + prefix;
        return "ATTACH 'ducklake:moraine:" + base + "/lake' AS lake (DATA_PATH '" + base + "/data/')";
    }

    private static Connection openWithSecret(String key, String secret) throws SQLException {
        Connection c = Lake.open();
        Lake.exec(c, "INSTALL httpfs");
        Lake.exec(c, "LOAD httpfs");
        Lake.exec(c, secretSql(key, secret));
        return c;
    }

    @Test
    @DisplayName("A bare-endpoint S3 secret attaches an s3:// lake; writes survive a re-attach")
    void s3RoundTrip() throws Exception {
        String prefix = "moraine-contract-" + System.currentTimeMillis();
        String key = System.getenv("AWS_ACCESS_KEY_ID");
        String secret = System.getenv("AWS_SECRET_ACCESS_KEY");
        try (Connection c = openWithSecret(key, secret)) {
            Lake.exec(c, attachSql(prefix));
            Lake.exec(c, "CREATE TABLE lake.t(i INT)");
            Lake.exec(c, "INSERT INTO lake.t VALUES (1), (2)");
            Lake.exec(c, "INSERT INTO lake.t SELECT 10 + range FROM range(5000)");
        }
        try (Connection c = openWithSecret(key, secret)) {
            Lake.exec(c, attachSql(prefix));
            assertEquals(5002, Lake.scalar(c, "SELECT count(*) FROM lake.t"));
        }
    }

    @Test
    @DisplayName("An attach with credentials the store refuses fails quickly instead of hanging")
    void refusedCredentialsFailFast() throws Exception {
        String prefix = "moraine-contract-badkey-" + System.currentTimeMillis();
        ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "attach-with-bad-key");
            t.setDaemon(true);
            return t;
        });
        CompletableFuture<String> outcome = CompletableFuture.supplyAsync(() -> {
            try (Connection c = openWithSecret(System.getenv("AWS_ACCESS_KEY_ID"), "definitely-not-the-secret")) {
                Lake.exec(c, attachSql(prefix));
                return "attached";
            } catch (SQLException e) {
                return "failed: " + e.getMessage();
            }
        }, pool);
        try {
            String result = outcome.get(30, TimeUnit.SECONDS);
            assertTrue(result.startsWith("failed"), "a refused key must not attach: " + result);
        } catch (TimeoutException e) {
            fail("ATTACH with a refused key did not return within 30 s (SlackerDB relies on it failing fast)");
        } finally {
            pool.shutdownNow();
        }
    }
}
