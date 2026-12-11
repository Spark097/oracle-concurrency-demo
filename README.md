# Oracle 並行処理デモ

Oracle Database の並行処理の挙動（読み取り一貫性、行ロック、ロストアップデート、アトミック更新）を、純粋な JDBC とシングルスレッドで再現するデモプログラムです。

## 前提環境

- GitHub Codespaces（`.devcontainer` により JDK 25・Maven・Docker が自動構成されます）
- またはローカルの JDK 25・Maven・Docker 環境

## 起動方法

1. Oracle Database コンテナ（`gvenzl/oracle-free:slim`）を起動します。

```bash
./scripts/start-oracle.sh
```

パスワードを変更したい場合は `ORACLE_PASSWORD` 環境変数を指定してください（未指定時のデフォルトは `pass123`）。

```bash
ORACLE_PASSWORD=your_password ./scripts/start-oracle.sh
```

2. デモを実行します。

```bash
mvn -q compile exec:java
```

`ORACLE_PASSWORD` を指定して起動した場合は、実行時にも同じ環境変数を渡してください。

```bash
ORACLE_PASSWORD=your_password mvn -q compile exec:java
```

特定のシナリオ番号だけ実行したい場合は `-Dexec.args` で指定できます。

```bash
mvn -q compile exec:java -Dexec.args="5 6"
```

## フォーマット・静的解析

- コード自動整形（Spotless / Palantir Java Format）:

```bash
mvn spotless:apply
```

- 静的コードチェック（Checkstyle）:

```bash
mvn checkstyle:check
```
