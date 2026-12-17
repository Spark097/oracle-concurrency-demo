package demo.concurrency.part3;

import demo.common.DatabaseConfig;
import demo.common.DbSession;
import demo.common.ScenarioRunner.ScenarioDefinition;
import java.sql.SQLException;
import java.util.List;
import java.util.OptionalInt;

/** 第3回: 複数行にまたがる競合（ライトスキュー）とその対策シナリオ集（シナリオ13〜20）。 */
public final class CrossRowScenarios {

    private static final int ORA_FOR_UPDATE_NOT_ALLOWED_WITH_AGGREGATE = 1786;
    private static final int ORA_CANNOT_SELECT_FOR_UPDATE_FROM_VIEW = 2014;
    private static final int MIN_TOTAL_WAREHOUSE_QTY = 20;
    private static final int WAREHOUSE_DEDUCT_AMOUNT = 10;
    private static final int NEW_ORDER_AMOUNT = 150;

    private static final String SELECT_WAREHOUSE_SUM = """
            SELECT SUM(qty)
              FROM warehouse
            """;

    private static final String SELECT_WAREHOUSE_ROWS_FOR_UPDATE = """
            SELECT qty
              FROM warehouse
             ORDER BY code
               FOR UPDATE
            """;

    private static final String SELECT_WAREHOUSE_ROWS_FOR_UPDATE_WAIT_2 = """
            SELECT qty
              FROM warehouse
             ORDER BY code
               FOR UPDATE WAIT 2
            """;

    private static final String SELECT_CUSTOMER_ORDER_SUM = """
            SELECT NVL(SUM(amount), 0)
              FROM customer_order
             WHERE customer_id = 1
            """;

    private static final String SELECT_CUSTOMER_LIMIT_FOR_UPDATE = """
            SELECT credit_limit
              FROM customer
             WHERE id = 1
               FOR UPDATE
            """;

    private static final String SELECT_CUSTOMER_LIMIT_FOR_UPDATE_WAIT_2 = """
            SELECT credit_limit
              FROM customer
             WHERE id = 1
               FOR UPDATE WAIT 2
            """;

    /** ユーティリティクラスのためインスタンス化を禁止する。 */
    private CrossRowScenarios() {}

    /** 第3回の全シナリオ定義（13〜20）を返す。 */
    public static List<ScenarioDefinition> all() {
        return List.of(
                new ScenarioDefinition(
                        "13",
                        "シナリオ13: ライトスキュー（異なる行への並行更新）",
                        CrossRowScenarios::initWarehouseTable,
                        CrossRowScenarios::writeSkew),
                new ScenarioDefinition(
                        "14",
                        "シナリオ14: ライトスキュー + SERIALIZABLE",
                        CrossRowScenarios::initWarehouseTableForSnapshot,
                        CrossRowScenarios::writeSkewSerializable),
                new ScenarioDefinition(
                        "15",
                        "シナリオ15: 集約サブクエリ付き単一 UPDATE でも防げない",
                        CrossRowScenarios::initWarehouseTable,
                        CrossRowScenarios::singleSqlSubqueryStillFails),
                new ScenarioDefinition(
                        "16",
                        "シナリオ16: 修正案（読み取った複数行を FOR UPDATE でロック）",
                        CrossRowScenarios::initWarehouseTable,
                        CrossRowScenarios::fixByLockingReadRows),
                new ScenarioDefinition(
                        "17",
                        "シナリオ17: 集約関数には FOR UPDATE を付けられない",
                        CrossRowScenarios::initWarehouseTable,
                        CrossRowScenarios::aggregateForUpdateError),
                new ScenarioDefinition(
                        "18",
                        "シナリオ18: ファントムリード起因のライトスキュー（与信枠超過）",
                        CrossRowScenarios::initCustomerOrderTables,
                        CrossRowScenarios::phantomWriteSkew),
                new ScenarioDefinition(
                        "19",
                        "シナリオ19: 修正案（親行 customer を FOR UPDATE でロック）",
                        CrossRowScenarios::initCustomerOrderTables,
                        CrossRowScenarios::fixByLockingParentRow),
                new ScenarioDefinition(
                        "20",
                        "シナリオ20: 修正案（親行に集計カラム open_amount を持つ）",
                        CrossRowScenarios::initCustomerOpenAmountTable,
                        CrossRowScenarios::fixByOpenAmountColumn));
    }

    /** warehouse(code, qty) テーブルを初期化し、X=15・Y=15（合計 30）を登録する。 */
    private static String initWarehouseTable(DatabaseConfig config) throws SQLException {
        config.recreateTable(
                "warehouse",
                """
                CREATE TABLE warehouse (
                    code VARCHAR2(10) PRIMARY KEY,
                    qty  NUMBER
                )
                """,
                "INSERT INTO warehouse (code, qty) VALUES ('X', 15)",
                "INSERT INTO warehouse (code, qty) VALUES ('Y', 15)");
        return "warehouse(X=15, Y=15, 合計=30, ルール: 合計>=20)";
    }

