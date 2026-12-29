# sqala-kotlin 查询设计：可组合的 AST 与验证后的 Query Plan

**决策：编译时检查可见的查询结构，生成计划时用同一套规则复查最终 AST。** 用户仍然直接组合查询，无需 `compile { ... }`，也无需连接数据库。允许先保存不完整的查询片段，不把不可见的部分当作已经验证。

本文是当前实现的设计基线。[早期设想](../kotlin查询库设计.md)保留最初的问题与候选语法；具体用法见 [SQL 与 DSL 对照](../SQL示例.md)。

## 1. 从一条可复用的查询开始

以下代码使用 [示例表模型](../examples/src/main/kotlin/demo/Database.kt)。定义查询的文件只需依赖 `runtime` 并启用编译器插件，不需要数据库连接。

```kotlin
import sqala.*

fun User.isAdult() = age >= 18
fun User.isValid() = isAdult() && active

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
  │ K2 FIR 插件：检查 SQL 专用函数的使用位置、函数引用和直接嵌套的聚合
  │ K2 IR 插件：翻译子句、生成解码器；再跨子句分析，错误定位到源码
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

## 3. 编译器的前端处理与两次 IR 遍历

[`@CompileTimeOnly`](../runtime/src/main/kotlin/sqala/Dsl.kt) 标记必须由插件翻译的调用，不限制翻译后 `Query` 值的传递。未加载插件时，Kotlin 的 `@RequiresOptIn(ERROR)` 默认拒绝这些调用。插件只为安装了检查器的 FIR 会话启用这一个标记；显式 `@OptIn` 不能代替翻译，也不会关闭插件的检查。

[FIR 检查器](../plugin/src/main/kotlin/sqala/plugin/CompileTimeChecker.kt) 按解析后的声明和所属 lambda 判断调用是否合法。例如 `from<User>()` 可以独立构造查询，`join` 必须紧接 `on`，`count()` 不能出现在普通集合或 SQL 的 `filter` 中。内层 SELECT 独立判断聚合层级。IDE 不强制解析其他文件的函数体；片段展开后是否合法、是否还有 SQL 专用调用落入普通 Kotlin 代码，由 IR 再检查。

[前端插件](../plugin/src/main/kotlin/sqala/plugin/FragmentUsage.kt) 按解析后的声明跟踪查询片段的跨文件调用，包括嵌套调用。普通函数不需要 `inline`。为兼容已有代码，仍会对用作查询片段的 `inline` 函数抑制 `NOTHING_TO_INLINE`，不修改模块警告级别或 IDE 检查。

[行表达式索引](../plugin/src/main/kotlin/sqala/plugin/RowFragments.kt) 在 IR 改写前收集函数体。调用依赖当前行，或封装了 `sum`、`lower` 等 SQL 专用函数时，插件在调用处替换形参并翻译表达式，原函数不变。聚合、分组等检查仍使用调用处的子句和行作用域。仅计算外部参数的普通 Kotlin 调用不会被展开。

跨文件复用需要同时看到定义和调用方。插件会把关联文件登记给 Kotlin 增量编译器。为支持另一个文件**首次**引用已有函数，也会登记含有可跨文件访问、带参数且返回标量的候选函数的文件。因此一次增量构建可能多编译这些文件。

IR 插件按解析后的声明识别 `sqala.from` 和查询类型上的 `filter`、`map`、`on` 等方法，不匹配普通集合上的同名调用。以 `older` 为例，插件生成的代码等价于下面的运行时调用：

```kotlin
val older = sqlSelect1(query, "filter",
    sqlOp(">", sqlField(0, 0, "age"), sqlParam(30, "Int")))
