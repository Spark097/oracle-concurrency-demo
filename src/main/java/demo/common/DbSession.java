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

    // 代表的な Oracle エラーコード
    private static final int ORA_UNIQUE_CONSTRAINT_VIOLATED = 1;
    // Oracle 23ai/26ai は WAIT タイムアウト時に ORA-00054、旧バージョンは ORA-30006 を返す
    private static final int ORA_RESOURCE_BUSY = 54;
    private static final int ORA_USER_REQUESTED_CANCEL = 1013;
    private static final int ORA_FOR_UPDATE_NOT_ALLOWED_WITH_AGGREGATE = 1786;
    private static final int ORA_CANNOT_SELECT_FOR_UPDATE_FROM_VIEW = 2014;
    private static final int ORA_CANT_SERIALIZE_ACCESS = 8177;
    private static final int ORA_RESOURCE_BUSY_WAIT_EXPIRED = 30006;

    private final String name;
    private final DatabaseConfig config;
    private Connection connection;
    private final TimelineLogger logger;

    /** ResultSet の現在行を任意の型へ変換する関数型インターフェース。 */
    @FunctionalInterface
    public interface RowMapper<T> {
        /** 現在行から値を取り出す。 */
        T map(ResultSet rs) throws SQLException;
    }

    /** 指定された接続とロガーでセッションを生成する。 */
    private DbSession(String name, DatabaseConfig config, Connection connection, TimelineLogger logger) {
        this.name = name;
        this.config = config;
        this.connection = connection;
        this.logger = logger;
    }

    /** 指定したセッション名で新しい DB セッションを開く。 */
    public static DbSession open(String name, DatabaseConfig config, TimelineLogger logger) throws SQLException {
        return new DbSession(name, config, config.openConnection(), logger);
    }

    /** トランザクション制御文（SET TRANSACTION 等）を実行して出力する。 */
    public void execute(String sql, String resultLabel) throws SQLException {
        long start = System.nanoTime();
        try (Statement stmt = connection.createStatement()) {
            stmt.execute(sql);
            logger.log(name, sql, resultLabel, start);
        }
    }

    /** 並行実行時にロック待ち開始ログを出力する。 */
    public void logWaiting(String sql) {
        logger.logWaiting(name, sql);
    }

    /** UPDATE / INSERT 文を実行し、更新行数をタイムラインへ出力して返す。 */
    public int update(String sql) throws SQLException {
        long start = System.nanoTime();
        try (Statement stmt = connection.createStatement()) {
            int updated = stmt.executeUpdate(sql);
            logger.log(name, sql, formatAffectedRows(sql, updated), start);
            return updated;
        }
    }

    /** クエリタイムアウト付きで UPDATE / INSERT 文を実行し、待機タイムアウト（ORA-01013 等）も結果として出力する。 */
    public OptionalInt updateWithTimeout(String sql, int timeoutSeconds) throws SQLException {
        long start = System.nanoTime();
        // DISABLE_OOB=ON 環境（gvenzl/oracle-free 等）で setQueryTimeout が効かない場合も確実に 2 秒で戻す
        int timeoutMillis = timeoutSeconds * 1_000;
        connection.setNetworkTimeout(Runnable::run, timeoutMillis);
        try (Statement stmt = connection.createStatement()) {
            stmt.setQueryTimeout(timeoutSeconds);
            int updated = stmt.executeUpdate(sql);
            connection.setNetworkTimeout(Runnable::run, 0);
            logger.log(name, sql, formatAffectedRows(sql, updated), start);
            return OptionalInt.of(updated);
        } catch (SQLException e) {
            if (e.getErrorCode() == ORA_USER_REQUESTED_CANCEL) {
                connection.setNetworkTimeout(Runnable::run, 0);
                logger.log(name, sql, formatOraError(e.getErrorCode()), start);
                return OptionalInt.empty();
            }
            if (isSocketTimeout(e)) {
                logger.log(name, sql, "ORA-01013相当（ロック待ちタイムアウト）", start);
                reopenConnection();
                return OptionalInt.empty();
            }
            throw e;
        }
    }

    /** UPDATE / INSERT 文を実行し、想定内の Oracle エラーが発生した場合は結果として出力する。 */
    public OptionalInt updateExpectingError(String sql, int... expectedOraCodes) throws SQLException {
        long start = System.nanoTime();
        try (Statement stmt = connection.createStatement()) {
            int updated = stmt.executeUpdate(sql);
            logger.log(name, sql, formatAffectedRows(sql, updated), start);
            return OptionalInt.of(updated);
        } catch (SQLException e) {
            if (isExpected(e.getErrorCode(), expectedOraCodes)) {
                logger.log(name, sql, formatOraError(e.getErrorCode()), start);
                return OptionalInt.empty();
            }
            throw e;
        }
    }

    /** SELECT 文で qty を取得し、結果を出力して値を返す。 */
    public int selectQty(String sql) throws SQLException {
        return selectInt(sql, "qty");
    }

    /** 単一の整数値を返す SELECT 文を実行し、指定ラベル付きで出力して値を返す。 */
    public int selectInt(String sql, String label) throws SQLException {
        return selectOne(sql, rs -> rs.getInt(1), value -> label + "=" + value);
    }

    /** 単一行の SELECT 文を実行し、指定したマッパーと表示形式で結果を出力して返す。 */
    public <T> T selectOne(String sql, RowMapper<T> mapper, Function<T, String> formatter) throws SQLException {
        long start = System.nanoTime();
        T value = querySingleRow(sql, mapper);
        logger.log(name, sql, formatter.apply(value), start);
        return value;
    }

    /** SELECT 文を実行し、想定内の Oracle エラーが発生した場合は結果として出力する。 */
    public void selectExpectingError(String sql, int... expectedOraCodes) throws SQLException {
        long start = System.nanoTime();
        try (Statement stmt = connection.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            int value = rs.next() ? rs.getInt(1) : 0;
            logger.log(name, sql, "結果=" + value, start);
        } catch (SQLException e) {
            if (isExpected(e.getErrorCode(), expectedOraCodes)) {
                logger.log(name, sql, formatOraError(e.getErrorCode()), start);
                return;
            }
            throw e;
        }
    }

    /** FOR UPDATE WAIT 付き SELECT を実行し、取得できた場合は qty を、ロック待ちタイムアウト時は空を返す。 */
    public OptionalInt selectQtyForUpdateWait(String sql) throws SQLException {
        return selectIntForUpdateWait(sql, "qty");
    }

    /** FOR UPDATE WAIT 付きで単一整数を取得し、ロック待ちタイムアウト時は空を返す。 */
    public OptionalInt selectIntForUpdateWait(String sql, String label) throws SQLException {
        long start = System.nanoTime();
        try {
            int value = querySingleRow(sql, rs -> rs.getInt(1));
            logger.log(name, sql, label + "=" + value, start);
            return OptionalInt.of(value);
        } catch (SQLException e) {
            int code = e.getErrorCode();
            if (code == ORA_RESOURCE_BUSY_WAIT_EXPIRED || code == ORA_RESOURCE_BUSY) {
                logger.log(name, sql, formatOraError(code), start);
                return OptionalInt.empty();
            }
            throw e;
        }
    }

    /** 複数行を FOR UPDATE（WAIT 含む）でロックして合計値を算出し、タイムアウト時は空を返す。 */
    public OptionalInt selectSumForUpdateWait(String sql, String label) throws SQLException {
        long start = System.nanoTime();
        try (Statement stmt = connection.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            int sum = 0;
            int rows = 0;
            while (rs.next()) {
                sum += rs.getInt(1);
                rows++;
            }
            logger.log(name, sql, rows + "行ロック, " + label + "=" + sum, start);
            return OptionalInt.of(sum);
        } catch (SQLException e) {
            int code = e.getErrorCode();
            if (code == ORA_RESOURCE_BUSY_WAIT_EXPIRED || code == ORA_RESOURCE_BUSY) {
                logger.log(name, sql, formatOraError(code), start);
                return OptionalInt.empty();
            }
            throw e;
        }
    }

    /** 現在のトランザクションをコミットして結果を出力する。 */
    public void commit() throws SQLException {
        synchronized (logger) {
            long start = System.nanoTime();
            connection.commit();
            logger.log(name, "COMMIT", "コミット完了", start);
        }
    }

    /** 現在のトランザクションを明示的にロールバックして結果を出力する。 */
    public void rollback() throws SQLException {
        synchronized (logger) {
            long start = System.nanoTime();
            connection.rollback();
            logger.log(name, "ROLLBACK", "ロールバック完了", start);
        }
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

    /** 指定したエラーコードが想定一覧に含まれるか判定する。 */
    private static boolean isExpected(int actualCode, int... expectedCodes) {
        for (int expected : expectedCodes) {
            if (actualCode == expected) {
                return true;
            }
        }
        return false;
    }

    /** 例外チェーンにソケット読み取りタイムアウトが含まれるか判定する。 */
    private static boolean isSocketTimeout(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof java.net.SocketTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** タイムアウトで切断された接続を安全に閉じて再接続する。 */
    private void reopenConnection() throws SQLException {
        close();
        this.connection = config.openConnection();
    }

    /** SQL の種類に応じて影響行数の表示ラベル（行挿入 / 行更新）を返す。 */
    private static String formatAffectedRows(String sql, int count) {
        String trimmed = sql.trim().toUpperCase(Locale.US);
        if (trimmed.startsWith("INSERT")) {
            return count + "行挿入";
        }
        return count + "行更新";
    }

    /** Oracle エラーコードを日本語の説明付き文字列に整形する。 */
    private static String formatOraError(int code) {
        String oraCode = String.format(Locale.US, "ORA-%05d", code);
        return switch (code) {
            case ORA_UNIQUE_CONSTRAINT_VIOLATED -> oraCode + "（一意制約違反）";
            case ORA_RESOURCE_BUSY, ORA_RESOURCE_BUSY_WAIT_EXPIRED -> oraCode + "（ロック待ちタイムアウト）";
            case ORA_USER_REQUESTED_CANCEL -> oraCode + "（タイムアウトにより中断）";
            case ORA_FOR_UPDATE_NOT_ALLOWED_WITH_AGGREGATE, ORA_CANNOT_SELECT_FOR_UPDATE_FROM_VIEW ->
                oraCode + "（集約関数に FOR UPDATE 不可）";
            case ORA_CANT_SERIALIZE_ACCESS -> oraCode + "（直列化アクセス不可）";
            default -> oraCode;
        };
    }
}
