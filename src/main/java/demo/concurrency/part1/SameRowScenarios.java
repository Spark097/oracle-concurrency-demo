package demo.concurrency.part1;

import demo.common.DatabaseConfig;
import demo.common.DbSession;
import demo.common.ScenarioRunner.ScenarioDefinition;
import java.sql.SQLException;
import java.util.List;
import java.util.OptionalInt;

/** 第1回: 同一行に対する並行更新・ロック制御のシナリオ集（シナリオ1〜6）。 */
public final class SameRowScenarios {

    private static final String SELECT_STOCK_QTY = """
            SELECT qty
              FROM stock
             WHERE id = 1
            """;

    private static final String SELECT_STOCK_QTY_FOR_UPDATE = """
            SELECT qty
              FROM stock
             WHERE id = 1
               FOR UPDATE
            """;

    private static final String SELECT_STOCK_QTY_FOR_UPDATE_WAIT_2 = """
            SELECT qty
              FROM stock
             WHERE id = 1
               FOR UPDATE WAIT 2
            """;

    private static final String SELECT_STOCK_QTY_AND_VERSION = """
            SELECT qty, version
              FROM stock
             WHERE id = 1
            """;

    /** 楽観ロック検証用の 1 行データ（在庫数とバージョン番号）。 */
    private record StockRow(int qty, int version) {
        /** タイムライン表示用の文字列を返す。 */
        String format() {
            return "qty=" + qty + ", version=" + version;
        }
    }

    /** ユーティリティクラスのためインスタンス化を禁止する。 */
    private SameRowScenarios() {}

    /** 第1回の全シナリオ定義（1〜6）を返す。 */
    public static List<ScenarioDefinition> all() {
        return List.of(
                new ScenarioDefinition(
                        "1",
                        "シナリオ1: 書き込みは読み取りをブロックしない",
                        SameRowScenarios::initStockTable,
                        SameRowScenarios::writeDoesNotBlockRead),
                new ScenarioDefinition(
                        "2",
                        "シナリオ2: 書き込みは書き込みをブロックする",
                        SameRowScenarios::initStockTable,
                        SameRowScenarios::writeBlocksWrite),
                new ScenarioDefinition(
                        "3", "シナリオ3: ロストアップデート", SameRowScenarios::initStockTable, SameRowScenarios::lostUpdate),
                new ScenarioDefinition(
                        "4", "シナリオ4: アトミック更新", SameRowScenarios::initStockTable, SameRowScenarios::atomicUpdate),
                new ScenarioDefinition(
                        "5",
                        "シナリオ5: 悲観ロック（SELECT ... FOR UPDATE）",
                        SameRowScenarios::initStockTable,
                        SameRowScenarios::pessimisticLock),
                new ScenarioDefinition(
                        "6",
                        "シナリオ6: 楽観ロック（version 列）",
                        SameRowScenarios::initVersionedStockTable,
                        SameRowScenarios::optimisticLock));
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

    /** バージョン列付きの stock(id, qty, version) テーブルを初期化し、(1, 10, 1) を登録する。 */
    private static String initVersionedStockTable(DatabaseConfig config) throws SQLException {
        config.recreateTable("stock", """
                CREATE TABLE stock (
                    id      NUMBER PRIMARY KEY,
                    qty     NUMBER,
                    version NUMBER
                )
                """, """
                INSERT INTO stock (id, qty, version)
                VALUES (1, 10, 1)
                """);
        return "stock(id=1, qty=10, version=1)";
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

    /** シナリオ5: SELECT ... FOR UPDATE で先に行ロックを取ることで、ロストアップデートを防ぐ。 */
    private static void pessimisticLock(DbSession a, DbSession b) throws SQLException {
        // A が先に行ロックを取得して在庫 10 を読み取る
        int qtyA = a.selectQty(SELECT_STOCK_QTY_FOR_UPDATE);

        // B が行ロック取得を試みるが、A のロックにより 2 秒待機後にタイムアウトする
        b.selectQtyForUpdateWait(SELECT_STOCK_QTY_FOR_UPDATE_WAIT_2);

        // A が 3 減算してコミットし、行ロックを解放する
        a.update("""
                UPDATE stock
                   SET qty = %d
                 WHERE id = 1
                """.formatted(qtyA - 3));
        a.commit();

        // ロック解放後、B が再度 FOR UPDATE で最新値（7）を取得して 5 減算する
        OptionalInt lockedQtyB = b.selectQtyForUpdateWait(SELECT_STOCK_QTY_FOR_UPDATE_WAIT_2);
        int qtyB = lockedQtyB.orElseThrow(() -> new SQLException("B が行ロックを取得できませんでした"));
        b.update("""
                UPDATE stock
                   SET qty = %d
                 WHERE id = 1
                """.formatted(qtyB - 5));
        b.commit();

        // 最終的な在庫を確認する
        a.selectQty(SELECT_STOCK_QTY);
    }

    /** シナリオ6: version 列を WHERE 条件に含め、更新行数 0 を検知したら再読込してリトライする。 */
    private static void optimisticLock(DbSession a, DbSession b) throws SQLException {
        StockRow rowA = selectStockRow(a);
        StockRow rowB = selectStockRow(b);

        // A が version=1 を条件に 3 減算してコミットする（version は 2 になる）
        a.update("""
                UPDATE stock
                   SET qty = %d, version = version + 1
                 WHERE id = 1
                   AND version = %d
                """.formatted(rowA.qty() - 3, rowA.version()));
        a.commit();

        // B が古い version=1 のまま更新を試みる（競合のため 0 行更新になる）
        int updatedByB = b.update("""
                UPDATE stock
                   SET qty = %d, version = version + 1
                 WHERE id = 1
                   AND version = %d
                """.formatted(rowB.qty() - 5, rowB.version()));

        // 0 行更新なら最新行を読み直してリトライする
        if (updatedByB == 0) {
            StockRow latestB = selectStockRow(b);
            b.update("""
                    UPDATE stock
                       SET qty = %d, version = version + 1
                     WHERE id = 1
                       AND version = %d
                    """.formatted(latestB.qty() - 5, latestB.version()));
        }
        b.commit();

        // 最終的な在庫とバージョンを確認する
        selectStockRow(a);
    }

    /** stock テーブルから qty と version を読み取る。 */
    private static StockRow selectStockRow(DbSession session) throws SQLException {
        return session.selectOne(
                SELECT_STOCK_QTY_AND_VERSION, rs -> new StockRow(rs.getInt(1), rs.getInt(2)), StockRow::format);
    }
}
