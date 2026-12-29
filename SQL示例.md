# 常见 SQL 与 Kotlin DSL 对照

以下片段来自 [Main.kt](examples/src/main/kotlin/demo/Main.kt) 和 [UserQueries.kt](examples/src/main/kotlin/demo/UserQueries.kt)，使用 `import sqala.*` 和 [Database.kt](examples/src/main/kotlin/demo/Database.kt) 中的表模型、DTO 与样例数据。SQL、参数和结果取自 `./gradlew -q :examples:run`，SQL 仅调整了空白。参数按 JDBC 绑定顺序列出。

所有片段只构造查询，不访问数据库。用 `page.render()` 查看 SQL；执行时 `import sqala.jdbc.fetch`，向 JDBC 连接提交查询，例如 `val contacts: List<Contact> = db.fetch(page)`。

按场景查阅：01–05 筛选、连接和聚合；06–07 子查询；08–10 动态条件；11–14 外连接、空值、参数与查询复用；15–18 分支、最新记录、去重和排除；19 嵌套扩展谓词与单表实体读取。

## 01 · 按条件筛选、连续排序、分页和 DTO 投影

多次 `sortBy` 追加排序键，未指定方向时默认升序。`take` 和 `drop` 表示 SQL 的 LIMIT 和 OFFSET。

```kotlin
val minAge = 18
val page: Query<Contact> = from<User>()
    .filter { it.active == true && it.age >= minAge }
    .sortBy { it.age.desc() }.sortBy { it.id }
    .map { Contact(it.id, it.name) }
    .take(10).drop(1)
```

```sql
SELECT t0."id", t0."name"
FROM "users" t0
WHERE ((t0."active" IS TRUE) AND (t0."age" >= ?))
ORDER BY t0."age" DESC, t0."id" ASC
LIMIT ? OFFSET ?
```

```text
参数：[18, 10, 1]
结果：[Contact(id=2, name=Bob)]
```

## 02 · 内连接与闭区间

`on` 里两侧都不可空。`tupleOf` 既能组合排序键，也能组合返回值。

```kotlin
val paid = from<User>().join<Order>().on { u, o -> u.id == o.userId }
    .filter { _, o -> o.amount in 40..80 }
    .sortBy { u, o -> tupleOf(u.name, o.amount.desc()) }
    .map { u, o -> tupleOf(u.name, o.amount) }
```

```sql
SELECT t0."name", t1."amount"
FROM "users" t0
INNER JOIN "orders" t1 ON (t0."id" = t1."user_id")
WHERE (t1."amount" BETWEEN ? AND ?)
ORDER BY t0."name" ASC, t1."amount" DESC
```

```text
参数：[40, 80]
结果：[Tuple2(first=Ada, second=80), Tuple2(first=Ada, second=40)]
```

## 03 · 查找没有订单的用户，嵌套投影

`leftJoin` 之后右表变成 `Order?`。`o?.id == null` 查找未匹配的行，`?:` 给金额提供默认值。嵌套的 `Contact` 会平铺成两列，读取时再构造。

```kotlin
val joined: SelectQuery2<User, Order?> =
    from<User>().leftJoin<Order>().on { u, o -> u.id == o.userId }
val missing = joined.filter { _, o -> o?.id == null }
    .map { u, o -> tupleOf(Contact(u.id, u.name), o?.amount ?: 0) }
```

```sql
SELECT t0."id", t0."name", COALESCE(t1."amount", ?)
FROM "users" t0
LEFT JOIN "orders" t1 ON (t0."id" = t1."user_id")
WHERE (t1."id" IS NULL)
```

```text
参数：[0]
结果：[Tuple2(first=Contact(id=4, name=Dan), second=0)]
```

## 04 · 按用户汇总，筛选至少有两笔订单的分组

聚合过滤写在 `having`，不是 `filter`。`count()` 对应 `COUNT(*)`，`sum(Int?)` 返回 `Long?`。

```kotlin
val totals = from<Order>().groupBy { it.userId }
    .having { count() > 1 }
    .sortBy { sum(it.amount).descNullsLast() }
    .map { o -> Summary(o.userId, count(), sum(o.amount)) }
```

```sql
SELECT t0."user_id", COUNT(*), SUM(t0."amount")
FROM "orders" t0
GROUP BY t0."user_id"
HAVING (COUNT(*) > ?)
ORDER BY SUM(t0."amount") DESC NULLS LAST
```

```text
参数：[1]
结果：[Summary(userId=1, orders=2, total=120)]
```

## 05 · 字符串插值、条件表达式和自定义函数

`length` 在 [Database.kt](examples/src/main/kotlin/demo/Database.kt) 用 `@ScalarFunction("LENGTH")` 声明。参数按 SQL 占位符出现顺序绑定，投影里的参数排在 WHERE 之前。

```kotlin
val labels = from<User>().filter { it.id in listOf(1, 4) }
    .sortBy { it.id }
    .map { u -> tupleOf("id=${u.id}", if (u.age >= 18) "adult" else "minor", length(u.name)) }
```

