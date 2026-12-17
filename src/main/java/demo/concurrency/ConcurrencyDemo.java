package demo.concurrency;

import demo.common.DatabaseConfig;
import demo.common.ScenarioRunner;
import demo.common.ScenarioRunner.ScenarioDefinition;
import demo.concurrency.crossrow.CrossRowScenarios;
import demo.concurrency.readconsistency.ReadConsistencyScenarios;
import demo.concurrency.samerow.SameRowScenarios;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Oracle 並行処理デモのエントリポイント。引数未指定時は全シナリオ、番号指定時は該当シナリオのみ実行する。 */
public final class ConcurrencyDemo {

    /** エントリポイント専用クラスのためインスタンス化を禁止する。 */
    private ConcurrencyDemo() {}

    /** 登録済みの並行処理シナリオ（第1回〜第3回）を順番に実行する。 */
    public static void main(String[] args) throws SQLException {
        ScenarioRunner runner = new ScenarioRunner(DatabaseConfig.fromEnv());

        List<ScenarioDefinition> scenarios = new ArrayList<>();
        scenarios.addAll(SameRowScenarios.all());
        scenarios.addAll(ReadConsistencyScenarios.all());
        scenarios.addAll(CrossRowScenarios.all());

        Set<String> selectedIds = Set.of(args);
        runner.runAll(scenarios, selectedIds);
    }
}
