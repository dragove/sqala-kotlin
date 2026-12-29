@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package sqala.plugin

import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import sqala.functionName

internal fun IrType.scalarKind(): String? = when (val fq = classFqName?.asString()) {
    "kotlin.String", "kotlin.Boolean", "kotlin.Int", "kotlin.Long", "kotlin.Float",
    "kotlin.Double", "kotlin.Short", "kotlin.Byte" -> fq.substringAfterLast('.')
    else -> null
}

private val directions = mapOf(
    "sqala.asc" to "ASC", "sqala.desc" to "DESC",
    "sqala.ascNullsFirst" to "ASC NULLS FIRST", "sqala.descNullsLast" to "DESC NULLS LAST"
)
private val binary = mapOf(
    IrStatementOrigin.GT to ">", IrStatementOrigin.GTEQ to ">=",
    IrStatementOrigin.LT to "<", IrStatementOrigin.LTEQ to "<=",
    IrStatementOrigin.PLUS to "+", IrStatementOrigin.MINUS to "-",
    IrStatementOrigin.MUL to "*", IrStatementOrigin.DIV to "/", IrStatementOrigin.PERC to "%"
)

internal class ExpressionLowering(private val q: QueryLowering, private val clause: String) {
    private val ir = q.ir
    private val locals = mutableMapOf<IrValueSymbol, IrExpression>()
    private var enclosingAggregate: String? = null

    private fun op(kind: String, vararg args: IrExpression) =
        q.runtime("sqlOp", ir.irString(kind), rest = args.toList())

    private val expanding = mutableSetOf<IrSimpleFunction>()
    private var fragmentSite: IrCall? = null
    private var expansions = 0

    fun translate(e: IrExpression): IrExpression = q.locate(expression(e), fragmentSite ?: e)

    private fun expression(e: IrExpression): IrExpression = when (e) {
        is IrConst -> if (e.value == null) op("NULL") else bind(e)
        // A when subject can be referenced by several branches. IR nodes cannot be shared.
        is IrGetValue -> locals[e.symbol]?.let { translate(it.deepCopyWithSymbols()) } ?: bind(e)
        is IrCall -> call(e)
        is IrConstructorCall -> {
            if (clause != "map" || e.type.classOrNull?.owner?.isData != true || e.arguments.any { it == null }) {
                throw SqlError(e, "Expected a data class projection with all arguments supplied")
            }
            op("tuple", *e.arguments.map { translate(it!!) }.toTypedArray())
        }
        is IrBlock -> block(e)
        is IrWhen -> conditional(e)
        is IrStringConcatenation -> e.arguments.mapIndexed(::textPart).reduce { left, right -> op("||", left, right) }
        is IrTypeOperatorCall -> when (e.operator) {
            IrTypeOperator.IMPLICIT_CAST, IrTypeOperator.IMPLICIT_NOTNULL -> translate(e.argument)
            else -> throw SqlError(e, "Unsupported SQL cast: " + e.operator)
        }
        else -> throw SqlError(e, "Unsupported expression in $clause: " + e::class.simpleName)
    }

