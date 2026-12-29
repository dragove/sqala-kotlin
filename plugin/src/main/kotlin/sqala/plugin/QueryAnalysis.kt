@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package sqala.plugin

import java.util.IdentityHashMap
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import sqala.*

private data class Site(val file: IrFile, val expression: IrExpression)

private data class Facts(
    val opaque: Boolean = false,
    val dynamicLimit: Boolean = false,
    val missingEntityDecoder: Boolean = false,
)

internal fun IrCall.stableProperty(): IrProperty? {
    val fn = symbol.owner
    if (fn.parent !is IrFile || fn.origin != IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR) return null
    return fn.correspondingPropertySymbol?.owner?.takeUnless { it.isVar || it.isDelegated }
}

/**
 * Interpret only the small set of AST constructors emitted by this plugin.
 * No user code runs here. A parameter is a literal, a stable symbol, or an
 * opaque occurrence. Locations use identity, SQL keys use structural equality.
 */
internal class QueryAnalysis(
    val fragments: RowFragments,
    private val report: (IrFile, IrElement, String) -> Unit
) : QueryValidator() {
    val generated = IdentityHashMap<IrCall, String>()
    val failed = mutableSetOf<IrCall>()
    private val sources = IdentityHashMap<IrExpression, Site>()
    private val locations = IdentityHashMap<Expr, Site>()
    private val reported = mutableSetOf<Pair<Site, String>>()
    private val expressions = IdentityHashMap<IrExpression, Expr>()
    private val queries = IdentityHashMap<IrExpression, List<SqlQuery>>()
    private val facts = IdentityHashMap<SqlQuery, Facts>()
    private val unknown = listOf(SqlQuery("").also { facts[it] = Facts(opaque = true) })
    private val branches = IdentityHashMap<Expr.Subquery, List<SqlQuery>>()
    private lateinit var use: Site

    fun locate(code: IrExpression, file: IrFile, at: IrExpression) {
        sources.putIfAbsent(code, Site(file, at))
    }

    override fun opaque(query: SqlQuery) = facts.getValue(query).opaque
    override fun dynamicLimit(query: SqlQuery) = facts.getValue(query).dynamicLimit
    override fun alternatives(e: Expr.Subquery) = branches.getValue(e)

    override fun error(at: Expr?, message: String) {
        val site = locations[at] ?: use
        if (reported.add(site to message)) report(site.file, site.expression, message)
    }

    fun check(file: IrFile) {
        file.acceptChildrenVoid(object : IrVisitorVoid() {
            private var owner: IrSimpleFunction? = null
            private var inQuery = false

            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                val previous = owner
                owner = declaration
                declaration.acceptChildrenVoid(this)
                owner = previous
            }

            override fun visitCall(expression: IrCall) {
                if (expression in failed) return
                val factory = generated[expression]
                val name = expression.fqName
                val fn = expression.symbol.owner
                // Check even runtime parameters nested in generated query factories.
                // The only legal leftovers are the original bodies of SQL helpers.
                if (factory == null && (fn.isCompileTimeOnly() || fragments.requiresSql(fn))) {
                    when {
                        name in joins -> report(file, expression, "Use on directly after ${fn.name}")
                        name == "sqala.sqlOnly" && owner?.isSqlFunction() == true -> Unit
                        owner?.let(fragments::wasExpanded) != true ->
                            report(file, expression, "Use ${fn.name} only inside a SQL lambda")
                    }
                }
                if (inQuery) {
                    expression.acceptChildrenVoid(this)
                    return
                }
                val terminal = name in terminals
                val modifier = name in modifiers
                if (terminal || modifier || factory in queryRoots) {
                    use = Site(file, expression)
                    val target = if (terminal) expression.arg(if (name == "sqala.jdbc.fetch") 1 else 0) else expression
                    val complete = terminal || modifier || factory == "sqlProject"
                    resolve(target).forEach {
                        validate(it, complete)
                        if (name == "sqala.jdbc.fetch" && expression.arguments.size == 2 && it.projection.isEmpty()) {
                            if (it.joins.isNotEmpty()) error(null, "Use map on a join or supply a row reader to fetch")
                            else if (facts.getValue(it).missingEntityDecoder) {
                                error(null, "No decoder for ${it.table}; use map or supply a row reader to fetch")
                            }
                        }
                    }
                    // Child clauses and correlated SELECTs have already been visited
                    // in their correct scopes. Never validate them as standalone roots.
                    if (factory != null) {
                        inQuery = true
                        expression.acceptChildrenVoid(this)
                        inQuery = false
                        return
                    }
                }
                expression.acceptChildrenVoid(this)
            }
        })
    }

    // Cache by IR identity, not by source text. A recursion or a mutable variable
    // is an opaque prefix, not evidence for an empty GROUP BY or a single row.
    private fun resolve(e: IrExpression): List<SqlQuery> {
        queries[e]?.let { return it }
        queries[e] = unknown
        val result = when (e) {
            is IrGetValue -> (e.symbol.owner as? IrVariable)?.takeUnless { it.isVar }?.initializer?.let(::resolve)
            is IrGetField -> e.symbol.owner.takeIf { it.isFinal }?.initializer?.expression?.let(::resolve)
            is IrTypeOperatorCall -> resolve(e.argument)
            is IrBlock -> (e.statements.lastOrNull() as? IrExpression)?.let(::resolve)
            is IrWhen -> e.branches.flatMap { resolve(it.result) }
            is IrCall -> resolveCall(e)
            else -> null
        }
        // Limit the number of query shapes produced by repeated conditional composition.
        return (result?.takeIf { it.size in 1..64 } ?: unknown).also { queries[e] = it }
    }

    private fun resolveCall(e: IrCall): List<SqlQuery>? {
        val name = generated[e] ?: e.fqName.takeIf { it in modifiers }
        when (name) {
            "sqlFrom" -> return listOf(SqlQuery(e.literal(0)).also {
                facts[it] = Facts(missingEntityDecoder = e.arg(1) is IrConst)
            })
            "sqlProject", "sqlSelect2", "sqlSelect3" -> return resolve(e.arg(0))
            "sqlSelect1", "sqlClause", "sqlJoin", "sqala.Query.distinct", "sqala.Query.take", "sqala.Query.drop" -> Unit
            else -> {
                val fn = e.symbol.owner
                if (fn.modality != Modality.FINAL || fn.isExternal) return null
                val property = fn.correspondingPropertySymbol?.owner
                if (property != null && !property.isVar && !property.isDelegated &&
                    fn.origin == IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR) {
                    return property.backingField?.initializer?.expression?.let(::resolve)
                }
                val statement = (fn.body as? IrBlockBody)?.statements?.singleOrNull() as? IrReturn
                return statement?.value?.let(::resolve)
            }
        }
        val count = if (name == "sqala.Query.take" || name == "sqala.Query.drop") intValue(e.arg(1)) else null
        return resolve(e.arg(0)).map { base ->
            val query = when (name) {
                "sqlSelect1", "sqlClause" -> base.append(e.literal(1), expr(e.arg(2)))
                "sqlJoin" -> base.copy(joins = base.joins + Join(e.literal(1), e.literal(2), expr(e.arg(3))))
                "sqala.Query.distinct" -> base.copy(distinct = true)
                "sqala.Query.take" -> base.copy(limit = count)
                else -> base.copy(offset = count)
            }
            val prior = facts.getValue(base)
            facts[query] = if (name == "sqala.Query.take") prior.copy(dynamicLimit = count == null) else prior
            query
        }
    }

    // Check this locally: a different file may be the first one to resolve the query.
    fun checkPagination(e: IrCall) {
        val name = e.symbol.owner.name.asString()
        if ((name == "take" || name == "drop") && e.fqName in modifiers && (intValue(e.arg(1)) ?: 0) < 0) {
            throw SqlError(e.arg(1), "$name requires a non-negative argument")
        }
    }

    private fun intValue(e: IrExpression): Int? = when (e) {
        is IrConst -> e.value as? Int
        is IrGetValue -> (e.symbol.owner as? IrVariable)?.takeUnless { it.isVar }?.initializer?.let(::intValue)
        is IrCall -> if (e.origin == IrStatementOrigin.UMINUS) intValue(e.arg(0))?.let { -it }
            else (e.stableProperty()?.backingField?.initializer?.expression as? IrConst)?.value as? Int
        else -> null
    }

    private fun expr(e: IrExpression): Expr {
        expressions[e]?.let { return it }
        val call = e as IrCall
        fun args(i: Int) = (call.arg(i) as IrVararg).elements.map { expr(it as IrExpression) }
        val value = when (generated[call]) {
            "sqlField" -> Expr.Field(call.literal(0), call.literal(1), call.literal(2))
            "sqlParam" -> parameter(call.arg(0), call.literal(1))
            "sqlOp" -> Expr.Op(call.literal(0), args(1))
            "sqlFunction" -> Expr.Function(call.literal(0), args(2), call.literal(1))
            "sqlIn" -> Expr.Op("IN", listOf(expr(call.arg(0)), parameter(call.arg(1))))
            "sqlSubquery" -> {
                val options = resolve(call.arg(0))
                Expr.Subquery(options.first(), call.literal(1)).also { branches[it] = options }
            }
            else -> error("Not a generated SQL expression: ${call.fqName}")
        }
        sources[e]?.let { locations[value] = it }
        expressions[e] = value
        return value
    }

    private fun parameter(e: IrExpression, kind: String? = null) = Expr.Param(when (e) {
        is IrConst -> e.value
        is IrGetValue -> e.symbol
        is IrCall -> e.stableProperty()?.symbol ?: e
        else -> e
    }, kind)

    @Suppress("UNCHECKED_CAST")
    private fun <T> IrCall.literal(index: Int) = (arg(index) as IrConst).value as T

    private companion object {
        val terminals = setOf("sqala.Query.plan", "sqala.Query.render", "sqala.jdbc.fetch")
        val modifiers = setOf("sqala.Query.take", "sqala.Query.drop", "sqala.Query.distinct")
        val queryRoots = setOf("sqlSelect1", "sqlSelect2", "sqlSelect3", "sqlProject")
    }
}
