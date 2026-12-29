package sqala

import sqala.Expr.*

// The low-level AST entry point must go through the same checks as Query.render().
fun SqlQuery.render(): BoundSql = QueryPlan<Nothing>(this, null).render()

internal fun renderSql(plan: QueryPlan<*>): BoundSql {
    val renderer = Renderer()
    return BoundSql(renderer.select(plan.ast), renderer.params.toList())
}

private val identifier = Regex("[a-zA-Z_][a-zA-Z_0-9]*")
private fun quote(name: String) = "\"" + name.replace("\"", "\"\"") + "\""
private val directions = setOf("ASC", "DESC", "ASC NULLS FIRST", "DESC NULLS LAST")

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
        if (q.groups.isNotEmpty()) append(" GROUP BY " + q.groups.joinToString { expr(it) })
        if (q.having.isNotEmpty()) append(" HAVING " + q.having.joinToString(" AND ") { expr(it) })
        if (q.orders.isNotEmpty()) append(" ORDER BY " + q.orders.joinToString { order ->
            if (order is Op && order.kind in directions) expr(order) else expr(order) + " ASC"
        })
        q.limit?.let { append(" LIMIT " + bind(it)) }
        if (q.offset != null && q.limit == null) append(" LIMIT -1") // SQLite requires LIMIT before OFFSET.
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
        is Param -> bind(e.value)
        is Subquery -> "(" + select(e.query) + ")"
        is Expr.Function -> {
            require(identifier.matches(e.name)) { "Invalid SQL function name: " + e.name }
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
            in directions -> arg(0) + " " + op
            else -> error("Unsupported SQL operator: $op")
        }
    }
}
