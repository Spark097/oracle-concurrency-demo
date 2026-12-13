package demo.common;

import java.util.Locale;

/** シナリオ内のステップ番号を管理し、実行結果を 1 行のタイムライン形式で出力する。 */
public final class TimelineLogger {

    private int stepCount = 0;

    /** 1 ステップ分の SQL 実行結果と経過時間を標準出力へ書き出す。 */
    public synchronized void log(String sessionName, String sql, String result, long startNanos) {
        double elapsedSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
        System.out.printf(
                Locale.US,
                "[%d] %s: %s → %s (%.2fs)%n",
                ++stepCount,
                sessionName,
                toSingleLine(sql),
                result,
                elapsedSeconds);
    }

    /** 並行実行時にロック待ちを開始したことをタイムラインへ書き出す。 */
    public synchronized void logWaiting(String sessionName, String sql) {
        System.out.printf(
                Locale.US, "[%d] %s: %s → ロック待ち開始%n", ++stepCount, sessionName, toSingleLine(sql));
    }

    /** 複数行の SQL をログ表示用に 1 行へ整形する。 */
    private static String toSingleLine(String sql) {
        return sql.trim().replaceAll("\\s+", " ");
    }
}
