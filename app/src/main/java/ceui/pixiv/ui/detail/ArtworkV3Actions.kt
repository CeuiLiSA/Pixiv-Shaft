package ceui.pixiv.ui.detail

import android.content.Context
import android.content.Intent
import android.view.View
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.activities.BaseActivity
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.download.IllustDownload
import ceui.lisa.transformer.DetailTransitionPickerDialog
import ceui.lisa.utils.Common
import ceui.lisa.utils.Dev
import ceui.lisa.utils.Params
import ceui.lisa.utils.PixivOperate
import ceui.lisa.utils.ShareIllust
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.download.DownloadRecordStateSource
import ceui.pixiv.events.appEventBusOrNull
import ceui.pixiv.snapshot.showSnapshotCreateDialog
import ceui.pixiv.ui.bookmark.SelectTagBottomSheet
import ceui.pixiv.ui.bulk.UgoiraEngine
import ceui.pixiv.ui.detail.frames.openUgoiraFrames
import ceui.pixiv.ui.interpolate.RifeInterpolator
import ceui.pixiv.ui.interpolate.RifePrefs
import ceui.pixiv.ui.muted.MuteTagSheet
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.share.saveArtworkPoster
import ceui.pixiv.ui.share.shareFirstImage
import ceui.pixiv.ui.upscale.IllustAiHelper
import ceui.pixiv.ui.upscale.IllustAiStore
import ceui.pixiv.ui.upscale.UpscaleStatus
import ceui.pixiv.ui.upscale.ModelPickerDialog
import ceui.pixiv.ui.upscale.RembgModelPickerDialog
import ceui.pixiv.utils.playToggleHaptic
import ceui.pixiv.utils.setOnClick
import ceui.pixiv.ui.filter.openImageFilter
import ceui.pixiv.utils.toTagsBeans
import ceui.pixiv.wallpaper.WallpaperSetter
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.widget.WitLiquidGlassLayout
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import ceui.pixiv.witstudio.widget.WitLiquidGlassView
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 详情页的作品操作入口:悬浮胶囊上的下载 / 收藏(单击与长按)、下载完成后刷新胶囊、右上角更多菜单。
 *
 * 只管「点了做什么」;胶囊的着色、位置、显隐归 [V3FabBarController] 与宿主。快照模式不建本类
 * (快照只读,胶囊点击由宿主统一 toast)。一个视图生命周期一个实例。
 *
 * @param currentPageIndex 页码浮标当前指着的页(0 基,不在场时为 -1),海报按它取图。
 * @param aiHelper 宿主随视图持有的 AI 助手,菜单点到时现取。
 */
