# kotlin查询库设计

## 简介

设想是使用kotlin 2.5.0 kcp生成查询编译器，dsl形式大概为：

```kotlin
data class A(val x: Int, val y: String)

val query: Query<A> = from<A>().filter { a -> a.x > 1 }
```

查询构建的Query.filter等方法都是类型占位方法，运行时实现仅返回一个运行时异常。

Query的定义大概为：

```kotlin
class Query<T>(val ast: SqlQuery)
```

然后提供一个编译方法比如：

```kotlin
compile(
    from<A>().filter { a -> a.x > 1 }
)
```

使用kcp将compile内部代码编译成**运行时**对于Query的构造代码，把查询链构造成其中的ast字段。

## 查询复用和动态构建

在scala3里理论上可以这样复用查询片段：

```scala
inline def cond(a: A, x: Int) = a.x > x

compile(
    from[A].filter(a => cond(a, 1))
)
```

或是复用查询：

```scala
inline def baseQuery = from[A]

compile(
    baseQuery.filter(a => a.x > 1)
)
```

使用inline def存储查询片段，在最终compile方法里展开。

kotlin的kcp能不能处理类似的机制需要探索。

对于动态构建，compile里应支持if when val定义等控制流，比如对应的scala3代码

```scala
compile(
    val baseQuery = from[A]
    if true then baseQuery.filter(a => a.x > 1) else baseQuery
)
```

在每个控制流的每个分支，都把之前的查询片段内联进去重新编译一次查询，最终生成的运行时代码的大概结构为：

```scala
if true then Query(...) else Query(...)
```

kotlin的kcp能不能处理类似的机制同样需要探索。

## 表连接和类型推导

Query可以有子类型，比如：

```kotlin
class SelectQuery1<A>(...) : Query<A>()
```

然后由于kotlin标准库没有元组，我们需要在库里内置一套Tuple1-22，并提供对应的重载tupleOf工具方法。

对于.join：

```kotlin
from<A>().join<B>().on { a, b -> ... }
```

返回类型为SelectQuery2<A, B>。

这个类型的定义为：

```kotlin
class SelectQuery2<A, B>(...) : Query<Tuple2<A, B>>()
```

对于外连接，我们知道，数据库会产生额外的空值，所以比如：

```kotlin
from<A>().leftJoin<B>().on { a, b -> ... }
```

理论上类型应返回SelectQuery2<A, B?>。

把右侧连接表置为可空。

```kotlin
from<A>().rightJoin<B>().on { a, b -> ... }.leftJoin<C>().on { a, b, c -> ...}
```

理论上应返回SelectQuery2<A?, B, C?>。

也就是说，由于kotlin没有scala3那样的递归元组类型推导能力，需要内置SelectQuery1-22，并正确处理其中的外连接类型关系。

## 查询投影

上文中的外连接类型，不仅是为了类型安全构造查询使用，更是可以指导反序列化代码生成。因此比如SelectQuery2<A, B>，经由数据库查询后，反序列化结果应为Tuple2<A, B>。

我们也可以显示使用.map投影：

```kotlin
from<A>().map { a -> a.x }
```

投影理论上应支持：表达式，tupleOf，类型构造器，以及三者的递归嵌套形式，并在生成sql时，把查询列平铺为select列表，并支持生成递归构造的反序列化代码。

```kotlin
from<A>().map { a -> tupleOf(a.x + 1, a.y) }

data class DTO(val x: Int, val y: String)
from<A>().map { a -> DTO(a.x + 1, a.y) }
```

## 排序

支持几个方法.asc()，.desc()，.ascNullsFirst()等等，作为排序规范，这些方法依然是编译期类型占位，对于T.asc()，返回类型依然是T即可。

```kotlin
from<A>().sortBy { a -> a.x.desc() }.sortBy { a -> tupleOf(a.y, a.x.desc()) }
```

纯表达式，没有排序规范的翻译成ASC，然后支持tupleOf的排序规范元组，多次链式调用.sortBy直接向后追加排序。

## 表达式翻译

插件需要把lambda内部的表达式翻译成sql表达式。

表达式翻译初版可以支持：
字段选取，
二元运算，
一元运算，
字面量，
if和when翻译成sql的case when，
in List翻译成sql in，
in a..b翻译成sql between，
字符串插值器翻译成sql ||运算，
?:翻译成coalesce，
as?安全类型转换翻译成sql cast（因为sql转换可能返回null，因此不应支持as），
函数调用翻译成其他的sql函数调用。

其他不识别的表达式（比如引入外部的变量标识符），如果类型上符合能转换到sql的类型，则转成运行时求值的sql值表达式；否则在编译期报错。

由于我们把外连接置为可空类型，所以理论上也需要支持?.选取字段，以及?.let的嵌套调用形式的翻译。

kotlin的==永远返回Boolean，因此需要在==和!=上做一个机制，如果==和!=的表达式最终生成的类型为Boolean，而不是Boolean?（这种情况会在?.let { it == x }出现），并且比较两侧的操作数任意一侧的类型可空，则需要翻译成IS [NOT] DISTINCT FROM，不要处理成=和<>。

类似的，== true 和 == false，要翻译成IS TRUE和IS FALSE；== null要翻译成IS NULL。

in空列表翻译成1 = 0（不要直译成false，因为可能会在分组上产生GROUP BY FALSE这样的非法查询）。

对于函数调用，设想上提供注解ScalarFunction，AggFunction，WindowFunction。

比如：

```kotlin
@ScalarFunction(name = "FLOOR")
fun <T: Number?> floor(x: T): T = 运行时异常
```

这样带有注解的方法调用可以直接识别成sql函数。

对于窗口函数，调用规范大概类似：

```kotlin
rank().over()

rank().over(partitionBy(a.x).sortBy(a.y).rowsBetween(1.preceding(), currentRow()))
```

## 支持的子句

初版暂时可以支持from，join，on，filter，map，sortBy，groupBy，having，take，drop等。可以先不支持cte，union等查询。

## 子查询

子查询支持in子查询（在Query上加方法contains），

all any子查询（只能出现在比较右侧），

表达式子查询（需要提供Query<T>.asExpr()，返回T?，因为sql里不返回行的子查询作为表达式会得到NULL）。

生成sql时，子查询的表下标应该在外层查询基础上+1，因为有相关子查询的存在，整个查询的表别名不能重复，因此也需要在compile方法里维护整个查询的lambda参数和sql表下标的关系，避免生成sql错误。

## 语义分析

使用FIR插件做语义分析，比如检查：

filter中不能包含聚合函数，
聚合函数不能嵌套，
map中的列没有在分组列中也没有在查询中，
作为表达式的子查询返回多行。

编译期需要处理表达式元数据，比如查询所在的层级（子查询+1），从dsl里推导出的查询基数，表达式的聚合窗口信息。

做map中的列没有在分组列中也没有在查询中这种检测的时候需要对表达式进行归一化，再递归比较，因为groupBy方法里和map里的lambda参数名可能不相同。

并且这个检查不用做交换律检测，因为pg等数据库不支持。

然后在编译期报错，并把错误红线指向对应的子句或表达式位置。

文案可以参考pg，但把pg报错文案中的GROUP BY等风格的子句名改成实际的kotlin方法名并用反引号包裹。