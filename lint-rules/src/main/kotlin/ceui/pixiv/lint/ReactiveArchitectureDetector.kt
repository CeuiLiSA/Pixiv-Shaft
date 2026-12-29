package ceui.pixiv.lint

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UCatchClause
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UFile
import org.jetbrains.uast.UImportStatement
import org.jetbrains.uast.ULambdaExpression
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UTypeReferenceExpression
import org.jetbrains.uast.getParentOfType
import org.jetbrains.uast.visitor.AbstractUastVisitor

/**
 * Enforces single reactive primitive discipline (`StateFlow` / `SharedFlow` for new code,
 * no mixing `LiveData` and `StateFlow`/`SharedFlow` in the same file outside explicit bridges)
 * and guards against `runCatching` swallowing `CancellationException` in suspending code.
 */
class ReactiveArchitectureDetector : Detector(), SourceCodeScanner {

    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(UFile::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler? {
        if (context.isTestSource) return null
        val contents = context.getContents() ?: return null
        val mayHaveLiveData = contents.contains("LiveData") || contents.contains("androidx.lifecycle.*")
        val mayHaveFlow = contents.contains("StateFlow") ||
            contents.contains("SharedFlow") ||
            contents.contains("stateIn") ||
            contents.contains("shareIn") ||
            contents.contains("kotlinx.coroutines.flow.*")
        val mayHaveRunCatching = contents.contains("runCatching")
        if (!mayHaveLiveData && !mayHaveFlow && !mayHaveRunCatching) return null

        return object : UElementHandler() {
            override fun visitFile(node: UFile) {
                val relKey = ArchitectureBaselines.relativeSourceKey(context)
                val pkg = node.packageName
                var firstLiveDataNode: UElement? = null
                var firstFlowNode: UElement? = null

                // Fast pass over imports first — resolves the majority of files in O(imports).
                if (mayHaveLiveData || mayHaveFlow) {
                    for (imp in node.imports) {
                        val raw = imp.importReference?.asSourceString() ?: continue
                        if (firstLiveDataNode == null && mayHaveLiveData && raw.contains("LiveData")) {
                            if (isLiveDataFqn(resolveImportFqn(imp, raw))) {
                                firstLiveDataNode = imp
                            }
                        }
                        if (firstFlowNode == null && mayHaveFlow &&
                            (raw.contains("StateFlow") || raw.contains("SharedFlow"))
                        ) {
                            if (isFlowStateFqn(resolveImportFqn(imp, raw))) {
                                firstFlowNode = imp
                            }
                        }
                    }
                }

                val needTypeWalk = (mayHaveLiveData && firstLiveDataNode == null) ||
                    (mayHaveFlow && firstFlowNode == null)

                if (needTypeWalk || mayHaveRunCatching) {
                    node.accept(object : AbstractUastVisitor() {
                        override fun visitTypeReferenceExpression(node: UTypeReferenceExpression): Boolean {
                            if (!needTypeWalk || (firstLiveDataNode != null && firstFlowNode != null)) {
                                return super.visitTypeReferenceExpression(node)
                            }
                            val text = node.sourcePsi?.text.orEmpty()
                            if (firstLiveDataNode == null && mayHaveLiveData && text.contains("LiveData")) {
                                if (isLiveDataType(context, node.type)) {
                                    firstLiveDataNode = node
                                }
                            }
                            if (firstFlowNode == null && mayHaveFlow &&
                                (text.contains("StateFlow") || text.contains("SharedFlow"))
                            ) {
                                if (isFlowStateType(context, node.type)) {
                                    firstFlowNode = node
                                }
                            }
                            return super.visitTypeReferenceExpression(node)
                        }

                        override fun visitCallExpression(node: UCallExpression): Boolean {
                            val name = node.methodName
                            if (mayHaveRunCatching && name == "runCatching") {
                                checkSuspendRunCatching(context, node)
                            }
                            if (needTypeWalk && name != null) {
                                if (firstLiveDataNode == null && mayHaveLiveData &&
                                    (name in LIVEDATA_FACTORIES || name.contains("LiveData")) &&
                                    !isFrameworkFragmentLifecycleLiveData(node)
                                ) {
                                    if (isLiveDataType(context, node.returnType)) {
                                        firstLiveDataNode = node
                                    }
                                }
                                if (firstFlowNode == null && mayHaveFlow &&
                                    (name in FLOW_FACTORIES || name.contains("StateFlow") || name.contains("SharedFlow"))
                                ) {
                                    if (isFlowStateType(context, node.returnType)) {
                                        firstFlowNode = node
                                    }
                                }
                            }
                            return super.visitCallExpression(node)
                        }
                    })
                }

                val liveDataNode = firstLiveDataNode
                val flowNode = firstFlowNode

                if (liveDataNode != null &&
                    flowNode != null &&
                    relKey !in ArchitectureBaselines.ALLOWED_MIXED_LIVEDATA_FLOW_FILES
                ) {
                    context.report(
                        MIXED_LIVEDATA_AND_FLOW,
                        liveDataNode,
                        context.getLocation(liveDataNode),
                        "Do not mix LiveData and StateFlow/SharedFlow in the same file ($relKey); " +
                            "unify on StateFlow/SharedFlow.",
                    )
                }

                val inPixivPkg = pkg == "ceui.pixiv" || pkg.startsWith("ceui.pixiv.")
                if (liveDataNode != null &&
                    inPixivPkg &&
                    relKey !in ArchitectureBaselines.LEGACY_PIXIV_LIVEDATA_FILES
                ) {
                    context.report(
                        NEW_LIVEDATA_IN_PIXIV,
                        liveDataNode,
                        context.getLocation(liveDataNode),
                        "New ceui.pixiv files must use StateFlow/SharedFlow instead of LiveData.",
                    )
                }
            }
        }
    }

    private fun checkSuspendRunCatching(context: JavaContext, call: UCallExpression) {
        val resolved = call.resolve() ?: return
        val owner = resolved.containingClass?.qualifiedName
        if (owner != "kotlin.ResultKt" && owner != "kotlin.StandardKt") return

        val lambda = call.valueArguments.lastOrNull() as? ULambdaExpression ?: return
        if (!isInsideSuspendContext(context, call)) return

        var callsSuspend = false
        var handlesCancellation = false
        lambda.body.accept(object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                if (callsSuspend) return true
                val target = node.resolve()
                if (target != null && isSuspendMethod(context, target)) {
                    callsSuspend = true
                    return true
                }
                return super.visitCallExpression(node)
            }

            override fun visitCatchClause(node: UCatchClause): Boolean {
                if (node.parameters.any { isCancellationType(context, it.type) }) {
                    handlesCancellation = true
                }
                return super.visitCatchClause(node)
            }
        })

