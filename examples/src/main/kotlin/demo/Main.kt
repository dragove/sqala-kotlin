package demo

import java.sql.Connection
import java.sql.DriverManager
import sqala.*
import sqala.jdbc.fetch

fun activeUsers() = from<User>().filter { it.active == true }

private inline fun allUsers() = from<User>()

private inline fun olderThan(u: User, age: Int) = u.age > age

fun search(minAge: Int?, ids: List<Int>): Query<Contact> {
    val base = activeUsers().filter { it.id in ids }
    val filtered = if (minAge == null) base else base.filter { it.age >= minAge }
    return filtered.sortBy { it.id }.map { Contact(it.id, it.name) }
}

fun main(): Unit = DriverManager.getConnection("jdbc:sqlite::memory:").use(::verifyQueries)

fun verifyQueries(db: Connection) {
    db.seed()

    val minAge = 18
    val page: Query<Contact> = from<User>()
        .filter { it.active == true && it.age >= minAge }
        .sortBy { it.age.desc() }.sortBy { it.id }
        .map { Contact(it.id, it.name) }
        .take(10).drop(1)
    db.verify("01 WHERE / ORDER BY / LIMIT / OFFSET", page, Contact(2, "Bob"))
    check(page.render().params == listOf(18, 10, 1))

    val paid = from<User>().join<Order>().on { u, o -> u.id == o.userId }
        .filter { _, o -> o.amount in 40..80 }
        .sortBy { u, o -> tupleOf(u.name, o.amount.desc()) }
        .map { u, o -> tupleOf(u.name, o.amount) }
    db.verify("02 INNER JOIN / BETWEEN", paid, tupleOf("Ada", 80), tupleOf("Ada", 40))

    val joined: SelectQuery2<User, Order?> =
        from<User>().leftJoin<Order>().on { u, o -> u.id == o.userId }
    val missing = joined.filter { _, o -> o?.id == null }
        .map { u, o -> tupleOf(Contact(u.id, u.name), o?.amount ?: 0) }
    db.verify("03 LEFT JOIN / IS NULL / COALESCE", missing, tupleOf(Contact(4, "Dan"), 0))

    val totals = from<Order>().groupBy { it.userId }
        .having { count() > 1 }
        .sortBy { sum(it.amount).descNullsLast() }
        .map { o -> Summary(o.userId, count(), sum(o.amount)) }
    db.verify("04 GROUP BY / HAVING", totals, Summary(1, 2, 120L))

    val labels = from<User>().filter { it.id in listOf(1, 4) }
        .sortBy { it.id }
        .map { u -> tupleOf("id=${u.id}", if (u.age >= 18) "adult" else "minor", length(u.name)) }
    db.verify("05 CASE / || / scalar function", labels, tupleOf("id=1", "adult", 3), tupleOf("id=4", "minor", 3))
    check(labels.render().params == listOf("id=", 18, "adult", "minor", 1, 4))

    val buyers = from<User>().filter { u ->
        u.id in from<Order>().filter { it.amount >= 80 }.map { it.userId }
    }.sortBy { it.name }.map { it.name }
    db.verify("06 IN (SELECT ...)", buyers, "Ada", "Cai")

    val highest = from<User>().sortBy { it.id }.map { u ->
        tupleOf(u.name, from<Order>().filter { o -> o.userId == u.id }.map { max(it.amount) }.asExpr())
    }
    db.verify("07 correlated scalar subquery", highest,
        tupleOf("Ada", 80), tupleOf("Bob", 15), tupleOf("Cai", 90), tupleOf("Dan", null))

    db.verify("08 dynamic filter", search(21, listOf(1, 2)), Contact(1, "Ada"))
    db.verify("09 omitted filter", search(null, listOf(2, 3)), Contact(2, "Bob"))
    val empty = search(null, emptyList())
    db.verify("10 empty IN", empty)
    check("1 = 0" in empty.render().sql && empty.render().params.isEmpty())

    val three: SelectQuery3<User?, Order, Payment?> =
        from<User>().rightJoin<Order>().on { u, o -> u.id == o.userId }
            .leftJoin<Payment>().on { _, o, p -> o.id == p.orderId }
    val methods = three.filter { _, o, _ -> o.id == 11 }.map { u, _, p -> tupleOf(u?.name, p?.method) }
    db.verify("11 RIGHT JOIN / LEFT JOIN", methods, tupleOf("Ada", null))

    val nick: String? = null
    val noNick = from<User>().filter { it.nick == nick }.sortBy { it.id }.map { it.name }
    db.verify("12 nullable equality", noNick, "Bob", "Cai")
    check("IS NOT DISTINCT FROM" in noNick.render().sql)

    val input = "Ada' OR 1=1 --"
    val literal = from<User>().filter { it.name == input }.map { it.id }
    db.verify("13 untrusted value", literal)
    check(input !in literal.render().sql && literal.render().params == listOf(input))

    val inlineQuery = allUsers().filter { olderThan(it, 30) }.sortBy { it.id }.map { it.name }
    db.verify("14 inline query and predicate", inlineQuery, "Ada", "Cai")

    val tier = from<Order>().sortBy { it.id }.map { o ->
        when (o.amount / 10) {
            4 -> "medium"
            8, 9 -> "high"
            else -> "low"
        }
    }.drop(1)
    db.verify("15 WHEN / OFFSET", tier, "high", "low", "high")

    val latest = from<User>().sortBy { it.id }.map { u ->
        from<Order>().filter { o -> o.userId == u.id }
            .sortBy { it.id.desc() }.map { it.id }.take(1).asExpr()
    }
    db.verify("16 correlated ORDER BY / LIMIT 1", latest, 11, 12, 13, null)

    val prefix = "A"
    val names = from<User>().join<Order>().on { u, o -> u.id == o.userId }
        .filter { u, _ -> u.name like "$prefix%" }
        .map { u, _ -> u.name }.distinct()
    db.verify("17 DISTINCT / LIKE", names, "Ada")

    val after = from<User>().filter { it.name >= "C" && it.id !in listOf(4) }.map { it.name }
    db.verify("18 text comparison / NOT IN", after, "Cai")
    check(after.render().params == listOf("C", 4))

    val baseSql = query.render()
    val users: List<User> = db.fetch(query)
    val ada = User(1, "Ada", 32, true, "A")
    val bob = User(2, "Bob", 19, true, null)
    check(users.sortedBy { it.id } == listOf(ada, bob))
    check(baseSql.params == listOf(18))
    check(users.filter { it.isValid() } == users) // Ordinary Kotlin collections are untouched.
    val validNames = query.sortBy { it.id }.map { it.name }
    db.verify("19 nested inline extensions", query.sortBy { it.id }, ada, bob)

    fun ageGroup(over30: Boolean) =
        if (over30) query.filter { it.age > 30 } else query.filter { it.age <= 30 }

    val older = ageGroup(true)
    val younger = ageGroup(false)
    check(db.fetch(older) == listOf(ada))
    check(db.fetch(younger) == listOf(bob))
    check(query.render() == baseSql)
    check(db.fetch(validNames) == listOf("Ada", "Bob"))
    check(db.fetch(from<Order>().filter { it.id == 10 }) == listOf(Order(10, 1, 40)))

    val orders = from<Order>().filter { it.amount >= 40 }
    val counts: Query<Long?> = older.map { u ->
        orders.filter { o -> o.userId == u.id }.map { count() }.asExpr()
    }
    val plan: QueryPlan<Long?> = counts.plan()
    val bound = plan.render()
    check(bound.params == listOf(40, 18, 30))
    check(plan.render() == bound && counts.render() == bound)
    check(db.fetch(counts) == listOf(2L))

    val buyersWithOrders = query.filter { u -> u.id in orders.map { it.userId } }
    check(db.fetch(buyersWithOrders) == listOf(ada))
    val orderCounts = query.sortBy { it.id }.map { u ->
        orders.filter { it.userId == u.id }.map { count() }.asExpr()
    }
    check(db.fetch(orderCounts) == listOf(2L, 0L))

    // A parameter may carry grouping keys the compiler cannot see.
    fun countsFor(grouped: SelectQuery1<User>) = grouped.map { u ->
        orders.filter { it.userId == u.id }.map { count() }.asExpr()
    }
    val groupedByAge = countsFor(query.groupBy { it.age })
    val groupError = runCatching { groupedByAge.render() }.exceptionOrNull()
    check(groupError is IllegalArgumentException && groupError.message?.contains("groupBy") == true)
    val groupedById = query.groupBy { it.id }.sortBy { it.id }.map { u ->
        orders.filter { it.userId == u.id }.map { count() }.asExpr()
    }
    check(db.fetch(groupedById) == listOf(2L, 0L))

    // WHERE sees pre-grouping rows. The innermost SELECT reaches past the
    // orders scope to the user, even though id is not an output grouping key.
    val topBuyersByAge = query.filter { u ->
        u.id in orders.filter { o ->
            o.amount == orders.filter { it.userId == u.id }.map { max(it.amount) }.asExpr()
        }.map { it.userId }
    }.groupBy { it.age }.map { it.age }
    check(db.fetch(topBuyersByAge) == listOf(32))

    // Direct SELECT * and explicit result mapping also work.
    val unprojected: Query<User> = from<User>().filter { it.id == 1 }
    check(db.fetch(unprojected) { rs -> rs.getString("name") } == listOf("Ada"))
    // The same inner query is legal in IN, but not as a scalar with a dynamic limit > 1.
    val buyerIds = orders.map { it.userId }
    fun firstIds(n: Int) = query.map { buyerIds.take(n).asExpr() }
    val multipleRows = firstIds(2)
    check(db.fetch(query.filter { it.id in buyerIds }) == listOf(ada))
    fun expectCardinalityError(action: () -> Unit) {
        val failure = runCatching(action).exceptionOrNull()
        check(failure is IllegalArgumentException && failure.message?.contains("take(1)") == true)
    }
    expectCardinalityError { multipleRows.plan() }
    expectCardinalityError { multipleRows.render() }
    expectCardinalityError { db.fetch(multipleRows) }
    expectCardinalityError { db.fetch(multipleRows) { it.getInt(1) } }
    db.verifySemantics()
}
