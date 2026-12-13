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

    /** シナリオ2: 未コミットの UPDATE が保持する行ロックにより、別セッションの UPDATE は A のコミットまで待機する。 */
    private static void writeBlocksWrite(DbSession a, DbSession b) throws SQLException {
        a.update("""
                UPDATE stock
                   SET qty = 5
                 WHERE id = 1
                """);

        String updateB = """
                UPDATE stock
                   SET qty = 3
                 WHERE id = 1
                """;
        b.logWaiting(updateB);
        ConcurrentUpdate taskB = startConcurrentUpdate(() -> b.update(updateB));

        // B が行ロック待ちに入った状態で 1 秒後に A がコミットする
        sleepQuietly(1_000);
        a.commit();
        taskB.await();
        b.commit();

        a.selectQty(SELECT_STOCK_QTY);
    }

    /** シナリオ3: Java 側で計算した定数で上書きすると、B がロック待ちしても先の更新が上書きされて失われる。 */
    private static void lostUpdate(DbSession a, DbSession b) throws SQLException {
        int qtyA = a.selectQty(SELECT_STOCK_QTY);
        int qtyB = b.selectQty(SELECT_STOCK_QTY);

        // 双方とも古い読取値（10）をもとに Java 側で 1 減算する
        int nextQtyA = qtyA - 1;
        int nextQtyB = qtyB - 1;

        a.update("""
                UPDATE stock
                   SET qty = %d
                 WHERE id = 1
                """.formatted(nextQtyA));

        String updateB = """
                UPDATE stock
                   SET qty = %d
                 WHERE id = 1
                """.formatted(nextQtyB);
        b.logWaiting(updateB);
        ConcurrentUpdate taskB = startConcurrentUpdate(() -> b.update(updateB));

        // B が行ロック待ちに入った状態で 1 秒後に A がコミットする
        sleepQuietly(1_000);
        a.commit();
        taskB.await();
        b.commit();

        // A の -1 が失われ、最終結果は 8 ではなく 9 になる
        a.selectQty(SELECT_STOCK_QTY);
    }

    /** シナリオ4: UPDATE 内で相対値（qty - 1）を使うと、待機後に最新確定値から減算され更新が失われない。 */
    private static void atomicUpdate(DbSession a, DbSession b) throws SQLException {
        String decrementSql = """
                UPDATE stock
                   SET qty = qty - 1
                 WHERE id = 1
                """;
        a.update(decrementSql);

        b.logWaiting(decrementSql);
        ConcurrentUpdate taskB = startConcurrentUpdate(() -> b.update(decrementSql));

        // B が行ロック待ちに入った状態で 1 秒後に A がコミットする
        sleepQuietly(1_000);
        a.commit();
        taskB.await();
        b.commit();

        // 正しく 10 - 1 - 1 = 8 になる
        a.selectQty(SELECT_STOCK_QTY);
    }

    /** シナリオ5: SELECT ... FOR UPDATE で先に行ロックを取ることで、ロストアップデートを防ぐ。 */
    private static void pessimisticLock(DbSession a, DbSession b) throws SQLException {
        // A が先に行ロックを取得して在庫 10 を読み取る
        int qtyA = a.selectQty(SELECT_STOCK_QTY_FOR_UPDATE);

        // B が行ロック取得を試みるが、A のロックにより 2 秒待機後にタイムアウトする
        b.selectQtyForUpdateWait(SELECT_STOCK_QTY_FOR_UPDATE_WAIT_2);

        // A が 1 減算してコミットし、行ロックを解放する
        a.update("""
                UPDATE stock
                   SET qty = %d
                 WHERE id = 1
                """.formatted(qtyA - 1));
        a.commit();

        // ロック解放後、B が再度 FOR UPDATE で最新値（9）を取得して 1 減算する
        OptionalInt lockedQtyB = b.selectQtyForUpdateWait(SELECT_STOCK_QTY_FOR_UPDATE_WAIT_2);
        int qtyB = lockedQtyB.orElseThrow(() -> new SQLException("B が行ロックを取得できませんでした"));
        b.update("""
                UPDATE stock
                   SET qty = %d
                 WHERE id = 1
                """.formatted(qtyB - 1));
        b.commit();

        // 最終的な在庫を確認する（10 - 1 - 1 = 8）
        a.selectQty(SELECT_STOCK_QTY);
    }

    /** シナリオ6: version 列を WHERE 条件に含め、待機後の再評価で 0 行更新を検知したら再読込してリトライする。 */
    private static void optimisticLock(DbSession a, DbSession b) throws SQLException {
        StockRow rowA = selectStockRow(a);
        StockRow rowB = selectStockRow(b);

        // A が version=1 を条件に 1 減算する（まだコミットしない）
        a.update("""
                UPDATE stock
                   SET qty = %d, version = version + 1
                 WHERE id = 1
                   AND version = %d
                """.formatted(rowA.qty() - 1, rowA.version()));

        // B が古い version=1 のまま更新を試み、A の行ロック解放を待つ
        String updateB = """
                UPDATE stock
                   SET qty = %d, version = version + 1
                 WHERE id = 1
                   AND version = %d
                """.formatted(rowB.qty() - 1, rowB.version());
        b.logWaiting(updateB);
        ConcurrentUpdate taskB = startConcurrentUpdate(() -> b.update(updateB));

        // B が行ロック待ちに入った状態で 1 秒後に A がコミットする（version は 2 になる）
        sleepQuietly(1_000);
        a.commit();

        // 待機後、Oracle は新しい version=2 で WHERE を再評価し 0 行更新になる
        int updatedByB = taskB.await();

        // 0 行更新なら最新行を読み直してリトライする
        if (updatedByB == 0) {
            StockRow latestB = selectStockRow(b);
            b.update("""
                    UPDATE stock
                       SET qty = %d, version = version + 1
                     WHERE id = 1
                       AND version = %d
                    """.formatted(latestB.qty() - 1, latestB.version()));
        }
        b.commit();

        // 最終的な在庫とバージョンを確認する（qty=8, version=3）
        selectStockRow(a);
    }

    /** stock テーブルから qty と version を読み取る。 */
    private static StockRow selectStockRow(DbSession session) throws SQLException {
        return session.selectOne(
                SELECT_STOCK_QTY_AND_VERSION, rs -> new StockRow(rs.getInt(1), rs.getInt(2)), StockRow::format);
    }

    /** バックグラウンドスレッドでブロッキング UPDATE を開始する。 */
    private static ConcurrentUpdate startConcurrentUpdate(SqlIntSupplier task) {
        ConcurrentUpdate holder = new ConcurrentUpdate(task);
        holder.start();
        return holder;
    }

    /** 指定ミリ秒だけ現在スレッドを待機させる。 */
    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** SQLException を送出しうる整数返却処理の関数型インターフェース。 */
    @FunctionalInterface
    private interface SqlIntSupplier {
        /** SQL 処理を実行して結果の整数値を返す。 */
        int get() throws SQLException;
    }

    /** 別スレッドで実行した SQL の結果または例外を待機・回収するラッパー。 */
    private static final class ConcurrentUpdate {
        private final SqlIntSupplier task;
        private Thread thread;
        private int result;
        private SQLException sqlError;
        private RuntimeException runtimeError;

        private ConcurrentUpdate(SqlIntSupplier task) {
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

        private int await() throws SQLException {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("並行更新スレッドの待機が中断されました", e);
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
}
