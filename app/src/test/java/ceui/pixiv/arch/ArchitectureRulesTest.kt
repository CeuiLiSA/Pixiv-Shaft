package ceui.pixiv.arch

import java.io.File
import java.lang.reflect.Modifier
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 架构规范编译期 / 字节码级守卫（对应根目录 `AGENTS.md`）。
 *
 * 静态源码级约束（`@AndroidEntryPoint` 覆盖、禁止 `LocalBroadcastManager`、禁止混用 `LiveData`
 * 与 `StateFlow`/`SharedFlow`、`appServices()` 棘轮、`Shaft.*` 静态引用棘轮及 `runCatching` 协程取消检查）
 * 已迁至 `:lint-rules` 自定义 Android Lint（基于 UAST/PSI 符号解析，可在 Android Studio 编辑器实时标红
 * 并在 `:app:lintGithubDebug` / `:app:lintGoogleDebug` 中卡死 CI）。
 *
 * 本单测保留两类 Android Lint 无法直接替代的守卫：
 * 1. 验证 `:lint-rules` 始终接入根构建且 `:app` 开启 `abortOnError = true`；
 * 2. 反射检查 KSP 生成的 `Hilt_*` 字节码父类不包含 Kotlin 默认参数合成构造器（避免 ART 运行期
 *    `componentManagerLock == null` 崩溃）。
 */
class ArchitectureRulesTest {

    @Test
    fun `custom Android lint architecture rules are wired and fail builds on error`() {
        val rootBuild = resolveRepoFile("build.gradle").readText()
        val appBuild = resolveRepoFile("app/build.gradle").readText()
        val settings = resolveRepoFile("settings.gradle").readText()

        assertTrue(
            "settings.gradle must include :lint-rules",
            settings.contains(":lint-rules"),
        )
        assertTrue(
            "root build.gradle must wire lintChecks project(':lint-rules')",
            rootBuild.contains("lintChecks") && rootBuild.contains(":lint-rules"),
        )
        assertTrue(
            "app/build.gradle must keep lint abortOnError = true",
            appBuild.contains("abortOnError = true"),
        )
        assertTrue(
            "settings.gradle must include :baselineprofile",
            settings.contains(":baselineprofile"),
        )
        assertTrue(
            "app/build.gradle must wire baselineProfile project(':baselineprofile') and profileinstaller",
            appBuild.contains("baselineProfile project(':baselineprofile')") &&
                appBuild.contains("androidxProfileInstaller"),
        )
    }

    @Test
    fun `ktlint baseline contains zero non-app strict module entries`() {
        val baseline = resolveRepoFile("config/ktlint-baseline.xml")
        val text = baseline.readText()
        val nonAppFiles = Regex("""<file\s+name="([^"]+)"""")
            .findAll(text)
            .map { it.groupValues[1].replace('\\', '/') }
            .filterNot { it.startsWith("app/") }
            .toList()
        assertTrue(
            "config/ktlint-baseline.xml must only contain legacy :app files (non-app modules are 0-baseline):\n" +
                nonAppFiles.joinToString("\n"),
            nonAppFiles.isEmpty(),
        )
    }

    @Test
    fun `AndroidEntryPoint superclasses and feed base classes must not declare Kotlin default-parameter constructors`() {
        val loader = checkNotNull(javaClass.classLoader)
        val entryPoints = discoverAndroidEntryPoints()
        assertTrue("Expected @AndroidEntryPoint classes to be discovered", entryPoints.size >= 50)

        val classesToInspect = linkedSetOf<String>()
        classesToInspect += CORE_FEED_BASE_CLASSES

        val missingHiltBase = mutableListOf<String>()
        for (fqcn in entryPoints) {
            val pkg = fqcn.substringBeforeLast('.')
            val simpleName = fqcn.substringAfterLast('.')
            val hiltFqcn = "$pkg.Hilt_$simpleName"
            val entryClass = Class.forName(fqcn, false, loader)
            val hiltClass = runCatching { Class.forName(hiltFqcn, false, loader) }.getOrNull()
            if (hiltClass == null) {
                missingHiltBase += "$fqcn (missing $hiltFqcn)"
                continue
            }
            if (!Modifier.isFinal(entryClass.modifiers)) {
                classesToInspect += entryClass.name
            }
            var cur: Class<*>? = hiltClass.superclass
            while (cur != null && cur.name.startsWith("ceui.")) {
                classesToInspect += cur.name
                cur = cur.superclass
            }
        }

        assertTrue(
            "@AndroidEntryPoint classes missing generated Hilt_ superclass:\n${missingHiltBase.joinToString("\n")}",
            missingHiltBase.isEmpty(),
        )

        val violations = mutableListOf<String>()
        for (className in classesToInspect.sorted()) {
            val clazz = Class.forName(className, false, loader)
            val syntheticDefaults = clazz.declaredConstructors.filter { ctor ->
                ctor.parameterTypes.any { it.name == DEFAULT_CONSTRUCTOR_MARKER }
            }
            if (syntheticDefaults.isNotEmpty()) {
                violations += "$className -> ${syntheticDefaults.joinToString { it.toGenericString() }}"
            }
        }

        assertTrue(
            "Kotlin primary constructors with default parameters break Hilt_ subclass <init> delegation " +
                "(Hilt skips DefaultConstructorMarker ctors, leaving componentManagerLock == null on ART). " +
                "Replace default params with explicit secondary constructors:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    private fun discoverAndroidEntryPoints(): List<String> {
        val result = mutableListOf<String>()
        for ((_, code) in scanMainSources()) {
            if (!code.contains("@AndroidEntryPoint")) continue
            val pkg = PACKAGE_REGEX.find(code)?.groupValues?.get(1) ?: continue
            for (match in ANDROID_ENTRY_POINT_CLASS_REGEX.findAll(code)) {
                result += "$pkg.${match.groupValues[1]}"
            }
        }
        return result.distinct().sorted()
    }

    private fun scanMainSources(): List<Pair<String, String>> {
        val srcRoot = resolveRepoFile("app/src/main/java")
        return srcRoot.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .map { file ->
                val rel = file.relativeTo(srcRoot).invariantSeparatorsPath
                rel to stripComments(file.readText())
            }
            .sortedBy { it.first }
            .toList()
    }

    private fun resolveRepoFile(repoRelPath: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle").isFile) {
                val target = File(dir, repoRelPath)
                if (target.exists()) return target
            }
            dir = dir.parentFile
        }
        error("Cannot locate $repoRelPath from working dir ${System.getProperty("user.dir")}")
    }