        if (!callsSuspend || handlesCancellation) return
        if (enclosingChainReThrowsCancellation(call)) return

        context.report(
            SUSPEND_RUN_CATCHING,
            call,
            context.getNameLocation(call),
            "runCatching inside a suspend function catches CancellationException and can break " +
                "structured concurrency; catch specific exceptions or rethrow CancellationException.",
        )
    }

    private fun isInsideSuspendContext(context: JavaContext, node: UElement): Boolean {
        val enclosingMethod = node.getParentOfType<UMethod>(strict = true) ?: return false
        if (context.evaluator.isSuspend(enclosingMethod.javaPsi)) return true
        val ktFun = enclosingMethod.sourcePsi as? KtNamedFunction
        if (ktFun?.hasModifier(KtTokens.SUSPEND_KEYWORD) == true) return true
        var cursor: UElement? = node.uastParent
        while (cursor != null && cursor != enclosingMethod) {
            if (cursor is ULambdaExpression) {
                val ktLambda = cursor.sourcePsi as? KtLambdaExpression
                val typeText = cursor.getExpressionType()?.canonicalText.orEmpty()
                if (ktLambda != null && typeText.contains("kotlin.coroutines.Continuation")) {
                    return true
                }
            }
            cursor = cursor.uastParent
        }
        return false
    }

    private fun isSuspendMethod(context: JavaContext, method: PsiMethod): Boolean {
        if (context.evaluator.isSuspend(method)) return true
        val ktFun = method.navigationElement as? KtNamedFunction
        if (ktFun?.hasModifier(KtTokens.SUSPEND_KEYWORD) == true) return true
        return method.parameterList.parameters.lastOrNull()
            ?.type?.canonicalText?.startsWith("kotlin.coroutines.Continuation") == true
    }

    private fun enclosingChainReThrowsCancellation(call: UCallExpression): Boolean {
        val parentText = call.uastParent?.sourcePsi?.text.orEmpty()
        return parentText.contains("CancellationException")
    }

    private fun isCancellationType(context: JavaContext, type: PsiType?): Boolean {
        val cls = (type as? PsiClassType)?.resolve() ?: return false
        val qn = cls.qualifiedName
        if (qn == "kotlinx.coroutines.CancellationException" ||
            qn == "kotlin.coroutines.cancellation.CancellationException" ||
            qn == "java.util.concurrent.CancellationException"
        ) {
            return true
        }
        return context.evaluator.extendsClass(cls, "java.util.concurrent.CancellationException", false)
    }

    private fun resolveImportFqn(node: UImportStatement, fallback: String): String? =
        when (val resolved = node.resolve()) {
            is PsiClass -> resolved.qualifiedName
            is PsiMember -> resolved.containingClass?.qualifiedName
            else -> fallback
        }

    private fun isLiveDataFqn(fqn: String?): Boolean = fqn in LIVEDATA_FQNS

    private fun isFlowStateFqn(fqn: String?): Boolean = fqn in FLOW_STATE_FQNS

    private fun isFrameworkFragmentLifecycleLiveData(node: UCallExpression): Boolean {
        val name = node.methodName ?: return false
        if (name != "getViewLifecycleOwnerLiveData" && name != "viewLifecycleOwnerLiveData") {
            return false
        }
        val owner = node.resolve()?.containingClass?.qualifiedName ?: return true
        return owner == "androidx.fragment.app.Fragment"
    }

    private fun isLiveDataType(context: JavaContext, type: PsiType?): Boolean {
        val rawText = type?.canonicalText ?: return false
        val base = rawText.substringBefore('<')
        if (base in LIVEDATA_FQNS) return true
        if (!base.startsWith("androidx.lifecycle.") && !base.startsWith("ceui.")) return false
        val cls = (type as? PsiClassType)?.resolve() ?: return false
        return context.evaluator.extendsClass(cls, "androidx.lifecycle.LiveData", false)
    }

    private fun isFlowStateType(context: JavaContext, type: PsiType?): Boolean {
        val rawText = type?.canonicalText ?: return false
        val base = rawText.substringBefore('<')
        if (base in FLOW_STATE_FQNS) return true
        if (!base.startsWith("kotlinx.coroutines.flow.") && !base.startsWith("ceui.")) return false
        val cls = (type as? PsiClassType)?.resolve() ?: return false
        return context.evaluator.extendsClass(cls, "kotlinx.coroutines.flow.SharedFlow", false) ||
            context.evaluator.extendsClass(cls, "kotlinx.coroutines.flow.StateFlow", false)
    }

    companion object {
        private val LIVEDATA_FQNS = setOf(
            "androidx.lifecycle.LiveData",
            "androidx.lifecycle.MutableLiveData",
            "androidx.lifecycle.MediatorLiveData",
        )

        private val FLOW_STATE_FQNS = setOf(
            "kotlinx.coroutines.flow.StateFlow",
            "kotlinx.coroutines.flow.MutableStateFlow",
            "kotlinx.coroutines.flow.SharedFlow",
            "kotlinx.coroutines.flow.MutableSharedFlow",
        )

        private val LIVEDATA_FACTORIES = setOf(
            "LiveData",
            "MutableLiveData",
            "MediatorLiveData",
            "asLiveData",
            "liveData",
        )

        private val FLOW_FACTORIES = setOf(
            "MutableStateFlow",
            "MutableSharedFlow",
            "asStateFlow",
            "asSharedFlow",
            "stateIn",
            "shareIn",
        )

        private val IMPLEMENTATION = Implementation(
            ReactiveArchitectureDetector::class.java,
            Scope.JAVA_FILE_SCOPE,
        )

        val MIXED_LIVEDATA_AND_FLOW = IMPLEMENTATION.shaftIssue(
            id = "ShaftMixedLiveDataAndFlow",
            briefDescription = "Do not mix LiveData and StateFlow/SharedFlow in one file",
            explanation = "Each class/file must stick to a single reactive primitive. " +
                "New code uses StateFlow/SharedFlow; only explicit compatibility bridges " +
                "(ObjectPool, FollowVisibility) may reference both.",
        )

        val NEW_LIVEDATA_IN_PIXIV = IMPLEMENTATION.shaftIssue(
            id = "ShaftNewLiveDataInPixiv",
            briefDescription = "Do not introduce LiveData in ceui.pixiv",
            explanation = "New code under ceui.pixiv must use StateFlow or SharedFlow instead " +
                "of LiveData (see AGENTS.md).",
        )

        val SUSPEND_RUN_CATCHING = IMPLEMENTATION.shaftIssue(
            id = "ShaftSuspendRunCatching",
            briefDescription = "Avoid swallowing CancellationException via runCatching",
            explanation = "kotlin.runCatching catches Throwable including CancellationException. " +
                "Inside suspend functions calling suspend operations, catch specific exceptions " +
                "or rethrow CancellationException to preserve structured concurrency.",
            priority = 6,
            severity = Severity.WARNING,
        )
    }
}
