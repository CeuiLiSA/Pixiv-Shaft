package ceui.pixiv.arch

import java.io.File
import java.lang.reflect.Modifier
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 架构规范自动化守卫（对应根目录 `AGENTS.md` 的 DI / 响应式 / 通信约束）。
 *
 * 采用「零容忍新债 + 棘轮只降不升」策略：
 * - 所有具体 Activity 必须声明 `@AndroidEntryPoint`（100% 强约束）；
 * - 除显式兼容桥（`ObjectPool` / `FollowVisibility`）外，禁止同文件混用 `LiveData` 与 `StateFlow/SharedFlow`；
 * - 进程内事件统一走 `AppEventBus`，禁止重新引入 `LocalBroadcastManager`；
 * - Activity 与 ViewModel 层禁止新增 `.appServices()` 调用，非 Hilt 历史桥接文件只允许缩减、禁止新增；
 * - `ceui.pixiv` 包内禁止新增 `LiveData` 与 `Shaft.*` 静态引用文件（仅存量历史基线放行，清理后可直接收紧）。
 */
class ArchitectureRulesTest {

    @Test
    fun `all manifest-registered app Activities declare AndroidEntryPoint`() {
        val manifest = resolveAppFile("src/main/AndroidManifest.xml")
        val srcRoot = resolveAppFile("src/main/java")
        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(manifest)

        val nodes = doc.getElementsByTagName("activity")
        val checked = mutableListOf<String>()
        val missing = mutableListOf<String>()
        for (i in 0 until nodes.length) {
            val attrs = nodes.item(i).attributes ?: continue
            val rawName = attrs.getNamedItemNS(ANDROID_NS, "name")?.nodeValue ?: continue
            val fqcn = if (rawName.startsWith(".")) "ceui.lisa$rawName" else rawName
            if (!fqcn.startsWith("ceui.")) continue

            val relBase = fqcn.replace('.', '/')
            val source = listOf("$relBase.kt", "$relBase.java")
                .map { File(srcRoot, it) }
                .firstOrNull { it.isFile }
                ?: continue
            checked += fqcn
            val code = stripComments(source.readText())
            if (!code.contains("@AndroidEntryPoint")) {
                missing += fqcn
            }
        }

        assertTrue("Expected manifest Activities to be discovered", checked.size >= 13)
        assertTrue(
            "Concrete Activities missing @AndroidEntryPoint:\n${missing.joinToString("\n")}",
            missing.isEmpty(),
        )
    }

    @Test
    fun `no file mixes LiveData and StateFlow or SharedFlow outside explicit bridge allowlist`() {
        val unexpected = scanMainSources().filter { (_, code) ->
            LIVE_DATA_REGEX.containsMatchIn(code) && FLOW_STATE_REGEX.containsMatchIn(code)
        }.map { it.first }
            .filterNot { it in ALLOWED_MIXED_LIVEDATA_FLOW_FILES }

        assertTrue(
            "Files mixing LiveData and StateFlow/SharedFlow (not in bridge allowlist):\n" +
                unexpected.joinToString("\n"),
            unexpected.isEmpty(),
        )
    }

    @Test
    fun `zero LocalBroadcastManager references remain in production code`() {
        val hits = scanMainSources()
            .filter { (_, code) -> code.contains("LocalBroadcastManager") }
            .map { it.first }

        assertTrue(
            "LocalBroadcastManager is banned; use AppEventBus (:communication) instead:\n" +
                hits.joinToString("\n"),
            hits.isEmpty(),
        )
    }

    @Test
    fun `no new appServices call sites and zero Activity or ViewModel call sites`() {
        val actual = scanMainSources()
            .filter { (rel, code) ->
                rel != "ceui/pixiv/services/ServiceProvider.kt" && APP_SERVICES_REGEX.containsMatchIn(code)
            }
            .map { it.first }

        val uiOrVmViolations = actual.filter { rel ->
            val fileName = rel.substringAfterLast('/')
            fileName.endsWith("Activity.kt") ||
                fileName.endsWith("Activity.java") ||
                fileName.endsWith("ViewModel.kt") ||
                fileName.endsWith("ViewModel.java")
        }
        assertTrue(
            "Activities and ViewModels must use Hilt injection instead of appServices():\n" +
                uiOrVmViolations.joinToString("\n"),
            uiOrVmViolations.isEmpty(),
        )

        val unexpected = actual.filterNot { it in LEGACY_APP_SERVICES_FILES }
        assertTrue(
            "New appServices() call sites detected; prefer Hilt constructor/field injection:\n" +
                unexpected.joinToString("\n"),
            unexpected.isEmpty(),
        )
    }

