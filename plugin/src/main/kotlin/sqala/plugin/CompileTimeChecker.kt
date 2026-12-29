package sqala.plugin

import org.jetbrains.kotlin.config.AnalysisFlag
import org.jetbrains.kotlin.config.AnalysisFlags
import org.jetbrains.kotlin.config.LanguageVersionSettings
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactoryToRendererMap
import org.jetbrains.kotlin.diagnostics.KtDiagnosticsContainer
import org.jetbrains.kotlin.diagnostics.error1
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory
import org.jetbrains.kotlin.diagnostics.rendering.CommonRenderers
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirLanguageSettingsComponent
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.SessionConfiguration
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirQualifiedAccessExpressionChecker
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.isMetadataCompilation
import org.jetbrains.kotlin.fir.languageVersionSettings
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.psi.KtElement

internal object SqalaErrors : KtDiagnosticsContainer() {
    val SQALA_COMPILE_TIME_ONLY by error1<KtElement, String>()
    override fun getRendererFactory(): BaseDiagnosticRendererFactory = Messages

    private object Messages : BaseDiagnosticRendererFactory() {
        override val MAP by KtDiagnosticFactoryToRendererMap("Sqala") {
            it.put(SQALA_COMPILE_TIME_ONLY, "sqala: {0}", CommonRenderers.STRING)
        }
    }
}

internal const val COMPILE_TIME_ONLY = "sqala.CompileTimeOnly"
private val compileTimeOnly = ClassId.topLevel(FqName(COMPILE_TIME_ONLY))
private val scalar = ClassId.topLevel(FqName("sqala.ScalarFunction"))
private val aggregate = ClassId.topLevel(FqName("sqala.AggFunction"))

// Only the session with our checkers should opt in to the throwing DSL stubs.
// IDEA creates FIR sessions from module settings, not the CLI configuration.
@OptIn(SessionConfiguration::class)
internal fun FirSession.enableSqlDsl() {
    val settings = languageVersionSettings
    val optIns = settings.getFlag(AnalysisFlags.optIn)
    if (COMPILE_TIME_ONLY in optIns) return
    val enabled = object : LanguageVersionSettings by settings {
        private val markers = optIns + COMPILE_TIME_ONLY

        @Suppress("UNCHECKED_CAST")
        override fun <T> getFlag(flag: AnalysisFlag<T>): T =
            if (flag == AnalysisFlags.optIn) markers as T else settings.getFlag(flag)
    }
    register(FirLanguageSettingsComponent::class, FirLanguageSettingsComponent(enabled, isMetadataCompilation))
}

internal fun FirQualifiedAccessExpression.target() =
    (calleeReference as? FirResolvedNamedReference)?.resolvedSymbol as? FirNamedFunctionSymbol

internal fun FirNamedFunctionSymbol.isClause() =
    isQueryClause(name.asString()) { callableId.asSingleFqName().parent().asString() }

// Report on the callee, not the whole receiver chain. IR still checks that a
// permitted call really was translated, including uses hidden behind helpers.
internal class CompileTimeChecker(
    private val isFragment: (FirNamedFunctionSymbol) -> Boolean,
) : FirQualifiedAccessExpressionChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirQualifiedAccessExpression) {
        if (expression !is FirFunctionCall && expression !is FirCallableReferenceAccess) return
        val fn = expression.target() ?: return
        val session = context.session
        fun FirNamedFunctionSymbol.sqlFunction() = hasAnnotation(scalar, session) || hasAnnotation(aggregate, session)
        if (!fn.hasAnnotation(compileTimeOnly, session) && !fn.sqlFunction()) return

        val name = fn.name.asString()
        val id = fn.callableId.asSingleFqName().asString()
        // A local variable (including the subject of when (val x = ...))
        // doesn't introduce a new SQL scope. A nested Kotlin lambda does.
        val owner = context.containingDeclarations.lastOrNull { it is FirFunctionSymbol<*> }
        val message = when {
            expression is FirCallableReferenceAccess ->
                "Cannot take a reference to $name; the sqala compiler must translate a direct call"
            id in joinConditions && (expression.explicitReceiver as? FirFunctionCall)?.target()
                ?.callableId?.asSingleFqName()?.asString() !in joins -> "Use on directly after join"
            fn.isClause() -> {
                if (expression is FirFunctionCall && name != "from" &&
                    expression.argumentList.arguments.singleOrNull()?.unwrapAnonymousFunctionExpression() == null
                ) "Pass a lambda literal to $name" else return
            }
            id == "sqala.sqlOnly" -> {
                if (owner is FirNamedFunctionSymbol && owner.sqlFunction()) return
                "Use sqlOnly only as the body of a @ScalarFunction or @AggFunction"
            }
            id in joins -> {
                if (context.containingElements.any {
                    it is FirFunctionCall && it.explicitReceiver === expression &&
                        it.target()?.callableId?.asSingleFqName()?.asString() in joinConditions
                }) return
                "Use on directly after $name"
            }
            owner is FirNamedFunctionSymbol && isFragment(owner) -> return
            owner is FirAnonymousFunctionSymbol -> context.sqlUseError(expression, owner, fn) ?: return
            else -> "Use $name only inside a SQL lambda"
        }
        reporter.reportOn(expression.calleeReference.source ?: expression.source, SqalaErrors.SQALA_COMPILE_TIME_ONLY, message)
    }

    // Stop at the clause owning this exact lambda. An aggregate in a nested
    // SELECT has its own scope, and a collection lambda is never a SQL scope.
    private fun CheckerContext.sqlUseError(
        expression: FirQualifiedAccessExpression,
        owner: FirAnonymousFunctionSymbol,
        fn: FirNamedFunctionSymbol,
    ): String? {
        val isAggregate = fn.hasAnnotation(aggregate, session)
        var enclosing: String? = null
        for (parent in containingElements.asReversed()) {
            if (parent !is FirFunctionCall || parent === expression) continue
            val called = parent.target() ?: continue
            if (called.isClause() && parent.argumentList.arguments.any {
                it.unwrapAnonymousFunctionExpression()?.symbol == owner
            }) {
                val clause = called.name.asString()
                return when {
                    isAggregate -> aggregateError(fn.name.asString(), clause, enclosing)
                    fn.callableId.asSingleFqName().asString() in sortDirections && clause != "sortBy" ->
                        "Use ${fn.name} only in sortBy"
                    else -> null
                }
            }
            if (isAggregate && enclosing == null && called.hasAnnotation(aggregate, session)) {
                enclosing = called.name.asString()
            }
        }
        return "Use ${fn.name} only inside a SQL lambda"
    }
}
