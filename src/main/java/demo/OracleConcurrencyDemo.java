package demo;

import java.sql.SQLException;

/**
 * Oracle Database の並行処理の挙動を、純粋な JDBC・シングルスレッドで再現するデモプログラム。
 */
public class OracleConcurrencyDemo {

    private static final String SELECT_STOCK_QTY = """
            SELECT qty
              FROM stock
             WHERE id = 1
            """;

    private static final String SELECT_STOCK_QTY_FOR_UPDATE_WAIT_2 = """
            SELECT qty
              FROM stock
             WHERE id = 1
               FOR UPDATE WAIT 2
            """;

    private final DatabaseConfig config;

    /** デモ実行インスタンスを生成する。 */
    public OracleConcurrencyDemo(DatabaseConfig config) {
        this.config = config;
    }

    /** 2 つのセッションを使って 1 つの検証シナリオを実行する関数型インターフェース。 */
    @FunctionalInterface
    private interface Scenario {
        /** シナリオ内の SQL 手順を順番に実行する。 */
        void run(DbSession sessionA, DbSession sessionB) throws SQLException;
    }

    /** 4 つの並行処理シナリオを順番に実行するエントリポイント。 */
    public static void main(String[] args) throws SQLException {
        OracleConcurrencyDemo demo = new OracleConcurrencyDemo(DatabaseConfig.fromEnv());

        demo.runScenario("シナリオ1: 書き込みは読み取りをブロックしない", OracleConcurrencyDemo::writeDoesNotBlockRead);
        demo.runScenario("シナリオ2: 書き込みは書き込みをブロックする", OracleConcurrencyDemo::writeBlocksWrite);
        demo.runScenario("シナリオ3: ロストアップデート", OracleConcurrencyDemo::lostUpdate);
        demo.runScenario("シナリオ4: アトミック更新", OracleConcurrencyDemo::atomicUpdate);
    }

    /** シナリオ1: 未コミットの UPDATE 中でも、別セッションの通常の SELECT はブロックされない。 */
    private static void writeDoesNotBlockRead(DbSession a, DbSession b) throws SQLException {
        // 未コミットのまま保持し、B から更新前の値が見えることを確認する
        a.update("""
                UPDATE stock
                   SET qty = 5
                 WHERE id = 1
                """);
        b.selectQty(SELECT_STOCK_QTY);
        a.commit();
        b.selectQty(SELECT_STOCK_QTY);
    }

    /** シナリオ2: 未コミットの UPDATE が保持する行ロックにより、別セッションの FOR UPDATE は待機・タイムアウトする。 */
    private static void writeBlocksWrite(DbSession a, DbSession b) throws SQLException {
        a.update("""
                UPDATE stock
                   SET qty = 5
                 WHERE id = 1
                """);
        // A が行ロックを保持しているため 2 秒待機後にタイムアウトする
        b.selectQtyForUpdateWait(SELECT_STOCK_QTY_FOR_UPDATE_WAIT_2);
        a.commit();
        // コミットでロック解放されたため最新値 5 を取得できる
        b.selectQtyForUpdateWait(SELECT_STOCK_QTY_FOR_UPDATE_WAIT_2);
    }

    /** シナリオ3: Java 側で計算した定数で上書きすると、先の更新が後の更新に上書きされて失われる。 */
    private static void lostUpdate(DbSession a, DbSession b) throws SQLException {
        int qtyA = a.selectQty(SELECT_STOCK_QTY);
        int qtyB = b.selectQty(SELECT_STOCK_QTY);

        // 双方とも古い読取値（10）をもとに Java 側で計算する
        int nextQtyA = qtyA - 3;
        int nextQtyB = qtyB - 5;

        a.update("""
                UPDATE stock
                   SET qty = %d
                 WHERE id = 1
                """.formatted(nextQtyA));
        a.commit();

        b.update("""
                UPDATE stock
                   SET qty = %d
                 WHERE id = 1
                """.formatted(nextQtyB));
        b.commit();

        // A の -3 が失われ、最終結果は 2 ではなく 5 になる
        a.selectQty(SELECT_STOCK_QTY);
    }

    /** シナリオ4: UPDATE 内で相対値（qty - n）を使うと、最新確定値から減算され更新が失われない。 */
    private static void atomicUpdate(DbSession a, DbSession b) throws SQLException {
        a.selectQty(SELECT_STOCK_QTY);
        b.selectQty(SELECT_STOCK_QTY);

        a.update("""
                UPDATE stock
                   SET qty = qty - 3
                 WHERE id = 1
                """);
        a.commit();

        b.update("""
                UPDATE stock
                   SET qty = qty - 5
                 WHERE id = 1
                """);
        b.commit();

        // 正しく 10 - 3 - 5 = 2 になる
        a.selectQty(SELECT_STOCK_QTY);
    }

    /** テーブル初期化・2 セッション接続・シナリオ実行・自動クローズを一括で行う。 */
    private void runScenario(String title, Scenario scenario) throws SQLException {
        System.out.println("=== " + title + " ===");
        config.resetStockTable();

        TimelineLogger logger = new TimelineLogger();
        try (DbSession sessionA = DbSession.open("A", config, logger);
                DbSession sessionB = DbSession.open("B", config, logger)) {
            scenario.run(sessionA, sessionB);
        }
        System.out.println();
    }
}
