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

    @FunctionalInterface
    private interface Scenario {
        void run(Connection a, Connection b, StepCounter step) throws SQLException;
    }

    private static final class StepCounter {
        // シナリオ内のステップ番号
        private int count = 0;

        int next() {
            // 次のステップ番号を採番する
            return ++count;
        }
    }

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
            executeSelectQty(step, "B", b, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);

            // A が更新をコミットする
            executeCommit(step, "A", a);

            // B が再度 SELECT を実行する（コミット後の 5 を読む）
            executeSelectQty(step, "B", b, """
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
            executeSelectQtyForUpdateWait(step, "B", b, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                       FOR UPDATE WAIT 2
                    """);

            // A が更新をコミットし、行ロックを解放する
            executeCommit(step, "A", a);

            // B が再度行ロック取得を試みる（ロック解放後のため 5 を取得）
            executeSelectQtyForUpdateWait(step, "B", b, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                       FOR UPDATE WAIT 2
                    """);
        });

        // シナリオ3: ロストアップデート
        runScenario("シナリオ3: ロストアップデート", (a, b, step) -> {
            // A が現在の在庫（10）を読み取る
            int qtyA = executeSelectQty(step, "A", a, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);

            // B も同じ在庫（10）を読み取る
            int qtyB = executeSelectQty(step, "B", b, """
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
            executeCommit(step, "A", a);

            // B が古い読取値に基づく定数 5 で上書きする（A の更新が失われる）
            executeUpdate(step, "B", b, """
                    UPDATE stock
                       SET qty = %d
                     WHERE id = 1
                    """.formatted(nextQtyB));

            // B が変更をコミットする
            executeCommit(step, "B", b);

            // 最終的な在庫を確認する（2 ではなく 5 になる）
            executeSelectQty(step, "A", a, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);
        });

        // シナリオ4: アトミック更新
        runScenario("シナリオ4: アトミック更新", (a, b, step) -> {
            // A が現在の在庫（10）を読み取る
            executeSelectQty(step, "A", a, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);

            // B が現在の在庫（10）を読み取る
            executeSelectQty(step, "B", b, """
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
            executeCommit(step, "A", a);

            // B が相対値（qty - 5）で更新する（最新値 7 から減算される）
            executeUpdate(step, "B", b, """
                    UPDATE stock
                       SET qty = qty - 5
                     WHERE id = 1
                    """);

            // B が変更をコミットする
            executeCommit(step, "B", b);

            // 最終的な在庫を確認する（正しく 2 になる）
            executeSelectQty(step, "A", a, """
                    SELECT qty
                      FROM stock
                     WHERE id = 1
                    """);
        });
    }

    private static void runScenario(String title, Scenario scenario) throws SQLException {
        // シナリオの見出しを表示する
        System.out.println("=== " + title + " ===");
        // 検証用テーブルを初期状態に戻す
        resetTable();

        // セッション A・B の接続を準備する
        Connection sessionA = null;
        Connection sessionB = null;
        try {
            // セッション A を開く
            sessionA = openConnection();
            // セッション B を開く
            sessionB = openConnection();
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

    private static void resetTable() throws SQLException {
        // 初期化用の接続とステートメントを開く
        try (Connection conn = openConnection();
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

    private static Connection openConnection() throws SQLException {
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

    private static void executeUpdate(StepCounter step, String session, Connection conn, String sql)
            throws SQLException {
        // 実行開始時刻を記録する
        long start = System.nanoTime();
        // UPDATE 文を実行する
        try (Statement stmt = conn.createStatement()) {
            // 更新行数を取得する
            int updated = stmt.executeUpdate(sql);
            // 実行結果をタイムライン形式で出力する
            printStep(step.next(), session, sql, updated + "行更新", start);
        }
    }

    private static int executeSelectQty(StepCounter step, String session, Connection conn, String sql)
            throws SQLException {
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
            printStep(step.next(), session, sql, "qty=" + qty, start);
            // 取得した在庫数を返す
            return qty;
        }
    }

    private static void executeSelectQtyForUpdateWait(StepCounter step, String session, Connection conn, String sql)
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
            printStep(step.next(), session, sql, "qty=" + qty, start);
        } catch (SQLException e) {
            // Oracle のエラーコードを確認する
            int code = e.getErrorCode();
            // ロック待ちタイムアウトであれば証拠として出力する
            if (code == ORA_RESOURCE_BUSY_WAIT_EXPIRED || code == ORA_RESOURCE_BUSY) {
                // ORA-XXXXX 形式のコード文字列を組み立てる
                String oraCode = String.format(Locale.US, "ORA-%05d", code);
                // エラー結果をタイムライン形式で出力する
                printStep(step.next(), session, sql, oraCode + "（ロック待ちタイムアウト）", start);
                return;
            }
            // 想定外のエラーはそのまま再送出する
            throw e;
        }
    }

    private static void executeCommit(StepCounter step, String session, Connection conn) throws SQLException {
        // 実行開始時刻を記録する
        long start = System.nanoTime();
        // トランザクションをコミットする
        conn.commit();
        // コミット結果をタイムライン形式で出力する
        printStep(step.next(), session, "COMMIT", "コミット完了", start);
    }

    private static void printStep(int stepNumber, String session, String sql, String result, long startNanos) {
        // 経過時間を秒単位で算出する
        double elapsedSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
        // 1 行のタイムライン形式で標準出力へ書き出す
        System.out.printf(
                Locale.US,
                "[%d] %s: %s → %s (%.2fs)%n",
                stepNumber,
                session,
                toSingleLine(sql),
                result,
                elapsedSeconds);
    }

    private static String toSingleLine(String sql) {
        // 複数行の SQL をログ表示用に 1 行へ整形する
        return sql.trim().replaceAll("\\s+", " ");
    }
}
