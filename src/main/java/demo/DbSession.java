package demo;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/** 1 つの DB セッション（手動コミット接続）を表し、SQL 実行とタイムライン出力を担う。 */
final class DbSession implements AutoCloseable {

    // Oracle 23ai/26ai は WAIT タイムアウト時に ORA-00054、旧バージョンは ORA-30006 を返す
    private static final int ORA_RESOURCE_BUSY = 54;
    private static final int ORA_RESOURCE_BUSY_WAIT_EXPIRED = 30006;

    private final String name;
    private final Connection connection;
    private final TimelineLogger logger;

    /** 指定された接続とロガーでセッションを生成する。 */
    private DbSession(String name, Connection connection, TimelineLogger logger) {
        this.name = name;
        this.connection = connection;
        this.logger = logger;
    }

    /** 指定したセッション名で新しい DB セッションを開く。 */
    static DbSession open(String name, DatabaseConfig config, TimelineLogger logger) throws SQLException {
        return new DbSession(name, config.openConnection(), logger);
    }

    /** UPDATE 文を実行し、更新行数をタイムラインへ出力する。 */
    void update(String sql) throws SQLException {
        long start = System.nanoTime();
        try (Statement stmt = connection.createStatement()) {
            int updated = stmt.executeUpdate(sql);
            logger.log(name, sql, updated + "行更新", start);
        }
    }

    /** SELECT 文で qty を取得し、結果を出力して値を返す。 */
    int selectQty(String sql) throws SQLException {
        long start = System.nanoTime();
        int qty = querySingleInt(sql);
        logger.log(name, sql, "qty=" + qty, start);
        return qty;
    }

    /** FOR UPDATE WAIT 付き SELECT を実行し、ロック待ちタイムアウトも結果として出力する。 */
    void selectQtyForUpdateWait(String sql) throws SQLException {
        long start = System.nanoTime();
        try {
            int qty = querySingleInt(sql);
            logger.log(name, sql, "qty=" + qty, start);
        } catch (SQLException e) {
            int code = e.getErrorCode();
            if (code == ORA_RESOURCE_BUSY_WAIT_EXPIRED || code == ORA_RESOURCE_BUSY) {
                String oraCode = String.format(Locale.US, "ORA-%05d", code);
                logger.log(name, sql, oraCode + "（ロック待ちタイムアウト）", start);
                return;
            }
            throw e;
        }
    }

    /** 現在のトランザクションをコミットして結果を出力する。 */
    void commit() throws SQLException {
        long start = System.nanoTime();
        connection.commit();
        logger.log(name, "COMMIT", "コミット完了", start);
    }

    /** 未確定の変更をロールバックし、接続を安全にクローズする。 */
    @Override
    public void close() {
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // クリーンアップ時の例外は後続処理へ影響させない
        }
        try {
            connection.close();
        } catch (SQLException ignored) {
            // クリーンアップ時の例外は後続処理へ影響させない
        }
    }

    /** 単一の整数カラムを返す SELECT 文を実行する。 */
    private int querySingleInt(String sql) throws SQLException {
        try (Statement stmt = connection.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            if (!rs.next()) {
                throw new SQLException("stock テーブルに行が見つかりません");
            }
            return rs.getInt(1);
        }
    }
}
