package sqala

data class BoundSql(val sql: String, val params: List<Any?>)

// A database adapter supplies the current row. Projections use 1-based indices;
// unprojected single-table queries resolve columns by name, not schema order.
interface Row {
    fun indexOf(column: String): Int
    fun read(index: Int, kind: String): Any?
}

sealed interface Expr {
    // levelsUp = 0 refers to the current SELECT; 1 refers to its parent, etc.
    data class Field(val levelsUp: Int, val slot: Int, val name: String) : Expr
    data class Param(val value: Any?) : Expr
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

// Small public ABI used by generated IR in the application module.
fun <A> sqlFrom(table: String, read: ((Row) -> A)?) = SelectQuery1(SqlQuery(table), read)
fun sqlRead(row: Row, index: Int, kind: String): Any? = row.read(index, kind)
fun sqlReadField(row: Row, name: String, kind: String): Any? = row.read(row.indexOf(name), kind)
fun sqlField(levelsUp: Int, slot: Int, name: String): Expr = Expr.Field(levelsUp, slot, name)
fun sqlParam(value: Any?): Expr = Expr.Param(value)
fun sqlOp(kind: String, vararg args: Expr): Expr = Expr.Op(kind, args.toList())
fun sqlFunction(name: String, aggregate: Boolean, vararg args: Expr): Expr =
    Expr.Function(name, args.toList(), aggregate)

fun sqlIn(value: Expr, list: List<*>): Expr =
    if (list.isEmpty()) sqlOp("emptyIn") else Expr.Op("IN", listOf(value) + list.map(Expr::Param))

fun sqlSubquery(query: Query<*>, scalar: Boolean): Expr = Expr.Subquery(query.ast, scalar)

fun sqlJoin(query: Query<*>, kind: String, table: String, on: Expr): SqlQuery =
    query.ast.copy(joins = query.ast.joins + Join(kind, table, on))

private fun Expr.flatten(): List<Expr> =
    if (this is Expr.Op && kind == "tuple") args.flatMap { it.flatten() } else listOf(this)

fun sqlClause(query: Query<*>, clause: String, expr: Expr): SqlQuery = with(query.ast) {
    when (clause) {
        "filter" -> copy(filters = filters + expr)
        "groupBy" -> copy(groups = groups + expr.flatten())
        "having" -> copy(having = having + expr)
        "sortBy" -> copy(orders = orders + expr.flatten())
        "map" -> copy(projection = expr.flatten())
        else -> error("Unknown clause: $clause")
    }
}

fun <A> sqlSelect1(query: SelectQuery1<A>, clause: String, expr: Expr) =
    SelectQuery1(sqlClause(query, clause, expr), query.decode)
fun <A, B> sqlSelect2(ast: SqlQuery) = SelectQuery2<A, B>(ast)
fun <A, B, C> sqlSelect3(ast: SqlQuery) = SelectQuery3<A, B, C>(ast)
fun <T> sqlProject(ast: SqlQuery, read: (Row) -> T): Query<T> = Projected(ast, read)
