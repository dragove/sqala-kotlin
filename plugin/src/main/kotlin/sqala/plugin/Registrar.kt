@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package sqala.plugin

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocation
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.fileMappingTracker
import org.jetbrains.kotlin.config.messageCollector
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter
import org.jetbrains.kotlin.incremental.components.ICFileMappingTracker
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.patchDeclarationParents
import org.jetbrains.kotlin.ir.visitors.IrTransformer

@OptIn(ExperimentalCompilerApi::class, org.jetbrains.kotlin.config.MessageCollectorAccess::class)
class SqalaRegistrar : CompilerPluginRegistrar() {
    override val pluginId = "sqala"
    override val supportsK2 = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        FirExtensionRegistrarAdapter.registerExtension(SqalaFirRegistrar(configuration.fileMappingTracker))
        IrGenerationExtension.registerExtension(SqalaExtension(configuration.messageCollector, configuration.fileMappingTracker))
    }
}

internal class SqlError(val at: IrElement, message: String) : RuntimeException(message)

internal val IrCall.fqName: String
    get() {
        val fn = symbol.owner
        // Query methods called on SelectQueryN are K2 fake overrides.
        val declaration = if (fn.isFakeOverride) fn.overriddenSymbols.singleOrNull()?.owner ?: fn else fn
        return declaration.fqNameWhenAvailable?.asString().orEmpty()
    }

// A query can start anywhere (a field initializer, a helper, a branch, a call argument).
// Match the resolved DSL declarations, never a similarly named Kotlin collection method.
internal inline fun isQueryClause(name: String, owner: () -> String): Boolean = when (name) {
    "from" -> owner() == "sqala"
    "on" -> owner() in joinOwners
    "filter", "map", "groupBy", "having", "sortBy" -> owner() in selectOwners
    else -> false
}

private val joinOwners = setOf("sqala.Join2", "sqala.Join3")
private val selectOwners = setOf("sqala.SelectQuery1", "sqala.SelectQuery2", "sqala.SelectQuery3")
internal val joinConditions = joinOwners.map { "$it.on" }.toSet()
internal val joins = setOf("sqala.SelectQuery1", "sqala.SelectQuery2").flatMap {
    listOf("$it.join", "$it.leftJoin", "$it.rightJoin")
}.toSet()

internal val IrCall.queryClause: String?
    get() = symbol.owner.name.asString().takeIf { isQueryClause(it) { fqName.substringBeforeLast('.') } }

private class SqalaExtension(
    private val messages: MessageCollector,
    private val tracker: ICFileMappingTracker?,
) : IrGenerationExtension {
    private fun report(file: IrFile, at: IrElement, message: String) {
        val entry = file.fileEntry
        val offset = at.startOffset.coerceAtLeast(0)
        val location = CompilerMessageLocation.create(
            entry.name, entry.getLineNumber(offset) + 1, entry.getColumnNumber(offset) + 1, null
        )
        messages.report(CompilerMessageSeverity.ERROR, "sqala: $message", location)
    }

    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val analysis = QueryAnalysis(RowFragments(moduleFragment, tracker), ::report)
        for (file in moduleFragment.files) {
            var changed = false
            file.transformChildren(object : IrTransformer<Unit>() {
                override fun visitCall(expression: IrCall, data: Unit): IrExpression = try {
                    if (expression.queryClause == null) {
                        analysis.checkPagination(expression)
                        expression.transformChildren(this, data)
                        expression
                    } else {
                        changed = true
                        QueryLowering(pluginContext, file, expression, analysis).lower(expression)
                    }
                } catch (error: SqlError) {
                    report(file, error.at, error.message.orEmpty())
                    analysis.failed.add(expression)
                    expression
                }
            }, Unit)
            // Inlined fragments and subquery decoders have moved out of SQL lambdas.
            if (changed) file.patchDeclarationParents()
        }
        // A val or a query helper may be declared later, even in a different file.
        moduleFragment.files.forEach(analysis::check)
    }
}
