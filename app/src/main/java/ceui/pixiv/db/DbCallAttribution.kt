package ceui.pixiv.db

/**
 * 数据库慢调用的页面归因判定与 Retrace 友好的调用帧摘要。
 *
 * 保持纯 Kotlin 无 Android 依赖，便于单测覆盖。
 * 不依赖协程或 Fragment 源码类名，避免 R8 独立重命名导致归因失效。
 */
internal object DbCallAttribution {

    private val frameworkPrefixes = listOf(
        "java.",
        "javax.",
        "kotlin.",
        "kotlinx.",
        "android.",
        "androidx.",
        "dalvik.",
        "sun.",
        "com.android.",
        "io.reactivex.",
    )

    fun isFromCurrentPage(
        explicitPageKey: String?,
        currentPageKey: String?,
        beginMainThread: Boolean,
        explicitBackground: Boolean,
    ): Boolean {
        if (explicitBackground) return false
        if (currentPageKey == null) return false
        if (explicitPageKey != null) return explicitPageKey == currentPageKey
        return beginMainThread
    }

    /**
     * 提取首条可用于 R8 Retrace 的标准栈帧（`at className.methodName(fileName:lineNumber)`）。
     */
    fun extractCallerSummary(
        stack: Array<StackTraceElement>,
        ignoredExactClasses: Set<String> = emptySet(),
    ): String? {
        for (el in stack) {
            val cls = el.className
            if (cls in ignoredExactClasses) continue
            if (frameworkPrefixes.any { cls.startsWith(it) }) continue
            val file = el.fileName?.takeIf { it.isNotBlank() } ?: "SourceFile"
            return if (el.lineNumber > 0) {
                "at $cls.${el.methodName}($file:${el.lineNumber})"
            } else {
                "at $cls.${el.methodName}($file)"
            }
        }
        return null
    }
}
