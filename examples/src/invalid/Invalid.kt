package broken
import sqala.*
data class A(val x: Int, val y: String)

val aggregateInFilter = from<A>().filter { count() > 1 }
val nestedAggregate = from<A>().map { count(max(it.x)) }
val unsupportedMethod = from<A>().filter { it.y.startsWith("a") }
val badSort = from<A>().map { it.x.desc() }

fun byId(id: Int) = from<A>().filter { it.x == id }
val invalidCapture = from<A>().map { outer -> byId(outer.x).map { count() }.asExpr() }
