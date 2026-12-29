package broken
import sqala.*
import sqala.jdbc.fetch
data class A(val x: Int, val y: String)
data class B(val x: Int, val flag: Boolean)

val aggregateInFilter = from<A>().filter { count() > 1 } // error@44: Aggregate count is not allowed in `filter`
val nestedAggregate = from<A>().map { count(max(it.x)) } // error@45: Nested aggregate max is not allowed
val unsupportedMethod = from<A>().filter { it.y.startsWith("a") } // error@49: Unsupported row expression in `filter`
val badSort = from<A>().map { it.x.desc() } // error@36: Use desc only in sortBy

fun byId(id: Int) = from<A>().filter { it.x == id }
val invalidCapture = from<A>().map { outer -> byId(outer.x).map { count() }.asExpr() } // error@52: Row reference escaped into Kotlin code

val aggregateInOn = from<A>().join<B>().on { a, _ -> count(a.x) > 0 } // error@54: Aggregate count is not allowed in `on`
val aggregateInGroup = from<A>().groupBy { sum(it.x) } // error@44: Aggregate sum is not allowed in `groupBy`
val constantKey = from<A>().groupBy { 10 } // error@39: groupBy must reference a column of this query
val mixed = from<A>().map { tupleOf(count(), it.x) } // error@49: Column x in map must appear in groupBy
val wrapped = from<A>().map { count() + it.x } // error@44: Column x in map must appear in groupBy
val invalidGroup = from<A>().groupBy { it.x }.map { lower(it.y) } // error@62: Column y in map must appear in groupBy
val distinctGroup = from<A>().groupBy { it.x }.map { it.y }.distinct() // error@57: Column y in map must appear in groupBy
val invalidHaving = from<A>().groupBy { it.x }.having { it.y == "a" }.map { count() } // error@60: Column y in having must appear in groupBy
val missingGroup = from<A>().having { it.x > 1 }.map { it.x } // error@39: having requires groupBy or an aggregate
val invalidSort = from<A>().sortBy { it.y.desc() }.map { sum(it.x) } // error@41: Column y in sortBy must appear in groupBy
val aggregateSort = from<A>().sortBy { count() }.map { it.x } // error@59: Column x in map must appear in groupBy
val groupedStar = from<A>().groupBy { it.x }.render() // error@42: Use map to project grouping keys
val distinctSort = from<A>().sortBy { it.y.desc() }.map { it.x }.distinct() // error@42: For distinct, each sortBy expression must appear in map
val directionInSum = from<A>().sortBy { sum(it.x.desc()) }.map { count() } // error@50: Use a sort direction only on a complete sortBy key
val tupleInCount = from<A>().map { count(tupleOf(it.x, it.y)) } // error@42: Use tupleOf or a data class
val otherSlot = from<A>().join<B>().on { a, b -> a.x == b.x }
    .groupBy { a, _ -> a.x }.map { _, b -> b.x } // error@46: Column x in map must appear in groupBy

val ids = from<A>().map { it.x }
val unbounded = from<A>().map { ids.asExpr() } // error@37: asExpr requires take(1)
val twoRows = from<A>().map { ids.take(2).asExpr() } // error@43: asExpr requires take(1)
val groupedCount = from<A>().map { from<B>().groupBy { it.x }.map { count() }.asExpr() } // error@79: asExpr requires take(1)
val manyColumns = from<A>().map { from<A>().map { tupleOf(it.x, it.y) }.take(1).asExpr() } // error@81: A subquery must project one scalar column with map
val outerAggregate = from<A>().map { a -> from<B>().map { count(a.x) }.asExpr() } // error@59: Aggregate COUNT cannot reference only outer columns
val correlation = from<A>().groupBy { it.y }.map { a ->
    from<B>().filter { it.x == a.x }.map { count() }.asExpr() // error@34: Column x in filter must appear in outer groupBy
}
val nested = from<A>().groupBy { it.y }.map { a ->
    from<B>().map { from<B>().filter { it.x == a.x }.map { count() }.asExpr() }.take(1).asExpr() // error@50: Column x in filter must appear in outer groupBy
}
val negativeTake = from<A>().take(-1) // error@35: take requires a non-negative argument
val negativeDrop = ids.drop(-2) // error@29: drop requires a non-negative argument
val badMin = from<B>().map { min(it.flag) } // error@30: PostgreSQL does not support MIN(Boolean)
val badMod = from<A>().map { it.x % 2.5 } // error@30: PostgreSQL does not support % on floating-point values
val alias = byId(1).groupBy { it.y }
val aliasedProjection = alias.map { it.x } // error@40: Column x in map must appear in groupBy
fun groups() = from<A>().groupBy { it.x }
val helperProjection = groups().map { it.y } // error@42: Column y in map must appear in groupBy
fun branch(flag: Boolean): Query<Int> {
    val result = if (flag) from<A>().groupBy { it.x } else from<A>().groupBy { it.y }
    return result.map { it.x } // error@28: Column x in map must appear in groupBy
}

