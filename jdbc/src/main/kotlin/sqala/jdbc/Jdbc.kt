package sqala.jdbc

import java.sql.Connection
import java.sql.ResultSet
import sqala.Query
import sqala.QueryPlan
import sqala.Row

/** Execute a reusable query, leaving the connection and transaction with the caller. */
fun <T> Connection.fetch(query: Query<T>): List<T> {
    val plan = query.plan()
    val decode = checkNotNull(plan.decode) { "Use map or supply a reader to db.fetch(query) { rs -> ... }" }
    return execute(plan) { rs ->
        val row = JdbcRow(rs)
        buildList { while (rs.next()) add(decode(row)) }
    }
}

fun <R> Connection.fetch(query: Query<*>, read: (ResultSet) -> R): List<R> =
    execute(query.plan()) { rs -> buildList { while (rs.next()) add(read(rs)) } }

private fun <T> Connection.execute(plan: QueryPlan<*>, read: (ResultSet) -> T): T {
    val (sql, params) = plan.render()
    prepareStatement(sql).use { statement ->
        params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        return statement.executeQuery().use(read)
    }
}

private class JdbcRow(private val rs: ResultSet) : Row {
    override fun indexOf(column: String) = rs.findColumn(column)

    override fun read(index: Int, kind: String): Any? {
        val value = when (kind) {
            "String" -> rs.getString(index)
            "Boolean" -> rs.getBoolean(index)
            "Byte" -> rs.getByte(index)
            "Short" -> rs.getShort(index)
            "Int" -> rs.getInt(index)
            "Long" -> rs.getLong(index)
            "Float" -> rs.getFloat(index)
            "Double" -> rs.getDouble(index)
            else -> error("Unsupported column type: $kind")
        }
        return if (rs.wasNull()) null else value
    }
}
