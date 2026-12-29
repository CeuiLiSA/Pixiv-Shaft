package ceui.pixiv.lint

import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.SourceCodeScanner
import org.jetbrains.uast.UAnonymousClass
import org.jetbrains.uast.UClass

/**
 * Ensures every concrete `ceui.*` Activity in `:app` declares `@AndroidEntryPoint`.
 *
 * Scoped to application modules (`!context.project.isLibrary`) so standalone Hilt-free library
 * modules such as `:applock` remain decoupled from Hilt.
 */
class ActivityEntryPointDetector : Detector(), SourceCodeScanner {

    override fun applicableSuperClasses(): List<String> = listOf("android.app.Activity")

    override fun visitClass(context: JavaContext, declaration: UClass) {
        if (context.isTestSource || context.project.isLibrary) return
        if (declaration is UAnonymousClass) return
        if (context.evaluator.isAbstract(declaration) || declaration.isInterface) return

        val fqcn = declaration.qualifiedName ?: return
        if (!fqcn.startsWith("ceui.")) return

        if (declaration.findAnnotation(ANDROID_ENTRY_POINT_ANNOTATION) == null) {
            context.report(
                ACTIVITY_MISSING_ANDROID_ENTRY_POINT,
                declaration,
                context.getNameLocation(declaration),
                "Concrete Activity $fqcn must be annotated with @AndroidEntryPoint.",
            )
        }
    }

    companion object {
        private const val ANDROID_ENTRY_POINT_ANNOTATION = "dagger.hilt.android.AndroidEntryPoint"

        private val IMPLEMENTATION = Implementation(
            ActivityEntryPointDetector::class.java,
            Scope.JAVA_FILE_SCOPE,
        )

        val ACTIVITY_MISSING_ANDROID_ENTRY_POINT = IMPLEMENTATION.shaftIssue(
            id = "ShaftActivityMissingAndroidEntryPoint",
            briefDescription = "Concrete Activity missing @AndroidEntryPoint",
            explanation = "All concrete ceui.* Activities in :app must be annotated with " +
                "@AndroidEntryPoint so Hilt injection is uniformly available across the app.",
        )
    }
}