    private fun call(e: IrCall): IrExpression {
        val fn = e.symbol.owner
        val name = fn.name.asString()
        val fq = e.fqName
        fun arg(i: Int) = translate(e.arg(i))
        if (e.origin == IrStatementOrigin.GET_PROPERTY) {
            val getter = fn.correspondingPropertySymbol?.owner
            val row = e.arguments.firstOrNull()?.let(::resolve) as? IrGetValue
            if (row != null && getter != null) {
                val column = getter.sqlName("Column")
                q.field(row.symbol, column ?: getter.name.asString())?.let { field ->
                    if (column == null && fn.origin != IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR && fn.body != null) {
                        throw SqlError(e, "Computed property ${getter.name} is not a column; use a row helper")
                    }
                    if (column != null && (column.isEmpty() || '\u0000' in column)) throw SqlError(e, "Invalid SQL column name")
                    if (e.type.scalarKind() == null) throw SqlError(e, "Unsupported SQL column type for ${getter.name}")
                    return field
                }
            }
        }
        if (fq == "sqala.tupleOf") {
            if (clause !in setOf("map", "sortBy", "groupBy")) throw SqlError(e, "Unexpected tuple in $clause")
            return op("tuple", *e.arguments.indices.map(::arg).toTypedArray())
        }
        directions[fq]?.let {
            if (clause != "sortBy") throw SqlError(e, "Use $name only in sortBy")
            return op(it, arg(0))
        }
        val aggregate = fn.sqlName("AggFunction")
        val function = aggregate ?: fn.sqlName("ScalarFunction")
        if (function != null) {
            if (!functionName.matches(function)) throw SqlError(e, "Invalid SQL function name: $function")
            if (fq in setOf("sqala.min", "sqala.max") && e.type.scalarKind() == "Boolean") {
                throw SqlError(e, "PostgreSQL does not support $function(Boolean); use BOOL_AND or BOOL_OR")
            }
            if (aggregate != null) {
                if (clause !in setOf("map", "having", "sortBy")) {
                    throw SqlError(e, "Aggregate $name is not allowed in `$clause`")
                }
                if (enclosingAggregate != null) throw SqlError(e, "Nested aggregate $name is not allowed inside $enclosingAggregate")
                enclosingAggregate = name
            }
            val args = e.arguments.indices.map { index ->
                val value = e.arg(index)
                if (value is IrConst && value.value == null && fq in setOf("sqala.sum", "sqala.avg")) {
                    q.runtime("sqlParam", value, ir.irString("Int"))
                } else arg(index)
            }
            if (aggregate != null) enclosingAggregate = null
            return q.runtime("sqlFunction", ir.irString(function), ir.irBoolean(aggregate != null), rest = args)
        }
        when {
            fq == "sqala.like" -> return op("LIKE", arg(0), arg(1))
            fq == "sqala.Query.asExpr" -> {
                if (fragmentSite != null) throw SqlError(e, "Write subqueries directly in the SQL lambda")
                if (e.type.scalarKind() == null) throw SqlError(e, "A subquery must project one scalar column with map")
                return q.runtime("sqlSubquery", q.lower(e.arg(0)), ir.irBoolean(true))
            }
            name == "EQEQ" -> return equality(e, false)
            fq == "kotlin.Boolean.not" -> {
                val inner = e.arg(0) as? IrCall
                return if (inner?.symbol?.owner?.name?.asString() == "EQEQ") equality(inner, true)
                else op("NOT", arg(0))
            }
            name == "contains" && e.origin in setOf(IrStatementOrigin.IN, IrStatementOrigin.NOT_IN) ->
                return contains(e)
            e.origin == IrStatementOrigin.UMINUS -> return op("negate", arg(0))
            e.origin == IrStatementOrigin.UPLUS -> return arg(0)
            e.origin == IrStatementOrigin.PLUS && e.type.isString() ->
                return op("||", textPart(0, e.arg(0)), textPart(1, e.arg(1)))
        }
        binary[e.origin]?.let { operator ->
            if (operator == "/" || operator == "%") {
                val divisor = (e.arg(1) as? IrConst)?.value as? Number
                if (divisor?.toDouble() == 0.0) throw SqlError(e.arg(1), "Division by zero in SQL expression")
            }
            if (operator == "%" && e.type.scalarKind() in setOf("Float", "Double")) {
                throw SqlError(e, "PostgreSQL does not support % on floating-point values")
            }
            // Comparable comparisons arrive as (left.compareTo(right) <op> 0).
            val inner = e.arg(0) as? IrCall
            if (inner != null && inner.origin == e.origin && inner.symbol.owner.name.asString() == "compareTo") {
                return op(operator, translate(inner.arg(0)), translate(inner.arg(1)))
            }
            return op(operator, arg(0), arg(1))
        }
        if (fn.parent is IrFile && fn.correspondingPropertySymbol == null &&
            (fragmentSite != null || q.fragments.requiresSql(fn) || e.arguments.any { it != null && isRowInput(it) })) {
            return expand(e)
        }
        // A parameter in the SQL lambda may be computed in Kotlin. A call hidden
        // in a substituted body must not be executed, moved or duplicated.
        if (fragmentSite != null && !isStableValue(e)) {
            val label = fn.correspondingPropertySymbol?.owner?.name ?: fn.name
            throw SqlError(e, "Cannot translate $label inside a SQL helper; pass a value instead")
        }
        return bind(e)
    }