```

第一遍只翻译当前子句，记录生成的 AST 构造调用与原始表达式的对应关系。第二遍在本轮编译的文件全部翻译完后，沿接收者解析查询。它只解释插件自己生成的构造调用和 `Query` 的分页、去重操作，不执行用户的 Kotlin 代码。字段按层级、表位置和列名比较，参数按字面量或稳定符号比较；源码位置单独按节点身份保存，不影响分组键的相等性。

例如 `val g = from<User>().groupBy { it.age }` 是合法片段。`g.map { it.name }` 的错误在 `name` 处；`g.render()` 则提示不要在分组后直接 `SELECT *`。投影、去重、分页、嵌入子查询和 `plan` / `render` / `fetch` 都会触发完整性检查。

分析会跟踪不可变局部变量、可见的属性初始化器、简单单返回值函数及 `if` / `when` 的各个候选查询。递归、可变引用、形参、不可见的函数体或超过 64 个候选形状的组合按未知来源处理，不做任意函数求值或路径可达性证明。动态 `take(n)` 不假定 `n` 是 1。每条实际构造出的查询仍必须通过 `QueryPlan`。

- **复用查询**：返回 `SelectQuery1<User>` 的普通函数可以继续追加条件。显式声明为 `Query<User>` 会隐藏 `filter` 等构造方法，适合只读和执行边界。
- **复用行表达式**：同一模块的顶层、非泛型函数可以跨文件复用，函数体必须是能翻译为 SQL 的单个标量表达式。实参限整行、直接列、常量或变量，避免重复执行传入的计算。递归或无法翻译的调用会在编译期报错；子查询直接写在查询 lambda 中。插件不从其他模块或依赖 JAR 中还原函数体。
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
| 跨子句分析 | 可见的分组键、聚合和裸列混用、关联列、`DISTINCT` 排序、子查询形状、静态分页参数 | 编译错误，附文件、行、列和相关子句 |
| 构造 AST | `take` / `drop` 非负，记录子查询是 `IN` 还是标量用途 | 非法局部参数立即失败；允许暂时不完整的查询 |
| 生成计划 | 递归检查表的可见性、分组、`having`、子查询列数和标量基数 | `IllegalArgumentException`，在 JDBC 准备语句之前失败 |
| 适配器与数据库 | 解码器可用性、真实表结构、方言和驱动行为 | 适配器或数据库错误 |

**分组反例。** 将 `counts` 的外层换成 `older.groupBy { it.age }.map { u -> ... }`，子查询仍引用 `u.id`。一组可能有多个用户，不能为每组任选一个 ID。编译器在内层 `filter` 的 `u.id` 处报错：`Column id in filter must appear in outer groupBy or be used in an aggregate`。若分组键来自不可见的函数参数，则由计划检查拒绝。改为按 `it.id` 分组则合法。

验证器为每个 SELECT 分开保存输入和输出作用域。`on` 只看得到此前的表和正在连接的表；`filter` 对应分组前的 WHERE。分组后的投影、`having` 和排序只能使用分组键或聚合结果。子查询继承它出现位置的可见性，内层聚合不能解除外层分组约束。

同一层的 `map`、`having` 或 `sortBy` 存在聚合时，即使没有显式 `groupBy`，也不能在聚合外随意引用本层列。为兼容 SQLite，无分组时不要只在 `having` 或排序中写聚合而投影常量。只引用外层列的聚合会被 PostgreSQL 归到外层，DSL 拒绝这种容易误读的写法；可以用内层 `filter` 关联，再聚合内层列。`distinct()` 不改变分组约束，且排序键去掉方向后必须在投影中。

**带参数的分组键。** `groupBy { it.age / 10 }.map { tupleOf(it.age / 10, count()) }` 渲染为 `SELECT (t0."age" / ?), COUNT(*) ... GROUP BY 1`。若把 `?` 重复打印，PostgreSQL 会把它们当作不同参数，即使绑定值相同。完整投影的键可用 SELECT 列序号复用；带参数的组合键若在 `having` 等位置重复，不能靠列序号复用，检查器会提示。普通字段和无参数组合键无需此处理。

**子查询基数。** `IN` 和 `asExpr()` 都要求投影一列。`IN` 可以返回多行；`asExpr()` 要求至多一行，当前接受 `take(0)`、`take(1)` 或无分组的聚合投影。无行时结果为 `NULL`，所以返回 `T?`。暂不从主键、唯一索引或谓词推断基数。

## 6. 模块与验证入口

| 模块 | 职责与源码 |
| --- | --- |
| `semantics` | [SQL 树与子句组合](../semantics/src/main/kotlin/sqala/SqlQuery.kt)、[语义检查](../semantics/src/main/kotlin/sqala/Validation.kt)。源码同时编进插件和运行时，插件仍可单 JAR 加载。 |
| `plugin` | [识别 DSL](../plugin/src/main/kotlin/sqala/plugin/Registrar.kt)、[查询和解码器生成](../plugin/src/main/kotlin/sqala/plugin/QueryLowering.kt)、[表达式翻译](../plugin/src/main/kotlin/sqala/plugin/ExpressionLowering.kt)、[静态分析与源码定位](../plugin/src/main/kotlin/sqala/plugin/QueryAnalysis.kt)。只在编译构造查询的模块时加载。 |
| `runtime` | [AST](../runtime/src/main/kotlin/sqala/Ast.kt)、[计划](../runtime/src/main/kotlin/sqala/QueryPlan.kt)、[渲染](../runtime/src/main/kotlin/sqala/Render.kt)。不依赖 JDBC。 |
| `jdbc` | [Connection.fetch](../jdbc/src/main/kotlin/sqala/jdbc/Jdbc.kt) 依赖 `runtime`，按顺序绑定参数，关闭 statement 和结果集，不关闭连接或提交事务。 |
| `examples` | [SQLite 示例](../examples/src/main/kotlin/demo/Main.kt)和[嵌入式 PostgreSQL](../examples/src/test/kotlin/demo/PostgresTest.kt)运行同一组[语义回归](../examples/src/main/kotlin/demo/Semantics.kt)；分别编译[无插件](../examples/src/withoutPlugin/MissingPlugin.kt)、[FIR](../examples/src/invalidFir/CompileTimeOnly.kt) 和 [IR](../examples/src/invalid/Invalid.kt) 负例，逐条核对诊断位置与消息。 |

从仓库根目录运行 `./gradlew clean check`。新增表达式时同时验证 SQL、参数顺序、执行结果及预期失败阶段。查询片段至少应覆盖独立使用、被复用、被嵌入三种场景。

当前基线是 Kotlin 2.5.0 K2、PostgreSQL 18.7 和 SQLite。插件 JAR 声明兼容 IntelliJ IDEA 2026.3（构建号 263），该版本可在编辑器中显示 FIR 诊断；其他版本未验证。检查不读取数据库元数据，假定表映射、空值约束和注解声明的 SQL 函数签名正确，不能排除数据相关错误（如溢出、动态除零）或驱动差异。
