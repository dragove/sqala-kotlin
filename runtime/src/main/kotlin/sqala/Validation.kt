package sqala

// Check the final tree too: a query may have been assembled across functions or branches.
private val Expr.children: List<Expr>
    get() = when (this) {
        is Expr.Op -> args
        is Expr.Function -> args
        else -> emptyList() // A nested SELECT has its own aggregation scope.
    }

private fun Expr.hasAggregate(): Boolean =
    (this is Expr.Function && aggregate) || children.any { it.hasAggregate() }

// Both IN and asExpr require one column, but only asExpr limits the row count.
private fun Expr.Subquery.checkShape() = with(query) {
    require(projection.size == 1) { "A subquery must project one scalar column with map" }
    if (scalar) {
        require(limit == 0 || limit == 1 || (groups.isEmpty() && projection.single().hasAggregate())) {
            "asExpr requires take(1) or an aggregate without groupBy"
        }
    }
}

// A subquery inherits the visibility of its occurrence. An outer WHERE sees all
// input rows; an outer SELECT after grouping can only expose grouping keys.
private data class Scope(val tables: Int, val keys: List<Expr>? = null)

internal fun SqlQuery.validate() = validate(emptyList())

private fun SqlQuery.validate(parents: List<Scope>) {
    val expressions = projection + having + orders
    val aggregated = expressions.any { it.hasAggregate() }
    require(having.isEmpty() || groups.isNotEmpty() || aggregated) { "having requires groupBy or an aggregate" }
    val input = Scope(joins.size + 1)
    val output = if (groups.isEmpty() && !aggregated) input else {
        require(projection.isNotEmpty()) { "Use map to project grouping keys and aggregates" }
        input.copy(keys = groups)
    }

    fun check(e: Expr, scope: Scope) {
        // Aggregation releases only this SELECT's restrictions, never its parents'.
        val current = if (scope.keys != null &&
            (e in scope.keys || (e is Expr.Function && e.aggregate))) input else scope
        when (e) {
            is Expr.Field -> {
                val owner = if (e.levelsUp == 0) current else parents.getOrNull(parents.size - e.levelsUp)
                require(owner != null && e.slot in 0 until owner.tables) {
                    "Column " + e.name + " references a table outside its query scope"
                }
                require(owner.keys == null || e.copy(levelsUp = 0) in owner.keys) {
                    "Column " + e.name + " must appear in groupBy or an aggregate"
                }
            }
            is Expr.Subquery -> {
                e.checkShape()
                e.query.validate(parents + current)
            }
            else -> e.children.forEach { check(it, current) }
        }
    }
    joins.forEachIndexed { i, join -> check(join.on, Scope(i + 2)) }
    filters.forEach { check(it, input) }
    groups.forEach { check(it, input) }
    expressions.forEach { check(it, output) }
}
