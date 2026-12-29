package broken

import sqala.*

val byY = from<A>().groupBy { it.y }
fun A.label() = lower(y)
fun A.total() = sum(x)
fun A.hasTotal() = total() != null
fun A.first(): Boolean = second()
fun A.second(): Boolean = first()
fun A.recursive(): Boolean = x == 0 || recursive()
fun A.logged(): Boolean { println(y); return x > 0 }
var counter = 0
fun tick(): Int { counter++; return counter }
fun A.unsafe() = x > tick()
fun A.moreThan(n: Int) = x > n
val changing: Int get() = tick()
fun A.withGetter() = x > changing
fun A.withList() = x in listOf(1, tick())

// Ordinary collection calls must retain Kotlin's inline warning, even in this file.
inline fun A.label(suffix: String) = y + suffix // warning@1: NOTHING_TO_INLINE
val labels = listOf(A(1, "a")).map { it.label("!") }
