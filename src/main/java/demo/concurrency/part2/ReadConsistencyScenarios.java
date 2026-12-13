package demo.concurrency.part2;

import demo.common.DatabaseConfig;
import demo.common.DbSession;
import demo.common.ScenarioRunner.ScenarioDefinition;
import java.sql.SQLException;
import java.util.List;

/** 第2回: 読み取り時点・分離レベル・同一主キー挿入のシナリオ集（シナリオ7〜12b）。 */
public final class ReadConsistencyScenarios {

    private static final int ORA_UNIQUE_CONSTRAINT_VIOLATED = 1;
    private static final int ORA_CANT_SERIALIZE_ACCESS = 8177;

    private static final String SELECT_STOCK_QTY = """
            SELECT qty
              FROM stock
             WHERE id = 1
            """;

    private static final String COUNT_OPEN_ORDERS = """
            SELECT COUNT(*)
              FROM orders
             WHERE status = 'OPEN'
            """;

    /** ユーティリティクラスのためインスタンス化を禁止する。 */
    private ReadConsistencyScenarios() {}

    /** 第2回の全シナリオ定義（7〜12b）を返す。 */
    public static List<ScenarioDefinition> all() {
        return List.of(
                new ScenarioDefinition(
                        "7",
                        "シナリオ7: 読み取りスキュー（非再現読み取り）",
                        ReadConsistencyScenarios::initStockTable,
                        ReadConsistencyScenarios::readSkew),
                new ScenarioDefinition(
                        "8",
                        "シナリオ8: 読み取りスキューの修正（SET TRANSACTION READ ONLY）",
                        ReadConsistencyScenarios::initStockTableForSnapshot,
                        ReadConsistencyScenarios::readOnlyFix),
                new ScenarioDefinition(
                        "9",
                        "シナリオ9: ファントムリード（READ COMMITTED）",
                        ReadConsistencyScenarios::initOrdersTable,
                        ReadConsistencyScenarios::phantomRead),
                new ScenarioDefinition(
                        "10",
                        "シナリオ10: ファントムリードの修正（SET TRANSACTION READ ONLY）",
                        ReadConsistencyScenarios::initOrdersTableForSnapshot,
                        ReadConsistencyScenarios::phantomReadFix),
                new ScenarioDefinition(
                        "11",
                        "シナリオ11: SERIALIZABLE での更新競合（ORA-08177）",
                        ReadConsistencyScenarios::initStockTableForSnapshot,
                        ReadConsistencyScenarios::serializableConflict),
                new ScenarioDefinition(
                        "12",
                        "シナリオ12: 同じ主キーの同時 INSERT（A がコミット）",
                        ReadConsistencyScenarios::initStockTable,
                        ReadConsistencyScenarios::duplicatePrimaryKeyCommit),
                new ScenarioDefinition(
                        "12b",
                        "シナリオ12b: 同じ主キーの同時 INSERT（A がロールバック）",
                        ReadConsistencyScenarios::initStockTable,
                        ReadConsistencyScenarios::duplicatePrimaryKeyRollback));
    }

    /** 基本の stock(id, qty) テーブルを初期化し、(1, 10) を登録する。 */
    private static String initStockTable(DatabaseConfig config) throws SQLException {
        config.recreateTable("stock", """
                CREATE TABLE stock (
                    id  NUMBER PRIMARY KEY,
                    qty NUMBER
                )
                """, """
                INSERT INTO stock (id, qty)
                VALUES (1, 10)
                """);
        return "stock(id=1, qty=10)";
    }

    /** スナップショット系トランザクション用に stock テーブルを初期化する。 */
    private static String initStockTableForSnapshot(DatabaseConfig config) throws SQLException {
        String state = initStockTable(config);
        config.awaitSnapshotBoundary();
        return state;
    }

    /** orders(id, status) テーブルを初期化し、OPEN の行を 3 件登録する。 */
    private static String initOrdersTable(DatabaseConfig config) throws SQLException {
        config.recreateTable(
                "orders",
                """
                CREATE TABLE orders (
                    id     NUMBER PRIMARY KEY,
                    status VARCHAR2(20)
                )
                """,
                "INSERT INTO orders (id, status) VALUES (1, 'OPEN')",
                "INSERT INTO orders (id, status) VALUES (2, 'OPEN')",
                "INSERT INTO orders (id, status) VALUES (3, 'OPEN')");
        return "orders(OPEN=3件)";
    }

    /** スナップショット系トランザクション用に orders テーブルを初期化する。 */
    private static String initOrdersTableForSnapshot(DatabaseConfig config) throws SQLException {
        String state = initOrdersTable(config);
        config.awaitSnapshotBoundary();
        return state;
    }

    /** シナリオ7: 同一トランザクション内でも、別セッションのコミット前後で SELECT 結果が変わる。 */
    private static void readSkew(DbSession a, DbSession b) throws SQLException {
        a.selectQty(SELECT_STOCK_QTY);
        b.update("""
                UPDATE stock
                   SET qty = 5
                 WHERE id = 1
                """);
        b.commit();
        // A は未コミットのまま再読込する
        a.selectQty(SELECT_STOCK_QTY);
    }

