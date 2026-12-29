package sqala.plugin

import java.io.File
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.DeclarationCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirFileChecker
import org.jetbrains.kotlin.fir.analysis.checkers.unwrapVarargValue
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.utils.isInline
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildAnnotation
import org.jetbrains.kotlin.fir.expressions.builder.buildAnnotationArgumentMapping
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildVarargArgumentsExpression
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.firProvider
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneTypeOrNull
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.visitors.FirVisitor
import org.jetbrains.kotlin.incremental.components.ICFileMappingTracker
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.types.ConstantValueKind

internal class SqalaFirRegistrar(private val tracker: ICFileMappingTracker?) : FirExtensionRegistrar() {
    override fun ExtensionRegistrarContext.configurePlugin() {
        +{ session: FirSession -> FragmentCheckers(session, tracker) }
    }
}

private class FragmentCheckers(session: FirSession, tracker: ICFileMappingTracker?) : FirAdditionalCheckersExtension(session) {
    override val declarationCheckers = object : DeclarationCheckers() {
        override val fileCheckers = setOf(FragmentUsage(session, tracker))
    }
}

// Track both ends of a cross-file call, including mixed inline/non-inline chains.
// K2 also reads @Suppress before running function checkers, well before IR lowering.
@OptIn(DirectDeclarationsAccess::class)
private class FragmentUsage(
    private val session: FirSession,
    private val tracker: ICFileMappingTracker?,
) : FirFileChecker(MppCheckerKind.Common) {
    private val used by lazy { findFragments() }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirFile) {
        if (session.firProvider.isPhasedFirAllowed) return // Don't force lazy IDE bodies.
        // Even a file with no inline declarations may call a helper in another file.
        val fragments = used
        for (fn in declaration.declarations) {
            if (fn is FirNamedFunction && fn.isInline && fn in fragments) suppressInlineWarning(fn)
        }
    }

    private fun findFragments(): Set<FirNamedFunction> {
        val provider = session.firProvider
        val files = provider.symbolProvider.symbolNamesProvider.getPackageNames().orEmpty()
            .flatMap { provider.getFirFilesByPackage(FqName(it)) }
        val candidates = files.asSequence().flatMap { it.declarations }.filterIsInstance<FirNamedFunction>()
            .filter { it.typeParameters.isEmpty() && it.body?.statements?.singleOrNull() is FirReturnExpression }
            .associateBy { it.symbol }
        if (candidates.isEmpty()) return emptySet()
        val fragments = mutableSetOf<FirNamedFunction>()
        val crossFile = mutableSetOf<FirFile>()

        // Follow resolved calls, including nested helpers declared in other files.
        class UsageVisitor(val caller: FirFile) : FirVisitor<Unit, Boolean>() {
            override fun visitElement(element: FirElement, data: Boolean) = element.acceptChildren(this, data)

            private fun mark(call: FirFunctionCall?, expand: Boolean) {
                val fragment = candidates[call?.target()] ?: return
                if (!expand && !fragment.isInline) return // A query factory needs no body substitution.
                val source = provider.getFirCallableContainerFile(fragment.symbol)
                if (source != null && source !== caller) {
                    crossFile += source
                    crossFile += caller
                }
                if (fragments.add(fragment) && expand) fragment.body?.accept(this, true)
            }

            override fun visitFunctionCall(functionCall: FirFunctionCall, data: Boolean) {
                val id = functionCall.target()?.callableId
                if (id != null && isQueryClause(id.callableName.asString()) { id.asSingleFqName().parent().asString() }) {
                    val receiver = functionCall.explicitReceiver
                    mark(receiver as? FirFunctionCall, expand = false)
                    receiver?.accept(this, false)
                    functionCall.argumentList.accept(this, true)
                    return
                }
                if (data) mark(functionCall, expand = true) // Inside a SQL lambda or another fragment.
                functionCall.acceptChildren(this, data)
            }

            private fun FirFunctionCall.target() =
                (calleeReference as? FirResolvedNamedReference)?.resolvedSymbol as? FirNamedFunctionSymbol
        }
        files.forEach { it.accept(UsageVisitor(it), false) }
        crossFile.forEach { file ->
            file.sourceFile?.path?.let { tracker?.recordSourceReferencedByCompilerPlugin(File(it)) }
        }
        return fragments
    }
}

private fun suppressInlineWarning(fn: FirNamedFunction) {
    val warning = "NOTHING_TO_INLINE"
    val suppress = StandardClassIds.Annotations.Suppress
    val names = StandardClassIds.Annotations.ParameterNames.suppressNames
    val existing = fn.annotations.firstOrNull { it.annotationTypeRef.coneTypeOrNull?.classId == suppress }
    val previous = existing?.argumentMapping?.mapping?.get(names)?.unwrapVarargValue().orEmpty()
    if (previous.any { (it as? FirLiteralExpression)?.value == warning }) return
    val args = buildAnnotationArgumentMapping {
        mapping[names] = buildVarargArgumentsExpression {
            val string = StandardClassIds.String.constructClassLikeType()
            coneElementTypeOrNull = string
            coneTypeOrNull = StandardClassIds.Array.constructClassLikeType(arrayOf(string))
            arguments += previous
            arguments += buildLiteralExpression(null, ConstantValueKind.String, warning, setType = true)
        }
    }
    if (existing != null) existing.replaceArgumentMapping(args)
    else fn.replaceAnnotations(fn.annotations + buildAnnotation {
        annotationTypeRef = buildResolvedTypeRef { coneType = suppress.constructClassLikeType() }
        argumentMapping = args
    })
}
