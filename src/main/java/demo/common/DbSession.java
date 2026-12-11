package demo.common;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.function.Function;

/** 1 つの DB セッション（手動コミット接続）を表し、SQL 実行とタイムライン出力を担う。 */
public final class DbSession implements AutoCloseable {

    // Oracle 23ai/26ai は WAIT タイムアウト時に ORA-00054、旧バージョンは ORA-30006 を返す
    private static final int ORA_RESOURCE_BUSY = 54;
    private static final int ORA_RESOURCE_BUSY_WAIT_EXPIRED = 30006;

    private final String name;
    private final Connection connection;
    private final TimelineLogger logger;

    /** ResultSet の現在行を任意の型へ変換する関数型インターフェース。 */
    @FunctionalInterface
    public interface RowMapper<T> {
        /** 現在行から値を取り出す。 */
        T map(ResultSet rs) throws SQLException;
    }

    /** 指定された接続とロガーでセッションを生成する。 */
    private DbSession(String name, Connection connection, TimelineLogger logger) {
        this.name = name;
        this.connection = connection;
        this.logger = logger;
    }

    /** 指定したセッション名で新しい DB セッションを開く。 */
    public static DbSession open(String name, DatabaseConfig config, TimelineLogger logger) throws SQLException {
        return new DbSession(name, config.openConnection(), logger);
    }

    /** UPDATE 文を実行し、更新行数をタイムラインへ出力して返す。 */
    public int update(String sql) throws SQLException {
        long start = System.nanoTime();
        try (Statement stmt = connection.createStatement()) {
            int updated = stmt.executeUpdate(sql);
            logger.log(name, sql, updated + "行更新", start);
            return updated;
        }
    }

    /** SELECT 文で qty を取得し、結果を出力して値を返す。 */
    public int selectQty(String sql) throws SQLException {
        return selectOne(sql, rs -> rs.getInt(1), qty -> "qty=" + qty);
    }

    /** 単一行の SELECT 文を実行し、指定したマッパーと表示形式で結果を出力して返す。 */
    public <T> T selectOne(String sql, RowMapper<T> mapper, Function<T, String> formatter) throws SQLException {
        long start = System.nanoTime();
        T value = querySingleRow(sql, mapper);
        logger.log(name, sql, formatter.apply(value), start);
        return value;
    }

    /** FOR UPDATE WAIT 付き SELECT を実行し、取得できた場合は qty を、ロック待ちタイムアウト時は空を返す。 */
    public OptionalInt selectQtyForUpdateWait(String sql) throws SQLException {
        long start = System.nanoTime();
        try {
            int qty = querySingleRow(sql, rs -> rs.getInt(1));
            logger.log(name, sql, "qty=" + qty, start);
            return OptionalInt.of(qty);
        } catch (SQLException e) {
            int code = e.getErrorCode();
            if (code == ORA_RESOURCE_BUSY_WAIT_EXPIRED || code == ORA_RESOURCE_BUSY) {
                String oraCode = String.format(Locale.US, "ORA-%05d", code);
                logger.log(name, sql, oraCode + "（ロック待ちタイムアウト）", start);
                return OptionalInt.empty();
            }
            throw e;
        }
    }

    /** 現在のトランザクションをコミットして結果を出力する。 */
    public void commit() throws SQLException {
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

    /** 単一行を返す SELECT 文を実行し、マッパーで変換する。 */
    private <T> T querySingleRow(String sql, RowMapper<T> mapper) throws SQLException {
        try (Statement stmt = connection.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            if (!rs.next()) {
                throw new SQLException("対象行が見つかりません");
            }
            return mapper.map(rs);
        }
    }
}
