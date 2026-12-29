# sqala-kotlin 查询设计：可组合的 AST 与验证后的 Query Plan

**决策：构造查询时只记录当前子句能确定的信息，完整查询的合法性由运行时统一检查。** 不要求用户写 `compile { ... }`，也不依赖插件追踪每个变量、函数或条件分支的来源。

本文是当前实现的设计基线。[早期设想](../kotlin查询库设计.md)保留最初的问题与候选语法；具体用法见 [SQL 与 DSL 对照](../SQL示例.md)。

## 1. 从一条可复用的查询开始

以下代码使用 [示例表模型](../examples/src/main/kotlin/demo/Database.kt)。定义查询的文件只需依赖 `runtime` 并启用编译器插件，不需要数据库连接。

```kotlin
import sqala.*

inline fun User.isAdult() = age >= 18
inline fun User.isValid() = isAdult() && active

val query = from<User>().filter { it.isValid() }
val older = query.filter { it.age > 30 }
val orders = from<Order>().filter { it.amount >= 40 }

val counts: Query<Long?> = older.map { u ->
    orders.filter { o -> o.userId == u.id }
        .map { count() }
        .asExpr()
}
```

执行端使用 `import sqala.jdbc.fetch`。`db` 是调用方管理的 JDBC `Connection`。

```kotlin
val users: List<User> = db.fetch(query)    // Ada、Bob，顺序未指定
val result: List<Long?> = db.fetch(counts) // [2]：Ada 有两笔符合条件的订单
```

`older` 不会修改 `query`，关联条件也不会写回 `orders`。如果要根据请求选择条件，可以直接写 `if (minAge == null) query else query.filter { it.age >= minAge }`。这个 `if` 决定构造哪棵树；行表达式里的 `if` 则生成 SQL `CASE`。

## 2. 查询的生命周期

```text
Kotlin 源码
  │ K2 IR 插件：识别 DSL 声明、翻译行表达式、生成解码器
  ▼
普通 Kotlin 构造代码 ── 执行 val、函数和分支 ──► Query<T> / SqlQuery AST
                                                  │ 完整语义检查
                                                  ▼
                                            QueryPlan<T>
                                                  │ 分配别名、按 SQL 顺序绑定参数
                                                  ▼
                                        BoundSql(sql, params)
                                                  │ 仅 db.fetch 访问数据库
                                                  ▼
                                               List<T>
```

| 对象 | 已经确定 | 尚未确定或不负责 |
| --- | --- | --- |
| `Query<T>` | 当前子句、相对字段引用、已捕获的参数值、可用的行解码器 | 后续子句、嵌入位置、整棵树是否合法 |
| `QueryPlan<T>` | 完整树通过当前规则的检查，保留结果解码信息 | 不持有连接或预编译语句，不是数据库优化器的物理执行计划 |
| `BoundSql` | SQL 文本、占位符对应的参数列表 | 不执行 SQL，不负责把行恢复成 `T` |

`query.render()` 和 `db.fetch(query)` 都先创建计划，不能绕过完整检查。适配器可用 `query.plan()` 取得计划；业务代码不必显式调用它。只有 `fetch` 会准备语句。每次渲染都使用独立的别名计数器和参数列表。

## 3. 编译期只处理局部可知的事实

插件按解析后的声明识别 `sqala.from` 和查询类型上的 `filter`、`map`、`on` 等方法，不匹配普通集合上的同名调用。以 `older` 为例，插件生成的代码等价于下面的运行时调用：

```kotlin
val older = sqlSelect1(query, "filter",
    sqlOp(">", sqlField(0, 0, "age"), sqlParam(30)))
```

插件只需要知道 `it` 是当前子句的第一个表参数。`query` 可以来自另一个文件、普通函数或运行时分支，插件不需要还原它的定义。运行时追加过滤条件并返回新查询，不拼接 SQL 字符串。

- **复用查询**：返回 `SelectQuery1<User>` 的普通函数可以继续追加条件。显式声明为 `Query<User>` 会隐藏 `filter` 等构造方法，适合只读和执行边界。
- **复用行表达式**：`isValid()` 和 `isAdult()` 由插件展开。当前只支持本次编译可见的顶层、非泛型、单表达式 `inline` 函数，实参限常量或变量。
- **区分值与列**：外部 Kotlin 值在构造查询时求值，作为参数绑定；`u.id` 代表尚未读取的列。把它传给普通 Kotlin 工厂 `byId(u.id)` 会在编译期报错，应在可见 `u` 的查询子句中补上关联条件。

## 4. 相关子查询：先记位置，后分配别名

