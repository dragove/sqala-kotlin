package demo

import java.sql.Connection
import sqala.*
import sqala.jdbc.fetch

@Table("users")
data class User(val id: Int, val name: String, val age: Int, val active: Boolean, val nick: String?)

@Table("orders")
data class Order(val id: Int, @Column("user_id") val userId: Int, val amount: Int)

@Table("payments")
data class Payment(@Column("order_id") val orderId: Int, val method: String)

data class Summary(val userId: Int, val orders: Long, val total: Long?)
data class Contact(val id: Int, val name: String)

@ScalarFunction("LENGTH")
fun length(s: String): Int = sqlOnly()

fun Connection.seed() = createStatement().use { stmt ->
    stmt.execute("CREATE TABLE users (id INTEGER PRIMARY KEY, name TEXT, age INTEGER, active BOOLEAN, nick TEXT)")
    // Deliberately different from the constructor order: SELECT * must decode by column name.
    stmt.execute("CREATE TABLE orders (id INTEGER PRIMARY KEY, amount INTEGER, user_id INTEGER)")
    stmt.execute("CREATE TABLE payments (order_id INTEGER, method TEXT)")
    stmt.execute("""
        INSERT INTO users VALUES
        (1, 'Ada', 32, TRUE, 'A'), (2, 'Bob', 19, TRUE, NULL),
        (3, 'Cai', 42, FALSE, NULL), (4, 'Dan', 16, TRUE, 'D')
    """)
    stmt.execute("INSERT INTO orders(id, user_id, amount) VALUES (10, 1, 40), (11, 1, 80), (12, 2, 15), (13, 3, 90)")
    stmt.execute("INSERT INTO payments VALUES (10, 'cash'), (12, 'card')")
}

fun <T> Connection.verify(label: String, query: Query<T>, vararg expected: T) {
    val (sql, params) = query.render()
    val actual = fetch(query)
    check(actual == expected.toList()) { "$label: $actual != " + expected.toList() + "\n$sql\n$params" }
    println("$label\n$sql\nparams = $params\nrows   = $actual\n")
}