```sql
SELECT (? || t0."id"), CASE WHEN (t0."age" >= ?) THEN ? ELSE ? END, LENGTH(t0."name")
FROM "users" t0
WHERE (t0."id" IN (?, ?))
ORDER BY t0."id" ASC
```

```text
参数：[id=, 18, adult, minor, 1, 4]
结果：[Tuple3(first=id=1, second=adult, third=3), Tuple3(first=id=4, second=minor, third=3)]
```

## 06 · 在子查询返回的集合中查找

子查询必须用 `map` 投影出一列；`in` 允许它返回多行。

```kotlin
val buyers = from<User>().filter { u ->
    u.id in from<Order>().filter { it.amount >= 80 }.map { it.userId }
}.sortBy { it.name }.map { it.name }
```

```sql
SELECT t0."name"
FROM "users" t0
WHERE (t0."id" IN (
  SELECT t1."user_id"
  FROM "orders" t1
  WHERE (t1."amount" >= ?)
))
ORDER BY t0."name" ASC
```

```text
参数：[80]
结果：[Ada, Cai]
```

## 07 · 相关子查询：每个用户的最大订单金额

内层的 `o.userId` 和外层的 `u.id` 分别使用 `t1` 与 `t0`。无订单时 `MAX` 返回 NULL。

```kotlin
val highest = from<User>().sortBy { it.id }.map { u ->
    tupleOf(u.name, from<Order>().filter { o -> o.userId == u.id }.map { max(it.amount) }.asExpr())
}
```

```sql
SELECT t0."name", (
  SELECT MAX(t1."amount")
  FROM "orders" t1
  WHERE (t1."user_id" = t0."id")
)
FROM "users" t0
ORDER BY t0."id" ASC
```

```text
参数：[]
结果：[Tuple2(first=Ada, second=80), Tuple2(first=Bob, second=15), Tuple2(first=Cai, second=90), Tuple2(first=Dan, second=null)]
```

## 08 · 动态查询：传入最低年龄

下面三例共用 `search`。普通 Kotlin 分支决定是否添加过滤条件，查询本身不会被修改。

```kotlin
fun activeUsers() = from<User>().filter { it.active == true }

fun search(minAge: Int?, ids: List<Int>): Query<Contact> {
    val base = activeUsers().filter { it.id in ids }
    val filtered = if (minAge == null) base else base.filter { it.age >= minAge }
    return filtered.sortBy { it.id }.map { Contact(it.id, it.name) }
}

val result = search(21, listOf(1, 2))
```

```sql
SELECT t0."id", t0."name"
FROM "users" t0
WHERE (t0."active" IS TRUE) AND (t0."id" IN (?, ?)) AND (t0."age" >= ?)
ORDER BY t0."id" ASC
```

```text
参数：[1, 2, 21]
结果：[Contact(id=1, name=Ada)]
```

## 09 · 动态查询：省略最低年龄

这里根本不生成年龄谓词，也不为它绑定 NULL。

```kotlin
val result = search(null, listOf(2, 3))
```

```sql
SELECT t0."id", t0."name"
FROM "users" t0
WHERE (t0."active" IS TRUE) AND (t0."id" IN (?, ?))
ORDER BY t0."id" ASC
```

```text
参数：[2, 3]
结果：[Contact(id=2, name=Bob)]
```

## 10 · 动态查询：空集合

空列表生成恒假条件，不生成 `IN ()`。

```kotlin
val result = search(null, emptyList())
```

```sql
SELECT t0."id", t0."name"
FROM "users" t0
WHERE (t0."active" IS TRUE) AND (1 = 0)
ORDER BY t0."id" ASC
```

```text
参数：[]
结果：[]
```

## 11 · 三表外连接与空值传播

第一次右连接让 `User` 可空；后续左连接保留这个类型，并让 `Payment` 也可空。

```kotlin
val three: SelectQuery3<User?, Order, Payment?> =
    from<User>().rightJoin<Order>().on { u, o -> u.id == o.userId }
        .leftJoin<Payment>().on { _, o, p -> o.id == p.orderId }
val methods = three.filter { _, o, _ -> o.id == 11 }.map { u, _, p -> tupleOf(u?.name, p?.method) }
```

```sql
SELECT t0."name", t2."method"
FROM "users" t0
RIGHT JOIN "orders" t1 ON (t0."id" = t1."user_id")
LEFT JOIN "payments" t2 ON (t1."id" = t2."order_id")
WHERE (t1."id" = ?)
```

```text
参数：[11]
结果：[Tuple2(first=Ada, second=null)]
```

## 12 · 可空参数的相等比较

可空变量用 `IS NOT DISTINCT FROM`，值为 null 时显式转换占位符类型，避免 PostgreSQL 无法确定参数类型。直接写 `it.nick == null` 则生成 `IS NULL`。

```kotlin
val nick: String? = null
val noNick = from<User>().filter { it.nick == nick }.sortBy { it.id }.map { it.name }
```

