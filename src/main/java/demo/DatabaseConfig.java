package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

/** Oracle 接続設定の保持と、検証用テーブルの初期化を担当する。 */
final class DatabaseConfig {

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
    static DatabaseConfig fromEnv() {
        String envPassword = System.getenv("ORACLE_PASSWORD");
        String resolvedPassword = (envPassword == null || envPassword.isEmpty()) ? DEFAULT_PASSWORD : envPassword;
        return new DatabaseConfig(DEFAULT_JDBC_URL, DEFAULT_USER, resolvedPassword);
    }

    /** 自動コミット無効（手動トランザクション制御）の JDBC 接続を開く。 */
    Connection openConnection() throws SQLException {
        Connection conn = DriverManager.getConnection(jdbcUrl, user, password);
        conn.setAutoCommit(false);
        return conn;
    }

    /** stock テーブルを再作成し、初期データ (1, 10) を登録してコミットする。 */
    void resetStockTable() throws SQLException {
        try (Connection conn = openConnection();
                Statement stmt = conn.createStatement()) {
            dropStockTableIfExists(stmt);
            stmt.execute("""
                    CREATE TABLE stock (
                        id  NUMBER PRIMARY KEY,
                        qty NUMBER
                    )
                    """);
            stmt.executeUpdate("""
                    INSERT INTO stock (id, qty)
                    VALUES (1, 10)
                    """);
            conn.commit();
        }
    }

    /** stock テーブルが存在する場合のみ削除する。 */
    private void dropStockTableIfExists(Statement stmt) throws SQLException {
        try {
            stmt.execute("DROP TABLE stock");
        } catch (SQLException e) {
            if (e.getErrorCode() != ORA_TABLE_OR_VIEW_DOES_NOT_EXIST) {
                throw e;
            }
        }
    }
}