    private fun isStableValue(e: IrExpression): Boolean = when (e) {
        is IrConst, is IrGetValue -> true
        is IrCall -> e.stableProperty()?.let {
            it.parent === q.file || !DescriptorVisibilities.isPrivate(it.visibility)
        } == true
        else -> false
    }

    private fun isRowInput(e: IrExpression): Boolean = when (e) {
        is IrGetValue -> q.isRow(e.symbol) || e.symbol in locals
        is IrCall -> e.origin == IrStatementOrigin.GET_PROPERTY &&
            (e.arguments.firstOrNull() as? IrGetValue)?.let { q.isRow(it.symbol) } == true
        else -> false
    }

    private fun expand(call: IrCall): IrExpression {
        val fn = call.symbol.owner
        if (!expanding.add(fn)) throw SqlError(call, "Recursive SQL helper ${fn.name} is not supported")
        // Bound both long chains and exponential expansion of repeated helper calls.
        if (expanding.size > 64 || ++expansions > 1024) throw SqlError(call, "SQL helper expansion is too large")
        val previous = fragmentSite
        try {
            val body = q.fragments.substitute(call, q.file) { arg ->
                isStableValue(arg) || (arg is IrCall && isRowInput(arg) &&
                    arg.symbol.owner.origin == IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR)
            }
            fragmentSite = previous ?: call
            return translate(body)
        } catch (error: SqlError) {
            if (fragmentSite == null) throw error
            throw SqlError(call, error.message.orEmpty())
        } finally {
            fragmentSite = previous
            expanding.remove(fn)
        }
    }

    // PostgreSQL needs at least one text operand for ||. Kotlin string templates
    // also stringify null instead of making the entire concatenation NULL.
    private fun textPart(index: Int, e: IrExpression): IrExpression {
        val value = translate(e)
        return when {
            e.type.isNullable() -> op("nullableText", value)
            index == 0 && !e.type.isString() -> op("text", value)
            else -> value
        }
    }

    private fun equality(e: IrCall, negated: Boolean): IrExpression {
        val left = e.arg(0)
        val right = e.arg(1)
        val literal = (right as? IrConst) ?: (left as? IrConst)
        if (literal != null && (literal.value == null || literal.value is Boolean)) {
            val test = when (literal.value) { true -> "TRUE"; false -> "FALSE"; else -> "NULL" }
            return op(if (negated) "IS NOT $test" else "IS $test", translate(if (literal === right) left else right))
        }
        val nullable = left.type.isNullable() || right.type.isNullable()
        val kind = when {
            nullable -> if (negated) "IS DISTINCT FROM" else "IS NOT DISTINCT FROM"
            else -> if (negated) "<>" else "="
        }
        return op(kind, translate(left), translate(right))
    }

    private fun contains(e: IrCall): IrExpression {
        val collection = e.arg(0)
        val element = translate(e.arg(1))
        return when {
            collection is IrCall && collection.origin == IrStatementOrigin.RANGE ->
                op("BETWEEN", element, translate(collection.arg(0)), translate(collection.arg(1)))
            e.fqName == "sqala.Query.contains" -> {
                if (fragmentSite != null) throw SqlError(e, "Write subqueries directly in the SQL lambda")
                if (e.arg(1).type.scalarKind() == null) throw SqlError(e, "IN requires a scalar column")
                val query = q.runtime("sqlSubquery", q.lower(collection), ir.irBoolean(false))
                op("inQuery", element, q.locate(query, e))
            }
            collection.type.classFqName?.asString() in setOf("kotlin.collections.List", "kotlin.collections.MutableList") -> {
                val kind = (collection.type as? IrSimpleType)?.arguments?.singleOrNull()?.typeOrNull?.scalarKind()
                if (kind == null || kind != e.arg(1).type.scalarKind()) {
                    throw SqlError(collection, "IN requires a list of the same scalar type as the tested expression")
                }
                if (fragmentSite != null && !isStableValue(collection) && !isLiteralList(collection)) {
                    throw SqlError(collection, "Pass the list as a parameter to the SQL helper")
                }
                checkExternal(collection)
                q.runtime("sqlIn", element, collection)
            }
            else -> throw SqlError(e, "Expected a list, a closed range, or a projected query after in")
        }
    }

