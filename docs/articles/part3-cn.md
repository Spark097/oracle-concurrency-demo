# 用实测日志理解 Oracle 并发处理【第 3 篇：仅靠行锁守不住的情况】

> 本文是「用实测日志理解 Oracle 并发处理」系列的第 3 篇（完结篇）。
> - 第 1 篇：[実測ログで理解するOracleの並行処理【第1回：3つの分類とOracleのMVCC】](https://qiita.com/ka9165421/items/143e4c538b5c62442123)
> - 第 2 篇：用实测日志理解 Oracle 并发处理【第 2 篇：能靠行锁守住的情况】（发布后补充链接）
> - 演示代码：[oracle-concurrency-demo（GitHub）](https://github.com/Spark097/oracle-concurrency-demo)
> - 验证环境与日志阅读方式请参考第 1 篇。

在第 2 篇中，我们看完了两个会话（A 和 B，下文简称“2 人”）同时修改数据的 **分类 3**（读写＋读写）前半部分——**能靠行锁守住的情况**。只要存在已经存在的同一行，或者同一个主键值这种“可以锁住的点”，就能通过原子更新、悲观锁或乐观锁守住数据一致性。

这一篇（第 3 篇）进入分类 3 的后半部分：**仅靠行锁守不住的情况**。

当业务规则跨了**多行甚至多张表**时，A 和 B 改的根本不是同一行。因为没有天然共同的“点”可以锁，Oracle 默认的行锁互不碰撞，业务规则就会被突破。

本篇会先用实测日志验证为什么第 2 篇的工具在这里直接失灵，再沿着 **“没有点可锁，就自己造一个点，或者造出锁的交集”** 这条主线，通过 8 个实验（实验 1〜8）拆解 3 种核心设计解法。

---

## 跨多行的并发冲突：写偏斜

先看最基础的跨多行场景，这里使用仓库库存表 `warehouse`：

```sql
CREATE TABLE warehouse (
    code VARCHAR2(10) PRIMARY KEY,
    qty  NUMBER
);
```

初始数据有以下 2 行（合计 30），业务规则是 **“全仓库库存合计必须始终 ≥ 20”**：

| `code` | `qty` |
| :--- | :--- |
| `'X'` | `15` |
| `'Y'` | `15` |

### 实验 1：并发修改不同行导致规则被打破（对应仓库场景 13）

#### 实验目的
A 打算从仓库 `X` 出库 10，B 打算从仓库 `Y` 出库 10。双方都先用 `SUM(qty)` 查到合计 30，判断“扣 10 后依然 ≥ 20”，然后各自 `UPDATE` 不同的行，观察最终结果。

#### 运行结果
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

#### 解析
- `[1]` 和 `[2]` 中 2 人都读到了 `sum=30`。接着 `[3]` 中 A 更新 `X` 行，`[4]` 中 B 更新 `Y` 行。
- 因为改的是不同的行，两人的行锁完全不冲突、没有任何等待，双双提交成功，最终 `[7]` 的合计掉到了 `10`（打破了 ≥ 20 的规则）。
- 这种多个事务基于同一前提各自修改不同行、最终合起来破坏整体一致性的现象，称为 **写偏斜（Write Skew）**。它和第 2 篇的丢失更新不同：谁的更新都没被覆盖，恰恰因为两个更新都生效了，整体规则才被打破。

---

## 第 2 篇的工具在这里全部失灵

面对写偏斜，很容易冒出三个直觉念头：“把隔离级别调到 `SERIALIZABLE` 行不行？”“写进一条带子查询的 `UPDATE` 行不行？”“给 `SUM` 加 `FOR UPDATE` 行不行？”下面用 3 个实验逐一验证：没有共同的“点”时，这三招全部失效。

### 实验 2：升到 `SERIALIZABLE` 也防不住（对应仓库场景 14）

#### 实验目的
让 A 和 B 都开启 `SERIALIZABLE` 隔离级别，再执行与实验 1 相同的并发更新。

#### 运行结果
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

#### 解析
- 即使开启了 `SERIALIZABLE`，A 和 B 依然没有任何报错、顺利提交，最终 `[9]` 的合计还是 `10`。
- PostgreSQL 的 `SERIALIZABLE`（SSI）能够检测出这类写偏斜，但 Oracle 的 `SERIALIZABLE` 本质上是 **快照隔离（Snapshot Isolation）**，只有在两个事务冲突修改同一行时才会报 `ORA-08177`。改不同行的写偏斜，靠调高隔离级别挡不住。

---

### 实验 3：带聚合子查询的单条 `UPDATE` 也防不住（对应仓库场景 15）

#### 实验目的
套用第 2 篇的“单条原子更新”，把 `(SELECT SUM(qty) FROM warehouse) - 10 >= 20` 直接写进 `UPDATE` 的 `WHERE` 条件里，看能否防住写偏斜。

#### 运行结果
```text
=== シナリオ15: 集約サブクエリ付き単一 UPDATE でも防げない ===
初期状態: warehouse(X=15, Y=15, 合計=30, ルール: 合計>=20)
[1] A: UPDATE warehouse SET qty = qty - 10 WHERE code = 'X' AND (SELECT SUM(qty) FROM warehouse) - 10 >= 20 → 1行更新 (0.02s)
[2] B: UPDATE warehouse SET qty = qty - 10 WHERE code = 'Y' AND (SELECT SUM(qty) FROM warehouse) - 10 >= 20 → 1行更新 (0.01s)
[3] A: COMMIT → コミット完了 (0.01s)
[4] B: COMMIT → コミット完了 (0.00s)
[5] A: SELECT SUM(qty) FROM warehouse → sum=10 (0.00s)
```

#### 解析
- 即使合进了一条 SQL，`[2]` 中 B 依然在 0.01 秒内直接通过，最终 `[5]` 合计跌到 `10`。
- 第 2 篇的原子更新和乐观锁之所以有效，是因为 B 等完 A 的行锁后，Oracle 会针对**被更新、被锁住的那一行**用最新值重新判断条件。而这里 A 锁的是 `X`、B 锁的是 `Y`，子查询读的 `X` 是另一行、不在 B 的更新锁目标里，所以 B 根本不会等待，也就不会触发重新判断。第 2 篇的工具，只有在有共同“点”的时候才有效。

---

### 实验 4：聚合函数不能加 `FOR UPDATE`（对应仓库场景 17）

#### 实验目的
尝试直接对 `SELECT SUM(qty)` 加上 `FOR UPDATE`，看 Oracle 是否允许。

#### 运行结果
```text
=== シナリオ17: 集約関数には FOR UPDATE を付けられない ===
初期状態: warehouse(X=15, Y=15, 合計=30, ルール: 合計>=20)
[1] A: SELECT SUM(qty) FROM warehouse FOR UPDATE → ORA-01786（集約関数に FOR UPDATE 不可） (0.03s)
```

#### 解析
- `[1]` 直接报 `ORA-01786`，SQL 根本无法执行。`FOR UPDATE` 锁的是表里实实在在的行，没法给 `SUM` 这种聚合计算结果加行锁。

---

## 解法 1：把判断用到的行用 1 条 SQL 一起 `FOR UPDATE`

写偏斜的根源在于 A 只锁 `X`、B 只锁 `Y`，两边的锁没有交集。如果涉及的行已经存在，只要**把作为判断依据的所有行（`X` 和 `Y`）用 1 条 SQL 一起 `FOR UPDATE` 锁住**，就能强行制造出锁的交集。

### 实验 5：把读到的多行一起 `FOR UPDATE` 锁住（对应仓库场景 16）

#### 实验目的
A 用 `SELECT qty FROM warehouse ORDER BY code FOR UPDATE` 一次性锁住 `X` 和 `Y` 两行，在应用层求和后扣减 `X`。验证 B 带 `WAIT 2` 执行同一 SQL 时会被挡住，等 A 提交后再查到合计 `20` 并放弃扣减。

#### 运行结果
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

#### 解析
- `[1]` 中 A 一次性锁住了 `X` 和 `Y` 两行，因此 `[2]` 中 B 执行同一条 SQL 时等待 2.01 秒后触发 `ORA-00054` 被挡在门外。
- `[3]`〜`[4]` 中 A 扣减 `X` 并提交释放锁后，`[5]` 中 B 重新加锁读到 `sum=20`。由于 `20 - 10 >= 20` 不成立，B 放弃更新，最终 `[7]` 的合计守在了 `20`。
- 只要判断依赖的行都已经存在，用 1 条 SQL 把它们一起 `FOR UPDATE` 就能制造出锁的交集。需要提醒的是，如果实务中分成**多条 SQL 分别对不同行加锁**，所有业务路径必须统一加锁顺序，否则容易引发死锁。

---

## 新增 `INSERT` 引发的写偏斜（授信额度超额）

解法 1 能奏效的前提，是 `X` 和 `Y` 已经存在在表里。可如果 **2 人并发 `INSERT` 全新的行**，新行还不存在，根本没法用 `FOR UPDATE` 锁，该怎么办？

这里使用父表 `customer` 和子表 `customer_order`，业务规则是 **“同一客户所有订单总额 ≤ 1000”**：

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

初始数据如下（客户 `id=1` 授信额度为 `1000`，已有订单合计 `800`）：

`customer`：

| `id` | `credit_limit` |
| :--- | :--- |
| `1` | `1000` |

`customer_order`：

| `id` | `customer_id` | `amount` |
| :--- | :--- | :--- |
| `1` | `1` | `800` |

### 实验 6：幻读起因的写偏斜（对应仓库场景 18）

#### 实验目的
A 新增订单 `id=2`（金额 150），B 同时新增订单 `id=3`（金额 150）。双方都先查到已有总额 `800`，认为 `800 + 150 <= 1000` 没问题，随后插入不同主键的新行，验证两者互不等待、最终超额。

#### 运行结果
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

#### 解析
- `[3]` 中 A 插入 `id=2` 尚未提交，`[4]` 中 B 插入 `id=3` 时因为主键不同，完全没有等待，0.01 秒就直接插入成功。
- 最终 `[7]` 订单总额冲到了 `1100`，突破了 `1000` 的授信上限。第 2 篇因为有“同一个主键值”这个点才能守住；但这里每笔新订单的主键各不相同，还不存在的新行也无法加 `FOR UPDATE`。

---

### 实验 7：解法 2 — 锁住父行 `customer`（对应仓库场景 19）

子表 `customer_order` 里虽然还没有新行，但父表 `customer` 里有 `id = 1` 这条**已经存在的唯一 1 行（一个“点”）**。只要所有给该客户下单的操作在第一步都先 `FOR UPDATE` 锁住父行，就能把子表的并发插入串行化。哪怕业务需要同时修改多张子表，只要大家先锁同一个共同的父行，同样适用。

#### 实验目的
A 和 B 下单前先执行 `SELECT credit_limit FROM customer WHERE id = 1 FOR UPDATE` 锁住父行。验证 B 会被挡住，直到 A 提交后重查总额 `950` 并放弃超额下单。

#### 运行结果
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

#### 解析
- `[1]` 中 A 锁住了父行 `customer(id=1)`，`[2]` 中 B 等待 2.01 秒后报 `ORA-00054` 被拦下。
- `[3]`〜`[5]` 中 A 插入 `id=2`（150）并提交后，`[6]`〜`[7]` 中 B 重新锁住父行并汇总，看到了最新的 `sum=950`。因为 `950 + 150 > 1000`，B 放弃插入，最终 `[9]` 总额守在 `950`。
- 但这种解法有一个必须正视的代价：**它依赖团队约定**。所有会修改子表的代码路径（包括 `INSERT`、`UPDATE`、`DELETE` 以及定时批处理）第一步都必须先锁同一个 `customer` 行；只要漏掉任何一处，保护就会失效，而且数据库本身不会强制校验这个约定。

---

### 实验 8：解法 3 — 在父行维护汇总列 `open_amount`（对应仓库场景 20）

再往前走一步，可以直接在父表 `customer` 里增加一个记录已用额度的汇总列 `open_amount`。把额度校验与累加收进父行的一条条件 `UPDATE` 里，就**把跨多行的问题彻底降维回了第 2 篇的单行原子更新**。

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

#### 实验目的
针对 `customer(id=1, credit_limit=1000, open_amount=800)`，A 和 B 同时执行带条件的原子 `UPDATE`。验证 B 等待 A 提交后，Oracle 用最新值重新判断条件并返回 `0行更新`。

#### 运行结果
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

#### 解析
- `[1]` 中 A 把 `open_amount` 加到 `950` 并持有行锁，`[2]` 中 B 的 `UPDATE` 进入锁等待。
- `[3]` 中 A 提交后，`[4]` 中等待了 1.01 秒的 B 恢复执行，Oracle 用最新的 `open_amount=950` 重新判断 `950 + 150 <= 1000`，条件不再成立，返回 `0行更新`。应用层据此直接拦截超额下单。
- 相比先 `SELECT ... FOR UPDATE`，这种做法锁持有时间更短；但代价是每次订单新增、取消或改金额时，都必须同步维护 `open_amount`，增加了与明细表保持一致的设计成本。

---

## 第 3 篇总结与全系列 3 篇总收束

### 跨多行 / 跨多表的三种解法对比

| 解法 | 怎么制造锁 | 适合什么场景 | 代价与注意点 |
| :--- | :--- | :--- | :--- |
| **判断用到的行一起 `FOR UPDATE`** | 在已存在的多行上制造锁的交集 | 规则只涉及少量已存在的行，且没有新行插入 | 防不住新 `INSERT`；行数多时锁范围过大 |
| **锁父行 `FOR UPDATE`** | 借用父表已存在的 1 行当作“点” | 有明确父行（如客户、账户）且涉及子表 `INSERT` | 属于约定：所有改子表的路径都必须先锁父行，数据库不强制检查 |
| **父行维护汇总列** | 把跨行汇总收拢为父行单行原子更新 | 并发高、希望尽量缩短持锁时间 | 订单增删改时必须维护汇总列与明细表的一致性 |

### 全系列 3 篇总览

最后把全 3 篇实测过的 Oracle 并发控制收束回最初的 3 个分类：

| 分类 | 2 人的操作组合 | 核心机制与应对思路 |
| :--- | :--- | :--- |
| **分类 1**（第 1 篇） | 读＋读 | 双方都不改数据，看同一个版本，不冲突 |
| **分类 2**（第 1 篇） | 读写＋读 | Oracle 的 **MVCC** 返回旧版本、写不阻塞读（多条 SQL 需要一致快照时用 `SET TRANSACTION READ ONLY`） |
| **分类 3 前半**（第 2 篇） | 读写＋读写<br>（能靠行锁守住） | 有同一行或同一主键值这个“点”。针对 `SELECT` 到 `UPDATE` 的间隙，选用 **原子更新 / 悲观锁 / 乐观锁** |
| **分类 3 后半**（第 3 篇） | 读写＋读写<br>（仅靠行锁守不住） | 没有共同的“点”，会发生写偏斜。通过**把判断行一起锁住**、**借父行当点来锁**，或**用汇总列降维回单行更新**来守住 |

Oracle 并发控制的概念虽然多，但只要抓住“2 人分别在做什么”以及“有没有可以锁住的『点』”这两条轴，遇到具体业务时就能很清楚该选哪一招。希望这 3 篇实测记录能在你设计并发与锁时派上用场。
