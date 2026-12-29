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
import org.jetbrains.kotlin.config.messageCollector
import org.jetbrains.kotlin.ir.IrElement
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
        IrGenerationExtension.registerExtension(SqalaExtension(configuration.messageCollector))
    }
}

internal class SqlError(val at: IrElement, message: String) : RuntimeException(message)

internal val IrCall.fqName: String get() = symbol.owner.fqNameWhenAvailable?.asString().orEmpty()

// A query can start anywhere (a field initializer, a helper, a branch, a call argument).
// Match the resolved DSL declarations, never a similarly named Kotlin collection method.
internal val IrCall.queryClause: String?
    get() {
        val name = symbol.owner.name.asString()
        return when (name) {
            "from" -> name.takeIf { fqName == "sqala.from" }
            "on" -> name.takeIf { fqName == "sqala.Join2.on" || fqName == "sqala.Join3.on" }
            "filter", "map", "groupBy", "having", "sortBy" -> when (fqName.substringBeforeLast('.')) {
                "sqala.SelectQuery1", "sqala.SelectQuery2", "sqala.SelectQuery3" -> name
                else -> null
            }
            else -> null
        }
    }

private class SqalaExtension(private val messages: MessageCollector) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        for (file in moduleFragment.files) {
            var changed = false
            file.transformChildren(object : IrTransformer<Unit>() {
                override fun visitCall(expression: IrCall, data: Unit): IrExpression {
                    if (expression.queryClause == null) {
                        expression.transformChildren(this, data)
                        return expression
                    }
                    return try {
                        changed = true
                        QueryLowering(pluginContext, file, expression).lower(expression)
                    } catch (error: SqlError) {
                        val entry = file.fileEntry
                        val offset = error.at.startOffset.coerceAtLeast(0)
                        val location = CompilerMessageLocation.create(
                            entry.name, entry.getLineNumber(offset) + 1, entry.getColumnNumber(offset) + 1, null
                        )
                        messages.report(CompilerMessageSeverity.ERROR, "sqala: " + error.message, location)
                        expression
                    }
                }
            }, Unit)
            // Inlined fragments and subquery decoders have moved out of SQL lambdas.
            if (changed) file.patchDeclarationParents()
        }
    }
}