    private fun isLiteralList(e: IrExpression): Boolean {
        if (e !is IrCall || e.fqName != "kotlin.collections.listOf") return false
        return e.arguments.all { arg ->
            when (arg) {
                is IrVararg -> arg.elements.all { it is IrExpression && isStableValue(it) }
                else -> arg != null && isStableValue(arg)
            }
        }
    }

    private fun resolve(e: IrExpression): IrExpression = when {
        e is IrTypeOperatorCall && e.operator == IrTypeOperator.IMPLICIT_CAST -> resolve(e.argument)
        e is IrGetValue && e.symbol in locals -> resolve(locals.getValue(e.symbol))
        else -> e
    }

    // K2 stores the receiver of ?. and the left side of ?: in a temporary.
    private fun block(e: IrBlock): IrExpression {
        val temp = e.statements.firstOrNull() as? IrVariable
        val branches = e.statements.lastOrNull() as? IrWhen
        if (temp?.initializer == null || branches == null || e.statements.size != 2) {
            throw SqlError(e, "Unsupported block in $clause")
        }
        locals[temp.symbol] = temp.initializer!!
        return when (e.origin) {
            IrStatementOrigin.ELVIS -> op("COALESCE", translate(temp.initializer!!), translate(branches.branches.first().result))
            IrStatementOrigin.SAFE_CALL -> {
                val access = branches.branches.last().result as? IrCall
                if (access?.origin != IrStatementOrigin.GET_PROPERTY) throw SqlError(e, "Expected ?.property")
                translate(access)
            }
            IrStatementOrigin.WHEN -> conditional(branches)
            else -> throw SqlError(e, "Unsupported block in $clause")
        }
    }

    private fun conditional(e: IrWhen): IrExpression {
        if (e.type.scalarKind() == null) throw SqlError(e, "SQL CASE branches must have one scalar result type")
        val first = e.branches.first()
        val last = e.branches.last()
        return when (e.origin) {
            IrStatementOrigin.ANDAND -> op("AND", translate(first.condition), translate(first.result))
            IrStatementOrigin.OROR -> op("OR", translate(first.condition), translate(last.result))
            else -> {
                val args = e.branches.dropLast(1).flatMap { listOf(translate(it.condition), translate(it.result)) }
                op("CASE", *(args + translate(last.result)).toTypedArray())
            }
        }
    }

    private fun bind(e: IrExpression): IrExpression {
        val kind = e.type.scalarKind() ?: throw SqlError(e, "Unsupported SQL parameter type: " + e.type.classFqName)
        checkExternal(e)
        return q.runtime("sqlParam", e, ir.irString(kind))
    }

    // Never move a reference to a removed lambda parameter into the surrounding method.
    private fun checkExternal(e: IrExpression) {
        e.acceptVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
            override fun visitCall(expression: IrCall) {
                if (expression.isSqlMarker() || q.fragments.requiresSql(expression.symbol.owner) || expression.queryClause != null ||
                    expression.symbol.owner.sqlName("AggFunction") != null ||
                    expression.symbol.owner.sqlName("ScalarFunction") != null) {
                    throw SqlError(expression, "SQL expressions cannot be evaluated as Kotlin parameters")
                }
                expression.acceptChildrenVoid(this)
            }
            override fun visitGetValue(expression: IrGetValue) {
                if (q.isRow(expression.symbol) || expression.symbol in locals) {
                    throw SqlError(e, "Unsupported row expression in `$clause`; use an annotated SQL function")
                }
            }
        })
    }
}
