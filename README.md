# sqala-kotlin · Kotlin SQL DSL

直接用 `from<User>().filter { it.isValid() }` 构造查询，保存、传递或继续组合，最后交给 `db.fetch(query)` 执行。**不需要 `compile` 包装，也不需要先拿到数据库连接。** Kotlin 2.5.0 K2 插件识别查询子句，普通 Kotlin 集合方法不受影响。

**[查询设计：AST 与 Query Plan](docs/architecture.md)** · [19 组 SQL ↔ DSL 对照](SQL示例.md) · [查询定义](examples/src/main/kotlin/demo/UserQueries.kt) · [执行与断言](examples/src/main/kotlin/demo/Main.kt) · [表模型与数据](examples/src/main/kotlin/demo/Database.kt)

## 定义一次，按需执行

```kotlin
import sqala.*

@Table("users")
data class User(val id: Int, val name: String, val age: Int, val active: Boolean, val nick: String?)

fun User.isAdult() = age >= 18
fun User.isValid() = isAdult() && active

val query = from<User>().filter { it.isValid() }
val names = query.sortBy { it.id }.map { it.name }
val bound = query.render()  // 仅查看 SQL 和参数
```

```sql
SELECT t0.* FROM "users" t0 WHERE ((t0."age" >= ?) AND t0."active")
-- params = [18]
```

执行代码可以放在另一个文件或模块中，`db` 是调用方持有的 JDBC `Connection`。

```kotlin
import java.sql.Connection
import sqala.jdbc.fetch

fun loadUsers(db: Connection): List<User> = db.fetch(query)
fun loadNames(db: Connection): List<String> = db.fetch(names)
```

查询不持有连接或结果集。`db.fetch` 每次都会绑定参数并执行，只关闭本次的 statement 和结果集，不关闭连接、不提交事务。`filter`、`map` 等操作返回新查询，不会修改 `query`。外部参数在**构造查询时**取值，需要每次变更的条件适合放进普通函数。

```kotlin
fun search(minAge: Int?): Query<String> {
    val selected = if (minAge == null) query else query.filter { it.age >= minAge }
    return selected.sortBy { it.id }.map { it.name }
}
```

查询外层的 `if` / `when` 是普通 Kotlin 分支，决定是否添加条件；行表达式里的 `if` / `when` 则翻译成 SQL `CASE`。查询和行表达式都能用普通函数复用，不需要 `inline` 或额外注解。上面的 `isValid()` 在查询里展开为 SQL，在 `users.filter { it.isValid() }` 这样的 Kotlin 集合操作中仍按原函数执行。

### 复用查询与相关子查询

可以先定义不依赖外层行的查询，在使用处补上关联条件：

```kotlin
val orders = from<Order>().filter { it.amount >= 40 }
val counts = query.sortBy { it.id }.map { u ->
    orders.filter { o -> o.userId == u.id }.map { count() }.asExpr()
}
```

这里的 `o.userId` 指向本层，`u.id` 指向上层。构造查询时只记录相对层级和表位置。不能把 `u.id` 当成已经读出的 Kotlin 值传给普通查询工厂：构造时还没有用户行。

`query.render()` 和 `db.fetch(query)` 都先将整棵 AST 检查为 `QueryPlan<T>`，再分配表别名和参数位置。也可以用 `query.plan()` 单独检查查询，不生成 SQL、不连接数据库。

如果在外层投影前加上 `groupBy { it.age }`，同一年龄可能对应多个用户，投影里的子查询不能再任取一个 `u.id`。改为按 `it.id` 分组则合法。外层 `filter` 对应分组前的 WHERE，其中的相关子查询仍可访问原始行。

### 只能在查询中使用的函数

`@CompileTimeOnly` 表示调用必须由插件翻译，不能作为普通 Kotlin 函数执行。可以保存翻译后的查询，但不能保存 DSL 函数引用：

```kotlin
val grouped = from<User>().groupBy { it.age + 1 }   // 可以稍后再 map
val sizes = grouped.map { tupleOf(it.age + 1, count()) }
val n = count()                      // 错误：count 只能用在 SQL 表达式里
val bad = query.filter { count() > 0 } // 错误：filter 中不能聚合
val filter = query::filter           // 错误：必须直接调用 filter
```

普通行表达式不需要加注解。若想把可复用的顶层标量函数限定在查询内，可以显式标记 `@CompileTimeOnly`。`@ScalarFunction` 和 `@AggFunction` 声明的函数已由插件按 SQL 专用函数检查。

### 编译时指出哪一列不合法

```kotlin
val grouped = from<User>().groupBy { it.age }
val bad = grouped.map { tupleOf(it.name, count()) }
//                                 ^ sqala: Column name in map must appear in groupBy or be used in an aggregate
val good = grouped.map { tupleOf(it.age, count()) }
```

