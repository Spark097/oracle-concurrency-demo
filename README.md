# Oracle 並行処理デモ

Oracle Database の並行処理の挙動（MVCC・読み取り一貫性、行ロック、ロストアップデート、アトミック更新、悲観ロック・楽観ロック、同じ主キーの同時 `INSERT`、複数行のライトスキュー）を、純粋な JDBC で実測・再現するデモプログラムです。

## 連載記事とシナリオ番号の対応表

本リポジトリの実測ログをもとにした連載記事（[docs/articles/](docs/articles/)）との対応は次のとおりです。

| 記事 | テーマ | 記事内の実験番号 | リポジトリのシナリオ番号 | パッケージ |
| :--- | :--- | :--- | :--- | :--- |
| **第1回** | 分類1（読み取り＋読み取り）＆ 分類2（読み書き＋読み取り：MVCC） | 2-1〜2-5 | `1`, `7`, `8`, `9`, `10` | `samerow`, `readconsistency` |
| **第2回** | 分類3の前半（行ロックで守れるケース） | 実験1〜7 | `2`, `3`, `4`, `5`, `6`, `12`, `12b` | `samerow`, `readconsistency` |
| **第3回** | 分類3の後半（行ロックだけでは守れないケース） | 実験1〜8 | `13`, `14`, `15`, `17`, `16`, `18`, `19`, `20` | `crossrow` |

- 第1回（Qiita公開済）: [実測ログで理解するOracleの並行処理【第1回：3つの分類とOracleのMVCC】](https://qiita.com/ka9165421/items/143e4c538b5c62442123)
- 記事アーカイブ: [docs/articles/](docs/articles/)

## 前提環境

- GitHub Codespaces（`.devcontainer` により JDK 25・Maven・Docker が自動構成されます）
- またはローカルの JDK 21+・Maven・Docker 環境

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
mvn -q compile exec:java -Dexec.args="2 3 4 5 6 12 12b"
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