字段用 `Field(levelsUp, slot, name)` 表示。`levelsUp` 是向外跨过的 SELECT 层数，`slot` 是目标层从零开始的表位置。连续调用两次 `filter` 不增加层级；JOIN 增加表位置；进入子查询才增加层级。

| 表达式 | 字段引用 | 在上例中的 SQL |
| --- | --- | --- |
| `o.userId` | `Field(0, 0, "user_id")` | `t1."user_id"` |
| `u.id` | `Field(1, 0, "id")` | `t0."id"` |

单独构造的 `orders` 只包含本层引用。使用它时才添加关联条件，因此换一个外层查询无需改写原来的别名。渲染 `counts` 得到：

```sql
SELECT (
    SELECT COUNT(*) FROM "orders" t1
    WHERE (t1."amount" >= ?) AND (t1."user_id" = t0."id")
)
FROM "users" t0
WHERE ((t0."age" >= ?) AND t0."active") AND (t0."age" > ?)
```

参数是 **`[40, 18, 30]`**，不是构造顺序 `[18, 30, 40]`。渲染器先为外层保留 `t0`，但 SQL 的投影先于外层 WHERE 出现，所以子查询的 `40` 最先绑定。

## 5. 语义分析的边界

| 时间 | 检查内容 | 失败表现 |
| --- | --- | --- |
| Kotlin 类型检查与插件翻译 | 参数类型、外连接可空性、禁止在 `filter` 中聚合、同层嵌套聚合、排序标记误用、行变量逃逸 | 编译诊断，定位到源文件 |
| 构造 AST | `take` / `drop` 非负，记录子查询是 `IN` 还是标量用途 | 非法局部参数立即失败；允许暂时不完整的查询 |
| 生成计划 | 递归检查表的可见性、分组、`having`、子查询列数和标量基数 | `IllegalArgumentException`，在 JDBC 准备语句之前失败 |
| 适配器与数据库 | 解码器可用性、真实表结构、方言和驱动行为 | 适配器或数据库错误 |

**分组反例。** 将 `counts` 的外层换成 `older.groupBy { it.age }.map { u -> ... }`，子查询仍引用 `u.id`。一组可能有多个用户，不能为每组任选一个 ID。构造这棵树不报错，生成计划时拒绝它。改为按 `it.id` 分组则合法。

验证器为每个 SELECT 分开保存输入和输出作用域。`on` 只看得到此前的表和正在连接的表；`filter` 对应分组前的 WHERE。分组后的投影、`having` 和排序只能使用分组键或聚合结果。子查询继承它出现位置的可见性，内层聚合不能解除外层分组约束。

**子查询基数。** `IN` 和 `asExpr()` 都要求投影一列。`IN` 可以返回多行；`asExpr()` 要求至多一行，当前接受 `take(0)`、`take(1)` 或无分组的聚合投影。无行时结果为 `NULL`，所以返回 `T?`。暂不从主键、唯一索引或谓词推断基数。

## 6. 模块与验证入口

| 模块 | 职责与源码 |
| --- | --- |
| `plugin` | [识别 DSL](../plugin/src/main/kotlin/sqala/plugin/Registrar.kt)、[查询和解码器生成](../plugin/src/main/kotlin/sqala/plugin/QueryLowering.kt)、[表达式翻译](../plugin/src/main/kotlin/sqala/plugin/ExpressionLowering.kt)。只在编译构造查询的模块时加载。 |
| `runtime` | [AST](../runtime/src/main/kotlin/sqala/Ast.kt)、[计划](../runtime/src/main/kotlin/sqala/QueryPlan.kt)、[作用域和分组检查](../runtime/src/main/kotlin/sqala/Validation.kt)、[渲染](../runtime/src/main/kotlin/sqala/Render.kt)。不依赖 JDBC。 |
| `jdbc` | [Connection.fetch](../jdbc/src/main/kotlin/sqala/jdbc/Jdbc.kt) 依赖 `runtime`，按顺序绑定参数，关闭 statement 和结果集，不关闭连接或提交事务。 |
| `examples` | [SQLite 集成断言](../examples/src/main/kotlin/demo/Main.kt)和[编译负例](../examples/src/invalid/Invalid.kt)。 |

从仓库根目录运行 `./gradlew clean check`。新增表达式时同时验证 SQL、参数顺序、执行结果及预期失败阶段。查询片段至少应覆盖独立使用、被复用、被嵌入三种场景。

当前基线是 Kotlin 2.5.0 K2 IR 和 SQLite。未来可以用 FIR 提前报告静态可知的跨子句错误，但运行时检查仍须覆盖动态组合。计划缓存、其他方言与数据库元数据推断不属于本次初始化范围。
