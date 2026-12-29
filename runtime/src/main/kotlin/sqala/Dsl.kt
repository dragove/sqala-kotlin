@file:Suppress("UNUSED_PARAMETER")

package sqala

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

fun sqlOnly(): Nothing =
    error("SQL-only expression: enable the sqala compiler plugin and use it inside a query clause")

fun <A : Any> from(): SelectQuery1<A> = sqlOnly()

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
    operator fun contains(value: T): Boolean = sqlOnly()
    fun asExpr(): T? = sqlOnly()
}

internal class Projected<T>(ast: SqlQuery, decode: ((Row) -> T)?) : Query<T>(ast, decode)

class SelectQuery1<A> internal constructor(ast: SqlQuery, decode: ((Row) -> A)?) : Query<A>(ast, decode) {
    fun filter(f: (A) -> Boolean): SelectQuery1<A> = sqlOnly()
    fun groupBy(f: (A) -> Any?): SelectQuery1<A> = sqlOnly()
    fun having(f: (A) -> Boolean): SelectQuery1<A> = sqlOnly()
    fun sortBy(f: (A) -> Any?): SelectQuery1<A> = sqlOnly()
    fun <T> map(f: (A) -> T): Query<T> = sqlOnly()
    fun <B : Any> join(): Join2<A, B, A, B> = sqlOnly()
    fun <B : Any> leftJoin(): Join2<A, B, A, B?> = sqlOnly()
    fun <B : Any> rightJoin(): Join2<A, B, A?, B> = sqlOnly()
}

class Join2<A, B, X, Y> private constructor() {
    fun on(f: (A, B) -> Boolean): SelectQuery2<X, Y> = sqlOnly()
}

class SelectQuery2<A, B> internal constructor(ast: SqlQuery) : Query<Tuple2<A, B>>(ast) {
    fun filter(f: (A, B) -> Boolean): SelectQuery2<A, B> = sqlOnly()
    fun groupBy(f: (A, B) -> Any?): SelectQuery2<A, B> = sqlOnly()
    fun having(f: (A, B) -> Boolean): SelectQuery2<A, B> = sqlOnly()
    fun sortBy(f: (A, B) -> Any?): SelectQuery2<A, B> = sqlOnly()
    fun <T> map(f: (A, B) -> T): Query<T> = sqlOnly()
    fun <C : Any> join(): Join3<A, B, C, A, B, C> = sqlOnly()
    fun <C : Any> leftJoin(): Join3<A, B, C, A, B, C?> = sqlOnly()
    fun <C : Any> rightJoin(): Join3<A, B, C, A?, B?, C> = sqlOnly()
}

class Join3<A, B, C, X, Y, Z> private constructor() {
    fun on(f: (A, B, C) -> Boolean): SelectQuery3<X, Y, Z> = sqlOnly()
}

class SelectQuery3<A, B, C> internal constructor(ast: SqlQuery) : Query<Tuple3<A, B, C>>(ast) {
    fun filter(f: (A, B, C) -> Boolean): SelectQuery3<A, B, C> = sqlOnly()
    fun groupBy(f: (A, B, C) -> Any?): SelectQuery3<A, B, C> = sqlOnly()
    fun having(f: (A, B, C) -> Boolean): SelectQuery3<A, B, C> = sqlOnly()
    fun sortBy(f: (A, B, C) -> Any?): SelectQuery3<A, B, C> = sqlOnly()
    fun <T> map(f: (A, B, C) -> T): Query<T> = sqlOnly()
}

fun <T> T.asc(): T = sqlOnly()
fun <T> T.desc(): T = sqlOnly()
fun <T> T.ascNullsFirst(): T = sqlOnly()
fun <T> T.descNullsLast(): T = sqlOnly()
infix fun String.like(pattern: String): Boolean = sqlOnly()

@AggFunction("COUNT") fun count(): Long = sqlOnly()
@AggFunction("COUNT") fun count(value: Any?): Long = sqlOnly()
@AggFunction("SUM") fun sum(value: Int?): Long? = sqlOnly()
@AggFunction("AVG") fun avg(value: Number?): Double? = sqlOnly()
@AggFunction("MAX") fun <T : Comparable<T>> max(value: T?): T? = sqlOnly()
@AggFunction("MIN") fun <T : Comparable<T>> min(value: T?): T? = sqlOnly()
@ScalarFunction("LOWER") fun lower(value: String?): String? = sqlOnly()
@ScalarFunction("UPPER") fun upper(value: String?): String? = sqlOnly()