    /** シナリオ8: SET TRANSACTION READ ONLY を使うと、トランザクション開始時点のスナップショットが維持される。 */
    private static void readOnlyFix(DbSession a, DbSession b) throws SQLException {
        a.execute("SET TRANSACTION READ ONLY", "READ ONLY 設定完了");
        a.selectQty(SELECT_STOCK_QTY);
        b.update("""
                UPDATE stock
                   SET qty = 5
                 WHERE id = 1
                """);
        b.commit();
        // 同一トランザクション中は開始時点の値（10）を読み続ける
        a.selectQty(SELECT_STOCK_QTY);
        a.commit();
        // コミット後は新しいトランザクションになるため最新値（5）を読む
        a.selectQty(SELECT_STOCK_QTY);
    }

    /** シナリオ9: READ COMMITTED 下では、別セッションが INSERT・コミットした行が 2 回目の COUNT に現れる。 */
    private static void phantomRead(DbSession a, DbSession b) throws SQLException {
        a.selectInt(COUNT_OPEN_ORDERS, "count");
        b.update("""
                INSERT INTO orders (id, status)
                VALUES (4, 'OPEN')
                """);
        b.commit();
        a.selectInt(COUNT_OPEN_ORDERS, "count");
    }

    /** シナリオ10: READ ONLY トランザクションでは、別セッションの INSERT 後も件数が変化しない。 */
    private static void phantomReadFix(DbSession a, DbSession b) throws SQLException {
        a.execute("SET TRANSACTION READ ONLY", "READ ONLY 設定完了");
        a.selectInt(COUNT_OPEN_ORDERS, "count");
        b.update("""
                INSERT INTO orders (id, status)
                VALUES (4, 'OPEN')
                """);
        b.commit();
        a.selectInt(COUNT_OPEN_ORDERS, "count");
    }

    /** シナリオ11: SERIALIZABLE 下で、トランザクション開始後に他セッションが更新した行を変更すると ORA-08177 になる。 */
    private static void serializableConflict(DbSession a, DbSession b) throws SQLException {
        a.execute("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE", "SERIALIZABLE 設定完了");
        a.selectQty(SELECT_STOCK_QTY);
        b.update("""
                UPDATE stock
                   SET qty = 5
                 WHERE id = 1
                """);
        b.commit();
        // A が更新を試みると直列化アクセス不可エラーになる
        a.updateExpectingError("""
                UPDATE stock
                   SET qty = 7
                 WHERE id = 1
                """, ORA_CANT_SERIALIZE_ACCESS);
    }

    /** シナリオ12: 同一主キーを A が未コミットで INSERT 中、B の INSERT は待機し、A コミット後に一意制約違反になる。 */
    private static void duplicatePrimaryKeyCommit(DbSession a, DbSession b) throws SQLException {
        a.update("""
                INSERT INTO stock (id, qty)
                VALUES (2, 20)
                """);

        String insertB = """
                INSERT INTO stock (id, qty)
                VALUES (2, 30)
                """;
        b.logWaiting(insertB);
        ConcurrentAction taskB = startConcurrentAction(() -> b.updateExpectingError(insertB, ORA_UNIQUE_CONSTRAINT_VIOLATED));

        // B が主キーのロック待ちに入った状態で 1 秒後に A がコミットする
        sleepQuietly(1_000);
        a.commit();
        taskB.await();
    }

    /** シナリオ12b: 同一主キーを INSERT した A がロールバックすれば、待機していた B の INSERT は成功する。 */
    private static void duplicatePrimaryKeyRollback(DbSession a, DbSession b) throws SQLException {
        a.update("""
                INSERT INTO stock (id, qty)
                VALUES (2, 20)
                """);

        String insertB = """
                INSERT INTO stock (id, qty)
                VALUES (2, 30)
                """;
        b.logWaiting(insertB);
        ConcurrentAction taskB = startConcurrentAction(() -> b.update(insertB));

        // B が主キーのロック待ちに入った状態で 1 秒後に A がロールバックする
        sleepQuietly(1_000);
        a.rollback();
        taskB.await();
        b.commit();
        a.selectQty("""
                SELECT qty
                  FROM stock
                 WHERE id = 2
                """);
    }

    /** バックグラウンドスレッドでブロッキング SQL を開始する。 */
    private static ConcurrentAction startConcurrentAction(SqlRunnable task) {
        ConcurrentAction action = new ConcurrentAction(task);
        action.start();
        return action;
    }

    /** 指定ミリ秒だけ現在スレッドを待機させる。 */
    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** SQLException を送出しうる処理の関数型インターフェース。 */
    @FunctionalInterface
    private interface SqlRunnable {
        /** SQL 処理を実行する。 */
        void run() throws SQLException;
    }

    /** 別スレッドで実行した SQL の完了と例外を待機・回収するラッパー。 */
    private static final class ConcurrentAction {
        private final SqlRunnable task;
        private Thread thread;
        private SQLException sqlError;
        private RuntimeException runtimeError;

        private ConcurrentAction(SqlRunnable task) {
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

        private void await() throws SQLException {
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