    /** SERIALIZABLE 用に warehouse テーブルを初期化する。 */
    private static String initWarehouseTableForSnapshot(DatabaseConfig config) throws SQLException {
        String state = initWarehouseTable(config);
        config.awaitSnapshotBoundary();
        return state;
    }

    /** customer と customer_order テーブルを初期化し、与信枠 1000・既存注文 800 を登録する。 */
    private static String initCustomerOrderTables(DatabaseConfig config) throws SQLException {
        config.recreateTable(
                "customer_order", """
                CREATE TABLE customer_order (
                    id          NUMBER PRIMARY KEY,
                    customer_id NUMBER,
                    amount      NUMBER
                )
                """, "INSERT INTO customer_order (id, customer_id, amount) VALUES (1, 1, 800)");
        config.recreateTable("customer", """
                CREATE TABLE customer (
                    id           NUMBER PRIMARY KEY,
                    credit_limit NUMBER
                )
                """, "INSERT INTO customer (id, credit_limit) VALUES (1, 1000)");
        return "customer(id=1, credit_limit=1000), customer_order(合計=800)";
    }

    /** open_amount 列付きの customer テーブルを初期化し、与信枠 1000・利用済 800 を登録する。 */
    private static String initCustomerOpenAmountTable(DatabaseConfig config) throws SQLException {
        config.recreateTable(
                "customer", """
                CREATE TABLE customer (
                    id           NUMBER PRIMARY KEY,
                    credit_limit NUMBER,
                    open_amount  NUMBER
                )
                """, "INSERT INTO customer (id, credit_limit, open_amount) VALUES (1, 1000, 800)");
        return "customer(id=1, credit_limit=1000, open_amount=800)";
    }

    /** シナリオ13: A が X、B が Y を更新するため行ロックが競合せず、合計がルール（>=20）を下回る。 */
    private static void writeSkew(DbSession a, DbSession b) throws SQLException {
        a.selectInt(SELECT_WAREHOUSE_SUM, "sum");
        b.selectInt(SELECT_WAREHOUSE_SUM, "sum");

        a.update("""
                UPDATE warehouse
                   SET qty = qty - 10
                 WHERE code = 'X'
                """);
        // 更新対象が異なる行（Y）のため待機せずに通る
        b.updateWithTimeout("""
                UPDATE warehouse
                   SET qty = qty - 10
                 WHERE code = 'Y'
                """, 2);

        a.commit();
        b.commit();
        a.selectInt(SELECT_WAREHOUSE_SUM, "sum");
    }

    /** シナリオ14: Oracle の SERIALIZABLE はスナップショット分離のため、異なる行への更新は ORA-08177 にならない。 */
    private static void writeSkewSerializable(DbSession a, DbSession b) throws SQLException {
        a.execute("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE", "SERIALIZABLE 設定完了");
        b.execute("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE", "SERIALIZABLE 設定完了");

        a.selectInt(SELECT_WAREHOUSE_SUM, "sum");
        b.selectInt(SELECT_WAREHOUSE_SUM, "sum");

        a.update("""
                UPDATE warehouse
                   SET qty = qty - 10
                 WHERE code = 'X'
                """);
        b.updateWithTimeout("""
                UPDATE warehouse
                   SET qty = qty - 10
                 WHERE code = 'Y'
                """, 2);

        a.commit();
        b.commit();
        a.selectInt(SELECT_WAREHOUSE_SUM, "sum");
    }

    /** シナリオ15: サブクエリで SUM を判定する単一 UPDATE でも、互いに相手の未コミット変更が見えず防げない。 */
    private static void singleSqlSubqueryStillFails(DbSession a, DbSession b) throws SQLException {
        a.update("""
                UPDATE warehouse
                   SET qty = qty - 10
                 WHERE code = 'X'
                   AND (SELECT SUM(qty) FROM warehouse) - 10 >= 20
                """);
        b.updateWithTimeout("""
                UPDATE warehouse
                   SET qty = qty - 10
                 WHERE code = 'Y'
                   AND (SELECT SUM(qty) FROM warehouse) - 10 >= 20
                """, 2);

        a.commit();
        b.commit();
        a.selectInt(SELECT_WAREHOUSE_SUM, "sum");
    }

