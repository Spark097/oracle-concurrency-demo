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

    // 接続先 JDBC URL
    private static final String JDBC_URL = "jdbc:oracle:thin:@//localhost:1521/FREEPDB1";
    // アプリケーション用 DB ユーザー
    private static final String DB_USER = "demo";
    // 環境変数未指定時のデフォルトパスワード
    private static final String DEFAULT_PASSWORD = "pass123";

    // ロック取得失敗時のエラーコード（Oracle 23ai/26ai での WAIT タイムアウト含む）
    private static final int ORA_RESOURCE_BUSY = 54;
    // DROP TABLE 時に対象テーブルが存在しないエラーコード
    private static final int ORA_TABLE_OR_VIEW_DOES_NOT_EXIST = 942;
    // FOR UPDATE WAIT タイムアウト時のエラーコード
    private static final int ORA_RESOURCE_BUSY_WAIT_EXPIRED = 30006;

    /** 2 つのセッション（A・B）を使って 1 つの検証シナリオを実行する関数型インターフェース。 */
    @FunctionalInterface
    private interface Scenario {
        /** シナリオ内の SQL 手順を順番に実行する。 */
        void run(Connection sessionA, Connection sessionB, StepCounter step) throws SQLException;
    }

    /** シナリオ内のステップ番号を 1 から連番で採番するカウンター。 */
    private static final class StepCounter {
        // シナリオ内の現在のステップ番号
        private int count = 0;

        /** 次のステップ番号を採番して返す。 */
        int next() {
            // カウンターを 1 進めて返す
            return ++count;
        }
    }

    /** 4 つの並行処理シナリオを順番に実行するエントリポイント。 */
    public static void main(String[] args) throws SQLException {
        // シナリオ1: 書き込みは読み取りをブロックしない
        runScenario("シナリオ1: 書き込みは読み取りをブロックしない", (a, b, step) -> {
            // A が在庫を 5 に更新する（未コミット）
            executeUpdate(step, "A", a, """
                    UPDATE stock
                       SET qty = 5
                     WHERE id = 1
                    """);

            // B が通常の SELECT を実行する（ブロックされず更新前の 10 を読む）
            selectQty(step, "B", b, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);

            // A が更新をコミットする
            commitTransaction(step, "A", a);

            // B が再度 SELECT を実行する（コミット後の 5 を読む）
            selectQty(step, "B", b, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);
        });

        // シナリオ2: 書き込みは書き込みをブロックする
        runScenario("シナリオ2: 書き込みは書き込みをブロックする", (a, b, step) -> {
            // A が在庫を 5 に更新し、行ロックを保持する（未コミット）
            executeUpdate(step, "A", a, """
                    UPDATE stock
                       SET qty = 5
                     WHERE id = 1
                    """);

            // B が 2 秒待ちで行ロック取得を試みる（A のロックによりタイムアウト）
            selectQtyForUpdateWait(step, "B", b, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                       FOR UPDATE WAIT 2
                    """);

            // A が更新をコミットし、行ロックを解放する
            commitTransaction(step, "A", a);

            // B が再度行ロック取得を試みる（ロック解放後のため 5 を取得）
            selectQtyForUpdateWait(step, "B", b, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                       FOR UPDATE WAIT 2
                    """);
        });

        // シナリオ3: ロストアップデート
        runScenario("シナリオ3: ロストアップデート", (a, b, step) -> {
            // A が現在の在庫（10）を読み取る
            int qtyA = selectQty(step, "A", a, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);

            // B も同じ在庫（10）を読み取る
            int qtyB = selectQty(step, "B", b, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);

            // A の更新後の値を Java 側で計算する（10 - 3 = 7）
            int nextQtyA = qtyA - 3;
            // B の更新後の値を Java 側で計算する（10 - 5 = 5）
            int nextQtyB = qtyB - 5;

            // A が計算済みの定数 7 で上書きする
            executeUpdate(step, "A", a, """
                    UPDATE stock
                       SET qty = %d
                     WHERE id = 1
                    """.formatted(nextQtyA));

            // A が変更をコミットする
            commitTransaction(step, "A", a);

            // B が古い読取値に基づく定数 5 で上書きする（A の更新が失われる）
            executeUpdate(step, "B", b, """
                    UPDATE stock
                       SET qty = %d
                     WHERE id = 1
                    """.formatted(nextQtyB));

            // B が変更をコミットする
            commitTransaction(step, "B", b);

            // 最終的な在庫を確認する（2 ではなく 5 になる）
            selectQty(step, "A", a, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);
        });

        // シナリオ4: アトミック更新
        runScenario("シナリオ4: アトミック更新", (a, b, step) -> {
            // A が現在の在庫（10）を読み取る
            selectQty(step, "A", a, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);

            // B が現在の在庫（10）を読み取る
            selectQty(step, "B", b, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);

            // A が相対値（qty - 3）で更新する
            executeUpdate(step, "A", a, """
                    UPDATE stock
                       SET qty = qty - 3
                     WHERE id = 1
                    """);

            // A が変更をコミットする
            commitTransaction(step, "A", a);

            // B が相対値（qty - 5）で更新する（最新値 7 から減算される）
            executeUpdate(step, "B", b, """
                    UPDATE stock
                       SET qty = qty - 5
                     WHERE id = 1
                    """);

            // B が変更をコミットする
            commitTransaction(step, "B", b);

            // 最終的な在庫を確認する（正しく 2 になる）
            selectQty(step, "A", a, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);
        });
    }

    /** テーブル初期化・2 セッション接続・シナリオ実行・ロールバック＆クローズを一括で行う。 */
    private static void runScenario(String title, Scenario scenario) throws SQLException {
        // シナリオの見出しを表示する
        System.out.println("=== " + title + " ===");
        // 検証用テーブルを初期状態に戻す
        resetStockTable();

        // セッション A・B の接続を準備する
        Connection sessionA = null;
        Connection sessionB = null;
        try {
            // セッション A を開く
            sessionA = openManualCommitConnection();
            // セッション B を開く
            sessionB = openManualCommitConnection();
            // シナリオを実行する
            scenario.run(sessionA, sessionB, new StepCounter());
        } finally {
            // セッション A をロールバックして閉じる
            rollbackAndClose(sessionA);
            // セッション B をロールバックして閉じる
            rollbackAndClose(sessionB);
        }
        // シナリオ間の区切りとして空行を出力する
        System.out.println();
    }

    /** stock テーブルを再作成し、初期行 (1, 10) を挿入してコミットする。 */
    private static void resetStockTable() throws SQLException {
        // 初期化用の接続とステートメントを開く
        try (Connection conn = openManualCommitConnection();
                Statement stmt = conn.createStatement()) {
            try {
                // 既存の stock テーブルを削除する
                stmt.execute("""
                        DROP TABLE stock
                        """);
            } catch (SQLException e) {
                // テーブル未存在以外のエラーはそのまま送出する
                if (e.getErrorCode() != ORA_TABLE_OR_VIEW_DOES_NOT_EXIST) {
                    throw e;
                }
            }

            // stock テーブルを作成する
            stmt.execute("""
                    CREATE TABLE stock (
                        id  NUMBER PRIMARY KEY,
                        qty NUMBER
                    )
                    """);

            // 初期データ (1, 10) を挿入する
            stmt.executeUpdate("""
                    INSERT INTO stock (id, qty)
                    VALUES (1, 10)
                    """);

            // 初期データの挿入をコミットする
            conn.commit();
        }
    }

    /** 自動コミット無効（手動トランザクション制御）の JDBC 接続を開く。 */
    private static Connection openManualCommitConnection() throws SQLException {
        // 環境変数 ORACLE_PASSWORD からパスワードを取得する
        String password = System.getenv("ORACLE_PASSWORD");
        // 未設定の場合はデフォルトパスワードを使用する
        if (password == null || password.isEmpty()) {
            password = DEFAULT_PASSWORD;
        }
        // JDBC 接続を作成する
        Connection conn = DriverManager.getConnection(JDBC_URL, DB_USER, password);
        // トランザクションを手動制御するため自動コミットを無効にする
        conn.setAutoCommit(false);
        // 作成した接続を返す
        return conn;
    }

    /** 未確定の変更をロールバックし、接続を安全にクローズする。 */
    private static void rollbackAndClose(Connection conn) {
        // 未接続の場合は何もしない
        if (conn == null) {
            return;
        }
        try {
            // 未確定の変更をロールバックする
            conn.rollback();
        } catch (SQLException ignored) {
            // クリーンアップ時の例外は無視する
        }
        try {
            // 接続をクローズする
            conn.close();
        } catch (SQLException ignored) {
            // クリーンアップ時の例外は無視する
        }
    }

    /** UPDATE 文を実行し、更新行数と所要時間をタイムライン形式で出力する。 */
    private static void executeUpdate(StepCounter step, String session, Connection conn, String sql)
            throws SQLException {
        // 実行開始時刻を記録する
        long start = System.nanoTime();
        // UPDATE 文を実行する
        try (Statement stmt = conn.createStatement()) {
            // 更新行数を取得する
            int updated = stmt.executeUpdate(sql);
            // 実行結果をタイムライン形式で出力する
            printTimelineStep(step.next(), session, sql, updated + "行更新", start);
        }
    }

    /** SELECT 文で qty を取得し、結果と所要時間を出力して値を返す。 */
    private static int selectQty(StepCounter step, String session, Connection conn, String sql) throws SQLException {
        // 実行開始時刻を記録する
        long start = System.nanoTime();
        // SELECT 文を実行する
        try (Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            // 対象行が存在しない場合は例外とする
            if (!rs.next()) {
                throw new SQLException("stock テーブルに行が見つかりません");
            }
            // qty 列の値を取得する
            int qty = rs.getInt(1);
            // 実行結果をタイムライン形式で出力する
            printTimelineStep(step.next(), session, sql, "qty=" + qty, start);
            // 取得した在庫数を返す
            return qty;
        }
    }

    /** FOR UPDATE WAIT 付き SELECT を実行し、ロック待ちタイムアウトも結果として出力する。 */
    private static void selectQtyForUpdateWait(StepCounter step, String session, Connection conn, String sql)
            throws SQLException {
        // 実行開始時刻を記録する
        long start = System.nanoTime();
        // FOR UPDATE WAIT 付きで SELECT を実行する
        try (Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            // 対象行が存在しない場合は例外とする
            if (!rs.next()) {
                throw new SQLException("stock テーブルに行が見つかりません");
            }
            // qty 列の値を取得する
            int qty = rs.getInt(1);
            // 取得できた値をタイムライン形式で出力する
            printTimelineStep(step.next(), session, sql, "qty=" + qty, start);
        } catch (SQLException e) {
            // Oracle のエラーコードを確認する
            int code = e.getErrorCode();
            // ロック待ちタイムアウトであれば証拠として出力する
            if (code == ORA_RESOURCE_BUSY_WAIT_EXPIRED || code == ORA_RESOURCE_BUSY) {
                // ORA-XXXXX 形式のコード文字列を組み立てる
                String oraCode = String.format(Locale.US, "ORA-%05d", code);
                // エラー結果をタイムライン形式で出力する
                printTimelineStep(step.next(), session, sql, oraCode + "（ロック待ちタイムアウト）", start);
                return;
            }
            // 想定外のエラーはそのまま再送出する
            throw e;
        }
    }

    /** 指定セッションのトランザクションをコミットし、結果を出力する。 */
    private static void commitTransaction(StepCounter step, String session, Connection conn) throws SQLException {
        // 実行開始時刻を記録する
        long start = System.nanoTime();
        // トランザクションをコミットする
        conn.commit();
        // コミット結果をタイムライン形式で出力する
        printTimelineStep(step.next(), session, "COMMIT", "コミット完了", start);
    }

    /** 1 ステップ分の実行結果をタイムライン形式で標準出力へ書き出す。 */
    private static void printTimelineStep(int stepNumber, String session, String sql, String result, long startNanos) {
        // 経過時間を秒単位で算出する
        double elapsedSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
        // 1 行のタイムライン形式で標準出力へ書き出す
        System.out.printf(
                Locale.US,
                "[%d] %s: %s → %s (%.2fs)%n",
                stepNumber,
                session,
                formatSqlAsSingleLine(sql),
                result,
                elapsedSeconds);
    }

    /** 複数行の SQL をタイムライン表示用に 1 行へ整形する。 */
    private static String formatSqlAsSingleLine(String sql) {
        // 改行と連続空白を半角スペース 1 つにまとめる
        return sql.trim().replaceAll("\\s+", " ");
    }
}
