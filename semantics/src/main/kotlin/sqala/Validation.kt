package sqala

internal val directions = setOf("ASC", "DESC", "ASC NULLS FIRST", "DESC NULLS LAST")
internal val aggregateClauses = setOf("map", "sortBy", "having")
internal val functionName = Regex("[a-zA-Z_][a-zA-Z_0-9]*")

internal fun Expr.sortKey(): Expr =
    if (this is Expr.Op && kind in directions) args.single() else this

private val Expr.children: List<Expr>
    get() = when (this) {
        is Expr.Op -> args
        is Expr.Function -> args
        else -> emptyList() // A nested SELECT has its own aggregation scope.
    }

private fun Expr.anyNode(test: (Expr) -> Boolean): Boolean =
    test(this) || children.any { it.anyNode(test) }

internal fun Expr.hasBindings() = anyNode { it is Expr.Param || it is Expr.Subquery }

private fun Expr.hasAggregate() = anyNode { it is Expr.Function && it.aggregate }

private fun Expr.hasLocalField() = anyNode { it is Expr.Field && it.levelsUp == 0 }

// null keys: input rows. Empty keys: one implicit group, no bare columns.
private data class Scope(val tables: Int?, val keys: List<Expr>? = null)

/**
 * The compiler knows the visible part of a query; the planner knows the entire tree.
 * Only the former can encounter an opaque prefix, an unknown limit or branches.
 * Keep source locations out of structural expression equality.
 */
internal open class QueryValidator {
    open fun opaque(query: SqlQuery): Boolean = false
    open fun dynamicLimit(query: SqlQuery): Boolean = false
    open fun alternatives(e: Expr.Subquery): List<SqlQuery> = listOf(e.query)
    open fun error(at: Expr?, message: String) { throw IllegalArgumentException(message) }

    fun validate(query: SqlQuery, complete: Boolean = true) = checkQuery(query, emptyList(), complete)

    private fun checkQuery(q: SqlQuery, parents: List<Scope>, complete: Boolean, use: Expr.Subquery? = null) {
        val unknown = opaque(q)
        val aggregated = (q.projection + q.having + q.orders).any { it.hasAggregate() }
        val grouped = q.groups.isNotEmpty() || aggregated
        if (complete && !unknown && !grouped && q.having.isNotEmpty()) {
            error(q.having.first(), "having requires groupBy or an aggregate; use filter for individual rows")
        }
        if (complete && grouped && q.projection.isEmpty() && !unknown) {
            error((q.groups + q.having + q.orders).first(), "Use map to project grouping keys and aggregates instead of SELECT *")
        }
        // SQLite otherwise treats a constant projection as a non-aggregate query,
        // even when HAVING or ORDER BY contains an aggregate.
        if (complete && !unknown && aggregated && q.groups.isEmpty() && q.projection.isNotEmpty() &&
            q.projection.none { it.hasAggregate() || it.hasLocalField() }) {
            error(q.projection.first(), "Without groupBy, project an aggregate in map when using one in having or sortBy")
        }

        val input = Scope(if (unknown) null else q.joins.size + 1)
        val output = if (complete && grouped && (!unknown || q.groups.isNotEmpty())) input.copy(keys = q.groups) else input

        fun check(e: Expr, scope: Scope, clause: String, root: Boolean = true, inAggregate: Boolean = false) {
            // Repeated JDBC placeholders are distinct PostgreSQL expressions. A complete
            // projected key can use its SELECT ordinal, but a nested occurrence cannot.
            val matchesKey = scope.keys?.contains(e) == true
            val usesOrdinal = root && clause != "having" && e in q.projection
            if (matchesKey && e.hasBindings() && !usesOrdinal) {
                error(e, "A parameterized groupBy key must be projected whole in map; PostgreSQL treats repeated parameters as different expressions")
            }
            val current = if (matchesKey) input else scope
            when (e) {
                is Expr.Field -> {
                    val owner = if (e.levelsUp == 0) current else parents.getOrNull(parents.size - e.levelsUp)
                    if (owner == null || e.slot < 0 || (owner.tables != null && e.slot >= owner.tables)) {
                        error(e, "Column ${e.name} references a table outside its query scope")
                    } else if (owner.keys != null && e.copy(levelsUp = 0) !in owner.keys) {
                        val outer = if (e.levelsUp > 0) "outer " else ""
                        error(e, "Column ${e.name} in $clause must appear in ${outer}groupBy or be used in an aggregate")
                    }
                }
                is Expr.Subquery -> alternatives(e).forEach { checkQuery(it, parents + current, true, e) }
                is Expr.Function -> {
                    if (!functionName.matches(e.name)) error(e, "Invalid SQL function name: ${e.name}")
                    if (e.aggregate) {
                        if (clause !in aggregateClauses) {
                            error(e, "Aggregate ${e.name} is not allowed in $clause")
                        }
                        if (inAggregate) error(e, "Nested aggregate ${e.name} is not allowed")
                        // PostgreSQL assigns an aggregate with only outer variables to
                        // the outer SELECT. It does not make this subquery single-row.
                        if (!e.hasLocalField() && e.anyNode { it is Expr.Field }) {
                            error(e, "Aggregate ${e.name} cannot reference only outer columns; aggregate a local column instead")
                        }
                    }
                    e.args.forEach { check(it, if (e.aggregate) input else current, clause, false, inAggregate || e.aggregate) }
                }
                is Expr.Op -> {
                    if (e.kind == "tuple") error(e, "Use tupleOf or a data class only as a projection or key list")
                    // The optional outer direction has already been stripped.
                    if (e.kind in directions) {
                        error(e, "Use a sort direction only on a complete sortBy key")
                    }
                    e.args.forEach { check(it, current, clause, false, inAggregate) }
                }
                is Expr.Param -> Unit
            }
        }

        q.joins.forEachIndexed { i, join -> check(join.on, Scope(if (unknown) null else i + 2), "on") }
        q.filters.forEach { check(it, input, "filter") }
        q.groups.forEach {
            if (!it.hasLocalField() && !(it is Expr.Op && it.kind == "emptyIn")) {
                error(it, "groupBy must reference a column of this query")
            }
            check(it, input, "groupBy")
        }
        q.projection.forEach { check(it, output, "map") }
        q.having.forEach { check(it, output, "having") }
        q.orders.forEach { order ->
            val key = order.sortKey()
            check(key, output, "sortBy")
            val selected = if (q.projection.isEmpty()) unknown || key is Expr.Field else key in q.projection
            if (q.distinct && !selected) {
                error(key, "For distinct, each sortBy expression must appear in map")
            }
        }

        if (use != null) {
            if (q.projection.size != 1 && (!unknown || q.projection.isNotEmpty())) {
                error(use, "A subquery must project one scalar column with map")
            } else if (use.scalar && (q.limit == null || q.limit > 1) && !dynamicLimit(q) &&
                (q.groups.isNotEmpty() || (!unknown && !aggregated))) {
                error(use, "asExpr requires take(1) or an aggregate without groupBy; use in for multiple rows")
            }
        }
    }
}
