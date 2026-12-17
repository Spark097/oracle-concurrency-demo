package demo.common;

import java.sql.SQLException;

/** 並行シナリオでバックグラウンドスレッド上のブロッキング SQL を実行・待機する共通ユーティリティ。 */
public final class ConcurrentHelper {

    /** ユーティリティクラスのためインスタンス化を禁止する。 */
    private ConcurrentHelper() {}

    /** SQLException を送出しうる整数返却処理の関数型インターフェース。 */
    @FunctionalInterface
    public interface SqlIntSupplier {
        /** SQL 処理を実行して結果の整数値を返す。 */
        int get() throws SQLException;
    }

    /** SQLException を送出しうる処理の関数型インターフェース。 */
    @FunctionalInterface
    public interface SqlRunnable {
        /** SQL 処理を実行する。 */
        void run() throws SQLException;
    }

    /** バックグラウンドスレッドで整数を返すブロッキング SQL を開始する。 */
    public static IntTask startInt(SqlIntSupplier task) {
        IntTask handle = new IntTask(task);
        handle.start();
        return handle;
    }

    /** バックグラウンドスレッドで戻り値のないブロッキング SQL を開始する。 */
    public static VoidTask start(SqlRunnable task) {
        VoidTask handle = new VoidTask(task);
        handle.start();
        return handle;
    }

    /** 指定ミリ秒だけ現在スレッドを待機させる。 */
    public static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 別スレッドで実行した整数返却 SQL の完了と例外を待機・回収するハンドル。 */
    public static final class IntTask {
        private final SqlIntSupplier task;
        private Thread thread;
        private int result;
        private SQLException sqlError;
        private RuntimeException runtimeError;

        private IntTask(SqlIntSupplier task) {
            this.task = task;
        }

        private void start() {
            this.thread = new Thread(() -> {
                try {
                    this.result = task.get();
                } catch (SQLException e) {
                    this.sqlError = e;
                } catch (RuntimeException e) {
                    this.runtimeError = e;
                }
            });
            this.thread.start();
        }

        /** スレッド完了まで待機し、結果の整数値を返す。 */
        public int await() throws SQLException {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("並行 SQL スレッドの待機が中断されました", e);
            }
            if (sqlError != null) {
                throw sqlError;
            }
            if (runtimeError != null) {
                throw runtimeError;
            }
            return result;
        }
    }

    /** 別スレッドで実行した SQL の完了と例外を待機・回収するハンドル。 */
    public static final class VoidTask {
        private final SqlRunnable task;
        private Thread thread;
        private SQLException sqlError;
        private RuntimeException runtimeError;

        private VoidTask(SqlRunnable task) {
            this.task = task;
        }

        private void start() {
            this.thread = new Thread(() -> {
                try {
                    task.run();
                } catch (SQLException e) {
                    this.sqlError = e;
                } catch (RuntimeException e) {
                    this.runtimeError = e;
                }
            });
            this.thread.start();
        }

        /** スレッド完了まで待機し、発生した例外があれば再送出する。 */
        public void await() throws SQLException {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("並行 SQL スレッドの待機が中断されました", e);
            }
            if (sqlError != null) {
                throw sqlError;
            }
            if (runtimeError != null) {
                throw runtimeError;
            }
        }
    }
}
