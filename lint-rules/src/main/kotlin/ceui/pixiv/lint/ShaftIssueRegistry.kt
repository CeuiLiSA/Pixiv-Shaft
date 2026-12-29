package ceui.pixiv.lint

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.Severity

/**
 * Custom Android Lint rules enforcing Pixiv-Shaft architecture invariants (see `AGENTS.md`).
 *
 * Replaces regex-based source scans with UAST/PSI symbol resolution so violations surface
 * directly inside Android Studio as well as CI (`:app:lintGithubDebug` / `:app:lintGoogleDebug`
 * and Android library `:lintDebug` tasks).
 */
class ShaftIssueRegistry : IssueRegistry() {
    override val vendor = Vendor(
        vendorName = "Pixiv-Shaft",
        identifier = ":lint-rules",
        feedbackUrl = "https://github.com/CeuiLiSA/Pixiv-Shaft/issues",
    )

    override val api: Int = CURRENT_API
    override val minApi: Int = 14

    override val issues: List<Issue> = listOf(
        CommunicationDetector.LOCAL_BROADCAST_MANAGER,
        ReactiveArchitectureDetector.MIXED_LIVEDATA_AND_FLOW,
        ReactiveArchitectureDetector.NEW_LIVEDATA_IN_PIXIV,
        ReactiveArchitectureDetector.SUSPEND_RUN_CATCHING,
        ActivityEntryPointDetector.ACTIVITY_MISSING_ANDROID_ENTRY_POINT,
        DependencyInjectionDetector.LEGACY_APP_SERVICES,
        DependencyInjectionDetector.STATIC_SHAFT_ACCESS,
    )
}

internal fun Implementation.shaftIssue(
    id: String,
    briefDescription: String,
    explanation: String,
    category: Category = Category.CORRECTNESS,
    priority: Int = 8,
    severity: Severity = Severity.ERROR,
): Issue = Issue.create(
    id = id,
    briefDescription = briefDescription,
    explanation = explanation,
    category = category,
    priority = priority,
    severity = severity,
    implementation = this,
)
