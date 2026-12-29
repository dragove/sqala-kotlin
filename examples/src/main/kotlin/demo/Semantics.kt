package demo

import java.sql.Connection
import sqala.*
import sqala.jdbc.fetch

private val bucket = 10

// Run the same regression cases against SQLite and PostgreSQL.
fun Connection.verifySemantics() {
    val grouped = from<Order>().groupBy { it.userId }
    val sizes = grouped.sortBy { it.userId }.map { tupleOf(it.userId + 1, count()) }
    check(fetch(sizes) == listOf(tupleOf(2, 2L), tupleOf(3, 1L), tupleOf(4, 1L)))
    val keys = grouped.groupBy { it.amount }.sortBy { it.amount }.map { it.amount }
    check(fetch(keys) == listOf(15, 40, 80, 90))
    val nameGroups = from<User>().groupBy { lower(it.name) }.sortBy { lower(it.name) }
        .map { tupleOf(lower(it.name), count()) }
    check(fetch(nameGroups).first() == tupleOf("ada", 1L))

    val byBucket = from<User>().groupBy { it.age / bucket }.sortBy { (it.age / bucket).desc() }
        .map { tupleOf(it.age / bucket, count()) }
    check(byBucket.render().params == listOf(bucket))
    check(fetch(byBucket) == listOf(tupleOf(4, 1L), tupleOf(3, 1L), tupleOf(1, 2L)))
    val distinctBuckets = from<User>().sortBy { it.age / 10 }.map { it.age / 10 }.distinct()
    check(fetch(distinctBuckets) == listOf(1, 3, 4))
    val repeated = from<User>().groupBy { it.age / bucket }
        .map { tupleOf(it.age / bucket, it.age / bucket) }
    check(fetch(repeated).toSet() == setOf(tupleOf(1, 1), tupleOf(3, 3), tupleOf(4, 4)))

    val whole = from<User>().having { count() > 1 }.map { count() + 1 }
    check(fetch(from<Order>().map { whole.asExpr() }.take(1)) == listOf(5L))
    check(fetch(from<User>().map { from<Order>().map { it.id }.take(0).asExpr() }.take(1)) == listOf(null))
    val within = from<User>().sortBy { it.id }.map { u ->
        from<Order>().filter { it.userId == u.id }.map { max(it.amount + u.id) }.asExpr()
    }
    check(fetch(within) == listOf(81, 17, 93, null))

    val combined = from<User>().join<Order>().on { u, o -> u.id == o.userId }
        .groupBy { u, o -> tupleOf(u.id, o.userId) }
        .having { _, o -> count(o.amount) > 1 }.map { u, o -> tupleOf(u.id, o.userId, count()) }
    check(fetch(combined) == listOf(tupleOf(1, 1, 2L)))

    val adjacent = from<User>().filter { it.id == 1 }.map { "${it.id}${it.age}" }
    check(fetch(adjacent) == listOf("132"))
    val nullable: Int? = null
    check(fetch(from<User>().map { sum(nullable) }) == listOf(null))
    check(fetch(from<User>().map { tupleOf(sum(null), avg(null), count(null)) }) ==
        listOf(tupleOf(null, null, 0L)))
    val greeting = from<User>().filter { it.id == 2 }.map { "nick=${it.nick}" }
    check(fetch(greeting) == listOf("nick=null"))

    // The planner still rejects illegal combinations that arrive through opaque parameters.
    fun ordered(source: SelectQuery1<User>) = source.map { it.age }.distinct()
    val invalid = ordered(from<User>().sortBy { it.id })
    check(runCatching { fetch(invalid) }.exceptionOrNull() is IllegalArgumentException)
}
