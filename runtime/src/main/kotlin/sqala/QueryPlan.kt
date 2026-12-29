package sqala

/**
 * A complete query checked in its final scope. Planning rechecks the entire tree:
 * an unfinished query can still acquire a projection or be embedded in a parent.
 * No connection, statement, aliases or positional bindings are stored here.
 */
class QueryPlan<T> internal constructor(
    internal val ast: SqlQuery,
    val decode: ((Row) -> T)?,
) {
    init {
        QueryValidator().validate(ast)
    }

    fun render(): BoundSql = renderSql(this)
}