val outside = ids.asExpr() // error@19: Use asExpr only inside a SQL lambda
val standaloneCount = count() // error@23: Use count only inside a SQL lambda
val unfinished = from<A>().leftJoin<B>() // error@28: Use on directly after join
val expressionAsParameter = from<A>().map { count().toInt() } // error@45: SQL expressions cannot be evaluated as Kotlin parameters
val invalidSource = from<Int>() // error@21: Expected a table model, not a scalar type
val mixedList = from<A>().filter { it.x in listOf<Any>(1, "2") } // error@44: IN requires a list of the same scalar type
val zero = from<A>().map { it.x / 0 } // error@35: Division by zero in SQL expression
val doubleDirection = from<A>().sortBy { it.x.desc().asc() } // error@47: Use a sort direction only on a complete sortBy key
val repeatedParameter = from<A>().groupBy { it.x / 10 }.having { it.x / 10 > 1 }.map { count() } // error@66: A parameterized groupBy key must be projected whole in map
val rawKey = from<A>().groupBy { it.x / 10 }.map { it.x } // error@55: Column x in map must appear in groupBy
val pattern = from<A>().groupBy { it.x }.map { if (it.y == "") count() else 0L } // error@55: Column y in map must appear in groupBy
val outerInInnerAggregate = from<A>().groupBy { it.y }.map { a ->
    from<B>().map { b -> max(a.x + b.x) }.asExpr() // error@32: Column x in map must appear in outer groupBy
}
val incompletePlan = from<A>().groupBy { it.x }.plan() // error@45: Use map to project grouping keys
fun badFetch(db: java.sql.Connection) = db.fetch(from<A>().groupBy { it.x }) // error@73: Use map to project grouping keys
fun missingReader(db: java.sql.Connection) = db.fetch(from<A>().join<B>().on { a, b -> a.x == b.x }) // error@49: Use map on a join or supply a row reader to fetch

data class Computed(val x: Int) { val twice get() = x * 2 }
val getter = from<Computed>().map { it.twice } // error@40: Computed property twice is not a column
@ScalarFunction("not ok") fun custom(x: Int): Int = sqlOnly()
val invalidName = from<A>().map { custom(it.x) } // error@35: Invalid SQL function name: not ok

val acrossFiles = byY.map { it.x } // error@32: Column x in map must appear in groupBy
val expanded = from<A>().groupBy { it.x }.map { it.label() } // error@52: Column y in map must appear in groupBy
val helperInWhere = from<A>().filter { it.total() == null } // error@43: Aggregate sum is not allowed in `filter`
val inWhere = from<A>().filter { it.hasTotal() } // error@37: Aggregate sum is not allowed in `filter`
val nestedSum = from<A>().map { count(it.total()) } // error@42: Nested aggregate sum is not allowed inside count
val standalone = A(1, "a").hasTotal() // error@28: Use hasTotal only inside a SQL lambda
val recurse = from<A>().filter { it.recursive() } // error@37: Recursive SQL helper recursive
val mutual = from<A>().filter { it.first() } // error@36: Recursive SQL helper first
val statements = from<A>().filter { it.logged() } // error@40: SQL helper logged must be a visible
val sideEffect = from<A>().filter { it.unsafe() } // error@40: SQL helper tick must be a visible
val badArg = from<A>().filter { it.moreThan(tick()) } // error@45: Pass a row, column, constant or variable to moreThan
val badGetter = from<A>().filter { it.withGetter() } // error@39: Cannot translate changing inside a SQL helper
val badList = from<A>().filter { it.withList() } // error@37: Pass the list as a parameter to the SQL helper
val suffixed = from<A>().groupBy { it.x }.take(1) // error@39: Use map to project grouping keys
val multiRowAfterDrop = from<A>().map { ids.drop(1).asExpr() } // error@53: asExpr requires take(1)
val negativeInner = from<A>().map { ids.take(-1).asExpr() } // error@46: take requires a non-negative argument
val implicitGroup = from<A>().having { count() > 1 }.map { 7 } // error@60: Without groupBy, project an aggregate in map

class Raw(val x: Int)
fun noDecoder(db: java.sql.Connection) = db.fetch(from<Raw>()) // error@45: No decoder for Raw
