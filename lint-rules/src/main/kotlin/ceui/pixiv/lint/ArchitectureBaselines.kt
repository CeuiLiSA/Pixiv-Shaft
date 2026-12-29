package ceui.pixiv.lint

import com.android.tools.lint.detector.api.JavaContext

/**
 * Ratchet baselines for legacy code migrated incrementally toward Hilt + StateFlow.
 *
 * Policy: zero new violations; entries here may only be removed as legacy files are migrated.
 */
internal object ArchitectureBaselines {

    /** Explicit compatibility bridges exposing legacy LiveData mirrors over StateFlow truth sources. */
    val ALLOWED_MIXED_LIVEDATA_FLOW_FILES: Set<String> = setOf(
        "ceui/pixiv/actions/FollowVisibility.kt",
        "ceui/pixiv/cache/ObjectPool.kt",
    )

    /** Remaining non-Activity / non-ViewModel legacy `appServices()` bridge files. */
    val LEGACY_APP_SERVICES_FILES: Set<String> = setOf(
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

    /** Remaining legacy `ceui.pixiv` files referencing `LiveData`. */
    val LEGACY_PIXIV_LIVEDATA_FILES: Set<String> = setOf(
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
        "ceui/pixiv/ui/common/NavFragmentViewModel.kt",
        "ceui/pixiv/ui/common/NovelTitleTranslationViewModel.kt",
        "ceui/pixiv/ui/detail/ArtworkMuteMask.kt",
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

    /** Remaining legacy `ceui.pixiv` files accessing `Shaft.*` statically. */
    val LEGACY_PIXIV_SHAFT_STATIC_FILES: Set<String> by lazy {
        val stream = ArchitectureBaselines::class.java.classLoader
            ?.getResourceAsStream("arch/pixiv-shaft-baseline.txt")
            ?: error("Missing bundled lint resource: arch/pixiv-shaft-baseline.txt")
        stream.bufferedReader().useLines { lines ->
            lines.map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toSet()
        }
    }

    /**
     * Resolves a source file to its package-relative path (e.g. `ceui/pixiv/cache/ObjectPool.kt`),
     * independent of source root layout (`src/main/java`, `src/github/java`, or Lint test fixtures).
     */
    fun relativeSourceKey(context: JavaContext): String {
        val pkg = context.uastFile?.packageName.orEmpty().trim()
        val fileName = context.file.name
        return if (pkg.isEmpty()) fileName else "${pkg.replace('.', '/')}/$fileName"
    }
}