    /** Strips `//` and `/* ... */` comments while preserving string/char literals. */
    private fun stripComments(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        val n = src.length
        var inStr = false
        var inChar = false
        var inTriple = false
        while (i < n) {
            val ch = src[i]
            val next = if (i + 1 < n) src[i + 1] else '\u0000'
            when {
                inTriple -> {
                    if (i + 2 < n && ch == '"' && src[i + 1] == '"' && src[i + 2] == '"') {
                        out.append("\"\"\"")
                        i += 3
                        inTriple = false
                    } else {
                        out.append(ch)
                        i++
                    }
                }
                inStr -> {
                    if (ch == '\\' && i + 1 < n) {
                        out.append(ch).append(next)
                        i += 2
                    } else if (ch == '"') {
                        out.append(ch)
                        inStr = false
                        i++
                    } else {
                        out.append(ch)
                        i++
                    }
                }
                inChar -> {
                    if (ch == '\\' && i + 1 < n) {
                        out.append(ch).append(next)
                        i += 2
                    } else if (ch == '\'') {
                        out.append(ch)
                        inChar = false
                        i++
                    } else {
                        out.append(ch)
                        i++
                    }
                }
                i + 2 < n && ch == '"' && src[i + 1] == '"' && src[i + 2] == '"' -> {
                    out.append("\"\"\"")
                    inTriple = true
                    i += 3
                }
                ch == '"' -> {
                    out.append(ch)
                    inStr = true
                    i++
                }
                ch == '\'' -> {
                    out.append(ch)
                    inChar = true
                    i++
                }
                ch == '/' && next == '/' -> {
                    while (i < n && src[i] != '\n') i++
                }
                ch == '/' && next == '*' -> {
                    i += 2
                    while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) {
                        if (src[i] == '\n') out.append('\n')
                        i++
                    }
                    i += 2
                }
                else -> {
                    out.append(ch)
                    i++
                }
            }
        }
        return out.toString()
    }

    private companion object {
        const val DEFAULT_CONSTRUCTOR_MARKER = "kotlin.jvm.internal.DefaultConstructorMarker"

        val PACKAGE_REGEX = Regex("""^\s*package\s+([A-Za-z0-9_.]+)""", RegexOption.MULTILINE)
        val ANDROID_ENTRY_POINT_CLASS_REGEX = Regex(
            """@AndroidEntryPoint\b(?:\s+@[A-Za-z0-9_.]+(?:\([^)]*\))?)*\s+(?:(?:public|protected|private|internal|open|abstract|final)\s+)*class\s+([A-Za-z0-9_]+)""",
        )

        val CORE_FEED_BASE_CLASSES = listOf(
            "ceui.pixiv.feeds.FeedFragment",
            "ceui.pixiv.ui.common.IllustFeedFragment",
            "ceui.pixiv.ui.common.NovelFeedFragment",
            "ceui.pixiv.ui.common.UserFeedFragment",
            "ceui.pixiv.ui.home.RecmdIllustFeedFragment",
        )
    }
}