    /** シナリオ16: 参照対象の両行（X・Y）を ORDER BY 付き FOR UPDATE でロックすれば直列化できる。 */
    private static void fixByLockingReadRows(DbSession a, DbSession b) throws SQLException {
        OptionalInt sumA = a.selectSumForUpdateWait(SELECT_WAREHOUSE_ROWS_FOR_UPDATE, "sum");
        // B は A が両行をロック中のため 2 秒待機後にタイムアウトする
        b.selectSumForUpdateWait(SELECT_WAREHOUSE_ROWS_FOR_UPDATE_WAIT_2, "sum");

        if (sumA.orElse(0) - WAREHOUSE_DEDUCT_AMOUNT >= MIN_TOTAL_WAREHOUSE_QTY) {
            a.update("""
                    UPDATE warehouse
                       SET qty = qty - 10
                     WHERE code = 'X'
                    """);
        }
        a.commit();

        // ロック解放後に B が再取得すると合計 20 のため、出庫せず終了する
        OptionalInt sumB = b.selectSumForUpdateWait(SELECT_WAREHOUSE_ROWS_FOR_UPDATE_WAIT_2, "sum");
        if (sumB.orElse(0) - WAREHOUSE_DEDUCT_AMOUNT >= MIN_TOTAL_WAREHOUSE_QTY) {
            b.update("""
                    UPDATE warehouse
                       SET qty = qty - 10
                     WHERE code = 'Y'
                    """);
        }
        b.commit();

        a.selectInt(SELECT_WAREHOUSE_SUM, "sum");
    }

    /** シナリオ17: 集約関数（SUM）を含む SELECT には FOR UPDATE を付けられずエラーになる。 */
    private static void aggregateForUpdateError(DbSession a, DbSession b) throws SQLException {
        a.selectExpectingError("""
                SELECT SUM(qty)
                  FROM warehouse
                   FOR UPDATE
                """, ORA_FOR_UPDATE_NOT_ALLOWED_WITH_AGGREGATE, ORA_CANNOT_SELECT_FOR_UPDATE_FROM_VIEW);
    }

    /** シナリオ18: 新規 INSERT 同士は主キーが異なるため一切待機せず、与信枠 1000 を超えて登録されてしまう。 */
    private static void phantomWriteSkew(DbSession a, DbSession b) throws SQLException {
        a.selectInt(SELECT_CUSTOMER_ORDER_SUM, "sum");
        b.selectInt(SELECT_CUSTOMER_ORDER_SUM, "sum");

        a.update("""
                INSERT INTO customer_order (id, customer_id, amount)
                VALUES (2, 1, 150)
                """);
        // 主キーが異なるため、A が未コミットでも B は待たずに挿入できる
        b.update("""
                INSERT INTO customer_order (id, customer_id, amount)
                VALUES (3, 1, 150)
                """);

        a.commit();
        b.commit();

        a.selectInt(SELECT_CUSTOMER_ORDER_SUM, "sum");
    }

    /** シナリオ19: 親テーブルの顧客行を先に FOR UPDATE でロックすれば、子テーブルへの INSERT を直列化できる。 */
    private static void fixByLockingParentRow(DbSession a, DbSession b) throws SQLException {
        OptionalInt limitA = a.selectIntForUpdateWait(SELECT_CUSTOMER_LIMIT_FOR_UPDATE, "credit_limit");
        // B は顧客行のロック待ちでタイムアウトする
        b.selectIntForUpdateWait(SELECT_CUSTOMER_LIMIT_FOR_UPDATE_WAIT_2, "credit_limit");

        int sumA = a.selectInt(SELECT_CUSTOMER_ORDER_SUM, "sum");
        if (sumA + NEW_ORDER_AMOUNT <= limitA.orElse(0)) {
            a.update("""
                    INSERT INTO customer_order (id, customer_id, amount)
                    VALUES (2, 1, 150)
                    """);
        }
        a.commit();

        // ロック解放後に B が再取得すると合計 950 のため、+150 は与信枠超過となり登録しない
        OptionalInt limitB = b.selectIntForUpdateWait(SELECT_CUSTOMER_LIMIT_FOR_UPDATE_WAIT_2, "credit_limit");
        if (limitB.isPresent()) {
            int sumB = b.selectInt(SELECT_CUSTOMER_ORDER_SUM, "sum");
            if (sumB + NEW_ORDER_AMOUNT <= limitB.getAsInt()) {
                b.update("""
                        INSERT INTO customer_order (id, customer_id, amount)
                        VALUES (3, 1, 150)
                        """);
            }
        }
        b.commit();

        a.selectInt(SELECT_CUSTOMER_ORDER_SUM, "sum");
    }

    /** シナリオ20: 親行に集計値 open_amount を持ち、条件付きアトミック更新で待機後の再評価により超過を防ぐ。 */
    private static void fixByOpenAmountColumn(DbSession a, DbSession b) throws SQLException {
        String updateSql = """
                UPDATE customer
                   SET open_amount = open_amount + 150
                 WHERE id = 1
                   AND open_amount + 150 <= credit_limit
                """;
        a.update(updateSql);

        b.logWaiting(updateSql);
        ConcurrentAction taskB = startConcurrentAction(() -> b.update(updateSql));

        // B が行ロック待ちに入った状態で 1 秒後に A がコミットする（open_amount=950）
        sleepQuietly(1_000);
        a.commit();

        // 待機後、Oracle は新しい open_amount=950 で条件を再評価し 0 行更新になる
        taskB.await();
        b.commit();

        a.selectInt("""
                SELECT open_amount
                  FROM customer
                 WHERE id = 1
                """, "open_amount");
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
