@file:Suppress("UNUSED_PARAMETER")

package sqala

/** This declaration must be consumed by the sqala compiler plugin, not invoked at runtime. */
@RequiresOptIn(
    message = "This SQL operation requires the sqala compiler plugin. Enable it in the module building the query.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION)
annotation class CompileTimeOnly

@Target(AnnotationTarget.CLASS)
annotation class Table(val name: String)

@Target(AnnotationTarget.PROPERTY)
annotation class Column(val name: String)

@Target(AnnotationTarget.FUNCTION)
annotation class ScalarFunction(val name: String)

@Target(AnnotationTarget.FUNCTION)
annotation class AggFunction(val name: String)

data class Tuple2<A, B>(val first: A, val second: B)
data class Tuple3<A, B, C>(val first: A, val second: B, val third: C)

fun <A, B> tupleOf(a: A, b: B) = Tuple2(a, b)
fun <A, B, C> tupleOf(a: A, b: B, c: C) = Tuple3(a, b, c)

@CompileTimeOnly fun sqlOnly(): Nothing =
    error("SQL-only expression: enable the sqala compiler plugin and use it inside a query clause")

@CompileTimeOnly fun <A : Any> from(): SelectQuery1<A> = sqlOnly()

sealed class Query<T>(val ast: SqlQuery, val decode: ((Row) -> T)? = null) {
    /** Validate the complete tree for an adapter, without accessing a database. */
    fun plan(): QueryPlan<T> = QueryPlan(ast, decode)
    fun render(): BoundSql = plan().render()
    fun distinct(): Query<T> = Projected(ast.copy(distinct = true), decode)
    fun take(n: Int): Query<T> {
        require(n >= 0)
        return Projected(ast.copy(limit = n), decode)
    }
    fun drop(n: Int): Query<T> {
        require(n >= 0)
        return Projected(ast.copy(offset = n), decode)
    }
    @CompileTimeOnly operator fun contains(value: T): Boolean = sqlOnly()
    @CompileTimeOnly fun asExpr(): T? = sqlOnly()
}

internal class Projected<T>(ast: SqlQuery, decode: ((Row) -> T)?) : Query<T>(ast, decode)

class SelectQuery1<A> internal constructor(ast: SqlQuery, decode: ((Row) -> A)?) : Query<A>(ast, decode) {
    @CompileTimeOnly fun filter(f: (A) -> Boolean): SelectQuery1<A> = sqlOnly()
    @CompileTimeOnly fun groupBy(f: (A) -> Any?): SelectQuery1<A> = sqlOnly()
    @CompileTimeOnly fun having(f: (A) -> Boolean): SelectQuery1<A> = sqlOnly()
    @CompileTimeOnly fun sortBy(f: (A) -> Any?): SelectQuery1<A> = sqlOnly()
    @CompileTimeOnly fun <T> map(f: (A) -> T): Query<T> = sqlOnly()
    @CompileTimeOnly fun <B : Any> join(): Join2<A, B, A, B> = sqlOnly()
    @CompileTimeOnly fun <B : Any> leftJoin(): Join2<A, B, A, B?> = sqlOnly()
    @CompileTimeOnly fun <B : Any> rightJoin(): Join2<A, B, A?, B> = sqlOnly()
}

class Join2<A, B, X, Y> private constructor() {
    @CompileTimeOnly fun on(f: (A, B) -> Boolean): SelectQuery2<X, Y> = sqlOnly()
}

class SelectQuery2<A, B> internal constructor(ast: SqlQuery) : Query<Tuple2<A, B>>(ast) {
    @CompileTimeOnly fun filter(f: (A, B) -> Boolean): SelectQuery2<A, B> = sqlOnly()
    @CompileTimeOnly fun groupBy(f: (A, B) -> Any?): SelectQuery2<A, B> = sqlOnly()
    @CompileTimeOnly fun having(f: (A, B) -> Boolean): SelectQuery2<A, B> = sqlOnly()
    @CompileTimeOnly fun sortBy(f: (A, B) -> Any?): SelectQuery2<A, B> = sqlOnly()
    @CompileTimeOnly fun <T> map(f: (A, B) -> T): Query<T> = sqlOnly()
    @CompileTimeOnly fun <C : Any> join(): Join3<A, B, C, A, B, C> = sqlOnly()
    @CompileTimeOnly fun <C : Any> leftJoin(): Join3<A, B, C, A, B, C?> = sqlOnly()
    @CompileTimeOnly fun <C : Any> rightJoin(): Join3<A, B, C, A?, B?, C> = sqlOnly()
}

class Join3<A, B, C, X, Y, Z> private constructor() {
    @CompileTimeOnly fun on(f: (A, B, C) -> Boolean): SelectQuery3<X, Y, Z> = sqlOnly()
}

class SelectQuery3<A, B, C> internal constructor(ast: SqlQuery) : Query<Tuple3<A, B, C>>(ast) {
    @CompileTimeOnly fun filter(f: (A, B, C) -> Boolean): SelectQuery3<A, B, C> = sqlOnly()
    @CompileTimeOnly fun groupBy(f: (A, B, C) -> Any?): SelectQuery3<A, B, C> = sqlOnly()
    @CompileTimeOnly fun having(f: (A, B, C) -> Boolean): SelectQuery3<A, B, C> = sqlOnly()
    @CompileTimeOnly fun sortBy(f: (A, B, C) -> Any?): SelectQuery3<A, B, C> = sqlOnly()
    @CompileTimeOnly fun <T> map(f: (A, B, C) -> T): Query<T> = sqlOnly()
}

@CompileTimeOnly fun <T> T.asc(): T = sqlOnly()
@CompileTimeOnly fun <T> T.desc(): T = sqlOnly()
@CompileTimeOnly fun <T> T.ascNullsFirst(): T = sqlOnly()
@CompileTimeOnly fun <T> T.descNullsLast(): T = sqlOnly()
@CompileTimeOnly infix fun String.like(pattern: String): Boolean = sqlOnly()

@CompileTimeOnly @AggFunction("COUNT") fun count(): Long = sqlOnly()
@CompileTimeOnly @AggFunction("COUNT") fun count(value: Any?): Long = sqlOnly()
@CompileTimeOnly @AggFunction("SUM") fun sum(value: Int?): Long? = sqlOnly()
@CompileTimeOnly @AggFunction("AVG") fun avg(value: Number?): Double? = sqlOnly()
@CompileTimeOnly @AggFunction("MAX") fun <T : Comparable<T>> max(value: T?): T? = sqlOnly()
@CompileTimeOnly @AggFunction("MIN") fun <T : Comparable<T>> min(value: T?): T? = sqlOnly()
@CompileTimeOnly @ScalarFunction("LOWER") fun lower(value: String?): String? = sqlOnly()
@CompileTimeOnly @ScalarFunction("UPPER") fun upper(value: String?): String? = sqlOnly()
