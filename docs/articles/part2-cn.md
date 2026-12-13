# 用实测日志理解 Oracle 并发处理【第 2 篇：能靠行锁守住的情况】

> 本文是「用实测日志理解 Oracle 并发处理」系列的第 2 篇。
> - 第 1 篇：[実測ログで理解するOracleの並行処理【第1回：3つの分類とOracleのMVCC】](https://qiita.com/ka9165421/items/143e4c538b5c62442123)
> - 演示代码：[oracle-concurrency-demo（GitHub）](https://github.com/Spark097/oracle-concurrency-demo)
> - 验证环境与日志阅读方式请参考第 1 篇。

在第 1 篇中，我们把两个会话（A 和 B，下文为了方便理解简称“2 人”）访问数据的模式分成了 3 类，并用实测日志确认了 **分类 1**（读＋读）和 **分类 2**（读写＋读）。只要至少有一方只是“读”，Oracle 靠 MVCC（多版本并发控制）就能在不阻塞读操作的前提下完成处理。

从这一篇开始，我们进入 **分类 3**（读写＋读写）。当 2 人同时要修改数据时，光靠 MVCC 已经不够，真正的并发冲突就会出现。

这个分类 3 按**有没有可以锁住的对象**（已经存在的行，或者主键值）分成两半：

- ① **能靠行锁守住的情况（行ロックで守れるケース）**（本篇：第 2 篇）<br>
  例如对已经存在的同一行执行 `UPDATE`，或者对同一个主键值并发执行 `INSERT`——要锁的对象非常明确。
- ② **仅靠行锁守不住的情况（行ロックだけでは守れないケース）**（下篇：第 3 篇）<br>
  例如跨多行的合计值或条件判断，靠单个行锁或主键值锁不住的场景。

本篇会通过 7 个实验（实验 1〜7）的真实控制台日志，一步步确认 ① **能靠行锁守住的情况**。

---

## 同一行的更新：从行锁到丢失更新

首先来看当 2 人同时更新已经存在的同一行时，Oracle 默认是怎么处理的。

### 实验 1：写会阻塞写（对应仓库场景 2）

#### 实验目的
让会话 A 对库存表 `stock` 中 `id = 1` 的行执行 `UPDATE` 且暂不 `COMMIT`。此时会话 B 对同一行执行 `UPDATE`，确认它与第 1 篇里的普通 `SELECT` 不同、会被阻塞等待。

#### 运行结果
```text
=== シナリオ2: 書き込みは書き込みをブロックする ===
初期状態: stock(id=1, qty=10)
[1] A: UPDATE stock SET qty = 5 WHERE id = 1 → 1行更新 (0.02s)
[2] B: UPDATE stock SET qty = 3 WHERE id = 1 → ロック待ち開始
[3] A: COMMIT → コミット完了 (0.00s)
[4] B: UPDATE stock SET qty = 3 WHERE id = 1 → 1行更新 (1.00s)
[5] B: COMMIT → コミット完了 (0.01s)
[6] A: SELECT qty FROM stock WHERE id = 1 → qty=3 (0.14s)
```

#### 解析
- `[1]` 中 A 执行 `UPDATE` 时，Oracle 会对 `id = 1` 加上行锁。这把锁会一直持有到 `[3]` 中 A 执行 `COMMIT` 才释放。
- `[2]` 中 B 尝试更新同一行时无法继续，进入锁等待。直到 `[3]` 中 A 提交后，`[4]` 中 B 才在等待 1.00 秒后完成了自己的更新。
- 对比第 1 篇“写不阻塞读”，普通读可以靠 MVCC 返回旧版本而不等待，但写与写不能同时修改同一行，必然产生等待。因此只要有一个事务长时间持锁不提交，后续所有更新同一行的请求都会堵住，引发响应变慢或超时。

---

### 实验 2：丢失更新（对应仓库场景 3）

实验 1 已经确认，Oracle 默认会对同一行的并发写入加行锁。那么，**有了行锁，同一行的更新就一定安全了吗？**

实际业务代码里，我们经常把“读”和“写”拆成两步：

1. 先用 `SELECT` 把当前库存读到应用层的变量里
2. 在应用层算出 `qty - 1`
3. 再把算好的值用 `UPDATE stock SET qty = 9 WHERE id = 1` 写回去

问题出在**加锁的时机**上。行锁是从 `UPDATE` 开始、一直持有到 `COMMIT` 才释放的。也就是说，**锁加得太晚了**，`SELECT` 和 `UPDATE` 之间存在一段**没有锁的间隙**。

#### 实验目的
初始库存 `qty = 10`，A 和 B 各自扣减 1 个库存。双方都按「`SELECT` → 应用层计算 `- 1` → `UPDATE`」执行，验证即使 B 确实等过 A 的行锁，更新是否依然会丢失。

#### 运行结果
```text
=== シナリオ3: ロストアップデート ===
初期状態: stock(id=1, qty=10)
[1] A: SELECT qty FROM stock WHERE id = 1 → qty=10 (0.01s)
[2] B: SELECT qty FROM stock WHERE id = 1 → qty=10 (0.00s)
[3] A: UPDATE stock SET qty = 9 WHERE id = 1 → 1行更新 (0.00s)
[4] B: UPDATE stock SET qty = 9 WHERE id = 1 → ロック待ち開始
[5] A: COMMIT → コミット完了 (0.01s)
[6] B: UPDATE stock SET qty = 9 WHERE id = 1 → 1行更新 (1.01s)
[7] B: COMMIT → コミット完了 (0.00s)
[8] A: SELECT qty FROM stock WHERE id = 1 → qty=9 (0.00s)
```

#### 解析
- `[1]` 和 `[2]` 中，A 和 B 都在没有锁的状态下读到了 `qty=10`，并在应用层各自算出了 `10 - 1 = 9`。
- `[3]` 中 A 将 `qty` 更新为 `9` 并持有行锁，`[4]` 中 B 的 `UPDATE` 进入锁等待。`[5]` 中 A 提交后，`[6]` 中 B 在等待 1.01 秒后继续执行并完成 `UPDATE`。
- 关键在于：**B 确实等了 1.01 秒的锁，但 `[8]` 的最终结果仍然是 `qty=9`，而不是 `qty=8`。** 因为 B 写进去的是等待前就算好的定值 `9`，直接把 A 的那次 `- 1` 覆盖掉了。
- 这种先前的更新被后面的更新覆盖而消失的现象，就是 **丢失更新（Lost Update）**。这段日志直接证明：**光靠 Oracle 默认的行锁，挡不住丢失更新。**

---

## 解决丢失更新的三种思路

既然丢失更新的根源在于 `SELECT` 和 `UPDATE` 之间的“间隙”，接下来的三种方案，本质上就是围绕这个间隙展开的三种不同应对方式。

### 实验 3：用原子更新消除间隙（对应仓库场景 4）

第一种思路是 **原子更新（Atomic Update）**。

所谓原子更新，就是不使用应用层事先读出来的旧值，而是用 `UPDATE stock SET qty = qty - 1 WHERE id = 1` 这样**一条 SQL 语句直接完成计算和写入**。因为不再把 `SELECT` 和 `UPDATE` 拆开，读写之间也就不再有间隙。

#### 实验目的
A 和 B 都执行 `UPDATE stock SET qty = qty - 1 WHERE id = 1`。确认 B 等待 A 提交后再执行时，最终库存会变成 `8` 而不是 `9`。

#### 运行结果
```text
=== シナリオ4: アトミック更新 ===
初期状態: stock(id=1, qty=10)
[1] A: UPDATE stock SET qty = qty - 1 WHERE id = 1 → 1行更新 (0.01s)
[2] B: UPDATE stock SET qty = qty - 1 WHERE id = 1 → ロック待ち開始
[3] A: COMMIT → コミット完了 (0.00s)
[4] B: UPDATE stock SET qty = qty - 1 WHERE id = 1 → 1行更新 (1.01s)
[5] B: COMMIT → コミット完了 (0.00s)
[6] A: SELECT qty FROM stock WHERE id = 1 → qty=8 (0.01s)
```

#### 解析
- `[1]` 中 A 执行 `qty = qty - 1` 并持有行锁，`[2]` 中 B 的 `UPDATE` 进入锁等待。
- `[3]` 中 A 提交之后，`[4]` 中 B 解除等待并在 1.01 秒后完成更新。此时 Oracle 会基于 A 提交后的**最新已提交值（`9`）重新计算 `qty - 1`**。
- 因此 `[6]` 查出的最终结果是 `qty=8`。虽然 B 同样等了 1.01 秒，但因为传给数据库的是 `qty - 1` 而不是算死的 `9`，A 的扣减没有丢失。
- 和实验 2 在应用层算好定值再写回不同，原子更新本身就不存在读写间隙，因此锁持有时间最短，应用层也不需要编写重试逻辑。

---

### 实验 4：用悲观锁把间隙锁住（对应仓库场景 5）

原子更新虽然简洁，但前提是一条 SQL 就能把计算做完。如果业务必须在读出库存之后，在应用层做复杂校验、或者结合其他表的数据决定怎么更新，`SELECT` 和 `UPDATE` 之间的间隙就无法消除。

这时可以用 **悲观锁（Pessimistic Lock）**。通过 `SELECT ... FOR UPDATE`，在读取的那一刻就先加上行锁，**把从 `SELECT` 到 `COMMIT` 的整段间隙都锁住**，不让其他会话插进来。

#### 实验目的
A 先执行 `SELECT ... FOR UPDATE` 拿住行锁，B 执行 `SELECT ... FOR UPDATE WAIT 2`。观察锁等待超时后的报错行为，以及 A 提交后 B 重新加锁并正确扣减到 `qty=8` 的过程。

#### 运行结果
```text
=== シナリオ5: 悲観ロック（SELECT ... FOR UPDATE） ===
初期状態: stock(id=1, qty=10)
[1] A: SELECT qty FROM stock WHERE id = 1 FOR UPDATE → qty=10 (0.01s)
[2] B: SELECT qty FROM stock WHERE id = 1 FOR UPDATE WAIT 2 → ORA-00054（ロック待ちタイムアウト） (2.01s)
[3] A: UPDATE stock SET qty = 9 WHERE id = 1 → 1行更新 (0.01s)
[4] A: COMMIT → コミット完了 (0.00s)
[5] B: SELECT qty FROM stock WHERE id = 1 FOR UPDATE WAIT 2 → qty=9 (0.00s)
[6] B: UPDATE stock SET qty = 8 WHERE id = 1 → 1行更新 (0.00s)
[7] B: COMMIT → コミット完了 (0.00s)
[8] A: SELECT qty FROM stock WHERE id = 1 → qty=8 (0.01s)
```

#### 解析
- `[1]` 中 A 执行 `FOR UPDATE` 时，虽然还没执行 `UPDATE`，`id = 1` 已经加上了行锁。
- `[2]` 中 B 执行 `FOR UPDATE WAIT 2`，等待 2.01 秒后触发锁等待超时报错。在本实测环境（Oracle AI Database 26ai Free）下，`WAIT 2` 超时返回的是 `ORA-00054`。如果把 `WAIT` 换成 `NOWAIT`，则不会等待，会立即报 `ORA-00054`。
- `[3]`〜`[4]` 中 A 更新为 `qty = 9` 并提交后，行锁释放。`[5]` 中 B 再次执行 `FOR UPDATE` 拿到了最新值 `qty=9`，最终在 `[8]` 得到正确的 `qty=8`。
- 相比原子更新，悲观锁允许在应用层夹入复杂判断，但代价是从 `SELECT` 到 `COMMIT` 全程都持锁；一旦处理耗时拉长，其他会话的等待和超时就会明显增多。

---

### 实验 5：用乐观锁检测间隙（对应仓库场景 6）

如果读写之间的间隙很长（比如把数据展示在页面上，等用户点击确认按钮后再提交），就绝对不能用悲观锁一直把行锁住。

这时可以用 **乐观锁（Optimistic Lock）**。读取时**不锁间隙**，而是在表里增加一个 `version` 列，到 `UPDATE` 时通过 `WHERE` 条件检查“在我读完之后的这段间隙里，有没有别人改过这行”。

#### 实验目的
A 和 B 同时读出 `qty=10, version=1`，A 先 `UPDATE` 把 `version` 升为 `2`。观察 B 用旧的 `version=1` 执行 `UPDATE` 时，在等待之后是否会变成 `0行更新`，以及应用层重读并重试后最终是否得到 `qty=8, version=3`。

#### 运行结果
```text
=== シナリオ6: 楽観ロック（version 列） ===
初期状態: stock(id=1, qty=10, version=1)
[1] A: SELECT qty, version FROM stock WHERE id = 1 → qty=10, version=1 (0.02s)
[2] B: SELECT qty, version FROM stock WHERE id = 1 → qty=10, version=1 (0.01s)
[3] A: UPDATE stock SET qty = 9, version = version + 1 WHERE id = 1 AND version = 1 → 1行更新 (0.01s)
[4] B: UPDATE stock SET qty = 9, version = version + 1 WHERE id = 1 AND version = 1 → ロック待ち開始
[5] A: COMMIT → コミット完了 (0.01s)
[6] B: UPDATE stock SET qty = 9, version = version + 1 WHERE id = 1 AND version = 1 → 0行更新 (1.01s)
[7] B: SELECT qty, version FROM stock WHERE id = 1 → qty=9, version=2 (0.00s)
[8] B: UPDATE stock SET qty = 8, version = version + 1 WHERE id = 1 AND version = 2 → 1行更新 (0.00s)
[9] B: COMMIT → コミット完了 (0.01s)
[10] A: SELECT qty, version FROM stock WHERE id = 1 → qty=8, version=3 (0.00s)
```

#### 解析
- `[1]` 和 `[2]` 中，A 和 B 都不加锁地读出 `qty=10, version=1`。
- `[3]` 中 A 用 `WHERE id = 1 AND version = 1` 更新并拿到行锁；`[4]` 中 B 用同样的条件发起 `UPDATE`，进入锁等待。
- `[5]` 中 A 提交后，该行的 `version` 变成了 `2`。接着 `[6]` 中 B 解除等待，**Oracle 会用新的 `version=2` 重新判断 `WHERE id = 1 AND version = 1`**，结果条件不再成立，返回 `0行更新`（1.01s）。
- 应用层看到更新行数为 `0`，就知道发生了并发修改，于是在 `[7]` 重新 `SELECT` 最新值（`qty=9, version=2`），在 `[8]` 重试更新，最终 `[10]` 得到 `qty=8, version=3`，成功避免了丢失更新。
- 相比悲观锁，乐观锁在读写间隙不持锁，即使像页面编辑这样耗时长也不会卡住其他会话；不过冲突发生时需要应用层自己做重试或报错提示，热点行并发高时重试次数容易上升。

---

### 三种方案对比

把这三种方案按间隙处理方式与实务影响整理到一张表里：

| 方案 | 间隙怎么处理 | 锁持有多久 | 适合什么场景 | 冲突时应用层要做什么 |
| :--- | :--- | :--- | :--- | :--- |
| **原子更新** | 合并成一条 SQL，消除间隙 | 仅 `UPDATE`〜`COMMIT` | 库存加减等单条 SQL 可完成的更新 | 基本不需要 |
| **悲观锁** | 用 `FOR UPDATE` 把间隙锁住 | `SELECT FOR UPDATE`〜`COMMIT` | 需要复杂业务校验、冲突多且耗时短的更新 | 处理超时重试或报错 |
| **乐观锁** | 不锁间隙，靠 `version` 检测 | 仅 `UPDATE`〜`COMMIT` | 含用户交互等间隙长、冲突少的更新 | 检测到 0 行更新后重读重试，或提示重新提交 |

无论选哪一种，只要操作的是同一行，都能挡住丢失更新。真正拉开差距的是“锁从什么时候拿到什么时候”以及“冲突后谁来善后”，实际开发里按耗时和冲突频率选型即可。

---

## 同じ主キーの同時 INSERT

前面看的都是已经存在的行上的 `UPDATE`。那如果**行还不存在，2 人同时 `INSERT` 同一个主键值**，结果会怎样？

虽然两笔数据都还没提交，行本身还不存在，但主键值是唯一索引（UNIQUE 索引）上的同一个**“点”**。Oracle 锁住的正是这个键值，所以后来插入同一个主键值的会话必须等待，直到先来的会话决定 `COMMIT` 还是 `ROLLBACK`。反过来，如果没有主键（唯一约束），根本不会发生等待，重复行会直接插进去。

### 实验 6：同一主键并发 INSERT・A 提交（对应仓库场景 12）

#### 实验目的
A 插入新主键 `id = 2` 且暂不提交，B 紧接着也插入 `id = 2`。验证 A 执行 `COMMIT` 后，等待中的 B 会收到什么结果。

#### 运行结果
```text
=== シナリオ12: 同じ主キーの同時 INSERT（A がコミット） ===
初期状態: stock(id=1, qty=10)
[1] A: INSERT INTO stock (id, qty) VALUES (2, 20) → 1行挿入 (0.00s)
[2] B: INSERT INTO stock (id, qty) VALUES (2, 30) → ロック待ち開始
[3] A: COMMIT → コミット完了 (0.01s)
[4] B: INSERT INTO stock (id, qty) VALUES (2, 30) → ORA-00001（一意制約違反） (1.01s)
```

#### 解析
- `[1]` 中 A 插入 `id = 2` 后尚未提交，此时 `[2]` 中 B 插入同一个主键不会立刻报错，而是进入锁等待。因为 A 之后还有可能回滚，Oracle 此时还不能直接判定重复。
- `[3]` 中 A 提交、确定 `id = 2` 已经存在的那一刻，`[4]` 中等待了 1.01 秒的 B 立刻收到 `ORA-00001（一意制約違反）`。
- 这也正好呼应了第 1 篇开头提到的乐观做法：应用层可以在 `INSERT` 遇到唯一约束异常时捕获它，再决定重试或转为更新。

---

### 实验 7：同一主键并发 INSERT・A 回滚（对应仓库场景 12b）

#### 实验目的
和实验 6 相同的前提，这次让 A 执行 `ROLLBACK` 而不是 `COMMIT`，观察等待中的 B 是否能够顺利插入。

#### 运行结果
```text
=== シナリオ12b: 同じ主キーの同時 INSERT（A がロールバック） ===
初期状態: stock(id=1, qty=10)
[1] A: INSERT INTO stock (id, qty) VALUES (2, 20) → 1行挿入 (0.00s)
[2] B: INSERT INTO stock (id, qty) VALUES (2, 30) → ロック待ち開始
[3] A: ROLLBACK → ロールバック完了 (0.00s)
[4] B: INSERT INTO stock (id, qty) VALUES (2, 30) → 1行挿入 (1.00s)
[5] B: COMMIT → コミット完了 (0.00s)
[6] A: SELECT qty FROM stock WHERE id = 2 → qty=30 (0.01s)
```

#### 解析
- `[1]`〜`[2]` 中 B 同样进入了锁等待，但 `[3]` 中 A 回滚之后，`id = 2` 的占位随之撤销。
- 于是 `[4]` 中等待了 1.00 秒的 B 顺利完成 `1行挿入`，最终 `[6]` 查到 `qty=30`。
- Oracle 之所以不立刻报错而让 B 等待，正是为了在 A 回滚时不连累 B 白白失败。

这里也自然引出了第 3 篇的核心分水岭：同一主键的并发 `INSERT` 之所以能守住，是因为**主键值本身就是一个可以锁住的“点”**；而像“符合某个条件的行集合”或“多行之和不超过上限”这样的业务规则，没有这样一个可以锁住的点，也就无法单靠行锁守住。

---

## 第 2 篇总结与第 3 篇预告

本篇的核心结论如下：

- **光有默认行锁不够**：同一行并发 `UPDATE` 虽然会等锁，但只要 `SELECT` 和 `UPDATE` 之间存在间隙，依然会发生丢失更新。
- **只要有可以锁住的对象（已存在的行，或主键值），就能守住**：
  - 同一行更新可以按间隙的处理方式，在 **原子更新**、**悲观锁**、**乐观锁** 三者中选用合适的一种。
  - 同一主键并发 `INSERT` 由 Oracle 锁住主键值这个“点”来排队，先提交则后者报 `ORA-00001`，先回滚则后者成功插入。

那么，**当没有可以锁住的单个行或主键值时**怎么办？下一篇（第 3 篇）将进入 **分类 3 的后半：仅靠行锁守不住的情况**，通过实测日志拆解跨多行的 **写偏斜（Write Skew）** 以及常见的设计解法。