同一组里不一定只有一个 `name`。要统计各年龄人数，投影 `age`；要统计每个年龄、姓名组合的人数，改用 `groupBy { tupleOf(it.age, it.name) }`。`distinct()` 只对投影去重，不能代替分组。PostgreSQL 还要求 `distinct()` 查询中的排序表达式出现在投影中。

插件对本次编译可见的查询做跨子句检查，包括 `val`、简单查询函数、分支和关联子查询。标量子查询必须用 `map` 选一列，并用 `take(1)` 等保证至多一行，或使用无分组的聚合投影。无法静态确定的组合仍由 `plan()` 在 JDBC 准备语句前检查。[完整规则与适用范围](docs/architecture.md#5-语义分析的边界)。

## 运行

Gradle Wrapper 9.6.1，实测 JDK 25。首次运行需要下载 Gradle 和 Maven Central 依赖。示例使用内存 SQLite。测试还会下载当前平台的 PostgreSQL 18.7 二进制文件，以普通用户启动临时实例，用完即关闭；不需要已有数据库服务。

```bash
./gradlew -q :examples:run   # 打印 SQL、绑定参数和结果，并校验返回值
./gradlew :examples:checkDiagnostics  # 核对编译负例的文件、行、列及错误消息
./gradlew clean check        # SQLite、PostgreSQL、IR 验证及编译负例
```

## 模块与职责

| 模块 | 职责 |
| --- | --- |
| [semantics](semantics/src/main/kotlin/sqala) | 编译插件和运行时共同使用的 SQL AST 和语义规则源码。 |
| [runtime](runtime/src/main/kotlin/sqala) | 类型化查询、不可变 SQL AST、查询计划验证、参数化渲染、与驱动无关的 `Row`。不依赖 JDBC。 |
| [plugin](plugin/src/main/kotlin/sqala/plugin) | 根据解析后的函数声明识别 `from`、`on`、`filter`、`groupBy`、`having`、`sortBy`、`map`，生成 AST 构造代码和行解码器。 |
| [jdbc](jdbc/src/main/kotlin/sqala/jdbc/Jdbc.kt) | 提供 `Connection.fetch(query)`、预编译语句、参数绑定和 JDBC 行访问。 |
| [examples](examples/build.gradle.kts) | 通过 `kotlinCompilerPluginClasspathMain` 加载插件，依赖 `:jdbc` 和 SQLite 驱动。 |

构造查询的模块依赖 `:runtime`，并像示例一样加载插件。只执行已有查询的模块只需依赖 `:jdbc` 和所用驱动。若 `from` 等调用提示缺少插件，请检查该模块的插件配置并重新同步 Gradle，不要用 `@OptIn` 绕过提示。

## 与[原始设计](kotlin查询库设计.md)的差异和限制

- **读取结果**：单表 `SELECT *` 支持非泛型、主构造器可访问且参数均为基础标量的 data class，按列名读取，支持 `@Table`、`@Column`。显式投影可嵌套 `tupleOf` 和提供全部参数的 data class，按 SELECT 列序还原，不用反射。多表查询请先 `map`，或使用 `db.fetch(query) { rs -> ... }` 手动读取。
- **组合能力**：支持一至三表、`Tuple2/3`。左右连接在 `on` 之后传播可空类型。`map` 后可接 `distinct`、`take`、`drop`。相关子查询通过层级与表位置绑定别名。
- **行表达式**：每个 lambda 限单表达式，支持算术、比较、逻辑、`in`、区间、空值判断、`?.字段`、`?:`、插值、`@ScalarFunction` 和 `@AggFunction`。
- **复用行表达式**：使用同一模块内的顶层、非泛型、单表达式函数，返回标量。支持跨文件和嵌套调用，不展开其他模块或依赖 JAR 中的函数体。实参可传整行、直接列、常量或变量。递归和副作用不受支持；需要执行的 Kotlin 计算请先存入 `val` 再传入。封装了 `sum`、`lower` 等 SQL 专用函数的片段只能在 SQL 表达式中调用。
- **检查**：IntelliJ IDEA 2026.3（构建号 263）加载插件后可直接提示 [DSL 越界调用](examples/src/invalidFir/CompileTimeOnly.kt)。[片段展开与跨子句检查](examples/src/invalid/Invalid.kt) 仍在编译时完成。编译器不连接数据库，不验证实际表结构、自定义函数签名、数据约束或数值溢出。
- **方言与版本**：使用 PostgreSQL 和 SQLite 验证，SQL 的 NULL、排序和数值语义以数据库为准。暂未实现窗口函数、`ALL/ANY`、`?.let`、`as?`、CTE、集合运算及写操作。插件依赖 Kotlin 2.5.0 内部 API，升级需复测。
