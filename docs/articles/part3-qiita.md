<!--
Qiita 投稿用メモ
- タイトル案: 実測ログで理解するOracleの並行処理【第3回：行ロックだけでは守れないケース】
- タグ案: Oracle, SQL, データベース, トランザクション, 排他制御
-->

> 本記事は「実測ログで理解するOracleの並行処理」シリーズの第3回（完結編）です。
> - 第1回：[実測ログで理解するOracleの並行処理【第1回：3つの分類とOracleのMVCC】](https://qiita.com/ka9165421/items/143e4c538b5c62442123)
> - 第2回：実測ログで理解するOracleの並行処理【第2回：行ロックで守れるケース】（公開後にリンクを追記予定）
> - 検証コード：[oracle-concurrency-demo（GitHub）](https://github.com/Spark097/oracle-concurrency-demo)
> - 検証環境・ログの見方は第1回を参照してください。

第2回では、2つのセッション（AとB、以下では「2人」と呼びます）が同時にデータを変更する **分類3**（読み書き＋読み書き）の前半として、**行ロックで守れるケース** を確認しました。すでに存在する同じ1行や、同じ主キー値という「ロックできる点」があれば、アトミック更新・悲観ロック・楽観ロックのいずれかで整合性を保てます。

今回の第3回は、分類3の後半である **行ロックだけでは守れないケース** を扱います。

業務ルールが**複数の行や複数のテーブル**にまたがるとき、AとBはそもそも同じ行を更新しません。ロックできる共通の「点」が存在しないため、Oracleのデフォルトの行ロック同士がぶつからず、ルールが破られてしまいます。

この記事では、なぜ第2回の道具がそのままでは効かないのかを実測ログで確かめたうえで、**「ロックできる点がないなら、自分で点を作るか、ロックの交差を作る」** という3つの設計パターンを8つの実験（実験1〜8）で順番に確認します。

---

## 複数行にまたがる競合：ライトスキュー

まずは、すでに存在する2つの行にまたがる業務ルールから見ていきます。ここでは倉庫在庫テーブル `warehouse` を使います。

```sql
CREATE TABLE warehouse (
    code VARCHAR2(10) PRIMARY KEY,
    qty  NUMBER
);
```

初期データは次の2行（合計30）で、**「全倉庫の在庫合計を常に20以上に保つ」** というルールがあるとします。

| `code` | `qty` |
| :--- | :--- |
| `'X'` | `15` |
| `'Y'` | `15` |

### 実験1：異なる行への並行更新でルールが破れる（リポジトリのシナリオ13）

#### 狙い
Aは倉庫 `X` から10、Bは倉庫 `Y` から10を同時に出庫しようとします。どちらも事前に `SUM(qty)` で合計30を確認して「10減らしても20以上ある」と判断し、それぞれ別々の行を `UPDATE` したとき何が起きるかを確認します。

#### 実行結果
```text
=== シナリオ13: ライトスキュー（異なる行への並行更新） ===
初期状態: warehouse(X=15, Y=15, 合計=30, ルール: 合計>=20)
[1] A: SELECT SUM(qty) FROM warehouse → sum=30 (0.25s)
[2] B: SELECT SUM(qty) FROM warehouse → sum=30 (0.00s)
[3] A: UPDATE warehouse SET qty = qty - 10 WHERE code = 'X' → 1行更新 (0.01s)
[4] B: UPDATE warehouse SET qty = qty - 10 WHERE code = 'Y' → 1行更新 (0.01s)
[5] A: COMMIT → コミット完了 (0.00s)
[6] B: COMMIT → コミット完了 (0.00s)
[7] A: SELECT SUM(qty) FROM warehouse → sum=10 (0.00s)
```

#### 解説
- `[1]` と `[2]` で2人とも `sum=30` を確認しました。続いて `[3]` でAが `X` 行、`[4]` でBが `Y` 行をそれぞれ更新します。
- 更新対象が違う行なので、AとBの行ロックはまったく衝突せず、待ち時間も発生しません。両方ともそのままコミットされ、`[7]` で合計は `10`（ルール違反）になりました。
- このように、複数のトランザクションが同じ前提を読み取り、互いに別の行を書き換えた結果、全体として整合性が壊れる現象を **ライトスキュー（Write Skew）** と呼びます。第2回のロストアップデートのように「どちらかの更新が上書きされて消えた」わけではなく、両方の更新が残った結果としてルールが破れている点が厄介です。

---

## 第2回の道具が通用しない

ライトスキューを前にすると、「分離レベルを上げればよいのでは」「1文のSQLにまとめればよいのでは」「`SUM` に `FOR UPDATE` を付ければよいのでは」と考えたくなります。しかし、共通の「点」がない状態では、どれも効きません。3つの実験で順番に確かめます。

### 実験2：`SERIALIZABLE` でも防げない（リポジトリのシナリオ14）

#### 狙い
2人とも分離レベルを `SERIALIZABLE` に上げた状態で、実験1と同じ更新を実行します。

#### 実行結果
```text
=== シナリオ14: ライトスキュー + SERIALIZABLE ===
初期状態: warehouse(X=15, Y=15, 合計=30, ルール: 合計>=20)
[1] A: SET TRANSACTION ISOLATION LEVEL SERIALIZABLE → SERIALIZABLE 設定完了 (0.01s)
[2] B: SET TRANSACTION ISOLATION LEVEL SERIALIZABLE → SERIALIZABLE 設定完了 (0.00s)
[3] A: SELECT SUM(qty) FROM warehouse → sum=30 (0.01s)
[4] B: SELECT SUM(qty) FROM warehouse → sum=30 (0.00s)
[5] A: UPDATE warehouse SET qty = qty - 10 WHERE code = 'X' → 1行更新 (0.01s)
[6] B: UPDATE warehouse SET qty = qty - 10 WHERE code = 'Y' → 1行更新 (0.01s)
[7] A: COMMIT → コミット完了 (0.01s)
[8] B: COMMIT → コミット完了 (0.00s)
[9] A: SELECT SUM(qty) FROM warehouse → sum=10 (0.00s)
```

#### 解説
- `SERIALIZABLE` にしても、AとBはエラーにならず両方コミットでき、`[9]` の合計は `10` になりました。
- PostgreSQLの `SERIALIZABLE`（SSI）はこのようなライトスキューを検知できますが、Oracleの `SERIALIZABLE` は本質的に **スナップショット分離（Snapshot Isolation）** であり、同じ行を競合して更新したときしかエラー（`ORA-08177`）になりません。異なる行を書き換えるライトスキューは分離レベルを上げるだけでは防げません。

---

### 実験3：集約サブクエリ付き単一 `UPDATE` でも防げない（リポジトリのシナリオ15）

#### 狙い
第2回で効果があったアトミック更新にならい、`WHERE` 句の中に `(SELECT SUM(qty) FROM warehouse) - 10 >= 20` を埋め込んだ1文の `UPDATE` で防げるか試します。

#### 実行結果
```text
=== シナリオ15: 集約サブクエリ付き単一 UPDATE でも防げない ===
初期状態: warehouse(X=15, Y=15, 合計=30, ルール: 合計>=20)
[1] A: UPDATE warehouse SET qty = qty - 10 WHERE code = 'X' AND (SELECT SUM(qty) FROM warehouse) - 10 >= 20 → 1行更新 (0.02s)
[2] B: UPDATE warehouse SET qty = qty - 10 WHERE code = 'Y' AND (SELECT SUM(qty) FROM warehouse) - 10 >= 20 → 1行更新 (0.01s)
[3] A: COMMIT → コミット完了 (0.01s)
[4] B: COMMIT → コミット完了 (0.00s)
[5] A: SELECT SUM(qty) FROM warehouse → sum=10 (0.00s)
```

#### 解説
- 1文にまとめたにもかかわらず、`[2]` のBは0.01秒でそのまま通り、`[5]` の合計は `10` になりました。
- 第2回のアトミック更新や楽観ロックが効いたのは、BがAの行ロックを待ったあと、Oracleが**更新対象としてロックしたその1行**に対して最新値で再評価を行ったからです。ここではAがロックしたのは `X`、Bがロックしたのは `Y` であり、サブクエリが参照する `X` にはBのロック待ちが発生しません。Bはそもそも待機しないため再評価も起きず、第2回の道具は「共通の点があるときだけ効く」ことが分かります。

---

### 実験4：集約関数には `FOR UPDATE` を付けられない（リポジトリのシナリオ17）

#### 狙い
`SELECT SUM(qty)` の結果そのものを `FOR UPDATE` でロックできないか試します。

#### 実行結果
```text
=== シナリオ17: 集約関数には FOR UPDATE を付けられない ===
初期状態: warehouse(X=15, Y=15, 合計=30, ルール: 合計>=20)
[1] A: SELECT SUM(qty) FROM warehouse FOR UPDATE → ORA-01786（集約関数に FOR UPDATE 不可） (0.03s)
```

#### 解説
- `[1]` で `ORA-01786` が返り、SQL自体が実行できません。`FOR UPDATE` はテーブル上の実在する行をロックする仕組みなので、複数行をまとめた計算結果（`SUM`）にはロックを付けられません。

---

## 対策1：判断に使う行を1文でまとめて `FOR UPDATE` する

Aが `X` だけ、Bが `Y` だけをロックするからすれ違います。すでに存在する複数行が相手なら、**判断の材料として読む行（`X` と `Y` の両方）を1文でまとめて `FOR UPDATE` する**ことで、強制的にロックの交差を作れます。

### 実験5：読み取った複数行を `FOR UPDATE` でロックする（リポジトリのシナリオ16）

#### 狙い
Aが `SELECT qty FROM warehouse ORDER BY code FOR UPDATE` で `X` と `Y` の両方をまとめてロックし、アプリ側で合計を計算して `X` を更新します。Bも同じSQLを `WAIT 2` 付きで実行したとき、Aのコミット後に合計 `20` を正しく見て出庫を見送れるか確認します。

#### 実行結果
```text
=== シナリオ16: 修正案（読み取った複数行を FOR UPDATE でロック） ===
初期状態: warehouse(X=15, Y=15, 合計=30, ルール: 合計>=20)
[1] A: SELECT qty FROM warehouse ORDER BY code FOR UPDATE → 2行ロック, sum=30 (0.02s)
[2] B: SELECT qty FROM warehouse ORDER BY code FOR UPDATE WAIT 2 → ORA-00054（ロック待ちタイムアウト） (2.01s)
[3] A: UPDATE warehouse SET qty = qty - 10 WHERE code = 'X' → 1行更新 (0.00s)
[4] A: COMMIT → コミット完了 (0.01s)
[5] B: SELECT qty FROM warehouse ORDER BY code FOR UPDATE WAIT 2 → 2行ロック, sum=20 (0.00s)
[6] B: COMMIT → コミット完了 (0.01s)
[7] A: SELECT SUM(qty) FROM warehouse → sum=20 (0.00s)
```

#### 解説
- `[1]` でAは `X` だけでなく `Y` も含めた2行をまとめてロックしました。そのため `[2]` でBが同じSQLを実行すると、2.01秒待った末に `ORA-00054` でブロックされます。
- `[3]`〜`[4]` でAが `X` を減算してコミットするとロックが解放され、`[5]` でBが再取得したときには `sum=20` になっています。「`20 - 10 >= 20`」を満たさないためBは更新を行わず、`[7]` で合計は `20` に守られました。
- このように、すでに存在する行が対象であれば、判断に使う行を1文でまとめて `FOR UPDATE` することでロックの交差を作れます。なお、実務で**複数の文に分けて別々の行をロックする場合は、すべての処理でロックする順番を揃えないとデッドロックの原因になります**。

---

## 新規 `INSERT` が絡むライトスキュー（与信枠超過）

対策1が機能したのは、`X` と `Y` がすでにテーブルに存在していたからです。では、**まだ存在しない行を2人が同時に `INSERT` する場面**ではどうでしょうか。

ここでは親テーブル `customer` と子テーブル `customer_order` を使います。ルールは **「顧客ごとの注文合計は1000以下」** です。

```sql
CREATE TABLE customer (
    id           NUMBER PRIMARY KEY,
    credit_limit NUMBER
);

CREATE TABLE customer_order (
    id          NUMBER PRIMARY KEY,
    customer_id NUMBER,
    amount      NUMBER
);
```

初期データは次のとおりです（顧客 `id=1` の与信枠は `1000`、既存注文の合計は `800`）。

`customer`：

| `id` | `credit_limit` |
| :--- | :--- |
| `1` | `1000` |

`customer_order`：

| `id` | `customer_id` | `amount` |
| :--- | :--- | :--- |
| `1` | `1` | `800` |

### 実験6：ファントムリード起因のライトスキュー（リポジトリのシナリオ18）

#### 狙い
Aが注文 `id=2`（金額150）、Bが注文 `id=3`（金額150）を同時に登録します。どちらも事前に注文合計 `800` を確認して「`800 + 150 <= 1000`」と判断したあと、別々の主キーで `INSERT` したとき、待たずに両方通ってしまうことを確認します。

#### 実行結果
```text
=== シナリオ18: ファントムリード起因のライトスキュー（与信枠超過） ===
初期状態: customer(id=1, credit_limit=1000), customer_order(合計=800)
[1] A: SELECT NVL(SUM(amount), 0) FROM customer_order WHERE customer_id = 1 → sum=800 (0.01s)
[2] B: SELECT NVL(SUM(amount), 0) FROM customer_order WHERE customer_id = 1 → sum=800 (0.00s)
[3] A: INSERT INTO customer_order (id, customer_id, amount) VALUES (2, 1, 150) → 1行挿入 (0.00s)
[4] B: INSERT INTO customer_order (id, customer_id, amount) VALUES (3, 1, 150) → 1行挿入 (0.01s)
[5] A: COMMIT → コミット完了 (0.01s)
[6] B: COMMIT → コミット完了 (0.00s)
[7] A: SELECT NVL(SUM(amount), 0) FROM customer_order WHERE customer_id = 1 → sum=1100 (0.00s)
```

#### 解説
- `[3]` でAが `id=2` を未コミットのまま挿入しても、`[4]` でBが挿入する `id=3` は主キーが異なるため一切待たされず0.01秒で通ります。
- その結果、`[7]` で注文合計は `1100` になり、与信枠 `1000` を超えてしまいました。第2回では「同じ主キー値」という点があったから守れましたが、新規注文はそれぞれ別の主キーを持つうえ、まだ存在しない行に `FOR UPDATE` をかけることもできません。

---

### 実験7：対策2 — 親行 `customer` を `FOR UPDATE` でロックする（リポジトリのシナリオ19）

子テーブル `customer_order` にはまだ行がなくても、親テーブル `customer` には `id = 1` という **すでに存在する1行**（点）があります。同じ顧客への注文登録を始める前に、まず親行を `FOR UPDATE` でロックすれば、子テーブルへの操作を1列に並べられます。複数の子テーブルを同時に更新する業務でも、共通の親行を最初にロックすれば同じ考え方がそのまま使えます。

#### 狙い
AとBが注文を登録する前に、まず `SELECT credit_limit FROM customer WHERE id = 1 FOR UPDATE` で親行をロックします。BがAのコミットまでブロックされ、ロック解放後に合計 `950` を見て登録を見送ることを確認します。

#### 実行結果
```text
=== シナリオ19: 修正案（親行 customer を FOR UPDATE でロック） ===
初期状態: customer(id=1, credit_limit=1000), customer_order(合計=800)
[1] A: SELECT credit_limit FROM customer WHERE id = 1 FOR UPDATE → credit_limit=1000 (0.01s)
[2] B: SELECT credit_limit FROM customer WHERE id = 1 FOR UPDATE WAIT 2 → ORA-00054（ロック待ちタイムアウト） (2.01s)
[3] A: SELECT NVL(SUM(amount), 0) FROM customer_order WHERE customer_id = 1 → sum=800 (0.01s)
[4] A: INSERT INTO customer_order (id, customer_id, amount) VALUES (2, 1, 150) → 1行挿入 (0.00s)
[5] A: COMMIT → コミット完了 (0.01s)
[6] B: SELECT credit_limit FROM customer WHERE id = 1 FOR UPDATE WAIT 2 → credit_limit=1000 (0.00s)
[7] B: SELECT NVL(SUM(amount), 0) FROM customer_order WHERE customer_id = 1 → sum=950 (0.00s)
[8] B: COMMIT → コミット完了 (0.00s)
[9] A: SELECT NVL(SUM(amount), 0) FROM customer_order WHERE customer_id = 1 → sum=950 (0.00s)
```

#### 解説
- `[1]` でAが親行 `customer(id=1)` をロックしたため、`[2]` のBは2.01秒待って `ORA-00054` で止まります。
- `[3]`〜`[5]` でAが `id=2`（150）を登録してコミットしたあと、`[6]`〜`[7]` でBが親行を取り直して集計すると `sum=950` が見えます。`950 + 150 > 1000` なのでBは登録をやめ、`[9]` で合計は `950` に収まりました。
- ただし、この方法には重要な前提があります。親行ロックは**子テーブルを変更するすべての処理経路（`INSERT`、`UPDATE`、`DELETE`、バッチ処理を含む）が、最初に同じ `customer` 行をロックする**という開発チーム内の約束事で成り立っています。1か所でもロックし忘れた処理があると保護が破れ、データベース側ではその漏れを検知できません。

---

### 実験8：対策3 — 親行に集計カラム `open_amount` を持つ（リポジトリのシナリオ20）

もう一段踏み込んで、親テーブル `customer` に利用済み金額を持つ集計カラム `open_amount` を追加する設計もあります。与信枠のチェックと加算を親行への1文の `UPDATE` にまとめれば、**複数行の競合問題を第2回の「同じ1行のアトミック更新」に落とし込めます**。

```sql
CREATE TABLE customer (
    id           NUMBER PRIMARY KEY,
    credit_limit NUMBER,
    open_amount  NUMBER
);
```

| `id` | `credit_limit` | `open_amount` |
| :--- | :--- | :--- |
| `1` | `1000` | `800` |

#### 狙い
`customer(id=1, credit_limit=1000, open_amount=800)` に対し、AとBが条件付きの `UPDATE` を同時に実行します。BがAの行ロックを待ったあと、最新値で再評価されて `0行更新` になることを確認します。

#### 実行結果
```text
=== シナリオ20: 修正案（親行に集計カラム open_amount を持つ） ===
初期状態: customer(id=1, credit_limit=1000, open_amount=800)
[1] A: UPDATE customer SET open_amount = open_amount + 150 WHERE id = 1 AND open_amount + 150 <= credit_limit → 1行更新 (0.02s)
[2] B: UPDATE customer SET open_amount = open_amount + 150 WHERE id = 1 AND open_amount + 150 <= credit_limit → ロック待ち開始
[3] A: COMMIT → コミット完了 (0.00s)
[4] B: UPDATE customer SET open_amount = open_amount + 150 WHERE id = 1 AND open_amount + 150 <= credit_limit → 0行更新 (1.01s)
[5] B: COMMIT → コミット完了 (0.00s)
[6] A: SELECT open_amount FROM customer WHERE id = 1 → open_amount=950 (0.01s)
```

#### 解説
- `[1]` でAが `open_amount` を `950` に更新して行ロックを取り、`[2]` でBの `UPDATE` はロック待ちに入ります。
- `[3]` でAがコミットすると、`[4]` で1.01秒待っていたBの `UPDATE` に対し、Oracleは新しい `open_amount=950` を使って `950 + 150 <= 1000` を再評価します。条件を満たさなくなるため結果は `0行更新` となり、アプリ側は与信枠超過を検知して注文登録を中止できます。
- `SELECT ... FOR UPDATE` で事前にロックを握り続ける必要がなく、ロック保持時間を短く保てるのが強みです。その代わり、注文の追加・キャンセル・金額変更のたびに `open_amount` も必ず同期させなければならず、明細テーブルとの整合性を維持する設計コストがかかります。

---

## 第3回のまとめと全3回の総まとめ

### 複数行・複数テーブルの競合に対する3つの対策

| 対策 | ロックの作り方 | 向いている場面 | 注意点・トレードオフ |
| :--- | :--- | :--- | :--- |
| **判断に使う行をまとめて `FOR UPDATE`** | 既存行すべてにロックの交差を作る | 対象がすでに存在する少数の行で、新規行が増えない | 新規 `INSERT` は防げない。対象行数が多いと広範囲が詰まる |
| **親行を `FOR UPDATE`** | 親テーブルの1行を「点」として借りる | 顧客・口座など明確な親行があり、子行の `INSERT` が絡む | 子テーブルを触る全処理で親行ロックを守る約束事が必要（DBは強制しない） |
| **親行に集計カラムを持つ** | 集計値を親行に集約し、単一行のアトミック更新にする | 高頻度な更新でロック時間を最小にしたい | 注文の増減時に集計カラムと明細の整合性を保つ仕組みが必要 |

### 全3回の総まとめ

3回を通して確認してきたOracleの並行処理を、最初の3分類にまとめて振り返ります。

| 分類 | 2人の組み合わせ | 主な仕組み・考え方 |
| :--- | :--- | :--- |
| **分類1**（第1回） | 読み取り＋読み取り | 誰も書き換えないため、同じバージョンを見るだけで競合しない |
| **分類2**（第1回） | 読み書き＋読み取り | Oracleの **MVCC** が古いバージョンを返すため、読み取りをブロックしない（複数SQLで一貫したスナップショットが必要なら `SET TRANSACTION READ ONLY`） |
| **分類3の前半**（第2回） | 読み書き＋読み書き<br>（行ロックで守れるケース） | 同じ行や同じ主キー値という「点」がある。`SELECT` と `UPDATE` の隙間に対し、**アトミック更新・悲観ロック・楽観ロック** を使い分ける |
| **分類3の後半**（第3回） | 読み書き＋読み書き<br>（行ロックだけでは守れないケース） | 共通の「点」がなくライトスキューが起きる。**判断対象の行をまとめてロックする**、**親行を点としてロックする**、または**集計カラムで単一行の問題に落とす**ことで守る |

Oracleの並行処理には多くの用語が登場しますが、「2人が何をしているか」と「ロックできる『点』があるかどうか」の2軸で整理すると、どの対策を選ぶべきかがぶれなくなります。この記事の実験ログが、実務でロック設計を考えるときの手がかりになれば幸いです。
