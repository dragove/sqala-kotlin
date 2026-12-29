package demo

import sqala.*

fun User.isAdult() = age >= 18
fun User.isValid() = isAdult() && active

fun above(value: Int, minimum: Int) = value > minimum
fun Order.belongsTo(user: User) = userId == user.id
fun Order.total() = sum(amount)
fun Order.hasSales() = total() != null
fun orderCount() = count()

// No connection or JDBC imports. Only the composable query AST is built here.
val query = from<User>().filter { it.isValid() }