```sql
SELECT t0."name"
FROM "users" t0
WHERE (t0."nick" IS NOT DISTINCT FROM CAST(? AS TEXT))
ORDER BY t0."id" ASC
```

```text
参数：[null]
结果：[Bob, Cai]
```

## 13 · 把外部输入作为参数绑定

字符串的内容不进入 SQL 文本，JDBC 通过 `PreparedStatement` 绑定它。

```kotlin
val input = "Ada' OR 1=1 --"
val literal = from<User>().filter { it.name == input }.map { it.id }
```

```sql
SELECT t0."id"
FROM "users" t0
WHERE (t0."name" = ?)
```

```text
参数：[Ada' OR 1=1 --]
结果：[]
```

## 14 · 复用 inline 查询和谓词

`olderThan` 是行表达式，需要展开函数体；返回查询的 `allUsers` 则不要求内联，也可以像用例 08 的 `activeUsers()` 一样用普通函数。插件会自动抑制这两个函数的 `NOTHING_TO_INLINE` 编译警告。

```kotlin
private inline fun allUsers() = from<User>()

private inline fun olderThan(u: User, age: Int) = u.age > age

val inlineQuery = allUsers().filter { olderThan(it, 30) }.sortBy { it.id }.map { it.name }
```

```sql
SELECT t0."name"
FROM "users" t0
WHERE (t0."age" > ?)
ORDER BY t0."id" ASC
```

```text
参数：[30]
结果：[Ada, Cai]
```

## 15 · 多分支条件和跳过首行

查询 lambda 内的 `when` 变为 CASE。SQLite 要求 OFFSET 前有 LIMIT，而 PostgreSQL 拒绝负的 LIMIT。单独 `drop` 使用有符号 64 位整数上限兼容两者。

```kotlin
val tier = from<Order>().sortBy { it.id }.map { o ->
    when (o.amount / 10) {
        4 -> "medium"
        8, 9 -> "high"
        else -> "low"
    }
}.drop(1)
```

```sql
SELECT CASE WHEN ((t0."amount" / ?) = ?) THEN ? WHEN (((t0."amount" / ?) = ?) OR ((t0."amount" / ?) = ?)) THEN ? ELSE ? END
FROM "orders" t0
ORDER BY t0."id" ASC
LIMIT 9223372036854775807 OFFSET ?
```

```text
参数：[10, 4, medium, 10, 8, 10, 9, high, low, 1]
结果：[high, low, high]
```

## 16 · 相关子查询：每个用户的最新订单

普通的非聚合标量子查询需显式 `take(1)`。没有匹配行时，`asExpr()` 的类型和结果都允许空值。

```kotlin
val latest = from<User>().sortBy { it.id }.map { u ->
    from<Order>().filter { o -> o.userId == u.id }
        .sortBy { it.id.desc() }.map { it.id }.take(1).asExpr()
}
```

```sql
SELECT (
  SELECT t1."id"
  FROM "orders" t1
  WHERE (t1."user_id" = t0."id")
  ORDER BY t1."id" DESC
  LIMIT ?
)
FROM "users" t0
ORDER BY t0."id" ASC
```

```text
参数：[1]
结果：[11, 12, 13, null]
```

## 17 · 前缀匹配和去重

`%` 是 LIKE 通配符；此处输入的前缀与 `%` 都通过参数传递。`distinct()` 作用于整个投影。

```kotlin
val prefix = "A"
val names = from<User>().join<Order>().on { u, o -> u.id == o.userId }
    .filter { u, _ -> u.name like "$prefix%" }
    .map { u, _ -> u.name }.distinct()
```

```sql
SELECT DISTINCT t0."name"
FROM "users" t0
INNER JOIN "orders" t1 ON (t0."id" = t1."user_id")
WHERE (t0."name" LIKE (? || ?))
```

```text
参数：[A, %]
结果：[Ada]
```

## 18 · 字符串比较和集合排除

字符串的排序规则取决于数据库。`!in` 翻译为对 IN 取反。

```kotlin
val after = from<User>().filter { it.name >= "C" && it.id !in listOf(4) }.map { it.name }
```

```sql
SELECT t0."name"
FROM "users" t0
WHERE ((t0."name" >= ?) AND (NOT (t0."id" IN (?))))
```

```text
参数：[C, 4]
结果：[Cai]
```

## 19 · 嵌套扩展谓词与单表实体读取

基础查询可在顶层定义，随后多处派生。`db.fetch(query)` 可直接读取 `List<User>`；下方展示带排序的 `db.fetch(ordered)`。`query` 本身不会被追加排序。

```kotlin
inline fun User.isAdult() = age >= 18
inline fun User.isValid() = isAdult() && active

val query = from<User>().filter { it.isValid() }
val ordered = query.sortBy { it.id }
```

```sql
SELECT t0.*
FROM "users" t0
WHERE ((t0."age" >= ?) AND t0."active")
ORDER BY t0."id" ASC
```

```text
参数：[18]
结果：[User(id=1, name=Ada, age=32, active=true, nick=A), User(id=2, name=Bob, age=19, active=true, nick=null)]
```
