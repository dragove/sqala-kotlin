package sqala

data class BoundSql(val sql: String, val params: List<Any?>)

// A database adapter supplies the current row. Projections use 1-based indices;
// unprojected single-table queries resolve columns by name, not schema order.
interface Row {
    fun indexOf(column: String): Int
    fun read(index: Int, kind: String): Any?
}

// Small public ABI used by generated IR in the application module.
fun <A> sqlFrom(table: String, read: ((Row) -> A)?) = SelectQuery1(SqlQuery(table), read)
fun sqlRead(row: Row, index: Int, kind: String): Any? = row.read(index, kind)
fun sqlReadField(row: Row, name: String, kind: String): Any? = row.read(row.indexOf(name), kind)
fun sqlField(levelsUp: Int, slot: Int, name: String): Expr = Expr.Field(levelsUp, slot, name)
fun sqlParam(value: Any?, kind: String? = null): Expr = Expr.Param(value, kind)
fun sqlOp(kind: String, vararg args: Expr): Expr = Expr.Op(kind, args.toList())
fun sqlFunction(name: String, aggregate: Boolean, vararg args: Expr): Expr =
    Expr.Function(name, args.toList(), aggregate)

fun sqlIn(value: Expr, list: List<*>): Expr =
    if (list.isEmpty()) sqlOp("emptyIn") else Expr.Op("IN", listOf(value) + list.map(Expr::Param))

fun sqlSubquery(query: Query<*>, scalar: Boolean): Expr = Expr.Subquery(query.ast, scalar)

fun sqlJoin(query: Query<*>, kind: String, table: String, on: Expr): SqlQuery =
    query.ast.copy(joins = query.ast.joins + Join(kind, table, on))

fun sqlClause(query: Query<*>, clause: String, expr: Expr): SqlQuery = query.ast.append(clause, expr)

fun <A> sqlSelect1(query: SelectQuery1<A>, clause: String, expr: Expr) =
    SelectQuery1(sqlClause(query, clause, expr), query.decode)
fun <A, B> sqlSelect2(ast: SqlQuery) = SelectQuery2<A, B>(ast)
fun <A, B, C> sqlSelect3(ast: SqlQuery) = SelectQuery3<A, B, C>(ast)
fun <T> sqlProject(ast: SqlQuery, read: (Row) -> T): Query<T> = Projected(ast, read)
