package broken

import sqala.*
import sqala.count as rowCount

data class A(val x: Int)

@ScalarFunction("ABS") fun absolute(x: Int): Int = sqlOnly()
@AggFunction("COUNT") fun tally(x: Int?): Long = sqlOnly()
@CompileTimeOnly fun increment(x: Int) = x + 1

val query = from<A>()
val ids = query.map { it.x }
val outside = ids.asExpr() // error@19: Use asExpr only inside a SQL lambda
val standaloneCount = rowCount() // error@23: Use count only inside a SQL lambda
fun printCount() { println(rowCount()) } // error@28: Use count only inside a SQL lambda
val unfinished = from<A>().leftJoin<A>() // error@28: Use on directly after leftJoin
val standaloneScalar = absolute(1) // error@24: Use absolute only inside a SQL lambda
val standaloneAggregate = tally(1) // error@27: Use tally only inside a SQL lambda
val standaloneSort = 1.desc() // error@24: Use desc only inside a SQL lambda
val standaloneLike = "a" like "%" // error@26: Use like only inside a SQL lambda
val standaloneIn = 2 in ids // error@22: Use contains only inside a SQL lambda
fun notAStub(): Nothing = sqlOnly() // error@27: Use sqlOnly only as the body of a @ScalarFunction or @AggFunction
val collection = listOf("x").map { upper(it) } // error@36: Use upper only inside a SQL lambda
val nested = query.filter { listOf(1).any { rowCount() > 0 } } // error@45: Use count only inside a SQL lambda

val constructor: () -> SelectQuery1<A> = ::from // error@44: Cannot take a reference to from
val clause = query::filter // error@21: Cannot take a reference to filter
val aggregator: () -> Long = ::rowCount // error@32: Cannot take a reference to count
val scalar = ::absolute // error@16: Cannot take a reference to absolute
val scalarSubquery = ids::asExpr // error@27: Cannot take a reference to asExpr

// An opt-in acknowledges the plugin prerequisite, not permission to execute SQL stubs.
@OptIn(CompileTimeOnly::class)
val optedIn = increment(42) // error@15: Use increment only inside a SQL lambda

val aggregateInFilter = from<A>().filter { rowCount() > 1 } // error@44: Aggregate count is not allowed in `filter`
val nestedAggregate = from<A>().map { tally(max(it.x)) } // error@45: Nested aggregate max is not allowed
val badSort = from<A>().map { it.x.desc() } // error@36: Use desc only in sortBy
val aggregateInOn = from<A>().join<A>().on { a, _ -> tally(a.x) > 0 } // error@54: Aggregate tally is not allowed in `on`
val aggregateInGroup = from<A>().groupBy { sum(it.x) } // error@44: Aggregate sum is not allowed in `groupBy`
fun separated(join: Join2<A, A, A, A>) = join.on { a, b -> a.x == b.x } // error@47: Use on directly after join
val predicate: (A) -> Boolean = { it.x > 1 }
val indirect = query.filter(predicate) // error@22: Pass a lambda literal to filter
