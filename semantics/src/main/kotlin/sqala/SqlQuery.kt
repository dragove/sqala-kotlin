package sqala

sealed interface Expr {
    // levelsUp = 0 refers to the current SELECT; 1 refers to its parent, etc.
    data class Field(val levelsUp: Int, val slot: Int, val name: String) : Expr
    data class Param(val value: Any?, val kind: String? = null) : Expr
    data class Op(val kind: String, val args: List<Expr>) : Expr
    data class Function(val name: String, val args: List<Expr>, val aggregate: Boolean) : Expr
    data class Subquery(val query: SqlQuery, val scalar: Boolean) : Expr
}

data class Join(val kind: String, val table: String, val on: Expr)

data class SqlQuery(
    val table: String,
    val joins: List<Join> = emptyList(),
    val filters: List<Expr> = emptyList(),
    val groups: List<Expr> = emptyList(),
    val having: List<Expr> = emptyList(),
    val orders: List<Expr> = emptyList(),
    val projection: List<Expr> = emptyList(),
    val distinct: Boolean = false,
    val limit: Int? = null,
    val offset: Int? = null,
)

private fun Expr.flatten(): List<Expr> =
    if (this is Expr.Op && kind == "tuple") args.flatMap { it.flatten() } else listOf(this)

internal fun SqlQuery.append(clause: String, expr: Expr): SqlQuery =
    when (clause) {
        "filter" -> copy(filters = filters + expr)
        "groupBy" -> copy(groups = groups + expr.flatten())
        "having" -> copy(having = having + expr)
        "sortBy" -> copy(orders = orders + expr.flatten())
        "map" -> copy(projection = expr.flatten())
        else -> error("Unknown clause: $clause")
    }
