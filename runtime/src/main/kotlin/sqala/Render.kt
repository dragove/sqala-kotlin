package sqala

import sqala.Expr.*

// The low-level AST entry point must go through the same checks as Query.render().
fun SqlQuery.render(): BoundSql = QueryPlan<Nothing>(this, null).render()

internal fun renderSql(plan: QueryPlan<*>): BoundSql {
    val renderer = Renderer()
    return BoundSql(renderer.select(plan.ast), renderer.params.toList())
}

private fun quote(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

private class Renderer {
    val params = mutableListOf<Any?>()
    private var nextAlias = 0
    private val scopes = mutableListOf<List<String>>()

    // The traversal order here, not the order of DSL calls, determines binding order.
    fun select(q: SqlQuery): String = buildString {
        val aliases = List(q.joins.size + 1) { "t" + nextAlias++ }
        scopes.add(aliases)
        append(if (q.distinct) "SELECT DISTINCT " else "SELECT ")
        if (q.projection.isEmpty()) append(aliases.joinToString { "$it.*" })
        else append(q.projection.joinToString { expr(it) })
        append(" FROM " + quote(q.table) + " " + aliases.first())
        q.joins.forEachIndexed { index, join ->
            require(join.kind in setOf("INNER", "LEFT", "RIGHT"))
            append(" " + join.kind + " JOIN " + quote(join.table) + " " + aliases[index + 1])
            append(" ON " + expr(join.on))
        }
        if (q.filters.isNotEmpty()) append(" WHERE " + q.filters.joinToString(" AND ") { expr(it) })
        // PostgreSQL compares parameter *positions*, not bound values. Reuse the
        // projected expression rather than emitting a second set of placeholders.
        fun positions(e: Expr): List<Int> =
            if (!e.hasBindings()) emptyList() else q.projection.indices.filter { q.projection[it] == e }
        if (q.groups.isNotEmpty()) append(" GROUP BY " + q.groups.joinToString { key ->
            val matches = positions(key)
            if (matches.isEmpty()) expr(key) else matches.joinToString { (it + 1).toString() }
        })
        if (q.having.isNotEmpty()) append(" HAVING " + q.having.joinToString(" AND ") { expr(it) })
        if (q.orders.isNotEmpty()) append(" ORDER BY " + q.orders.joinToString { order ->
            val direction = if (order is Op && order.kind in directions) order.kind else "ASC"
            val key = order.sortKey()
            val column = positions(key).firstOrNull()?.let { (it + 1).toString() } ?: expr(key)
            "$column $direction"
        })
        q.limit?.let { append(" LIMIT " + bind(it)) }
        if (q.offset != null && q.limit == null) append(" LIMIT " + Long.MAX_VALUE) // SQLite needs LIMIT; PostgreSQL rejects -1.
        q.offset?.let { append(" OFFSET " + bind(it)) }
        scopes.removeAt(scopes.lastIndex)
    }

    private fun bind(value: Any?): String {
        params.add(value)
        return "?"
    }

    private fun expr(e: Expr): String = when (e) {
        is Field -> {
            val alias = scopes[scopes.lastIndex - e.levelsUp][e.slot]
            alias + "." + quote(e.name)
        }
        is Param -> {
            val marker = bind(e.value)
            // setObject(null) alone cannot select an overload such as SUM(int).
            val type = if (e.value != null) null else when (e.kind) {
                "Byte", "Short" -> "SMALLINT"
                "Int" -> "INTEGER"
                "Long" -> "BIGINT"
                "Float" -> "REAL"
                "Double" -> "DOUBLE PRECISION"
                "Boolean" -> "BOOLEAN"
                "String" -> "TEXT"
                else -> null
            }
            if (type == null) marker else "CAST($marker AS $type)"
        }
        is Subquery -> "(" + select(e.query) + ")"
        is Expr.Function -> {
            val args = if (e.name == "COUNT" && e.args.isEmpty()) "*" else e.args.joinToString { expr(it) }
            e.name + "(" + args + ")"
        }
        is Op -> operation(e.kind, e.args)
    }

    private fun operation(op: String, args: List<Expr>): String {
        fun arg(i: Int) = expr(args[i])
        return when (op) {
            "=", "<>", "LIKE", "IS DISTINCT FROM", "IS NOT DISTINCT FROM", ">", "<", ">=", "<=",
            "+", "-", "*", "/", "%", "AND", "OR", "||" -> "(" + arg(0) + " $op " + arg(1) + ")"
            "IS NULL", "IS NOT NULL", "IS TRUE", "IS FALSE", "IS NOT TRUE", "IS NOT FALSE" ->
                "(" + arg(0) + " $op)"
            "NOT" -> "(NOT " + arg(0) + ")"
            "negate" -> "(-" + arg(0) + ")"
            "text" -> "CAST(" + arg(0) + " AS TEXT)"
            "nullableText" -> "COALESCE(CAST(" + arg(0) + " AS TEXT), 'null')"
            "NULL" -> "NULL"
            "emptyIn" -> "(1 = 0)"
            "IN" -> "(" + arg(0) + " IN (" + args.drop(1).joinToString { expr(it) } + "))"
            "inQuery" -> "(" + arg(0) + " IN " + arg(1) + ")"
            "BETWEEN" -> "(" + arg(0) + " BETWEEN " + arg(1) + " AND " + arg(2) + ")"
            "COALESCE" -> "COALESCE(" + arg(0) + ", " + arg(1) + ")"
            "CASE" -> buildString {
                append("CASE")
                for (i in 0 until args.lastIndex step 2) {
                    append(" WHEN " + arg(i) + " THEN " + arg(i + 1))
                }
                append(" ELSE " + arg(args.lastIndex) + " END")
            }
            else -> error("Unsupported SQL operator: $op")
        }
    }
}
