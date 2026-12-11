package demo.common;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

/** Oracle 接続設定の保持と、検証用テーブルの初期化を担当する。 */
public final class DatabaseConfig {

    private static final String DEFAULT_JDBC_URL = "jdbc:oracle:thin:@//localhost:1521/FREEPDB1";
    private static final String DEFAULT_USER = "demo";
    private static final String DEFAULT_PASSWORD = "pass123";
    private static final int ORA_TABLE_OR_VIEW_DOES_NOT_EXIST = 942;

    private final String jdbcUrl;
    private final String user;
    private final String password;

    /** 接続設定を保持するインスタンスを生成する。 */
    private DatabaseConfig(String jdbcUrl, String user, String password) {
        this.jdbcUrl = jdbcUrl;
        this.user = user;
        this.password = password;
    }

    /** 環境変数 ORACLE_PASSWORD（未指定時は pass123）から設定を生成する。 */
    public static DatabaseConfig fromEnv() {
        String envPassword = System.getenv("ORACLE_PASSWORD");
        String resolvedPassword = (envPassword == null || envPassword.isEmpty()) ? DEFAULT_PASSWORD : envPassword;
        return new DatabaseConfig(DEFAULT_JDBC_URL, DEFAULT_USER, resolvedPassword);
    }

    /** 自動コミット無効（手動トランザクション制御）の JDBC 接続を開く。 */
    public Connection openConnection() throws SQLException {
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", password);
        // Docker ポート転送越しでも setQueryTimeout のキャンセルが確実に届くよう OOB を無効化する
        props.setProperty("oracle.net.disableOob", "true");
        Connection conn = DriverManager.getConnection(jdbcUrl, props);
        conn.setAutoCommit(false);
        return conn;
    }

    /** 指定テーブルを再作成し、初期データ INSERT を実行してコミットする。 */
    public void recreateTable(String tableName, String createSql, String... insertSqls) throws SQLException {
        try (Connection conn = openConnection();
                Statement stmt = conn.createStatement()) {
            dropTableIfExists(stmt, tableName);
            stmt.execute(createSql);
            for (String insertSql : insertSqls) {
                stmt.executeUpdate(insertSql);
            }
            conn.commit();
        }
    }

    /** DDL 直後の READ ONLY / SERIALIZABLE での ORA-01466 を避けるため SCN-時刻マッピング境界を待つ。 */
    public void awaitSnapshotBoundary() {
        try {
            // Oracle の SCN と時刻の対応粒度は最大約 3 秒のため、DDL 直後のスナップショット競合を防ぐ
            Thread.sleep(3_100L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** テーブルが存在する場合のみ削除する。 */
    private void dropTableIfExists(Statement stmt, String tableName) throws SQLException {
        try {
            stmt.execute("DROP TABLE " + tableName);
        } catch (SQLException e) {
            if (e.getErrorCode() != ORA_TABLE_OR_VIEW_DOES_NOT_EXIST) {
                throw e;
            }
        }
    }
}