internal class ArtworkV3Actions(
    private val fragment: Fragment,
    private val illustId: Long,
    private val viewModel: ArtworkV3ViewModel,
    private val fabBar: V3FabBarController,
    private val currentPageIndex: () -> Int,
    private val aiHelper: () -> IllustAiHelper?,
    private val onOpenComicReader: () -> Unit,
    private val onForceOriginal: () -> Unit,
    private val requestRifeModelDownload: () -> Unit,
) {
    private val context: Context
        get() = fragment.requireContext()

    private var activeMoreMenu: WitLiquidGlassMenu? = null
    private var activeTransitionPickerDialog: WitDialog? = null

    private fun currentIllust(): Illust? = ObjectPool.get<Illust>(illustId).value

    fun refreshMoreMenuToggles() {
        activeMoreMenu?.refreshToggles()
    }

    fun dismissMoreMenu(animated: Boolean = false) {
        activeMoreMenu?.dismiss(animated)
        activeMoreMenu = null
    }

    fun dismissTransitionPicker() {
        activeTransitionPickerDialog?.let { dialog ->
            if (dialog.isShowing) {
                dialog.dismiss()
            }
        }
        activeTransitionPickerDialog = null
    }

    private fun showDetailTransitionPicker() {
        val activity = fragment.activity ?: return
        dismissTransitionPicker()
        val created = DetailTransitionPickerDialog.showForDetailActivity(activity) ?: return
        activeTransitionPickerDialog = created
        created.setOnDismissListener {
            if (activeTransitionPickerDialog === created) {
                activeTransitionPickerDialog = null
            }
        }
    }

    /** 下载 / 收藏按钮的单击与长按,以及下载完成广播。 */
    fun bindFabBar() {
        bindDownload()
        bindDownloadFinishReceiver()
        bindBookmark()
    }

    private fun bindDownload() {
        fabBar.binding.fabDownloadContainer.setOnClick {
            // 下载 FAB 的两条 bean 缺失早退(这里 + ViewModel.triggerDownload)会让点击彻底
            // 无声无息 —— issue #1105「点了下载什么都没发生」就是这个形态。经典详情页
            // (FragmentIllust.setupDownloadButton)一直有这条点击日志，V3 侧补齐，好让
            // 「点击没到」和「点击到了但入队被丢」在日志里分得开。
            val illust = currentIllust() ?: run {
                Timber.tag(DownloadRecordStateSource.LOG_TAG)
                    .w("click dropped illustId=%d reason=bean_missing", illustId)
                return@setOnClick
            }
            val currentDownloadState = viewModel.downloadFabState.value
            WitHaptics.selection(it)
            if (currentDownloadState is DownloadFab.Paused || currentDownloadState is DownloadFab.Resume) {
                Timber.tag(DownloadRecordStateSource.LOG_TAG).d("click resume paused download illustId=%d", illustId)
                viewModel.resumeDownload()
            } else {
                Timber.tag(DownloadRecordStateSource.LOG_TAG).d(
                    "click illustId=%d pages=%d resolution=%s",
                    illustId, illust.page_count, IllustDownload.defaultImageResolution(),
                )
                viewModel.triggerDownload(fragment.requireActivity() as? BaseActivity<*>)
                if (Shaft.sSettings.isAutoPostLikeWhenDownload && !illust.isBookmarked) {
                    fabBar.setBookmarked(true)
                    PixivOperate.postLikeDefaultStarType(illust)
                }
            }
        }
        fabBar.binding.fabDownloadContainer.setOnLongClickListener {
            WitHaptics.prepareLongClick(it)
            val illust = currentIllust() ?: return@setOnLongClickListener true
            val baseAct = fragment.requireActivity() as? BaseActivity<*>
            val resNames =
                arrayOf(
                    context.getString(R.string.resolution_original),
                    context.getString(R.string.resolution_large),
                    context.getString(R.string.resolution_medium),
                    context.getString(R.string.resolution_square_medium),
                )
            val resValues =
                arrayOf(
                    Params.IMAGE_RESOLUTION_ORIGINAL,
                    Params.IMAGE_RESOLUTION_LARGE,
                    Params.IMAGE_RESOLUTION_MEDIUM,
                    Params.IMAGE_RESOLUTION_SQUARE_MEDIUM,
                )
            WitDialog.MenuDialogBuilder(context)
                .addItems(resNames) { dialog, which ->
                    if (illust.page_count == 1) {
                        IllustDownload.downloadIllustFirstPageWithResolution(
                            illust,
                            resValues[which],
                            baseAct,
                        )
                    } else {
                        IllustDownload.downloadIllustAllPagesWithResolution(
                            illust,
                            resValues[which],
                            baseAct,
                        )
                    }
                    viewModel.refreshDownloadFab()
                    dialog.dismiss()
                }
                .show()
            true
        }
    }

    /** Manager / Ugoira 下载完成事件 → 刷新 FAB(轮询期间不干扰)。订阅随视图生命周期自动取消。 */
    private fun bindDownloadFinishReceiver() {
        val owner = fragment.viewLifecycleOwner
        val source = context.appEventBusOrNull()?.downloadFinished ?: return
        owner.lifecycleScope.launch {
            source.events.collect {
                // ViewPager 的前后缓存页也订阅了事件，但它们仅 STARTED；只让当前 RESUMED
                // 页面查下载状态，避免一次完成事件唤醒三页 DB 探测。
                if (
                    owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        !viewModel.isPollingProgress
                ) {
                    viewModel.refreshDownloadFab()
                }
            }
        }
    }

    private fun bindBookmark() {
        fabBar.binding.fabBookmark.setOnClick {
            val illust = currentIllust() ?: return@setOnClick
            val willBookmark = !illust.isBookmarked
            // 乐观着色与权威渲染(isBookmarked observer)同走 controller,取同一个内容色,
            // 避免取消收藏当帧闪一帧错色(详见 V3FabBarController.setBookmarked)。
            fabBar.setBookmarked(willBookmark)
            playToggleHaptic(it, willBookmark)
            PixivOperate.postLikeDefaultStarType(illust)
            if (willBookmark && Shaft.sSettings.isAutoDownloadAfterStar) {
                // 同样尊重「默认下载分辨率」。刻意**不**带 activity:收藏是个轻动作,不该顺手
                // 弹出 SAF 重选目录的对话框;闸门留给用户主动点下载 FAB 那条路径。
                IllustDownload.downloadIllustAllPagesWithResolution(
                    illust,
                    IllustDownload.defaultImageResolution(),
                )
            }
        }

        fabBar.binding.fabBookmark.setOnLongClickListener {
            WitHaptics.prepareLongClick(it)
            val illust = currentIllust() ?: return@setOnLongClickListener true
            SelectTagBottomSheet.show(
                fragment,
                illust.id,
                Params.TYPE_ILLUST,
                illust.tagNames.toTypedArray(),
            )
            true
        }
    }

    fun showMoreMenu(
        glassHost: WitLiquidGlassLayout? = null,
        anchor: View? = null,
        tone: WitLiquidGlassView.Tone = WitLiquidGlassView.Tone.THEME,
    ) {
        val illust = currentIllust() ?: return
        if (illust.isGif() && RifePrefs.isEnabled() && !RifeInterpolator.isAvailable(context)) {
            RifePrefs.setEnabled(false)
            UgoiraEngine.invalidateAll()
        }
        val itemsBlock: (
            addItem: (String, Int, () -> Unit) -> Unit,
            addSwitch: (String, Int, () -> Boolean, (Boolean) -> Unit) -> Unit,
            addSubmenu: (String, Int, ((String, Int, () -> Unit) -> Unit) -> Unit) -> Unit,
            addDivider: () -> Unit,
        ) -> Unit = { item, switchItem, submenu, divider ->
            if (illust.isGif()) {
                item(context.getString(R.string.ugoira_frames_menu), R.drawable.ic_ugoira_frames_24) {
                    openUgoiraFrames(context, illust)
                }
                switchItem(
                    context.getString(R.string.ugoira_rife_enable),
                    R.drawable.baseline_auto_awesome_24,
                    { RifePrefs.isEnabled() },
                    { enabled ->
                        if (enabled && !RifeInterpolator.isAvailable(context)) {
                            requestRifeModelDownload()
                        } else {
                            RifePrefs.setEnabled(enabled)
                            UgoiraEngine.invalidateAll()
                            Common.showToast(context.getString(R.string.string_428))
                        }
                    },
                )
            }
            if (!illust.isGif() && illust.page_count == 1) {
                item(context.getString(R.string.comic_reader_enter_illust), R.drawable.ic_baseline_menu_book_24) {
                    onOpenComicReader()
                }
            }
            item(
                DetailTransitionPickerDialog.menuItemLabel(context),
                R.drawable.baseline_auto_awesome_24,
            ) {
                showDetailTransitionPicker()
            }
            divider()
            submenu("${context.getString(R.string.share)}…", R.drawable.ic_share_black_24dp) { subItem ->
                subItem(context.getString(R.string.webview_handler_share), R.drawable.ic_share_black_24dp) {
                    object : ShareIllust(context, illust) {
                        override fun onPrepare() {}
                    }.execute()
                }
                subItem(context.getString(R.string.menu_copy_link), R.drawable.ic_baseline_launch_24) {
                    Common.copy(context, ShareIllust.URL_Head + illust.id)
                }
                subItem(context.getString(R.string.string_454), R.drawable.ic_share_black_24dp) {
                    fragment.shareFirstImage(illust)
                }
            }
            item(context.getString(R.string.artwork_poster_save), R.drawable.ic_setcat_photo) {
                // 多图作品按右上角页码浮标当前指向的那一页生成；已经滑进简介区时回退首图。
                fragment.saveArtworkPoster(illust, currentPageIndex().coerceAtLeast(0))
            }
            item(context.getString(R.string.snapshot_create), R.drawable.ic_snapshot_24) {
                fragment.showSnapshotCreateDialog(illust)
            }
            if (ceui.pixiv.ui.artlist.ArtlistNavigation.isAvailable()) {
                item(context.getString(R.string.artlist_add), R.drawable.ic_collections_black_24dp) {
                    ceui.pixiv.ui.artlist.ArtlistNavigation.add(context, illust)
                }
            }
            // ugoira 的 original 是 zip，逐页图片不存在，PDF 导出只对静态作品开放。
            if (!illust.isGif()) {
                item(context.getString(R.string.export_pdf), R.drawable.ic_baseline_picture_as_pdf_24) {
                    (fragment as? ArtworkV3Fragment)?.startPdfExport(illust, originalQuality = false)
                }
                item(context.getString(R.string.export_pdf_original), R.drawable.ic_baseline_picture_as_pdf_24) {
                    (fragment as? ArtworkV3Fragment)?.startPdfExport(illust, originalQuality = true)
                }
            }
            if (Dev.showPlazaShareInArtwork) {
                item(
                    context.getString(R.string.plaza_share_illust_to_plaza),
                    R.drawable.ic_plaza_feed_24,
                ) {
                    val intent = Intent(context, TemplateActivity::class.java)
                    intent.putExtra(
                        TemplateActivity.EXTRA_FRAGMENT,
                        TemplateRoute.PLAZA_COMPOSE.key,
                    )
                    intent.putExtra(
                        ceui.pixiv.plaza.ui.PlazaComposeFragment.ARG_PREFILL_ILLUST_ID,
                        illust.id,
                    )
                    intent.putExtra(
                        ceui.pixiv.plaza.ui.PlazaComposeFragment.ARG_OBJECT_TYPE,
                        if (illust.type == "manga") "manga" else "illust",
                    )
                    fragment.startActivity(intent)
                }
            }
            if (!illust.isGif()) {
                divider()
                // issue #898 / #515:详情页直接设壁纸(首图),不必先进全屏看图页。动图 original 是 zip,跳过。
                item(
                    context.getString(R.string.string_set_wallpaper),
                    R.drawable.ic_baseline_wallpaper_24,
                ) {
                    fragment.viewLifecycleOwner.lifecycleScope.launch {
                        WallpaperSetter.setFromIllust(fragment.requireActivity(), illust, 0)
                    }
                }
                item(context.getString(R.string.string_0), R.drawable.ic_remove_red_eye_black_24dp) {
                    onForceOriginal()
                }
                item(context.getString(R.string.string_ai_upscale), R.drawable.ic_upscale_add_photo) {
                    val pageIndex = currentPageIndex().coerceAtLeast(0)
                    val state = IllustAiStore.get(illust.id, pageIndex)
                    if (state?.hasUpscaleResult == true) {
                        Common.showToast(R.string.string_ai_upscale_already_completed)
                        return@item
                    }
                    if (state?.upscaleRunning == true || state?.upscaleStatus == UpscaleStatus.Queued) {
                        Common.showToast(R.string.string_ai_task_already_running)
                        return@item
                    }
                    ModelPickerDialog.pickOrUseDefault(fragment.childFragmentManager) { model ->
                        aiHelper()?.performUpscale(illust, model, pageIndex)
                    }
                }
                item(context.getString(R.string.string_ai_rembg), R.drawable.ic_baseline_filter_24) {
                    val pageIndex = currentPageIndex().coerceAtLeast(0)
                    val state = IllustAiStore.get(illust.id, pageIndex)
                    if (state?.hasRembgResult == true) {
                        Common.showToast(R.string.string_ai_rembg_already_completed)
                        return@item
                    }
                    if (state?.rembgRunning == true || state?.rembgStatus == UpscaleStatus.Queued) {
                        Common.showToast(R.string.string_ai_task_already_running)
                        return@item
                    }
                    RembgModelPickerDialog.pickOrUseDefault(fragment.childFragmentManager) { model ->
                        aiHelper()?.performRembg(illust, model, pageIndex)
                    }
                }
                item(context.getString(R.string.image_filter), R.drawable.ic_photo_filter_24) {
                    // 多图作品按页码浮标当前指向的那一页；已经滑进简介区时回退首图（同海报）。
                    openImageFilter(context, illust, currentPageIndex().coerceAtLeast(0))
                }
            }
            divider()
            item(context.getString(R.string.string_1), R.drawable.ic_baseline_settings_24) {
                MuteTagSheet.show(fragment.childFragmentManager, illust.tags?.toTagsBeans(), illust.user)
            }
            item(context.getString(R.string.string_355), R.drawable.ic_visibility_off_black_24dp) {
                PixivOperate.muteIllust(illust)
            }
            item(context.getString(R.string.flag_post), R.drawable.ic_baseline_flag_24) {
                val intent = Intent(context, TemplateActivity::class.java)
                intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.FLAG_REASON.key)
                intent.putExtra(ceui.pixiv.ui.flag.FlagDescFragment.FlagObjectIdKey, illust.id)
                intent.putExtra(
                    ceui.pixiv.ui.flag.FlagDescFragment.FlagObjectTypeKey,
                    ceui.lisa.models.ObjectSpec.POST,
                )
                fragment.startActivity(intent)
            }
        }

        if (glassHost != null && anchor != null) {
            var created: WitLiquidGlassMenu? = null
            created = WitLiquidGlassMenu.show(glassHost, anchor) {
                this.tone = tone
                this.borderless = true
                this.transparentBackground = true
                this.anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert
                onDismiss = {
                    if (activeMoreMenu === created) activeMoreMenu = null
                }
                itemsBlock(
                    { label, icon, onClick -> item(label, icon, onClick = onClick) },
                    { label, icon, isChecked, onToggle -> switchItem(label, icon, isChecked, onToggle) },
                    { label, icon, subBlock ->
                        submenu(label, icon) {
                            subBlock { subLabel, _, subOnClick ->
                                item(subLabel, 0, onClick = subOnClick)
                            }
                        }
                    },
                    { divider() },
                )
            }
            if (created != null) activeMoreMenu = created
            return
        }

        fragment.showV3Menu {
            itemsBlock(
                { label, icon, onClick -> item(label, icon, onClick) },
                { label, icon, isChecked, onToggle -> switchItem(label, icon, isChecked, onToggle) },
                { _, _, subBlock ->
                    subBlock { subLabel, subIcon, subOnClick ->
                        item(subLabel, subIcon, subOnClick)
                    }
                },
                {},
            )
        }
    }
}
