@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package sqala.plugin

import java.io.File
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.incremental.components.ICFileMappingTracker
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrTransformer
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.name.FqName

private val compileTimeOnly = FqName(COMPILE_TIME_ONLY)
internal fun IrSimpleFunction.isSqlFunction() = sqlName("ScalarFunction") != null || sqlName("AggFunction") != null
internal fun IrSimpleFunction.isCompileTimeOnly() = hasAnnotation(compileTimeOnly) || isSqlFunction()

// Only copy expressions into SQL call sites. The original declarations, and their
// ordinary Kotlin calls, keep Kotlin semantics. Index before lowering mutates IR.
internal class RowFragments(module: IrModuleFragment, tracker: ICFileMappingTracker?) {
    private val bodies = mutableMapOf<IrSimpleFunction, IrExpression>()
    private val requiresSql = mutableSetOf<IrSimpleFunction>()
    private val expanded = mutableSetOf<IrSimpleFunction>()

    init {
        for (file in module.files) {
            var reusable = false
            for (fn in file.declarations.filterIsInstance<IrSimpleFunction>()) {
                if (fn.typeParameters.isNotEmpty() || fn.isSuspend || fn.returnType.scalarKind() == null) continue
                if (fn.isSqlFunction()) continue
                val body = fn.body as? IrBlockBody ?: continue
                val result = body.statements.singleOrNull() as? IrReturn ?: continue
                bodies[fn] = result.value
                if (fn.hasAnnotation(compileTimeOnly)) requiresSql += fn
                if (fn.parameters.isNotEmpty() && !DescriptorVisibilities.isPrivate(fn.visibility)) reusable = true
            }
            // On the first use in a new file there is no previous call edge yet.
            // Keep potential definitions visible without recompiling all callers.
            if (reusable) tracker?.recordSourceReferencedByCompilerPlugin(File(file.fileEntry.name))
        }

        // A wrapper around count(), including a zero-argument or nested wrapper,
        // is an SQL expression even when none of its arguments references a row.
        val callers = mutableMapOf<IrSimpleFunction, MutableList<IrSimpleFunction>>()
        for ((fn, body) in bodies) {
            body.acceptVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
                override fun visitFunctionExpression(expression: IrFunctionExpression) = Unit
                override fun visitCall(expression: IrCall) {
                    val callee = expression.symbol.owner
                    // A query factory can run normally after its clauses are lowered.
                    if (callee.isCompileTimeOnly() && expression.queryClause == null && expression.fqName !in joins) {
                        requiresSql += fn
                    }
                    if (callee in bodies) callers.getOrPut(callee) { mutableListOf() }.add(fn)
                    expression.acceptChildrenVoid(this)
                }
            })
        }
        val pending = ArrayDeque(requiresSql)
        while (pending.isNotEmpty()) {
            for (fn in callers[pending.removeFirst()].orEmpty()) {
                if (requiresSql.add(fn)) pending.addLast(fn)
            }
        }
    }

    fun requiresSql(fn: IrSimpleFunction) = fn in requiresSql
    fun wasExpanded(fn: IrSimpleFunction) = fn in expanded

    fun substitute(call: IrCall, file: IrFile, isArgument: (IrExpression) -> Boolean): IrExpression {
        val fn = call.symbol.owner
        val body = bodies[fn] ?: throw SqlError(call,
            "SQL helper ${fn.name} must be a visible, non-generic top-level function returning one scalar expression")
        expanded += fn
        val bindings = fn.parameters.mapIndexed { index, param ->
            val arg = call.arg(index)
            if (!isArgument(arg)) {
                throw SqlError(arg, "Pass a row, column, constant or variable to ${fn.name}; bind other values to a val first")
            }
            param.symbol to arg
        }.toMap()
        return body.deepCopyWithSymbols(file).transform(object : IrTransformer<Unit>() {
            override fun visitGetValue(expression: IrGetValue, data: Unit): IrExpression =
                bindings[expression.symbol]?.deepCopyWithSymbols(file) ?: expression
        }, Unit)
    }
}
