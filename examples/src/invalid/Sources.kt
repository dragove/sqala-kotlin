package broken

import sqala.*

val byY = from<A>().groupBy { it.y }
inline fun A.label() = lower(y)
inline fun A.total() = sum(x)

// Ordinary collection calls must retain Kotlin's inline warning, even in this file.
inline fun A.label(suffix: String) = y + suffix // warning@1: NOTHING_TO_INLINE
val labels = listOf(A(1, "a")).map { it.label("!") }
