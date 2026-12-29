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
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UFile
import org.jetbrains.uast.UQualifiedReferenceExpression
import org.jetbrains.uast.USimpleNameReferenceExpression
import org.jetbrains.uast.getParentOfType
import org.jetbrains.uast.tryResolve
import org.jetbrains.uast.visitor.AbstractUastVisitor

/**
 * Enforces Hilt DI migration ratchets (see `AGENTS.md`) via UAST/PSI symbol resolution:
 * - Activities and ViewModels must never call `appServices()`; legacy non-UI call sites follow a
 *   shrinking allowlist, and `ServicesModule` is capped at <= 3 bridge references.
 * - New `ceui.pixiv.*` files must not reference static members of `ceui.lisa.activities.Shaft`.
 */
class DependencyInjectionDetector : Detector(), SourceCodeScanner {

    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(UFile::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler? {
        if (context.isTestSource) return null
        val contents = context.getContents() ?: return null
        val mayHaveAppServices = contents.contains("appServices")
        val mayHaveShaft = contents.contains("Shaft")
        if (!mayHaveAppServices && !mayHaveShaft) return null

        return object : UElementHandler() {
            override fun visitFile(node: UFile) {
                val relKey = ArchitectureBaselines.relativeSourceKey(context)
                val pkg = node.packageName
                val inPixivPkg = pkg == "ceui.pixiv" || pkg.startsWith("ceui.pixiv.")
                val checkStaticShaft = mayHaveShaft &&
                    inPixivPkg &&
                    relKey !in ArchitectureBaselines.LEGACY_PIXIV_SHAFT_STATIC_FILES

                if (!mayHaveAppServices && !checkStaticShaft) return

                val servicesModuleCalls = if (mayHaveAppServices && relKey == SERVICES_MODULE_FILE) {
                    mutableListOf<UCallExpression>()
                } else {
                    null
                }

                // Track any static-imported Shaft members (e.g. `import ceui.lisa.activities.Shaft.sSettings`).
                val shaftStaticImportNames = HashSet<String>()
                if (checkStaticShaft) {
                    for (imp in node.imports) {
                        val ref = imp.importReference?.asSourceString() ?: continue
                        if (ref.startsWith("$SHAFT_FQN.")) {
                            shaftStaticImportNames.add(ref.substringAfterLast('.'))
                        }
                    }
                }

                val reportedShaftOffsets = HashSet<Int>()

                node.accept(object : AbstractUastVisitor() {
                    override fun visitCallExpression(node: UCallExpression): Boolean {
                        if (mayHaveAppServices && node.methodName == "appServices" && isAppServicesCall(node)) {
                            if (servicesModuleCalls != null) {
                                servicesModuleCalls += node
                            } else {
                                checkAppServicesCall(context, node, relKey)
                            }
                        }
                        return super.visitCallExpression(node)
                    }

                    override fun visitQualifiedReferenceExpression(node: UQualifiedReferenceExpression): Boolean {
                        if (checkStaticShaft && receiverMentionsShaft(node) && isStaticShaftReference(node)) {
                            reportShaftStatic(node)
                        }
                        return super.visitQualifiedReferenceExpression(node)
                    }

                    override fun visitSimpleNameReferenceExpression(node: USimpleNameReferenceExpression): Boolean {
                        if (!checkStaticShaft ||
                            shaftStaticImportNames.isEmpty() ||
                            node.identifier !in shaftStaticImportNames ||
                            node.uastParent is UQualifiedReferenceExpression
                        ) {
                            return super.visitSimpleNameReferenceExpression(node)
                        }
                        val resolved = node.resolve() as? PsiMember
                        if (resolved != null &&
                            resolved.containingClass?.qualifiedName == SHAFT_FQN &&
                            context.evaluator.isStatic(resolved)
                        ) {
                            reportShaftStatic(node)
                        }
                        return super.visitSimpleNameReferenceExpression(node)
                    }

                    private fun reportShaftStatic(target: UElement) {
                        val offset = target.sourcePsi?.textRange?.startOffset ?: -1
                        if (offset >= 0 && !reportedShaftOffsets.add(offset)) return
                        context.report(
                            STATIC_SHAFT_ACCESS,
                            target,
                            context.getLocation(target),
                            "New ceui.pixiv files must inject dependencies via Hilt " +
                                "(SettingsProvider, @ApplicationContext, ServicesModule) instead of reading Shaft.* statically.",
                        )
                    }
                })

                if (servicesModuleCalls != null && servicesModuleCalls.size > MAX_SERVICES_MODULE_BACKREFS) {
                    val offending = servicesModuleCalls[MAX_SERVICES_MODULE_BACKREFS]
                    context.report(
                        LEGACY_APP_SERVICES,
                        offending,
                        context.getNameLocation(offending),
                        "ServicesModule.kt should only bridge legacy Shaft-owned fields " +
                            "(expected <= $MAX_SERVICES_MODULE_BACKREFS appServices() calls, found ${servicesModuleCalls.size}).",
                    )
                }
            }
        }
    }

    private fun receiverMentionsShaft(node: UQualifiedReferenceExpression): Boolean {
        val text = node.receiver.sourcePsi?.text ?: return false
        return text == "Shaft" || text.endsWith(".Shaft")
    }

    private fun isAppServicesCall(node: UCallExpression): Boolean {
        val owner = node.resolve()?.containingClass?.qualifiedName ?: return false
        return owner == SERVICE_PROVIDER_KT
    }

    private fun checkAppServicesCall(context: JavaContext, node: UCallExpression, relKey: String) {
        if (relKey == SERVICE_PROVIDER_FILE) return

        val enclosingClass = node.getParentOfType<UClass>(strict = true)
        if (enclosingClass != null && isActivityOrViewModel(context, enclosingClass)) {
            context.report(
                LEGACY_APP_SERVICES,
                node,
                context.getNameLocation(node),
                "Activities and ViewModels must use Hilt injection instead of appServices().",
            )
            return
        }

        if (relKey !in ArchitectureBaselines.LEGACY_APP_SERVICES_FILES) {
            context.report(
                LEGACY_APP_SERVICES,
                node,
                context.getNameLocation(node),
                "New appServices() call site in $relKey; prefer Hilt constructor or field injection.",
            )
        }
    }

    private fun isActivityOrViewModel(context: JavaContext, cls: UClass): Boolean {
        val evaluator = context.evaluator
        return evaluator.extendsClass(cls.javaPsi, "android.app.Activity", false) ||
            evaluator.extendsClass(cls.javaPsi, "androidx.lifecycle.ViewModel", false)
    }

    private fun isStaticShaftReference(node: UQualifiedReferenceExpression): Boolean {
        val receiverResolved = node.receiver.tryResolve()
        if (receiverResolved is PsiClass && receiverResolved.qualifiedName == SHAFT_FQN) {
            return true
        }
        val selectorResolved = node.selector.tryResolve() as? PsiMember
        return selectorResolved != null &&
            selectorResolved.containingClass?.qualifiedName == SHAFT_FQN &&
            selectorResolved.modifierList?.hasModifierProperty("static") == true
    }

    companion object {
        private const val SERVICE_PROVIDER_KT = "ceui.pixiv.services.ServiceProviderKt"
        private const val SERVICE_PROVIDER_FILE = "ceui/pixiv/services/ServiceProvider.kt"
        private const val SERVICES_MODULE_FILE = "ceui/pixiv/services/ServicesModule.kt"
        private const val SHAFT_FQN = "ceui.lisa.activities.Shaft"
        private const val MAX_SERVICES_MODULE_BACKREFS = 3

        private val IMPLEMENTATION = Implementation(
            DependencyInjectionDetector::class.java,
            Scope.JAVA_FILE_SCOPE,
        )

        val LEGACY_APP_SERVICES = IMPLEMENTATION.shaftIssue(
            id = "ShaftLegacyAppServices",
            briefDescription = "Disallow new appServices() service-locator calls",
            explanation = "Prefer Hilt constructor/field injection over Context.appServices(). " +
                "Activities and ViewModels have zero tolerance; remaining legacy bridges follow a shrinking allowlist.",
        )

        val STATIC_SHAFT_ACCESS = IMPLEMENTATION.shaftIssue(
            id = "ShaftStaticFieldAccess",
            briefDescription = "Disallow new static Shaft.* references in ceui.pixiv",
            explanation = "New ceui.pixiv code must inject dependencies via Hilt (SettingsProvider, " +
                "@ApplicationContext, ServicesModule) rather than accessing static members on Shaft.",
        )
    }
}