    @Test
    fun `ServicesModule does not add new appServices back-references`() {
        val servicesModule = resolveAppFile("src/main/java/ceui/pixiv/services/ServicesModule.kt")
        val code = stripComments(servicesModule.readText())
        val count = APP_SERVICES_REGEX.findAll(code).count()
        assertTrue(
            "ServicesModule.kt should only bridge legacy Shaft-owned fields (expected <= 3 appServices() calls, found $count)",
            count <= 3,
        )
    }

    @Test
    fun `no new ceui pixiv files introduce LiveData`() {
        val unexpected = scanMainSources()
            .filter { (rel, code) -> rel.startsWith("ceui/pixiv/") && LIVE_DATA_REGEX.containsMatchIn(code) }
            .map { it.first }
            .filterNot { it in LEGACY_PIXIV_LIVEDATA_FILES }

        assertTrue(
            "New ceui.pixiv files must use StateFlow/SharedFlow instead of LiveData:\n" +
                unexpected.joinToString("\n"),
            unexpected.isEmpty(),
        )
    }

    @Test
    fun `no new ceui pixiv files introduce static Shaft references`() {
        val baseline = loadBaseline("arch/pixiv-shaft-baseline.txt")
        val unexpected = scanMainSources()
            .filter { (rel, code) -> rel.startsWith("ceui/pixiv/") && SHAFT_STATIC_REGEX.containsMatchIn(code) }
            .map { it.first }
            .filterNot { it in baseline }

        assertTrue(
            "New ceui.pixiv files must inject dependencies via Hilt instead of reading Shaft.* statically:\n" +
                unexpected.joinToString("\n"),
            unexpected.isEmpty(),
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
        val srcRoot = resolveAppFile("src/main/java")
        return srcRoot.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .map { file ->
                val rel = file.relativeTo(srcRoot).invariantSeparatorsPath
                rel to stripComments(file.readText())
            }
            .sortedBy { it.first }
            .toList()
    }

    private fun resolveAppFile(pathInsideApp: String): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            File(cwd, pathInsideApp),
            File(cwd, "app/$pathInsideApp"),
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Cannot locate $pathInsideApp from working dir ${cwd.absolutePath}")
    }

