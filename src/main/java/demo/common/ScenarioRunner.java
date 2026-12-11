package demo.common;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;

/** シナリオの共通ライフサイクル（テーブル初期化・2 セッション接続・実行・自動クローズ）を管理する。 */
public final class ScenarioRunner {

    private final DatabaseConfig config;

    /** シナリオ開始前のテーブル初期化処理を表す関数型インターフェース。 */
    @FunctionalInterface
    public interface TableInitializer {
        /** 対象テーブルと初期データを準備し、初期状態の説明文字列を返す。 */
        String init(DatabaseConfig config) throws SQLException;
    }

    /** 2 つのセッションを使って 1 つの検証シナリオを実行する関数型インターフェース。 */
    @FunctionalInterface
    public interface ScenarioBody {
        /** シナリオ内の SQL 手順を順番に実行する。 */
        void run(DbSession sessionA, DbSession sessionB) throws SQLException;
    }

    /** 1 つのシナリオ定義（番号・見出し・初期化・手順）をまとめるレコード。 */
    public record ScenarioDefinition(String id, String title, TableInitializer initializer, ScenarioBody body) {}

    /** 指定した DB 設定を使うランナーを生成する。 */
    public ScenarioRunner(DatabaseConfig config) {
        this.config = config;
    }

    /** シナリオ一覧を実行する（selectedIds が空なら全件、指定時は該当番号のみ）。 */
    public void runAll(List<ScenarioDefinition> scenarios, Set<String> selectedIds) throws SQLException {
        for (ScenarioDefinition scenario : scenarios) {
            if (selectedIds.isEmpty() || selectedIds.contains(scenario.id())) {
                run(scenario);
            }
        }
    }

    /** 単一シナリオの初期化・実行・後始末を行う。 */
    public void run(ScenarioDefinition scenario) throws SQLException {
        System.out.println("=== " + scenario.title() + " ===");
        String initialState = scenario.initializer().init(config);
        System.out.println("初期状態: " + initialState);

        TimelineLogger logger = new TimelineLogger();
        try (DbSession sessionA = DbSession.open("A", config, logger);
                DbSession sessionB = DbSession.open("B", config, logger)) {
            scenario.body().run(sessionA, sessionB);
        }
        System.out.println();
    }
}
