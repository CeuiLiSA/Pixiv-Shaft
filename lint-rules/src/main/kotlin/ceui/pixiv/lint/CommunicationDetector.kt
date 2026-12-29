package ceui.pixiv.lint

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiMember
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UFile
import org.jetbrains.uast.UImportStatement
import org.jetbrains.uast.UQualifiedReferenceExpression
import org.jetbrains.uast.USimpleNameReferenceExpression
import org.jetbrains.uast.visitor.AbstractUastVisitor

/**
 * Enforces single in-process event bus (`AppEventBus` / `:communication`) by banning
 * `LocalBroadcastManager` via UAST/PSI symbol resolution.
 *
 * Uses an O(1) source fast-path so files that do not mention `LocalBroadcastManager` incur zero
 * PSI resolution cost (important for Android Studio live editing and large multi-flavor builds).
 */
class CommunicationDetector : Detector(), SourceCodeScanner {

    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(UFile::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler? {
        if (context.isTestSource) return null
        // Any import (including aliased `import ...LocalBroadcastManager as Lbm`), qualified access,
        // or type reference must contain the simple name somewhere in the compilation unit.
        val contents = context.getContents() ?: return null
        if (!contents.contains("LocalBroadcastManager")) return null

        return object : UElementHandler() {
            override fun visitFile(node: UFile) {
                if (node.packageName in BANNED_PACKAGES) return
                val reported = HashSet<Int>()
                val aliases = HashSet<String>().apply { add("LocalBroadcastManager") }

                fun reportOnce(target: UElement) {
                    val offset = target.sourcePsi?.textRange?.startOffset ?: -1
                    if (offset >= 0 && !reported.add(offset)) return
                    context.report(
                        LOCAL_BROADCAST_MANAGER,
                        target,
                        context.getLocation(target),
                        "LocalBroadcastManager is banned; use AppEventBus (:communication) instead.",
                    )
                }

                for (imp in node.imports) {
                    val sourceRef = imp.importReference?.asSourceString()
                    if (sourceRef != null && !sourceRef.contains("LocalBroadcastManager")) continue
                    val fqn = resolveImportFqn(imp, sourceRef)
                    if (isBannedFqn(fqn)) {
                        reportOnce(imp)
                        // Track Kotlin import aliases (`import ...LocalBroadcastManager as Lbm`).
                        val rawImport = imp.sourcePsi?.text.orEmpty()
                        val alias = rawImport.substringAfter(" as ", "").trim()
                            .substringBefore('\n').trim()
                        if (alias.isNotEmpty()) aliases.add(alias)
                    }
                }

                node.accept(object : AbstractUastVisitor() {
                    override fun visitCallExpression(node: UCallExpression): Boolean {
                        val receiverText = node.receiver?.sourcePsi?.text
                        val matchesReceiver = receiverText != null &&
                            aliases.any { receiverText == it || receiverText.endsWith(".$it") }
                        if (!matchesReceiver && node.methodName != "getInstance") {
                            return super.visitCallExpression(node)
                        }
                        val method = node.resolve()
                        val owner = method?.containingClass?.qualifiedName
                        val receiverType = node.receiverType?.canonicalText
                        if (isBannedFqn(owner) || isBannedFqn(receiverType)) {
                            reportOnce(node)
                        }
                        return super.visitCallExpression(node)
                    }

                    override fun visitQualifiedReferenceExpression(node: UQualifiedReferenceExpression): Boolean {
                        if (node.selector is UCallExpression) {
                            return super.visitQualifiedReferenceExpression(node)
                        }
                        val text = node.sourcePsi?.text.orEmpty()
                        if (aliases.none { text.contains(it) }) {
                            return super.visitQualifiedReferenceExpression(node)
                        }
                        val resolved = node.resolve()
                        val owner = when (resolved) {
                            is PsiClass -> resolved.qualifiedName
                            is PsiMember -> resolved.containingClass?.qualifiedName
                            else -> null
                        }
                        if (isBannedFqn(owner)) {
                            reportOnce(node)
                        }
                        return super.visitQualifiedReferenceExpression(node)
                    }

                    override fun visitSimpleNameReferenceExpression(node: USimpleNameReferenceExpression): Boolean {
                        if (node.identifier !in aliases) return super.visitSimpleNameReferenceExpression(node)
                        if (node.uastParent is UImportStatement || node.uastParent is UQualifiedReferenceExpression) {
                            return super.visitSimpleNameReferenceExpression(node)
                        }
                        val resolved = node.resolve()
                        val owner = when (resolved) {
                            is PsiClass -> resolved.qualifiedName
                            is PsiMember -> resolved.containingClass?.qualifiedName
                            else -> null
                        }
                        if (isBannedFqn(owner)) {
                            reportOnce(node)
                        }
                        return super.visitSimpleNameReferenceExpression(node)
                    }
                })
            }
        }
    }

    private fun resolveImportFqn(node: UImportStatement, fallback: String?): String? =
        when (val resolved = node.resolve()) {
            is PsiClass -> resolved.qualifiedName
            is PsiMember -> resolved.containingClass?.qualifiedName
            else -> fallback
        }

    private fun isBannedFqn(fqn: String?): Boolean {
        if (fqn == null) return false
        return fqn in BANNED_FQNS || BANNED_FQNS.any { fqn.startsWith("$it.") }
    }

    companion object {
        private val BANNED_PACKAGES = setOf(
            "androidx.localbroadcastmanager.content",
            "android.support.v4.content",
        )

        private val BANNED_FQNS = setOf(
            "androidx.localbroadcastmanager.content.LocalBroadcastManager",
            "android.support.v4.content.LocalBroadcastManager",
        )

        private val IMPLEMENTATION = Implementation(
            CommunicationDetector::class.java,
            Scope.JAVA_FILE_SCOPE,
        )

        val LOCAL_BROADCAST_MANAGER = IMPLEMENTATION.shaftIssue(
            id = "ShaftLocalBroadcastManager",
            briefDescription = "Disallow LocalBroadcastManager",
            explanation = "In-process events must use AppEventBus (:communication) with typed " +
                "EventTopic channels instead of LocalBroadcastManager.",
        )
    }
}
