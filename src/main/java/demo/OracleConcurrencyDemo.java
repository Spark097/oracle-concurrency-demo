package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/**
 * Oracle Database の並行処理の挙動を、純粋な JDBC・シングルスレッドで再現するデモプログラム。
 */
public class OracleConcurrencyDemo {

    private static final String JDBC_URL = "jdbc:oracle:thin:@//localhost:1521/FREEPDB1";
    private static final String DB_USER = "demo";
    private static final String DEFAULT_PASSWORD = "pass123";
    private static final int ORA_RESOURCE_BUSY = 54;
    private static final int ORA_TABLE_OR_VIEW_DOES_NOT_EXIST = 942;
    private static final int ORA_RESOURCE_BUSY_WAIT_EXPIRED = 30006;

    @FunctionalInterface
    private interface Scenario {
        void run(Connection a, Connection b, StepCounter step) throws SQLException;
    }

    private static final class StepCounter {
        private int count = 0;

        int next() {
            return ++count;
        }
    }

    public static void main(String[] args) throws SQLException {
        runScenario("シナリオ1: 書き込みは読み取りをブロックしない", (a, b, step) -> {
            executeUpdate(step, "A", a, "UPDATE stock SET qty = 5 WHERE id = 1");
            executeSelectQty(step, "B", b, "SELECT qty FROM stock WHERE id = 1");
            executeCommit(step, "A", a);
            executeSelectQty(step, "B", b, "SELECT qty FROM stock WHERE id = 1");
        });

        runScenario("シナリオ2: 書き込みは書き込みをブロックする", (a, b, step) -> {
            executeUpdate(step, "A", a, "UPDATE stock SET qty = 5 WHERE id = 1");
            executeSelectQtyForUpdateWait(step, "B", b, "SELECT qty FROM stock WHERE id = 1 FOR UPDATE WAIT 2");
            executeCommit(step, "A", a);
            executeSelectQtyForUpdateWait(step, "B", b, "SELECT qty FROM stock WHERE id = 1 FOR UPDATE WAIT 2");
        });

        runScenario("シナリオ3: ロストアップデート", (a, b, step) -> {
            int qtyA = executeSelectQty(step, "A", a, "SELECT qty FROM stock WHERE id = 1");
            int qtyB = executeSelectQty(step, "B", b, "SELECT qty FROM stock WHERE id = 1");

            // Java 側で計算した定数をそのまま上書きする
            int nextQtyA = qtyA - 3;
            int nextQtyB = qtyB - 5;

            executeUpdate(step, "A", a, "UPDATE stock SET qty = " + nextQtyA + " WHERE id = 1");
            executeCommit(step, "A", a);
            executeUpdate(step, "B", b, "UPDATE stock SET qty = " + nextQtyB + " WHERE id = 1");
            executeCommit(step, "B", b);
            executeSelectQty(step, "A", a, "SELECT qty FROM stock WHERE id = 1");
        });

        runScenario("シナリオ4: アトミック更新", (a, b, step) -> {
            executeSelectQty(step, "A", a, "SELECT qty FROM stock WHERE id = 1");
            executeSelectQty(step, "B", b, "SELECT qty FROM stock WHERE id = 1");
            executeUpdate(step, "A", a, "UPDATE stock SET qty = qty - 3 WHERE id = 1");
            executeCommit(step, "A", a);
            executeUpdate(step, "B", b, "UPDATE stock SET qty = qty - 5 WHERE id = 1");
            executeCommit(step, "B", b);
            executeSelectQty(step, "A", a, "SELECT qty FROM stock WHERE id = 1");
        });
    }

    private static void runScenario(String title, Scenario scenario) throws SQLException {
        System.out.println("=== " + title + " ===");
        resetTable();

        Connection sessionA = null;
        Connection sessionB = null;
        try {
            sessionA = openConnection();
            sessionB = openConnection();
            scenario.run(sessionA, sessionB, new StepCounter());
        } finally {
            rollbackAndClose(sessionA);
            rollbackAndClose(sessionB);
        }
        System.out.println();
    }

    private static void resetTable() throws SQLException {
        try (Connection conn = openConnection();
             Statement stmt = conn.createStatement()) {
            try {
                stmt.execute("DROP TABLE stock");
            } catch (SQLException e) {
                if (e.getErrorCode() != ORA_TABLE_OR_VIEW_DOES_NOT_EXIST) {
                    throw e;
                }
            }
            stmt.execute("CREATE TABLE stock (id NUMBER PRIMARY KEY, qty NUMBER)");
            stmt.executeUpdate("INSERT INTO stock (id, qty) VALUES (1, 10)");
            conn.commit();
        }
    }

    private static Connection openConnection() throws SQLException {
        String password = System.getenv("ORACLE_PASSWORD");
        if (password == null || password.isEmpty()) {
            password = DEFAULT_PASSWORD;
        }
        Connection conn = DriverManager.getConnection(JDBC_URL, DB_USER, password);
        conn.setAutoCommit(false);
        return conn;
    }

    private static void rollbackAndClose(Connection conn) {
        if (conn == null) {
            return;
        }
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // クリーンアップ時の例外は無視する
        }
        try {
            conn.close();
        } catch (SQLException ignored) {
            // クリーンアップ時の例外は無視する
        }
    }

    private static void executeUpdate(StepCounter step, String session, Connection conn, String sql) throws SQLException {
        long start = System.nanoTime();
        try (Statement stmt = conn.createStatement()) {
            int updated = stmt.executeUpdate(sql);
            printStep(step.next(), session, sql, updated + "行更新", start);
        }
    }

    private static int executeSelectQty(StepCounter step, String session, Connection conn, String sql) throws SQLException {
        long start = System.nanoTime();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            if (!rs.next()) {
                throw new SQLException("stock テーブルに行が見つかりません");
            }
            int qty = rs.getInt(1);
            printStep(step.next(), session, sql, "qty=" + qty, start);
            return qty;
        }
    }

    private static void executeSelectQtyForUpdateWait(StepCounter step, String session, Connection conn, String sql)
            throws SQLException {
        long start = System.nanoTime();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            if (!rs.next()) {
                throw new SQLException("stock テーブルに行が見つかりません");
            }
            int qty = rs.getInt(1);
            printStep(step.next(), session, sql, "qty=" + qty, start);
        } catch (SQLException e) {
            int code = e.getErrorCode();
            if (code == ORA_RESOURCE_BUSY_WAIT_EXPIRED || code == ORA_RESOURCE_BUSY) {
                String oraCode = String.format(Locale.US, "ORA-%05d", code);
                printStep(step.next(), session, sql, oraCode + "（ロック待ちタイムアウト）", start);
                return;
            }
            throw e;
        }
    }

    private static void executeCommit(StepCounter step, String session, Connection conn) throws SQLException {
        long start = System.nanoTime();
        conn.commit();
        printStep(step.next(), session, "COMMIT", "コミット完了", start);
    }

    private static void printStep(int stepNumber, String session, String sql, String result, long startNanos) {
        double elapsedSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
        System.out.printf(Locale.US, "[%d] %s: %s → %s (%.2fs)%n",
                stepNumber, session, sql, result, elapsedSeconds);
    }
}
