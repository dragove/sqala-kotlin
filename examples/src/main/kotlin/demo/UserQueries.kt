@file:Suppress("NOTHING_TO_INLINE")

package demo

import sqala.from

inline fun User.isAdult() = age >= 18
inline fun User.isValid() = isAdult() && active

// No connection or JDBC imports. Only the composable query AST is built here.
val query = from<User>().filter { it.isValid() }