    private fun loadBaseline(resourcePath: String): Set<String> {
        val stream = javaClass.classLoader?.getResourceAsStream(resourcePath)
            ?: error("Missing test resource: $resourcePath")
        return stream.bufferedReader().useLines { lines ->
            lines.map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toSet()
        }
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
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val DEFAULT_CONSTRUCTOR_MARKER = "kotlin.jvm.internal.DefaultConstructorMarker"

        val LIVE_DATA_REGEX = Regex("""\b(MutableLiveData|MediatorLiveData|LiveData)\b""")
        val FLOW_STATE_REGEX = Regex("""\b(MutableStateFlow|StateFlow|MutableSharedFlow|SharedFlow)\b""")
        val APP_SERVICES_REGEX = Regex("""\bappServices\s*\(""")
        val SHAFT_STATIC_REGEX = Regex("""\bShaft\.""")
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

        /** Explicit legacy LiveData compatibility bridges over StateFlow truth sources. */
        val ALLOWED_MIXED_LIVEDATA_FLOW_FILES = setOf(
            "ceui/pixiv/actions/FollowVisibility.kt",
            "ceui/pixiv/cache/ObjectPool.kt",
        )

        /** Ratchet allowlist of remaining non-Activity/non-ViewModel appServices() bridges. */
        val LEGACY_APP_SERVICES_FILES = setOf(
            "ceui/lisa/core/Manager.java",
            "ceui/lisa/download/IllustDownload.java",
            "ceui/lisa/http/TokenInterceptor.java",
            "ceui/lisa/utils/Common.java",
            "ceui/pixiv/actions/PixivActions.kt",
            "ceui/pixiv/api/Client.kt",
            "ceui/pixiv/db/bulkclean/BulkDownloadCacheCleaner.kt",
            "ceui/pixiv/db/mirror/BookmarkMirrorEntry.kt",
            "ceui/pixiv/download/StorageSpaceGuard.kt",
            "ceui/pixiv/feeds/host/ShaftFeedHost.kt",
            "ceui/pixiv/services/ServicesModule.kt",
            "ceui/pixiv/session/SessionManager.kt",
            "ceui/pixiv/snapshot/AutoSnapshotEngine.kt",
            "ceui/pixiv/snapshot/FollowingSnapshotFragment.kt",
            "ceui/pixiv/sticker/InlineStickerPicker.kt",
            "ceui/pixiv/sticker/StickerImageView.kt",
            "ceui/pixiv/sticker/StickerModelLoader.kt",
            "ceui/pixiv/sticker/StickerPicker.kt",
            "ceui/pixiv/ui/account/AccountDataPurge.kt",
            "ceui/pixiv/ui/bulk/BulkObjectFetcher.kt",
            "ceui/pixiv/ui/bulk/LegacyBatchEnqueue.kt",
            "ceui/pixiv/ui/bulk/UgoiraEngine.kt",
            "ceui/pixiv/ui/common/FeedThumbnailFailureNotifier.kt",
            "ceui/pixiv/ui/common/MirrorBookmarkBackfill.kt",
            "ceui/pixiv/ui/debug/DebugClearFollowingMirror.kt",
            "ceui/pixiv/ui/detail/UgoiraPlayerView.kt",
            "ceui/pixiv/ui/navigation/TemplateRouteFactory.kt",
            "ceui/pixiv/ui/novel/reader/ui/ReaderFontSheet.kt",
            "ceui/pixiv/ui/prime/CorpusTopicSupport.kt",
            "ceui/pixiv/ui/translate/CloudTranslator.kt",
            "ceui/pixiv/utils/ViewerStateMirror.kt",
        )

        /** Ratchet allowlist of legacy LiveData files still under ceui.pixiv. */
        val LEGACY_PIXIV_LIVEDATA_FILES = setOf(
            "ceui/pixiv/actions/FollowVisibility.kt",
            "ceui/pixiv/cache/ObjectPool.kt",
            "ceui/pixiv/config/RemoteAppConfig.kt",
            "ceui/pixiv/db/GeneralDao.kt",
            "ceui/pixiv/db/synonym/SynonymDao.kt",
            "ceui/pixiv/session/SessionManager.kt",
            "ceui/pixiv/snapshot/SnapshotIndex.kt",
            "ceui/pixiv/ui/comic/reader/ComicReaderRepositories.kt",
            "ceui/pixiv/ui/comic/reader/ComicReaderSettings.kt",
            "ceui/pixiv/ui/comic/reader/ComicSeriesListSheet.kt",
            "ceui/pixiv/ui/common/MutedWorkStore.kt",
            "ceui/pixiv/ui/common/NovelTitleTranslationViewModel.kt",
            "ceui/pixiv/ui/navigation/HomeShellHost.kt",
            "ceui/pixiv/ui/novel/NovelSeriesFeed.kt",
            "ceui/pixiv/ui/novel/NovelSeriesFragment.kt",
            "ceui/pixiv/ui/novel/NovelTextFeed.kt",
            "ceui/pixiv/ui/novel/NovelTextFragment.kt",
            "ceui/pixiv/ui/novel/reader/NovelReaderV3ViewModel.kt",
            "ceui/pixiv/ui/novel/reader/ReaderProgressStore.kt",
            "ceui/pixiv/ui/novel/reader/settings/ReaderSettings.kt",
            "ceui/pixiv/ui/novel/reader/ui/SeriesListSheet.kt",
            "ceui/pixiv/ui/search/SearchHintViewModel.kt",
            "ceui/pixiv/ui/search/SearchViewModel.kt",
            "ceui/pixiv/ui/synonym/SynonymMatchView.kt",
            "ceui/pixiv/ui/task/QueuedRunnable.kt",
            "ceui/pixiv/ui/translate/MangaBatchTranslateCenter.kt",
            "ceui/pixiv/ui/upscale/IllustAiStore.kt",
            "ceui/pixiv/ui/upscale/UpscaleTaskPool.kt",
            "ceui/pixiv/ui/usage/Nana7miQuotaNotice.kt",
            "ceui/pixiv/ui/works/ToggleToolnarViewModel.kt",
            "ceui/pixiv/utils/Event.kt",
            "ceui/pixiv/utils/LiveDataUtil.kt",
            "ceui/pixiv/utils/NetworkStateManager.kt",
        )
    }
}
