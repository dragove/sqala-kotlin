@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package sqala.plugin

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.getAnnotation
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.ir.visitors.IrTransformer
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames

internal fun IrAnnotationContainer.sqlName(annotation: String): String? {
    val a = getAnnotation(FqName("sqala.$annotation")) ?: return null
    return (a.arguments.firstOrNull() as? IrConst)?.value as? String
}

internal fun IrCall.arg(index: Int): IrExpression =
    arguments.getOrNull(index) ?: throw SqlError(this, "Missing argument for " + symbol.owner.name)

// Transform only the query-building part. Normal Kotlin locals and branches stay intact.
internal class QueryLowering(
    private val context: IrPluginContext,
    private val file: IrFile,
    root: IrCall,
    private val analysis: QueryAnalysis
) : IrTransformer<Unit>() {
    private val finder = context.finderForSource(file)
    val ir = DeclarationIrBuilder(context, file.symbol, root.startOffset, root.endOffset)
    private val scopes = mutableListOf<List<IrValueSymbol>>()

    fun lower(expression: IrExpression): IrExpression = expression.transform(this, Unit)

    fun locate(code: IrExpression, at: IrExpression): IrExpression {
        analysis.locate(code, file, at)
        return code
    }

    // K2's regular inliner runs later. Only expand simple, visible fragments here.
    // Do not duplicate calls with side effects when substituting an argument twice.
    fun inlineFragment(call: IrCall): IrExpression? {
        val fn = call.symbol.owner
        if (!fn.isInline || fn.parent !is IrFile || fn.typeParameters.isNotEmpty()) return null
        val statements = (fn.body as? IrBlockBody)?.statements
        val value = (statements?.singleOrNull() as? IrReturn)?.value ?: return null
        val bindings = fn.parameters.mapIndexed { index, p ->
            val arg = call.arg(index)
            if (arg !is IrConst && arg !is IrGetValue) {
                throw SqlError(arg, "Bind this inline argument to a val first")
            }
            p.symbol to arg
        }.toMap()
        return value.deepCopyWithSymbols(file).transform(object : IrTransformer<Unit>() {
            override fun visitGetValue(expression: IrGetValue, data: Unit): IrExpression =
                bindings[expression.symbol]?.deepCopyWithSymbols(file) ?: expression
        }, Unit)
    }

    fun field(symbol: IrValueSymbol, name: String): IrExpression? {
        for (i in scopes.indices.reversed()) {
            val slot = scopes[i].indexOf(symbol)
            if (slot >= 0) return with(ir) {
                runtime("sqlField", irInt(scopes.lastIndex - i), irInt(slot), irString(name))
            }
        }
        return null
    }

    fun isRow(symbol: IrValueSymbol) = scopes.any { symbol in it }

    // SQL fields are consumed by ExpressionLowering. Any row left in ordinary Kotlin
    // code (e.g. byId(outer.id)) would reference a lambda parameter we erase.
    override fun visitGetValue(expression: IrGetValue, data: Unit): IrExpression {
        if (isRow(expression.symbol)) {
            throw SqlError(expression, "Row reference escaped into Kotlin code; move the correlation into a query filter")
        }
        return expression
    }

    fun runtime(name: String, vararg args: IrExpression, rest: List<IrExpression>? = null): IrCall {
        val target = finder.findFunctions(CallableId(FqName("sqala"), Name.identifier(name))).single()
        return ir.irCall(target).apply {
            analysis.generated[this] = name
            args.forEachIndexed { index, arg -> arguments[index] = arg }
            if (rest != null) {
                val element = target.owner.parameters.last().varargElementType!!
                arguments[args.size] = ir.irVararg(element, rest)
            }
        }
    }

    private fun table(call: IrCall): IrExpression {
        val type = call.typeArguments.singleOrNull()
        val klass = type?.classOrNull?.owner ?: throw SqlError(call, "Expected a concrete table type")
        if (type.scalarKind() != null) throw SqlError(call, "Expected a table model, not a scalar type")
        val name = klass.sqlName("Table") ?: klass.name.asString()
        if (name.isEmpty() || '\u0000' in name) throw SqlError(call, "Invalid SQL table name")
        return ir.irString(name)
    }

    private fun typed(call: IrCall, result: IrCall): IrCall {
        result.type = call.type
        (call.type as IrSimpleType).arguments.forEachIndexed { i, arg -> result.typeArguments[i] = arg.typeOrNull }
        return result
    }

    private fun wrap(call: IrCall, ast: IrExpression): IrCall {
        val type = call.type as IrSimpleType
        val factory = when (type.classFqName?.asString()) {
            "sqala.SelectQuery2" -> "sqlSelect2"
            "sqala.SelectQuery3" -> "sqlSelect3"
            "sqala.Query" -> "sqlProject"
            else -> throw SqlError(call, "Unknown query result type")
        }
        val wrapped = if (factory == "sqlProject") runtime(factory, ast, decoder(call)) else runtime(factory, ast)
        return typed(call, wrapped)
    }

    private val rowType by lazy {
        finder.findFunctions(CallableId(FqName("sqala"), Name.identifier("sqlRead")))
            .single().owner.parameters.first().type
    }

    // A plain from<User>() can be fetched without a projection. Use column names for
    // SELECT * so physical column order and extra columns do not affect decoding.
    private fun entityDecoder(call: IrCall): IrExpression {
        val type = call.typeArguments.single() ?: return ir.irNull()
        val klass = type.classOrNull?.owner ?: return ir.irNull()
        val ctor = klass.primaryConstructor ?: return ir.irNull()
        if (!klass.isData || klass.typeParameters.isNotEmpty() ||
            ctor.visibility !in setOf(DescriptorVisibilities.PUBLIC, DescriptorVisibilities.INTERNAL) ||
            ctor.parameters.any { it.type.scalarKind() == null }) return ir.irNull()

        val fn = context.irFactory.buildFun {
            name = SpecialNames.ANONYMOUS
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            visibility = DescriptorVisibilities.LOCAL
            returnType = type
            startOffset = call.startOffset
            endOffset = call.endOffset
        }
        fn.parent = file // Patched to its enclosing declaration after lowering.
        val row = fn.addValueParameter("row", rowType)
        val properties = klass.properties.associateBy { it.name }
        val create = ir.irCallConstructor(ctor.symbol, emptyList())
        ctor.parameters.forEachIndexed { i, param ->
            val name = properties[param.name]?.sqlName("Column") ?: param.name.asString()
            val read = runtime("sqlReadField", ir.irGet(row), ir.irString(name), ir.irString(param.type.scalarKind()!!))
            create.arguments[i] = ir.irAs(read, param.type)
        }
        val builder = DeclarationIrBuilder(context, fn.symbol, call.startOffset, call.endOffset)
        fn.body = builder.irBlockBody { +irReturn(create) }
        return IrFunctionExpressionImpl(
            call.startOffset, call.endOffset, context.irBuiltIns.functionN(1).typeWith(rowType, type),
            fn, IrStatementOrigin.LAMBDA
        )
    }

    // Keep the projection's original constructors (including nested tupleOf calls),
    // replacing only their leaves with sequential row reads. No reflection or SQL parsing.
    private fun decoder(call: IrCall): IrFunctionExpression {
        val lambda = call.arg(1) as IrFunctionExpression
        val fn = lambda.function
        val result = ((fn.body as IrBlockBody).statements.single() as IrReturn).value
        fn.parameters = emptyList()
        val row = fn.addValueParameter("row", rowType)
        var index = 0
        fun decode(e: IrExpression): IrExpression {
            if (e is IrConstructorCall || (e is IrCall && e.fqName == "sqala.tupleOf")) {
                for (i in e.arguments.indices) {
                    e.arguments[i] = decode(e.arguments[i]!!)
                }
                return e
            }
            val kind = e.type.scalarKind()
                ?: throw SqlError(e, "Project scalar fields, tupleOf or a data class with explicit fields")
            return with(ir) {
                irAs(runtime("sqlRead", irGet(row), irInt(++index), irString(kind)), e.type)
            }
        }
        val builder = DeclarationIrBuilder(context, fn.symbol, fn.startOffset, fn.endOffset)
        fn.body = builder.irBlockBody { +irReturn(decode(result)) }
        lambda.type = context.irBuiltIns.functionN(1).typeWith(rowType, fn.returnType)
        return lambda
    }

    override fun visitCall(expression: IrCall, data: Unit): IrExpression {
        when (val clause = expression.queryClause) {
            null -> {
                analysis.checkPagination(expression)
                expression.transformChildren(this, data)
                return expression
            }
            "from" -> return typed(expression, runtime("sqlFrom", table(expression), entityDecoder(expression)))
            "on" -> {
                val join = expression.arg(0) as? IrCall
                    ?: throw SqlError(expression, "Use on directly after join")
                val kind = when (join.symbol.owner.name.asString()) {
                    "join" -> "INNER"
                    "leftJoin" -> "LEFT"
                    "rightJoin" -> "RIGHT"
                    else -> throw SqlError(join, "Unsupported join")
                }
                val ast = runtime("sqlJoin", lower(join.arg(0)), ir.irString(kind), table(join), body(expression))
                return wrap(expression, ast)
            }
            else -> {
                val receiver = lower(expression.arg(0))
                val value = body(expression)
                if (expression.type.classFqName?.asString() == "sqala.SelectQuery1") {
                    return typed(expression, runtime("sqlSelect1", receiver, ir.irString(clause), value))
                }
                return wrap(expression, runtime("sqlClause", receiver, ir.irString(clause), value))
            }
        }
    }

    private fun body(call: IrCall): IrExpression {
        val function = (call.arg(1) as? IrFunctionExpression)?.function
            ?: throw SqlError(call, "Expected a lambda literal")
        val statements = (function.body as? IrBlockBody)?.statements
        val result = (statements?.singleOrNull() as? IrReturn)?.value
            ?: throw SqlError(call, "Use a single expression in the SQL lambda")
        scopes.add(function.parameters.map { it.symbol })
        return try {
            ExpressionLowering(this, call.symbol.owner.name.asString()).translate(result)
        } finally {
            scopes.removeAt(scopes.lastIndex)
        }
    }
}
