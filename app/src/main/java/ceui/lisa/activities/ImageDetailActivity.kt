package ceui.lisa.activities

import android.content.Intent
import android.os.Bundle
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentPagerAdapter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewpager.widget.ViewPager
import ceui.lisa.R
import ceui.lisa.databinding.ActivityImageDetailBinding
import ceui.lisa.databinding.ViewV3FabBarBinding
import ceui.lisa.download.IllustDownload
import ceui.lisa.fragments.FragmentImageDetail
import ceui.lisa.helper.ImageViewerTransition
import ceui.lisa.helper.PageTransformerHelper
import ceui.lisa.utils.Common
import ceui.lisa.utils.Params
import ceui.lisa.utils.PixivOperate
import ceui.lisa.utils.Settings
import ceui.lisa.view.DragDismissLayout
import ceui.lisa.view.SeamlessCircularProgressIndicator
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.imageloader.PageImageSourceResolver
import ceui.pixiv.imageloader.awaitFile
import ceui.pixiv.ui.filter.openImageFilter
import ceui.pixiv.snapshot.AutoSnapshotEngine
import ceui.pixiv.ui.translate.MangaBatchTranslateCenter
import ceui.pixiv.snapshot.AutoSnapshotRepository
import ceui.pixiv.snapshot.SnapshotImageSaver
import ceui.pixiv.snapshot.SnapshotManagerFragment
import ceui.pixiv.snapshot.SnapshotRepository
import ceui.pixiv.snapshot.SnapshotRuntimeCache
import ceui.pixiv.snapshot.SnapshotViewerData
import ceui.pixiv.snapshot.ViewerBrowsingTracker
import ceui.pixiv.snapshot.localizeIllust
import ceui.pixiv.download.ImagePageSaver
import ceui.pixiv.ui.detail.DownloadFab
import ceui.pixiv.ui.detail.V3FabBarController
import ceui.pixiv.ui.detail.ViewerPageLink
import ceui.pixiv.ui.detail.observeSnapshotFrames
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.share.saveArtworkPoster
import ceui.pixiv.ui.translate.ComicTextDetectorModel
import ceui.pixiv.ui.translate.ComicTextDetectorModelManager
import ceui.pixiv.ui.translate.LocalMangaViewer
import ceui.pixiv.ui.translate.MangaOcrModel
import ceui.pixiv.ui.translate.MangaOcrModelManager
import ceui.pixiv.ui.translate.MangaTranslatePrepSheet
import ceui.pixiv.ui.upscale.BackgroundRemover
import ceui.pixiv.ui.upscale.ModelPickerDialog
import ceui.pixiv.ui.upscale.RembgModel
import ceui.pixiv.ui.upscale.RembgModelPickerDialog
import ceui.pixiv.ui.upscale.UpscaleModel
import ceui.pixiv.ui.upscale.UpscaleStatus
import ceui.pixiv.ui.upscale.UpscaleTask
import ceui.pixiv.ui.upscale.UpscaleTaskPool
import ceui.pixiv.ui.works.ToggleToolnarViewModel
import ceui.pixiv.utils.animateFadeInQuickly
import ceui.pixiv.utils.animateFadeOutQuickly
import ceui.pixiv.utils.playToggleHaptic
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.utils.ppppx
import ceui.pixiv.utils.setOnClick
import ceui.pixiv.wallpaper.WallpaperSetter
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.setTextWithIcon
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import ceui.pixiv.witstudio.widget.WitLiquidGlassView
import ceui.pixiv.ui.detail.OfflineUgoira
import ceui.pixiv.ui.detail.frames.openUgoiraFrames
import ceui.pixiv.utils.SystemBars
import java.io.File
import java.io.UnsupportedEncodingException
import java.net.URLDecoder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import timber.log.Timber

/** 图片二级详情 */
@AndroidEntryPoint
class ImageDetailActivity : BaseActivity<ActivityImageDetailBinding?>() {
    var mIllust: Illust? = null
        private set

    val isSnapshotMode: Boolean
        get() = "快照大图" == intent.getStringExtra("dataType")

    val isLocalMangaMode: Boolean
        get() = LocalMangaViewer.DATA_TYPE == intent.getStringExtra("dataType")

    /** 快照动图的离线帧源：大图页的播放器与逐帧入口都从这里取，不经引擎联网。 */
    var snapshotUgoira: OfflineUgoira? = null
        private set

    private val translationViewModel by viewModels<ImageTranslationViewModel>()

    @Inject lateinit var mangaBatchTranslateCenter: MangaBatchTranslateCenter

    @Inject lateinit var imagePageSaver: ImagePageSaver

    private var localIllust: List<String>? = ArrayList()
    private var currentPage: TextView? = null
    private var downloadSingle: TextView? = null
    internal var plazaImageSource: ceui.pixiv.plaza.ui.PlazaImageSource? = null
        private set

    private val observedAiTasks = mutableSetOf<ceui.pixiv.ui.upscale.AiQueueItem>()

    private var index = 0

    /** 上一次广播出去的大图页，用来去掉 onPageSelected 与 IDLE 对同一页的重复广播。 */
    private var lastPublishedPage = -1

    /**
     * 二级大图会话的浏览观测（每页驻留 + 是否缩放过 + 覆盖率）；只在「二级详情」且自动快照
     * 开启时装配，会话结束时提交样本供自动快照评分。见 [setupViewerBrowsingTracker] / [settleViewerBrowsing]。
     */
    private var viewerTracker: ViewerBrowsingTracker? = null
    private var viewerPage: FragmentImageDetail? = null
    private var viewerPageIndex = -1
    private var viewerVisibilityReceiver: ResultReceiver? = null
    private var reportedViewerImage: Boolean? = null
    private val viewModel by viewModels<ToggleToolnarViewModel>()

    /** 小红书式全屏弹窗转场(进场展开/竖向拖拽跟手/收场缩回),见 [ImageViewerTransition]。 */
    private var viewerTransition: ImageViewerTransition? = null
    private var restoredFromSavedState = false
    private var entryOrientation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        // 重建恢复(旋转关掉 configChanges 的场景不会走到,但进程重建会)不播进场动画
        restoredFromSavedState = savedInstanceState != null
        super.onCreate(savedInstanceState)
    }

    override fun setTheme(resid: Int) {
        super.setTheme(resid)
        // BaseActivity.updateTheme 会按用户主题色 setTheme(AppTheme_IndexN),把 manifest 里
        // ImageViewerTheme 的透明 windowBackground 盖回不透明;每次 setTheme 后都叠回窗口
        // 透明属性,保证 PhoneWindow 生成 DecorView 时读到透明背景。「能看见身后 Activity」
        // 本身由 manifest 主题在启动时决定,不受运行期换主题影响。
        theme.applyStyle(R.style.ImageViewerWindowOverlay, true)
    }

    /** 「二级详情」的下载 + 收藏胶囊(与一级 V3 详情页共用),仅该模式下装配。 */
    private var fabBar: V3FabBarController? = null

    /** 本地漫画模式下底部保存胶囊的显隐动画句柄。 */
    private var localFabFadeAnim: SpringAnimation? = null

    /** 当前展开中的右上角液态玻璃菜单，用于沉浸态切换 / 退出收场与拦截下拉退出。 */
    private var activeGlassMenu: WitLiquidGlassMenu? = null

    override fun initLayout(): Int {
        return R.layout.activity_image_detail
    }

    override fun bindView(root: View): ActivityImageDetailBinding = ActivityImageDetailBinding.bind(root)

    override fun initView() {
        // 新的查看器会话：上一次会话回传的「当前页那一格」已失效，见 ViewerPageLink.clearViewport
        ViewerPageLink.clearViewport()
        observeTranslationStatus()
        ceui.pixiv.ui.upscale.IllustAiStore.changes.observe(this) {
            baseBind?.viewPager?.currentItem?.let(::syncAiOverlayForPage)
        }
        val dataType = intent.getStringExtra("dataType")
        baseBind!!.viewPager.setPageTransformer(true, PageTransformerHelper.getCurrentTransformer())
        // issue #724: 个性化「看图时保留状态栏区域」开启时，给 ViewPager 顶部留出状态栏高度，
        // 让图片渲染在刘海/挖孔下方而不是铺满顶部被遮挡。用固定状态栏高度（而非 statusBars inset）
        // 是为了在双击进入沉浸/隐藏系统栏后顶部留白依旧保持。默认关闭，体验与原来完全一致。
        if (Shaft.sSettings.isKeepStatusBarWhenViewImage) {
            baseBind!!.viewPager.setPadding(0, SystemBars.statusBarHeight(), 0, 0)
        }
        val windowInsetsController =
            WindowInsetsControllerCompat(
                window,
                window.decorView,
            )
        val btnAi = findViewById<View>(R.id.btn_ai_menu)
        val fabBarView = findViewById<View>(R.id.fab_bar)
        ViewCompat.setOnApplyWindowInsetsListener(btnAi) { v, windowInsets ->
            val statusBarHeight = windowInsets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val lp = v.layoutParams as FrameLayout.LayoutParams
            lp.topMargin = statusBarHeight + 8
            v.layoutParams = lp
            windowInsets
        }
        // btnAi / fabBarView 只在「二级详情」和快照大图可用；放进 infoItems 会被 animateFadeInQuickly()
        // 顶掉 GONE 状态 (issue #872)。反过来,可用的模式必须放进来,否则进沉浸模式时
        // 底部信息和状态栏都收了,玻璃浮层还孤零零浮在图上。
        val infoItems = mutableListOf<View>()
        baseBind?.bottomRela?.let { infoItems.add(it) }
        if ("二级详情" == dataType || isSnapshotMode) {
            infoItems.add(fabBarView)
            infoItems.add(btnAi)
        } else if (isLocalMangaMode) {
            // 本地漫画模式只在当前页显示译图时露出保存胶囊，不放进 infoItems 避免退出沉浸时误显示。
            infoItems.add(btnAi)
        }
        windowInsetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        // issue #1242: 「看图时默认沉浸」开启时以沉浸态进场。重建恢复不再套用：配置变更重建时 ViewModel
        // 还留着用户切过的状态，不能盖掉；进程被杀后的恢复会退回非沉浸，可接受。
        // 首次下发直接收起工具条而不播淡出 —— 淡出从 alpha=1 起跳，会和进场转场抢 alpha 闪一下。
        var hideChromeInstantly = false
        if (!restoredFromSavedState && Shaft.sSettings.isImmersiveWhenViewImage &&
            ("二级详情" == dataType || isSnapshotMode)
        ) {
            viewModel.isFullscreenMode.value = true
            hideChromeInstantly = true
        }
        viewModel.isFullscreenMode.observe(this) { isFullScreen ->
            if (isFullScreen) {
                activeGlassMenu?.dismiss(animated = false)
                windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
                if (hideChromeInstantly) {
                    infoItems.forEach { it.visibility = View.INVISIBLE }
                } else {
                    infoItems.forEach { it.animateFadeOutQuickly() }
                }
            } else {
                windowInsetsController.show(WindowInsetsCompat.Type.systemBars())
                infoItems.forEach { it.animateFadeInQuickly() }
            }
            if (isLocalMangaMode) {
                syncLocalMangaFabBar(animate = !hideChromeInstantly)
            }
            hideChromeInstantly = false
        }
        setupViewerTransition(btnAi, fabBarView)
        if ("二级详情" == dataType) {
            currentPage = findViewById(R.id.current_page)
            mIllust = intent.getSerializableExtra("illust") as Illust?
            index = intent.getIntExtra("index", 0)
            if (mIllust == null) {
                // 没有 bean 就装配不了任何点击语义,别留一个看得见点不动的胶囊
                infoItems.remove(fabBarView)
                infoItems.remove(btnAi)
                fabBarView.visibility = View.GONE
                findViewById<View>(R.id.fab_bar_row).visibility = View.GONE
                return
            }
            // 译图仓库按作品分桶(app 级):绑定后本页各 Fragment 观察到的就是这部作品的译图,
            // 包括「翻译整部」在别的页面跑出来的
            translationViewModel.bindIllust(mIllust!!.id)
            val btnAiMenu = findViewById<View>(R.id.btn_ai_menu)
            btnAiMenu.visibility = View.VISIBLE
            btnAiMenu.setOnClickListener { anchor ->
                showAiGlassMenu(anchor, snapshotMode = false)
            }
            baseBind!!.viewPager.adapter =
                object : FragmentPagerAdapter(supportFragmentManager) {
                    override fun getItem(i: Int): Fragment {
                        return FragmentImageDetail.newInstance(i)
                    }

                    override fun getCount(): Int {
                        return mIllust!!.page_count
                    }

                    override fun setPrimaryItem(container: ViewGroup, position: Int, item: Any) {
                        super.setPrimaryItem(container, position, item)
                        val fragment = item as? FragmentImageDetail
                        if (viewerPage !== fragment || viewerPageIndex != position) {
                            viewerPage = fragment
                            viewerPageIndex = position
                            if (position == baseBind?.viewPager?.currentItem) {
                                syncViewerSnapshotFrame(position)
                            }
                        }
                    }
                }
            baseBind!!.viewPager.currentItem = index
            setupFabBar()
            if (mIllust!!.isGif()) setupUgoiraFramesEntry(mIllust!!)
            checkDownload(index)
            // 保存跑在进程级的 imagePageSaver,发起它的可能是已经退出的上一个大图页:按钮的进度 / 失败 / 存完
            // 跟着它的状态刷,翻走再翻回、退出再进同一作品都对得上(#1312)。只在当前页的状态变了时才刷,
            // 别的页的进度不触发这一页的「已下载」查库。
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    imagePageSaver.states
                        .map { states ->
                            val illustId = mIllust?.id ?: return@map null
                            val page = baseBind?.viewPager?.currentItem ?: return@map null
                            page to states[ImagePageSaver.PageKey(illustId, page)]
                        }
                        .distinctUntilChanged()
                        .collect { it?.let { (page, _) -> checkDownload(page) } }
                }
            }
            baseBind!!
                .viewPager
                .addOnPageChangeListener(
                    object : ViewPager.OnPageChangeListener {
                        override fun onPageScrolled(i: Int, v: Float, i1: Int) {}

                        override fun onPageSelected(i: Int) {
                            publishViewerPage(i)
                            syncViewerSnapshotFrame(i)
                            checkDownload(i)
                            currentPage?.setText(
                                String.format(
                                    Locale.getDefault(),
                                    "第 %d/%d P",
                                    i + 1,
                                    mIllust!!.page_count,
                                )
                            )
                        }

                        override fun onPageScrollStateChanged(state: Int) {
                            if (state != ViewPager.SCROLL_STATE_IDLE) return
                            publishViewerPage(baseBind?.viewPager?.currentItem ?: index)
                        }
                    }
                )
            if (mIllust!!.page_count == 1) {
                currentPage?.setVisibility(View.INVISIBLE)
            } else {
                currentPage?.setText(
                    String.format(
                        Locale.getDefault(),
                        "第 %d/%d P",
                        index + 1,
                        mIllust!!.page_count,
                    )
                )
            }
            setupViewerBrowsingTracker(mIllust!!)
        } else if (ceui.pixiv.plaza.ui.PlazaImageViewer.DATA_TYPE == dataType) {
            setupUploadedImageViewer(
                ceui.pixiv.plaza.ui.PlazaImageSource(
                    intent.getLongExtra(ceui.pixiv.plaza.ui.PlazaImageViewer.EXTRA_POST, 0),
                    ceui.pixiv.plaza.ui.PlazaImageViewer.images(intent),
                    intent.getLongExtra(ceui.pixiv.plaza.ui.PlazaImageViewer.EXTRA_VIEWER, 0),
                ),
            )
        } else if (ceui.pixiv.chat.ui.ChatImageViewer.DATA_TYPE == dataType) {
            setupUploadedImageViewer(ceui.pixiv.chat.ui.ChatImageViewer.source(intent))
        } else if (isSnapshotMode) {
            // 快照大图：复用现有查看器，只读本地快照文件，支持将快照图片保存到相册。
            findViewById<View>(R.id.download_this_one).visibility = View.GONE
            currentPage = findViewById(R.id.current_page)
            index = intent.getIntExtra("index", 0)
            setupSnapshotViewer()
        } else if (isLocalMangaMode) {
            // 本地漫画 OCR 翻译：复用现有看图器与 OCR 管线，仅保存当前页译图到用户图片目录/相册。
            findViewById<View>(R.id.download_this_one).visibility = View.GONE
            currentPage = findViewById(R.id.current_page)
            index = intent.getIntExtra("index", 0)
            setupLocalMangaViewer(infoItems, btnAi)
        } else if (ceui.pixiv.ui.common.ImageUrlViewer.DATA_TYPE_URL_SINGLE == dataType) {
            findViewById<View>(R.id.btn_ai_menu).visibility = View.GONE
            findViewById<View>(R.id.fab_bar_row).visibility = View.GONE
            currentPage = findViewById(R.id.current_page)
            val singleUrl = intent.getStringExtra(Params.URL)
            val singleTitle = intent.getStringExtra(Params.TITLE)
            if (singleUrl.isNullOrEmpty()) {
                finish()
                return
            }
            baseBind!!.viewPager.adapter =
                object : FragmentPagerAdapter(supportFragmentManager) {
                    override fun getItem(i: Int): Fragment =
                        FragmentImageDetail.newInstance(singleUrl, singleTitle)

                    override fun getCount(): Int = 1
                }
        } else if ("下载详情" == dataType) {
            findViewById<View>(R.id.btn_ai_menu).visibility = View.GONE
            findViewById<View>(R.id.fab_bar_row).visibility = View.GONE
            currentPage = findViewById(R.id.current_page)
            // 该模式下这个「按钮」只当文件路径标签用(历史行为),不参与下载
            downloadSingle = findViewById(R.id.download_this_one)
            downloadSingle?.visibility = View.VISIBLE
            localIllust = intent.getSerializableExtra("illust") as List<String>?
            index = intent.getIntExtra("index", 0)

            baseBind!!.viewPager.adapter =
                object : FragmentPagerAdapter(supportFragmentManager) {
                    override fun getItem(i: Int): Fragment {
                        return FragmentImageDetail.newInstance(localIllust!![i])
                    }

                    override fun getCount(): Int {
                        return localIllust!!.size
                    }
                }
            currentPage?.setVisibility(View.INVISIBLE)
            baseBind!!.viewPager.currentItem = index
            baseBind!!
                .viewPager
                .addOnPageChangeListener(
                    object : ViewPager.OnPageChangeListener {
                        override fun onPageScrolled(i: Int, v: Float, i1: Int) {}

                        override fun onPageSelected(i: Int) {
                            try {
                                downloadSingle?.setText(
                                    String.format(
                                        "%s%s",
                                        getString(R.string.file_path),
                                        URLDecoder.decode(localIllust!![i], "utf-8"),
                                    )
                                )
                            } catch (e: UnsupportedEncodingException) {
                                e.printStackTrace()
                            }
                        }

                        override fun onPageScrollStateChanged(i: Int) {}
                    }
                )
            try {
                downloadSingle?.setText(
                    String.format(
                        "%s%s",
                        getString(R.string.file_path),
                        URLDecoder.decode(localIllust!![index], "utf-8"),
                    )
                )
            } catch (e: UnsupportedEncodingException) {
                e.printStackTrace()
            }
        }
    }

    /**
     * 装配小红书式全屏弹窗转场:根布局(透明窗口上的黑底 + 竖向手势层)在图片到顶/底后 接管继续外拉，驱动 ViewPager 跟手位移/缩小,黑底与工具条透明度交给
     * [ImageViewerTransition]; 松手过阈值走统一收场(缩回缩略图矩形或沿手势方向淡出),否则回弹。进场从发起端带来的 [EXTRA_ENTER_BOUNDS]
     * 缩略图矩形展开,没带则居中放大淡入。
     */

    /** Uploaded images use the same pager and gestures as illustrations. */
    private fun setupUploadedImageViewer(source: ceui.pixiv.plaza.ui.PlazaImageSource?) {
        val size = source?.size ?: 0
        if (size == 0) {
            finish()
            return
        }
        plazaImageSource = source
        findViewById<View>(R.id.btn_ai_menu).visibility = View.GONE
        findViewById<View>(R.id.fab_bar).visibility = View.GONE
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.bottom_rela)) { view, insets ->
            view.setPadding(
                view.paddingLeft,
                view.paddingTop,
                view.paddingRight,
                insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom,
            )
            insets
        }
        findViewById<View>(R.id.download_this_one).visibility = View.GONE
        currentPage = findViewById(R.id.current_page)
        index = intent.getIntExtra("index", 0).coerceIn(0, size - 1)
        baseBind!!.viewPager.adapter =
            object :
                FragmentPagerAdapter(
                    supportFragmentManager,
                    BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT,
                ) {
                override fun getItem(position: Int): Fragment =
                    FragmentImageDetail.newInstance(position)

                override fun getCount(): Int = size
            }
        baseBind!!.viewPager.currentItem = index
        fun showPosition(position: Int) {
            currentPage?.text = getString(R.string.plaza_image_position, position + 1, size)
        }
        showPosition(index)
        baseBind!!
            .viewPager
            .addOnPageChangeListener(
                object : ViewPager.SimpleOnPageChangeListener() {
                    override fun onPageSelected(position: Int) = showPosition(position)
                }
            )
    }

    private fun setupSnapshotViewer() {
        val snapshotId = intent.getStringExtra(SnapshotManagerFragment.ARG_SNAPSHOT_ID)
        if (snapshotId.isNullOrEmpty()) {
            finish()
            return
        }
        val snapshotIsAuto =
            intent.getBooleanExtra(SnapshotManagerFragment.ARG_SNAPSHOT_IS_AUTO, false)
        val cached = SnapshotRuntimeCache.get(snapshotId)
        if (cached != null) {
            bindSnapshotViewer(cached)
            return
        }
        lifecycleScope.launch {
            // 快照可能已被管理页删掉 / manifest 损坏 —— loadViewerData 会抛。
            // 裸 launch 里逃逸的异常直接崩进程,这里就地兜住:提示 + 关页。
            val data =
                try {
                    withContext(Dispatchers.IO) {
                        if (snapshotIsAuto) {
                            AutoSnapshotRepository.loadAutoViewerData(
                                applicationContext,
                                snapshotId,
                            )
                        } else {
                            SnapshotRepository.loadViewerData(applicationContext, snapshotId)
                        }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Timber.w(e, "[Snapshot] open image viewer failed, id=%s", snapshotId)
                    Common.showToast(getString(R.string.snapshot_open_failed, e.message ?: ""))
                    finish()
                    return@launch
                }
            SnapshotRuntimeCache.put(snapshotId, data)
            bindSnapshotViewer(data)
        }
    }

    private fun bindSnapshotViewer(data: SnapshotViewerData) {
        if (isFinishing || isDestroyed) return
        mIllust = data.localizeIllust()
        val bean = mIllust ?: return
        val snapshotId = data.manifest.snapshotId
        val snapshotIsAuto = intent.getBooleanExtra(SnapshotManagerFragment.ARG_SNAPSHOT_IS_AUTO, false)
        // 先于 ViewPager 建页赋值：FragmentImageDetail 绑播放器时来取。
        snapshotUgoira = data.offlineUgoira(snapshotIsAuto)
        // 译图仓库按作品分桶，不 bind 的话「翻译整部」跑完了本页也收不到产物(译图不回显)。
        translationViewModel.bindIllust(bean.id)
        val pageCount = bean.page_count.coerceAtLeast(1)
        baseBind!!.viewPager.adapter =
            object : FragmentPagerAdapter(supportFragmentManager) {
                override fun getItem(i: Int): Fragment {
                    return FragmentImageDetail.newInstance(i)
                }

                override fun getCount(): Int = pageCount
            }
        baseBind!!.viewPager.currentItem = index.coerceIn(0, pageCount - 1)
        currentPage?.apply {
            if (pageCount <= 1) {
                visibility = View.INVISIBLE
            } else {
                visibility = View.VISIBLE
                text =
                    String.format(
                        Locale.getDefault(),
                        "第 %d/%d P",
                        index.coerceIn(0, pageCount - 1) + 1,
                        pageCount,
                    )
            }
        }
        baseBind!!
            .viewPager
            .addOnPageChangeListener(
                object : ViewPager.OnPageChangeListener {
                    override fun onPageScrolled(i: Int, v: Float, i1: Int) = Unit

                    override fun onPageSelected(i: Int) {
                        publishViewerPage(i)
                        renderSnapshotDownloadState(snapshotId, i)
                        currentPage?.setText(
                            String.format(Locale.getDefault(), "第 %d/%d P", i + 1, pageCount)
                        )
                    }

                    override fun onPageScrollStateChanged(i: Int) = Unit
                }
            )
        setupSnapshotFabBar(snapshotId, snapshotIsAuto)
        setupShowTranslatedToggle()
        setupSnapshotAiMenu()
        snapshotUgoira?.let { setupUgoiraFramesEntry(bean, it.frames.dir) }
    }

    /** 快照大图保留「保存当前图」按钮（纯本地导出到相册/下载目录），收藏按钮保留但只读。 */
    private fun setupSnapshotFabBar(snapshotId: String, snapshotIsAuto: Boolean) {
        val fabBind = ViewV3FabBarBinding.bind(findViewById(R.id.fab_bar))
        // 异步快照缓存未命中时本方法晚于 isFullscreenMode 首次回调执行，沉浸态须保持 INVISIBLE。
        fabBind.root.visibility =
            if (viewModel.isFullscreenMode.value == true) View.INVISIBLE else View.VISIBLE
        val fabBar = V3FabBarController(fabBind, saveCurrentImage = true)
        this.fabBar = fabBar
        fabBar.applyGlassStyle(
            material = WitLiquidGlassView.Material.REGULAR,
            tone = WitLiquidGlassView.Tone.DARK,
        )
        applyFabBarLayout(fabBar)
        attachFabBarInsets(fabBar)
        fabBind.fabDownloadContainer.visibility = View.VISIBLE
        fabBind.fabDivider.visibility = View.VISIBLE
        fabBind.fabDownloadContainer.contentDescription = getString(R.string.action_save_to_album)
        fabBind.fabDownloadContainer.setOnClick {
            val illust = mIllust ?: return@setOnClick
            val page = baseBind!!.viewPager.currentItem
            val translated = translatedFileOf(page)
            val appContext = applicationContext
            IllustDownload.check(this) {
                when {
                    translated != null ->
                        SnapshotImageSaver.saveTranslated(appContext, snapshotId, illust, page, translated)
                    illust.isGif() ->
                        SnapshotImageSaver.saveAll(appContext, snapshotId, snapshotIsAuto)
                    else ->
                        SnapshotImageSaver.savePage(appContext, snapshotId, snapshotIsAuto, page)
                }
            }
        }
        fabBind.fabBookmark.setOnClickListener { /* 快照只读，不触发收藏 */ }
        fabBind.fabBookmark.setOnLongClickListener {
            WitHaptics.prepareLongClick(it)
            true
        }
        fabBar.setBookmarked(mIllust?.isBookmarked ?: false)
        translationViewModel.displayedTranslatedPaths.observe(this) {
            baseBind?.viewPager?.currentItem?.let { page ->
                renderSnapshotDownloadState(snapshotId, page)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SnapshotImageSaver.states.collect {
                    baseBind?.viewPager?.currentItem?.let { page ->
                        renderSnapshotDownloadState(snapshotId, page)
                    }
                }
            }
        }
        renderSnapshotDownloadState(snapshotId, baseBind!!.viewPager.currentItem)
    }

    private fun renderSnapshotDownloadState(snapshotId: String, page: Int) {
        val illust = mIllust ?: return
        val translated = translatedFileOf(page)
        val state = when {
            translated != null -> SnapshotImageSaver.translatedFabState(snapshotId, page, translated)
            illust.isGif() -> SnapshotImageSaver.allFabState(snapshotId)
            else -> SnapshotImageSaver.pageFabState(snapshotId, page)
        }
        fabBar?.renderDownload(state)
    }

    /**
     * 胶囊位置 + 顺序偏好(#1090)。fab_bar 是 glass_stage 直接子 View(靠边时离边 20dp,与一级详情页一致);
     * 胶囊靠右时页码让到左边,否则两者会叠在同一行的右端。
     */
    private fun applyFabBarLayout(fabBar: V3FabBarController) {
        fabBar.applyLayoutPreference(sideMargin = 20.ppppx)
        val pageLabel = findViewById<View>(R.id.current_page)
        val lp = pageLabel.layoutParams as FrameLayout.LayoutParams
        lp.gravity = if (Shaft.sSettings.artworkV3FabPosition == Settings.ARTWORK_V3_FAB_POSITION_RIGHT) {
            Gravity.START
        } else {
            Gravity.END
        }
        pageLabel.layoutParams = lp
        findViewById<View>(R.id.btn_ugoira_frames)?.let { entry ->
            entry.layoutParams = (entry.layoutParams as FrameLayout.LayoutParams).also { it.gravity = lp.gravity }
        }
    }

    /** 胶囊与页码/逐帧行共享同一份「导航栏 inset + 24dp」底距,保证水平对齐。 */
    private fun attachFabBarInsets(fabBar: V3FabBarController) {
        fabBar.attachBottomInsetMargin()
        val row = findViewById<View>(R.id.fab_bar_row)
        ViewCompat.setOnApplyWindowInsetsListener(row) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val lp = v.layoutParams as ViewGroup.MarginLayoutParams
            val bottom = insets.bottom + 24.ppppx
            if (lp.bottomMargin != bottom) {
                lp.bottomMargin = bottom
                v.layoutParams = lp
            }
            windowInsets
        }
        if (row.isAttachedToWindow) {
            ViewCompat.requestApplyInsets(row)
        }
    }

    /**
     * 动图的「逐帧」入口:页码那一格的玻璃小胶囊(可见 40dp、整行 48dp 热区),与下载 + 收藏胶囊同排,
     * 随工具栏一起显隐。打开逐帧页挑帧、标记、保存原帧。
     */
    private fun setupUgoiraFramesEntry(illust: Illust, offlineDir: File? = null) {
        val entry = findViewById<TextView>(R.id.btn_ugoira_frames) ?: return
        val palette = V3Palette.from(this)
        val density = resources.displayMetrics.density
        entry.visibility = View.VISIBLE
        entry.textSize = 13f
        entry.typeface = v3Font(600)
        entry.setTextColor(palette.floatingPillContent)
        entry.setTextWithIcon(getString(R.string.ugoira_frames_entry), R.drawable.ic_ugoira_frames_24, sizeDp = 16, gapDp = 6)
        // 上下 4dp 透明沿只补热区;InsetDrawable 会把 inset 报成内边距,所以先设背景再设 padding。
        entry.background = android.graphics.drawable.InsetDrawable(
            palette.floatingPillBg(999f), 0, (4 * density).toInt(), 0, (4 * density).toInt(),
        )
        entry.setPadding((12 * density).toInt(), 0, (14 * density).toInt(), 0)
        entry.contentDescription = getString(R.string.ugoira_frames_menu)
        entry.setOnClick { openUgoiraFrames(this, illust, offlineDir) }
        entry.pressScale()
    }

    /** 快照大图保留 AI 菜单（数据源为本地快照文件），不显示下载相关动作。 */
    private fun setupSnapshotAiMenu() {
        if (mIllust == null) return
        val btnAiMenu = findViewById<View>(R.id.btn_ai_menu)
        btnAiMenu.visibility =
            if (viewModel.isFullscreenMode.value == true) View.INVISIBLE else View.VISIBLE
        btnAiMenu.setOnClickListener { anchor ->
            showAiGlassMenu(anchor, snapshotMode = true)
        }
    }

    /** 本地导入漫画/图片 OCR 翻译模式（#1406）：复用单页/整部/圈选翻译与译图保存。 */
    private fun setupLocalMangaViewer(infoItems: MutableList<View>, btnAi: View) {
        val bean = IntentCompat.getSerializableExtra(intent, "illust", Illust::class.java)
        if (bean == null || bean.page_count <= 0) {
            infoItems.remove(btnAi)
            btnAi.visibility = View.GONE
            findViewById<View>(R.id.fab_bar).visibility = View.GONE
            findViewById<View>(R.id.fab_bar_row).visibility = View.GONE
            finish()
            return
        }
        mIllust = bean
        translationViewModel.bindIllust(bean.id)
        val pageCount = bean.page_count
        val initialPage = index.coerceIn(0, pageCount - 1)
        index = initialPage
        btnAi.visibility =
            if (viewModel.isFullscreenMode.value == true) View.INVISIBLE else View.VISIBLE
        btnAi.setOnClickListener { anchor -> showLocalMangaAiMenu(anchor) }
        baseBind!!.viewPager.adapter =
            object : FragmentPagerAdapter(supportFragmentManager) {
                override fun getItem(i: Int): Fragment = FragmentImageDetail.newInstance(i)

                override fun getCount(): Int = pageCount
            }
        baseBind!!.viewPager.currentItem = initialPage
        currentPage?.apply {
            if (pageCount <= 1) {
                visibility = View.INVISIBLE
            } else {
                visibility = View.VISIBLE
                text =
                    String.format(
                        Locale.getDefault(),
                        "第 %d/%d P",
                        initialPage + 1,
                        pageCount,
                    )
            }
        }
        baseBind!!
            .viewPager
            .addOnPageChangeListener(
                object : ViewPager.SimpleOnPageChangeListener() {
                    override fun onPageSelected(position: Int) {
                        if (pageCount > 1) {
                            currentPage?.text =
                                String.format(Locale.getDefault(), "第 %d/%d P", position + 1, pageCount)
                        }
                        syncLocalMangaFabBar()
                    }
                }
            )
        setupLocalMangaFabBar()
        setupShowTranslatedToggle()
        syncLocalMangaFabBar()
    }

    /** 本地漫画模式底部保存胶囊：隐藏收藏段，仅在当前页显示译图时露出保存按钮。 */
    private fun setupLocalMangaFabBar() {
        val fabBind = ViewV3FabBarBinding.bind(findViewById(R.id.fab_bar))
        val fabBar = V3FabBarController(fabBind, saveCurrentImage = true)
        this.fabBar = fabBar
        fabBar.applyGlassStyle(
            material = WitLiquidGlassView.Material.REGULAR,
            tone = WitLiquidGlassView.Tone.DARK,
        )
        applyFabBarLayout(fabBar)
        attachFabBarInsets(fabBar)
        fabBind.fabDivider.visibility = View.GONE
        fabBind.fabBookmark.visibility = View.GONE
        fabBind.fabDownloadContainer.visibility = View.VISIBLE
        fabBind.fabDownloadContainer.contentDescription = getString(R.string.action_save_to_album)
        fabBind.fabDownloadContainer.setOnClick { saveLocalTranslatedPage() }
        translationViewModel.displayedTranslatedPaths.observe(this) { syncLocalMangaFabBar() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                LocalMangaViewer.saveStates.collect { syncLocalMangaFabBar() }
            }
        }
    }

    private fun syncLocalMangaFabBar(animate: Boolean = false) {
        if (!isLocalMangaMode || isFinishing || isDestroyed) return
        val fabBarView = findViewById<View>(R.id.fab_bar) ?: return
        val page = baseBind?.viewPager?.currentItem ?: return
        val translated = translatedFileOf(page)
        val shouldShow = translated != null && viewModel.isFullscreenMode.value != true
        localFabFadeAnim?.cancel()
        localFabFadeAnim = null
        if (shouldShow) {
            val file = translated!!
            if (animate && fabBarView.visibility != View.VISIBLE) {
                localFabFadeAnim = fabBarView.animateFadeInQuickly()
            } else {
                fabBarView.alpha = 1f
                fabBarView.visibility = View.VISIBLE
            }
            fabBar?.renderDownload(LocalMangaViewer.saveFabState(file))
        } else {
            if (animate && fabBarView.visibility == View.VISIBLE) {
                localFabFadeAnim = fabBarView.animateFadeOutQuickly()
            } else {
                fabBarView.alpha = 0f
                fabBarView.visibility = View.GONE
            }
        }
    }

    private fun saveLocalTranslatedPage() {
        val illust = mIllust ?: return
        val page = baseBind?.viewPager?.currentItem ?: return
        val translated = translatedFileOf(page) ?: return
        val sourceUrl =
            IllustDownload.getUrl(illust, page, Params.IMAGE_RESOLUTION_ORIGINAL)
                ?: IllustDownload.getUrl(illust, page, Params.IMAGE_RESOLUTION_LARGE)
        val appContext = applicationContext
        IllustDownload.check(this) {
            LocalMangaViewer.startSaveTranslatedPage(
                context = appContext,
                translatedFile = translated,
                sourceUriString = sourceUrl,
                pageIndex = page,
                pageCount = illust.page_count,
            )
        }
    }

    /** 本地漫画模式的右上角玻璃菜单：仅提供单页/整部/圈选 OCR 翻译，不混入 Pixiv 在线动作。 */
    private fun showLocalMangaAiMenu(anchor: View) {
        val illust = mIllust ?: return
        val glassStage = baseBind?.glassStage ?: return
        var created: WitLiquidGlassMenu? = null
        created = WitLiquidGlassMenu.show(glassStage, anchor) {
            onDismiss = {
                if (activeGlassMenu === created) activeGlassMenu = null
            }
            item(getString(R.string.string_ai_manga_translate_inline), R.drawable.ic_baseline_translate_24) {
                performAiMangaTranslateInline(illust, baseBind!!.viewPager.currentItem)
            }
            if (illust.page_count > 1) {
                item(getString(R.string.string_ai_manga_translate_batch), R.drawable.ic_baseline_menu_book_24) {
                    performAiMangaTranslateBatch(illust)
                }
            }
            item(getString(R.string.string_ai_manga_translate_manual), R.drawable.ic_select_all_24) {
                performAiMangaTranslateManual(illust, baseBind!!.viewPager.currentItem)
            }
        }
        if (created != null) activeGlassMenu = created
    }

    /** 右上角圆形液态玻璃按钮展开的 iOS 风格液态玻璃菜单（「二级详情」与快照大图共用）。 */
    private fun showAiGlassMenu(anchor: View, snapshotMode: Boolean) {
        val illust = mIllust ?: return
        val glassStage = baseBind?.glassStage ?: return
        var created: WitLiquidGlassMenu? = null
        created = WitLiquidGlassMenu.show(glassStage, anchor) {
            onDismiss = {
                if (activeGlassMenu === created) activeGlassMenu = null
            }
            if (!snapshotMode && illust.isGif()) {
                item(getString(R.string.ugoira_frames_menu), R.drawable.ic_ugoira_frames_24) {
                    openUgoiraFrames(this@ImageDetailActivity, illust)
                }
            }
            if (!illust.isGif()) {
                item(getString(R.string.string_ai_upscale), R.drawable.ic_upscale_add_photo) {
                    val pageIndex = baseBind!!.viewPager.currentItem
                    val state = ceui.pixiv.ui.upscale.IllustAiStore.get(illust.id, pageIndex)
                    if (state?.hasUpscaleResult == true) {
                        openAiResult(state.upscaleResultPath, state.upscaleOriginalPath, true)
                        return@item
                    }
                    if (state?.upscaleRunning == true || state?.upscaleStatus == UpscaleStatus.Queued) {
                        Common.showToast(R.string.string_ai_task_already_running)
                        return@item
                    }
                    ModelPickerDialog.pickOrUseDefault(supportFragmentManager) { model ->
                        performAiUpscale(illust, pageIndex, model)
                    }
                }
                item(getString(R.string.string_ai_rembg), R.drawable.ic_baseline_filter_24) {
                    val pageIndex = baseBind!!.viewPager.currentItem
                    val state = ceui.pixiv.ui.upscale.IllustAiStore.get(illust.id, pageIndex)
                    if (state?.hasRembgResult == true) {
                        openAiResult(state.rembgResultPath, state.rembgOriginalPath, false)
                        return@item
                    }
                    if (state?.rembgRunning == true || state?.rembgStatus == UpscaleStatus.Queued) {
                        Common.showToast(R.string.string_ai_task_already_running)
                        return@item
                    }
                    RembgModelPickerDialog.pickOrUseDefault(supportFragmentManager) { model ->
                        performAiRembg(illust, pageIndex, model)
                    }
                }
                item(getString(R.string.image_filter), R.drawable.ic_photo_filter_24) {
                    openImageFilter(this@ImageDetailActivity, illust, baseBind!!.viewPager.currentItem)
                }
            }
            if (!illust.isGif() || snapshotMode) {
                divider()
                item(getString(R.string.string_ai_manga_translate_inline), R.drawable.ic_baseline_translate_24) {
                    performAiMangaTranslateInline(illust, baseBind!!.viewPager.currentItem)
                }
                if (illust.page_count > 1) {
                    item(getString(R.string.string_ai_manga_translate_batch), R.drawable.ic_baseline_menu_book_24) {
                        performAiMangaTranslateBatch(illust)
                    }
                }
                item(getString(R.string.string_ai_manga_translate_manual), R.drawable.ic_select_all_24) {
                    performAiMangaTranslateManual(illust, baseBind!!.viewPager.currentItem)
                }
            }
            divider()
            if (!snapshotMode) {
                item(getString(R.string.artwork_poster_save), R.drawable.ic_setcat_photo) {
                    saveArtworkPoster(illust, baseBind!!.viewPager.currentItem)
                }
            }
            if (!illust.isGif() || snapshotMode) {
                item(getString(R.string.string_set_wallpaper), R.drawable.ic_baseline_wallpaper_24) {
                    performSetWallpaper(illust, baseBind!!.viewPager.currentItem)
                }
            }
        }
        if (created != null) activeGlassMenu = created
    }

    private fun setupViewerTransition(btnAi: View, fabBarView: View) {
        val rootLayout = baseBind!!.root as DragDismissLayout
        val chrome = listOfNotNull(baseBind?.bottomRela, fabBarView, btnAi)
        val transition =
            ImageViewerTransition(
                rootLayout,
                baseBind!!.viewPager,
                chrome,
                intent.getIntArrayExtra(EXTRA_ENTER_BOUNDS),
            )
        viewerTransition = transition
        entryOrientation = resources.configuration.orientation
        rootLayout.dragTargetView = baseBind!!.viewPager
        // 叠在图片上的浮层可见时禁止拖动退出，统一走 DragDismissLayout 的闸口：
        // ① AI 超分 / 抠图 / 翻译的进度与结果层（ai_overlay_root，本页固定子 view）；
        // ② 当前页的圈选翻译框选层（在 ViewPager 每一页里，按当前页查询）。
        // 后续新增浮层只需再补一条判定。
        findViewById<View>(R.id.ai_overlay_root)?.let(rootLayout::addDismissBlockingOverlay)
        rootLayout.addDismissBlockingCheck {
            activeGlassMenu?.isShowing == true ||
                currentImageFragment()?.isManualSelectionActive() == true
        }
        // 「上/下拖动退出」灵敏度走用户设置（设置 → 浏览设置 → 大图拖动退出控制）。
        // 默认值与 DragDismissLayout.DEFAULT_* 一致，用户没调过就是原有手感。
        val dismissSettings = Shaft.sSettings
        rootLayout.dismissDistanceFraction = dismissSettings.viewerDismissDistance
        rootLayout.flingDismissVelocityDp = dismissSettings.viewerDismissVelocity
        rootLayout.maxDragScaleShrink = dismissSettings.viewerDismissScaleShrink
        rootLayout.callback =
            object : DragDismissLayout.Callback {
                override fun canStartDismissDrag(direction: DragDismissLayout.Direction): Boolean =
                    currentImageFragment()?.canSwipeToDismiss(direction) ?: true

                override fun onDismissDragUpdate(fraction: Float) =
                    transition.onDragProgress(fraction)

                override fun onDismissDragRelease(
                    shouldDismiss: Boolean,
                    direction: DragDismissLayout.Direction,
                    velocityY: Float,
                ) {
                    // AI 翻译烧着 Token 时手势收掉也要走二次确认,与返回键同一闸口
                    if (shouldDismiss && !maybeConfirmAiExit()) {
                        dismissViewer(direction, velocityY = velocityY, fromSwipe = true)
                    } else {
                        transition.springBack(velocityY)
                    }
                }
            }
        if (restoredFromSavedState) {
            transition.showImmediately()
        } else {
            transition.playEnter()
        }
    }

    /** FragmentPagerAdapter 内建 tag 规则定位指定页 fragment(三种 dataType 的页面都是它)。 */
    private fun imageFragmentAt(page: Int): FragmentImageDetail? =
        supportFragmentManager.findFragmentByTag(
            "android:switcher:" + R.id.view_pager + ":" + page
        ) as? FragmentImageDetail

    private fun currentImageFragment(): FragmentImageDetail? =
        imageFragmentAt(baseBind!!.viewPager.currentItem)

    /**
     * 校验 [fragment] 是否正是当前前台正在看的那一页。
     * 本页的 `FragmentPagerAdapter` 会让左右隔壁页也停在 `RESUMED`，不能仅靠 Fragment 的 `isResumed` 判当前页。
     */
    internal fun isCurrentImageFragment(fragment: FragmentImageDetail): Boolean {
        val vp = baseBind?.viewPager ?: return false
        return lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            imageFragmentAt(vp.currentItem) === fragment
    }

    /**
     * 「二级详情」装配底部下载 + 收藏胶囊(布局/着色/顺序偏好/底距逻辑与一级 V3 详情页 共用 [V3FabBarController];点击语义归本页:下载 =
     * 保存**当前页**,收藏 = 收藏整个作品)。
     */
    private fun setupFabBar() {
        val fabBind = ViewV3FabBarBinding.bind(findViewById(R.id.fab_bar))
        fabBind.root.visibility = View.VISIBLE
        // 本页这颗按钮存的是**当前页**(译图时存译图),不是整部作品;Idle 态用「保存当前图」
        // 图标(图片框 + 箭头),别借一级 V3 详情页的整作品下载箭头,免得同一颗箭头两页含义不同(issue #1220)
        val fabBar = V3FabBarController(fabBind, saveCurrentImage = true)
        this.fabBar = fabBar
        // 全屏黑底看图舞台与一级详情页统一使用 REGULAR + DARK 液态玻璃
        fabBar.applyGlassStyle(
            material = WitLiquidGlassView.Material.REGULAR,
            tone = WitLiquidGlassView.Tone.DARK,
        )
        applyFabBarLayout(fabBar)
        attachFabBarInsets(fabBar)

        // 收藏态:先按 intent 带来的 bean 画一次,再观察 ObjectPool 里同 id 的权威 bean(若有)
        mIllust?.let { fabBar.setBookmarked(it.isBookmarked) }
        mIllust?.id?.let { id ->
            ObjectPool.get<Illust>(id).observe(this) { bean ->
                bean?.let { fabBar.setBookmarked(it.isBookmarked) }
            }
        }
        // 当前页译图产出 / 被清掉 / 切换「显示译图」时,下载按钮的保存对象随之切换,状态跟着刷新
        translationViewModel.displayedTranslatedPaths.observe(this) {
            baseBind?.viewPager?.currentItem?.let(::checkDownload)
        }
        setupShowTranslatedToggle()

        fabBind.fabDownloadContainer.setOnClick {
            val illust = likeTargetIllust() ?: return@setOnClick
            val page = baseBind!!.viewPager.currentItem
            if (illust.isGif()) {
                WitHaptics.selection(it)
                // ugoira/gif 要 zip→帧→gif 渲染,简单文件拷贝救不了,保留原下载链路(它做 unzipAndPlay)。
                IllustDownload.downloadIllustCertainPage(illust, page, mContext as BaseActivity<*>)
                autoLikeAfterDownloadIfNeeded(illust, fabBar)
                return@setOnClick
            }
            // 按钮怎么画全由 checkDownload 按 imagePageSaver 的状态推导,这里只按状态分派:
            // 保存中点一下 = 取消(开始写盘后不认,照常存完);其它(含上次失败的重试态)= 开始保存
            val key = ImagePageSaver.PageKey(illust.id, page)
            if (imagePageSaver.states.value[key] is ImagePageSaver.PageState.Saving) {
                WitHaptics.tick(it)
                imagePageSaver.cancel(key)
                return@setOnClick
            }
            // 这一页正显示译图:保存的就是看到的那张(原分辨率译图),不是底下的原图
            val target =
                translatedFileOf(page)?.let { ImagePageSaver.Target.Translated(it) }
                    ?: (IllustDownload.getUrl(illust, page, Params.IMAGE_RESOLUTION_ORIGINAL)
                        ?: IllustDownload.getUrl(illust, page, Params.IMAGE_RESOLUTION_LARGE))
                        ?.let { ImagePageSaver.Target.Original(it) }
                    ?: return@setOnClick
            WitHaptics.selection(it)
            imagePageSaver.save(illust, page, target)
        }

        fabBind.fabBookmark.setOnClick {
            val illust = likeTargetIllust() ?: return@setOnClick
            val willBookmark = !illust.isBookmarked
            // 乐观着色,权威态由上面的 ObjectPool 观察兜底(与 ArtworkV3Fragment 同款)
            fabBar.setBookmarked(willBookmark)
            playToggleHaptic(it, willBookmark)
            PixivOperate.postLikeDefaultStarType(illust)
            if (willBookmark && Shaft.sSettings.isAutoDownloadAfterStar) {
                IllustDownload.downloadIllustAllPages(illust)
            }
        }
    }

    /** 收藏/取消收藏作用于整个作品:优先取 ObjectPool 里的权威 bean(与一级详情共享乐观态),退回 intent 副本。 */
    private fun likeTargetIllust(): Illust? = mIllust?.let {
        ObjectPool.get<Illust>(it.id).value ?: it
    }

    private fun autoLikeAfterDownloadIfNeeded(illust: Illust, fabBar: V3FabBarController?) {
        if (Shaft.sSettings.isAutoPostLikeWhenDownload && !illust.isBookmarked) {
            if (!isFinishing && !isDestroyed) {
                fabBar?.setBookmarked(true)
            }
            PixivOperate.postLikeDefaultStarType(illust)
        }
    }

    /**
     * 「显示译图」勾选:勾上显示并保存译图,取消则显示并保存原图(显示层 [FragmentImageDetail] 与下载按钮都读
     * [ImageTranslationViewModel.displayedTranslatedPaths])。只在当前页有译图时出现,勾没勾都要能看见,
     * 所以可见性看的是未过滤的 translatedPaths。
     */
    private fun setupShowTranslatedToggle() {
        val toggle = findViewById<CompoundButton>(R.id.show_translated)
        val viewPager = baseBind!!.viewPager
        fun refreshVisibility() {
            val hasTranslation =
                translationViewModel.translatedPaths.value?.get(viewPager.currentItem)
                    ?.let { File(it).exists() } == true
            toggle.visibility = if (hasTranslation) View.VISIBLE else View.GONE
        }
        translationViewModel.showTranslated.observe(this) { toggle.isChecked = it }
        toggle.setOnCheckedChangeListener { _, checked ->
            translationViewModel.setShowTranslated(checked)
        }
        translationViewModel.translatedPaths.observe(this) { refreshVisibility() }
        viewPager.addOnPageChangeListener(
            object : ViewPager.SimpleOnPageChangeListener() {
                override fun onPageSelected(position: Int) {
                    refreshVisibility()
                    syncAiOverlayForPage(position)
                }
            }
        )
        syncAiOverlayForPage(viewPager.currentItem)
    }

    private fun checkDownload(i: Int) {
        val illust = mIllust ?: return
        val key = ImagePageSaver.PageKey(illust.id, i)
        val saveState = imagePageSaver.states.value[key]
        // 这一页还在保存(可能是上一个大图页发起的):进度圈,点一下取消
        if (saveState is ImagePageSaver.PageState.Saving) {
            fabBar?.renderDownload(DownloadFab.Downloading(saveState.percent))
            return
        }
        // 走到这里 saveState 只可能是 Failed 或 null。失败只对「存失败的那张」显示重试态:
        // 存译图失败后取消勾选「显示译图」,按钮存的就换成原图了,不该亮重试。
        val failedTarget = saveState?.target
        // 译图页的下载按钮保存的是译图,原图的「已下载」不代表译图存过,别亮绿勾误导;只认本进程存过的这张译图
        translatedFileOf(i)?.let { file ->
            fabBar?.renderDownload(
                when {
                    imagePageSaver.isTranslationSaved(file) -> DownloadFab.Done
                    (failedTarget as? ImagePageSaver.Target.Translated)?.file?.path == file.path ->
                        DownloadFab.Resume(0)
                    else -> DownloadFab.Idle
                }
            )
            return
        }
        lifecycleScope.launch {
            val downloaded =
                withContext(Dispatchers.IO) {
                    Common.isIllustDownloaded(illust, i)
                }
            // 快速翻页时旧页的 DB 探测可能晚于新页返回,过期结果不能盖掉当前页的状态
            if (baseBind?.viewPager?.currentItem != i) return@launch
            // 探测期间这页的译图到位了(重进看图页时译图在 onStart 才投影过来):按钮已按译图刷好
            if (translatedFileOf(i) != null) return@launch
            // 探测期间这页的保存状态变了(开始存 / 失败 / 存完):订阅会再刷一次,旧结果别盖掉
            if (imagePageSaver.states.value[key] != saveState) return@launch
            // 对齐一级 V3 详情页:已下载的页显示绿色「已下载」勾,而不是把按钮藏起来。已下载优先于
            // 上次的保存失败(之后批量下载可能已经把这页补上了);重试态与一级详情页「只剩失败页」同一个图标
            fabBar?.renderDownload(
                when {
                    downloaded -> DownloadFab.Done
                    failedTarget is ImagePageSaver.Target.Original -> DownloadFab.Resume(0)
                    else -> DownloadFab.Idle
                }
            )
        }
    }

    /** 这一页当前显示的译图文件(有译图且勾着「显示译图」才替换显示);否则返回 null,按原图处理。 */
    private fun translatedFileOf(page: Int): File? =
        translationViewModel.displayedTranslatedPaths.value?.get(page)?.let(::File)?.takeIf { it.exists() }

    override fun initData() {
        // 返回键/返回手势与下拉收掉共用 dismissViewer 收场动画。targetSdk 35+ 后预测式返回
        // 默认开启,系统不再回调 onBackPressed,必须用 OnBackPressedDispatcher 接管。
        //
        // 这页是透明窗口(身后一级详情可见),系统不会给它播跨 Activity 预测式动画,
        // 所以 callback 常开、自己做跟手:手势进度 → 内容缩小/朝手势方向平移、黑底变淡
        // (ImageViewerTransition.onBackGestureProgress);取消弹回;提交走统一收场,
        // 从当前缩放态接着缩回缩略图矩形/淡出,不跳变。
        // 不带 owner 注册(与 TemplateActivity 同理):垫在所有 Fragment callback 之下。
        onBackPressedDispatcher.addCallback(
            object : OnBackPressedCallback(true) {
                override fun handleOnBackStarted(backEvent: BackEventCompat) {
                    viewerTransition?.onBackGestureStarted()
                }

                override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                    viewerTransition?.onBackGestureProgress(
                        backEvent.progress,
                        fromLeftEdge = backEvent.swipeEdge == BackEventCompat.EDGE_LEFT,
                    )
                }

                override fun handleOnBackCancelled() {
                    viewerTransition?.springBack()
                }

                override fun handleOnBackPressed() {
                    if (maybeConfirmAiExit()) {
                        // 手势已经把内容缩下去了,弹确认框时先复位,选「继续翻译」才不会停在半缩状态
                        viewerTransition?.springBack()
                        return
                    }
                    finishViewer()
                }
            }
        )
    }

    /**
     * AI 翻译已向接口发过 POST(有 Token 成本)时,返回/手势退出前弹二次确认, 防止手滑退出白烧 Token。确认退出才取消流水线;选「继续翻译」则留在页面。 Google
     * 免费端点 / 还没发请求的阶段不弹,直接走原退出逻辑。
     */
    private fun maybeConfirmAiExit(): Boolean {
        if (!translationViewModel.shouldConfirmAiExit()) return false
        WitDialog.MessageDialogBuilder(this)
            .setTitle(R.string.ai_translate_exit_confirm_title)
            .setMessage(R.string.ai_translate_exit_confirm_message)
            .addAction(
                0,
                getString(R.string.ai_translate_exit_confirm_stay),
                WitDialogAction.ACTION_PROP_NEGATIVE,
            ) { dialog, _ ->
                dialog.dismiss()
            }
            .addAction(
                0,
                getString(R.string.ai_translate_exit_confirm_exit),
                WitDialogAction.ACTION_PROP_POSITIVE,
            ) { dialog, _ ->
                dialog.dismiss()
                translationViewModel.cancelActiveWorkflow()
                finishViewer()
            }
            .show()
        return true
    }

    /** 统一的退出入口(返回键 / AI 确认框的「退出」都走这里)。 */
    private fun finishViewer() {
        dismissViewer()
    }

    /**
     * 把「大图此刻停在哪一页」广播给身后的一级详情页，让它把视口滚到同一页。
     *
     * **挂在 [ViewPager.OnPageChangeListener.onPageSelected]**（手指抬起、目标页一定下那一刻），
     * 不能只挂 settle 完的 IDLE：IDLE 要等 200~300ms 的收尾动画，而「翻完立刻退出」是常态 ——
     * 那时 IDLE 还没到，详情页从没被驱动过，退出既拿不到归位目标、又会当着用户的面把列表滚过去。
     * IDLE 只当兜底（甩得更远时按最终落点再报一次），同页由 [lastPublishedPage] 去重。
     *
     * 只对**多图静态作品**广播：单图没有「第几页」，动图走 ugoira 没有分页语义。
     */
    private fun publishViewerPage(page: Int) {
        // 设置项（看图与详情 · 详情页跟随大图翻页滚动）默认「不跟随」；不跟随时完全不广播，
        // 详情页不会被驱动，退出也拿不到归位目标 —— 行为与加这个功能之前逐字一致。
        if (Shaft.sSettings.getViewerViewportLinkMode() == Settings.VIEWER_VIEWPORT_LINK_NONE) return
        // 二级详情与快照大图共用这套查看器，两者都跟随；其余模式（下载详情 / URL 单图 / 广场）不参与。
        val dataType = intent.getStringExtra("dataType")
        if ("二级详情" != dataType && "快照大图" != dataType) return
        val illust = mIllust ?: return
        if (illust.page_count <= 1 || illust.isGif()) return
        if (page == lastPublishedPage) return
        lastPublishedPage = page
        ViewerPageLink.publish(
            illustId = illust.id,
            entryPage = index,
            page = page,
        )
    }

    /**
     * 收场。归位目标按优先级取：
     * 1. 详情页回传的「当前页那一格」屏幕矩形 —— 视口已被联动挪到这一页，缩回它才对得上；
     * 2. 进场那张缩略图 —— 用户没翻过页（详情页没动过），矩形仍然有效，与改前逐字一致。
     *
     * 两者都拿不到（详情页还没排到那一格 / 转过屏）才退回淡出。动画播完才真正 finish
     * (透明主题 windowAnimationStyle=@null,系统不再叠动画)。
     *
     * [direction] 为空 = 没有方向偏好（返回键 / AI 确认框退出）：联动开着时降级为纯原地淡出，不凭空
     * 往某个方向滑；不跟随时按改前朝下滑。真的沿某个方向拖出去，降级总是跟着那个方向滑。
     */
    private fun dismissViewer(
        direction: DragDismissLayout.Direction? = null,
        velocityY: Float = 0f,
        fromSwipe: Boolean = false,
    ) {
        activeGlassMenu?.dismiss(animated = false)
        val transition =
            viewerTransition
                ?: run {
                    mActivity.finish()
                    return
                }
        val currentItem = baseBind?.viewPager?.currentItem
        val illustId = mIllust?.id
        val linkEnabled =
            Shaft.sSettings.getViewerViewportLinkMode() != Settings.VIEWER_VIEWPORT_LINK_NONE
        // 详情页只在真被联动挪动之后才回传视口（会话开始时已清空），所以「本会话有本作品的回传」
        // 就等于「详情页动过」。不能拿「大图翻没翻过页」代替：平板舞台、「仅已展开时」下折叠着的
        // 页面都不跟随，翻走又翻回时进场矩形仍然有效。
        val linkedViewport =
            if (linkEnabled) ViewerPageLink.viewport.value?.takeIf { it.illustId == illustId } else null
        val exitScreenBounds = linkedViewport?.takeIf { it.page == currentItem }?.screenRect
        // 详情页动过 → 进场那张缩略图已失准，只缩回当前页那一格（拿不到就淡出）；
        // 没动过（含「不跟随」）→ 与加这个功能之前一致：停在进场页才缩回缩略图。
        val backToBounds =
            (exitScreenBounds != null || (index == currentItem && linkedViewport == null)) &&
                resources.configuration.orientation == entryOrientation
        // 「没有方向偏好时原地淡出」只属于联动：不跟随时返回键仍按改前朝下滑走。
        val exitDirection =
            direction ?: if (linkEnabled) null else DragDismissLayout.Direction.DOWN
        Timber.d(
            "[ImageDetail] dismissViewer item=%d index=%d detailMoved=%s rect=%s backToBounds=%s dir=%s",
            currentItem ?: -1,
            index,
            linkedViewport != null,
            exitScreenBounds != null,
            backToBounds,
            exitDirection,
        )
        transition.playExit(
            backToBounds = backToBounds,
            direction = exitDirection,
            exitScreenBounds = exitScreenBounds,
            velocityY = velocityY,
            fromSwipe = fromSwipe,
        ) { mActivity.finish() }
    }

    /**
     * 二级大图浏览观测只在宿主可见时走表：切后台 / 被上层页压住时停表，回来接着算同一段。
     */
    override fun onStart() {
        super.onStart()
        viewerTracker?.resume(SystemClock.elapsedRealtime())
        syncViewerSnapshotFrame()
    }

    override fun onStop() {
        viewerTracker?.suspend(SystemClock.elapsedRealtime())
        super.onStop()
    }

    override fun onDestroy() {
        localFabFadeAnim?.cancel()
        localFabFadeAnim = null
        // 用户返回退出页面时立刻停掉翻译流水线并弹「翻译已取消」:
        // 不 cancel 的话 Google/AI 的阻塞 HTTP 会继续跑到超时,晚到的异常
        // 会被当成「翻译失败」误报给已经离开的用户。
        // 旋转等配置变更不走 isFinishing,ViewModel 存活、翻译继续,不打断。
        if (isFinishing) {
            translationViewModel.cancelActiveWorkflow()
        }
        // 二级大图会话结束：结算逐页浏览观测。旋屏重建不算结束，避免把一次会话切成两段。
        if (!isChangingConfigurations) {
            settleViewerBrowsing()
        }
        super.onDestroy()
    }

    /**
     * 二级大图会话的观测装配：只在「二级详情」且「插画/漫画自动生成快照」开启时接。
     *
     * 初始页要显式补一次：ViewPager.currentItem 在挂 OnPageChangeListener 之前就设好了，
     * onPageSelected 不会为初始页回调。
     */
    private fun setupViewerBrowsingTracker(illust: Illust) {
        if (!Shaft.sSettings.isAutoSnapshotOnIllustManga) return
        if (illust.isGif() || illust.page_count <= 0) return
        val pager = baseBind!!.viewPager
        viewerTracker = ViewerBrowsingTracker(pageCount = illust.page_count)
        viewerVisibilityReceiver = IntentCompat.getParcelableExtra(
            intent, EXTRA_SNAPSHOT_VIEWER_VISIBILITY, ResultReceiver::class.java,
        )
        pager.observeSnapshotFrames(lifecycle, ::syncViewerSnapshotFrame)
    }

    private fun syncViewerSnapshotFrame() {
        val page = baseBind?.viewPager?.currentItem ?: return
        syncViewerSnapshotFrame(page)
    }

    private fun syncViewerSnapshotFrame(page: Int) {
        val tracker = viewerTracker ?: return
        // 手势翻页时 ViewPager 会把 setPrimaryItem 延后到滚动收尾，直接按页查已预加载的 Fragment，
        // 避免缓存页在整段切页动画期间被误判为未出图。
        val fragment = if (viewerPageIndex == page) viewerPage else imageFragmentAt(page)
        val hasImage = fragment?.hasSnapshotImage() == true
        tracker.onPageVisible(page, SystemClock.elapsedRealtime(), hasImage)
        if (reportedViewerImage != hasImage) {
            reportedViewerImage = hasImage
            viewerVisibilityReceiver?.send(if (hasImage) RESULT_OK else RESULT_CANCELED, null)
        }
    }

    /** 会话结束：把逐页浏览观测交给引擎（引擎再按开关决定是否落盘）。 */
    private fun settleViewerBrowsing() {
        val tracker = viewerTracker ?: return
        viewerTracker = null
        val illust = mIllust ?: return
        val pages = tracker.finish(SystemClock.elapsedRealtime(), System.currentTimeMillis())
        if (pages.isEmpty()) return
        AutoSnapshotEngine.onViewerSessionEnd(illust.id, pages, illust.page_count)
    }

    /** [FragmentImageDetail] 观察到当前页离开初始缩放时回调。 */
    fun onViewerPageZoomed(page: Int) {
        viewerTracker?.onPageZoomed(page)
    }

    private fun performAiRembg(illust: Illust, pageIndex: Int, model: RembgModel) {
        val state = ceui.pixiv.ui.upscale.IllustAiStore.getOrCreate(illust.id, pageIndex)
        if (state.hasRembgResult) {
            openAiResult(state.rembgResultPath, state.rembgOriginalPath, false)
            return
        }
        if (state.rembgRunning || state.rembgStatus == UpscaleStatus.Queued) {
            Common.showToast(R.string.string_ai_task_already_running)
            return
        }
        val imageUrl =
            IllustDownload.getUrl(illust, pageIndex, Params.IMAGE_RESOLUTION_ORIGINAL)
                ?: IllustDownload.getUrl(illust, pageIndex, Params.IMAGE_RESOLUTION_LARGE)
                ?: return
        state.rembgStatus = UpscaleStatus.Preparing
        state.rembgProgress = 0f
        state.rembgStatusText = getString(R.string.string_ai_waiting_for_original_image)
        syncAiOverlayForPage(pageIndex)

        lifecycleScope.launch {
            val file =
                try {
                    PageImageSourceResolver.resolve(this@ImageDetailActivity, illust, pageIndex, imageUrl)
                        .awaitFile(this@ImageDetailActivity)
                        ?: error("no page image source: $imageUrl")
                } catch (e: CancellationException) {
                    state.rembgStatus = UpscaleStatus.Idle
                    syncAiOverlayForPage(pageIndex)
                    throw e
                } catch (e: Exception) {
                    state.rembgStatus = UpscaleStatus.Idle
                    syncAiOverlayForPage(pageIndex)
                    Common.showToast(R.string.string_ai_rembg_failed)
                    return@launch
                }
            val key = ceui.pixiv.ui.upscale.RembgTask.illustKey(illust.id, pageIndex)
            val task = ceui.pixiv.ui.upscale.RembgTaskPool.startTask(
                key,
                this@ImageDetailActivity,
                file,
                file.absolutePath,
                model
            )
            observeRembgTask(task)
        }
    }

    private fun observeRembgTask(task: ceui.pixiv.ui.upscale.RembgTask) =
        observeAiTask(task, task.progress, null, task.resultFile, task.originalFilePath, false)

    /**
     * AI 菜单「翻译漫画」入口。所有重活搬到了 [ImageTranslationViewModel], 这里只负责模型存在性检查 + 拉图 + 把 File 喂给 VM。 Overlay
     * UI 由 [observeTranslationStatus] 单独驱动。
     */
    private fun performAiMangaTranslateInline(illust: Illust, pageIndex: Int) {
        val ocrModel = MangaOcrModel.MANGA_OCR_BASE
        val ctdModel = ComicTextDetectorModel.CTD_BASE
        val ocrReady = MangaOcrModelManager.isModelReady(this, ocrModel)
        val ctdReady = ComicTextDetectorModelManager.isModelReady(this, ctdModel)
        if (!ocrReady || !ctdReady) {
            // 首次准备 sheet 把两次下载顺序串起来,完成后回调里直接重入翻译流水线 ——
            // 用户全程不离开 ImageDetailActivity,零跳转。
            if (supportFragmentManager.findFragmentByTag(MangaTranslatePrepSheet.TAG) != null)
                return
            val sheet = MangaTranslatePrepSheet()
            sheet.setOnReady { performAiMangaTranslateInline(illust, pageIndex) }
            sheet.show(supportFragmentManager, MangaTranslatePrepSheet.TAG)
            return
        }
        if (
            translationViewModel.running.value == true ||
                mangaBatchTranslateCenter.isRunning
        ) {
            Common.showToast(R.string.string_ai_translate_in_progress)
            return
        }

        val imageUrl =
            IllustDownload.getUrl(illust, pageIndex, Params.IMAGE_RESOLUTION_ORIGINAL)
                ?: IllustDownload.getUrl(illust, pageIndex, Params.IMAGE_RESOLUTION_LARGE)
                ?: return

        lifecycleScope.launch {
            val file = awaitLoadedFile(illust, pageIndex, imageUrl)
            if (file == null) {
                Common.showToast(R.string.string_ai_ocr_failed)
                return@launch
            }
            // 平板双栏另一个详情页正跑单页翻译时,begin 会失败:进程只允许一条单页流水线。
            if (!translationViewModel.start(file, pageIndex, ocrModel, ctdModel)) {
                Common.showToast(R.string.string_ai_translate_in_progress)
            }
        }
    }

    /**
     * AI 菜单「翻译整部」入口(issue #925):模型就绪检查与单页共用同一 prep sheet,通过后把 每一页的 original(缺则 large)url 按页序交给进程级
     * [ceui.pixiv.ui.translate.MangaBatchTranslateCenter] 整批跑。
     * 任务不跟本页生命周期走:进度在每个页面都挂着的悬浮小窗里,退出看图页也继续, 回来译图都在(本页 Fragment 观察的就是中心里这部作品的桶)。
     */
    private fun performAiMangaTranslateBatch(illust: Illust) {
        val ocrModel = MangaOcrModel.MANGA_OCR_BASE
        val ctdModel = ComicTextDetectorModel.CTD_BASE
        val ocrReady = MangaOcrModelManager.isModelReady(this, ocrModel)
        val ctdReady = ComicTextDetectorModelManager.isModelReady(this, ctdModel)
        if (!ocrReady || !ctdReady) {
            if (supportFragmentManager.findFragmentByTag(MangaTranslatePrepSheet.TAG) != null)
                return
            val sheet = MangaTranslatePrepSheet()
            sheet.setOnReady { performAiMangaTranslateBatch(illust) }
            sheet.show(supportFragmentManager, MangaTranslatePrepSheet.TAG)
            return
        }
        if (
            translationViewModel.running.value == true ||
                mangaBatchTranslateCenter.isRunning
        ) {
            Common.showToast(R.string.string_ai_translate_in_progress)
            return
        }
        val urls =
            (0 until illust.page_count).map { page ->
                IllustDownload.getUrl(illust, page, Params.IMAGE_RESOLUTION_ORIGINAL)
                    ?: IllustDownload.getUrl(illust, page, Params.IMAGE_RESOLUTION_LARGE)
            }
        if (mangaBatchTranslateCenter.start(illust, urls, ocrModel, ctdModel)) {
            // 整批产物不经过 VM.publishTranslated,开跑时就勾回「显示译图」,与单页翻译一致
            translationViewModel.setShowTranslated(true)
        } else {
            Common.showToast(R.string.string_ai_translate_in_progress)
        }
    }

    /**
     * AI 菜单「圈选翻译」入口(issue #891)。模型就绪检查复用「翻译漫画」那套(同一 prep sheet,本机只下一次),通过后只往 VM 投一个圈选请求,真正的框选 +
     * 流水线由当前页 [FragmentImageDetail] 接管 —— Activity 不直接持 Fragment 引用,也不碰图片触摸。
     */
    private fun performAiMangaTranslateManual(illust: Illust, pageIndex: Int) {
        val ocrModel = MangaOcrModel.MANGA_OCR_BASE
        val ctdModel = ComicTextDetectorModel.CTD_BASE
        val ocrReady = MangaOcrModelManager.isModelReady(this, ocrModel)
        val ctdReady = ComicTextDetectorModelManager.isModelReady(this, ctdModel)
        if (!ocrReady || !ctdReady) {
            if (supportFragmentManager.findFragmentByTag(MangaTranslatePrepSheet.TAG) != null)
                return
            val sheet = MangaTranslatePrepSheet()
            sheet.setOnReady { performAiMangaTranslateManual(illust, pageIndex) }
            sheet.show(supportFragmentManager, MangaTranslatePrepSheet.TAG)
            return
        }
        if (
            translationViewModel.running.value == true ||
                mangaBatchTranslateCenter.isRunning
        ) {
            Common.showToast(R.string.string_ai_translate_in_progress)
            return
        }
        translationViewModel.requestManualSelection(pageIndex)
    }

    /** VM.status 单一来源驱动 overlay:非 null 显示并刷状态/进度,null 淡出隐藏。 */
    private fun observeTranslationStatus() {
        translationViewModel.status.observe(this) { status ->
            val overlayRoot = findViewById<View>(R.id.ai_overlay_root) ?: return@observe
            val statusText = findViewById<TextView>(R.id.ai_status_text)
            val progressRing =
                findViewById<SeamlessCircularProgressIndicator>(R.id.ai_progress_ring)
            val progressText = findViewById<TextView>(R.id.ai_progress_text)

            if (status == null) {
                baseBind?.viewPager?.currentItem?.let(::syncAiOverlayForPage)
                return@observe
            }

            overlayRoot.animate().cancel()
            findViewById<View>(R.id.ai_loading_state).visibility = View.VISIBLE
            findViewById<View>(R.id.ai_done_state).visibility = View.GONE
            findViewById<TextView>(R.id.ai_eta_text).text = ""
            if (overlayRoot.visibility != View.VISIBLE) {
                overlayRoot.alpha = 0f
                overlayRoot.visibility = View.VISIBLE
                overlayRoot.animate().alpha(1f).setDuration(300).start()
            } else {
                overlayRoot.alpha = 1f
            }
            statusText.text = status.text
            val pct = status.progressPercent
            if (pct != null) {
                progressRing.isIndeterminate = false
                progressRing.setProgressCompat(pct, true)
                progressText.visibility = View.VISIBLE
                progressText.text = "$pct%"
            } else {
                progressRing.isIndeterminate = true
                progressText.visibility = View.GONE
            }
        }
        // status=null 在 running=false 之前发布；翻译释放共享遮罩后恢复当前页 AI 状态。
        translationViewModel.running.observe(this) { running ->
            if (!running) baseBind?.viewPager?.currentItem?.let(::syncAiOverlayForPage)
        }
    }

    /**
     * 等这一页的图就绪。优先本地（已下载 / 已缓存 / 本地 URL），没有再复用大图页显示层的
     * 同一共享任务:已加载直接返回、否则等它下完,不重复下载。
     */
    private suspend fun awaitLoadedFile(illust: Illust, page: Int, imageUrl: String): File? =
        try {
            PageImageSourceResolver.resolve(this, illust, page, imageUrl).awaitFile(this)
        } catch (e: CancellationException) {
            // 页面销毁导致协程取消:重抛,别把「取消」当成加载失败弹「识别失败」
            throw e
        } catch (e: Exception) {
            null
        }

    private fun performSetWallpaper(illust: Illust, pageIndex: Int) {
        lifecycleScope.launch {
            WallpaperSetter.setFromIllust(this@ImageDetailActivity, illust, pageIndex)
        }
    }

    private fun performAiUpscale(illust: Illust, pageIndex: Int, model: UpscaleModel) {
        val state = ceui.pixiv.ui.upscale.IllustAiStore.getOrCreate(illust.id, pageIndex)
        if (state.hasUpscaleResult) {
            openAiResult(state.upscaleResultPath, state.upscaleOriginalPath, true)
            return
        }
        if (state.upscaleRunning || state.upscaleStatus == UpscaleStatus.Queued) {
            Common.showToast(R.string.string_ai_task_already_running)
            return
        }
        val imageUrl =
            IllustDownload.getUrl(illust, pageIndex, Params.IMAGE_RESOLUTION_ORIGINAL)
                ?: IllustDownload.getUrl(illust, pageIndex, Params.IMAGE_RESOLUTION_LARGE)
                ?: return
        state.upscaleStatus = UpscaleStatus.Preparing
        state.upscaleProgress = 0f
        state.upscaleEta = 0f
        state.upscaleStatusText = getString(R.string.string_ai_waiting_for_original_image)
        syncAiOverlayForPage(pageIndex)

        // 复用大图页已加载的原图(与显示层同一共享任务),不重新下载；本地已下载这一页则直接用本地文件。
        lifecycleScope.launch {
            val file =
                try {
                    PageImageSourceResolver.resolve(this@ImageDetailActivity, illust, pageIndex, imageUrl)
                        .awaitFile(this@ImageDetailActivity)
                        // url 非空时 resolve 不会给 Unavailable；真出现就按加载失败走同一个兜底。
                        ?: error("no page image source: $imageUrl")
                } catch (e: CancellationException) {
                    state.upscaleStatus = UpscaleStatus.Idle
                    syncAiOverlayForPage(pageIndex)
                    throw e
                } catch (e: Exception) {
                    state.upscaleStatus = UpscaleStatus.Idle
                    syncAiOverlayForPage(pageIndex)
                    // 以前这里静默 return，点了「超分」什么都不发生，用户看不出是失败了。
                    Common.showToast(R.string.string_ai_upscale_failed)
                    return@launch
                }
            val key = UpscaleTask.illustKey(illust.id, pageIndex)
            val task =
                UpscaleTaskPool.startTask(
                    key,
                    this@ImageDetailActivity,
                    file,
                    file.absolutePath,
                    model,
                )
            observeUpscaleTask(task)
        }
    }

    private fun observeUpscaleTask(task: UpscaleTask) =
        observeAiTask(task, task.progress, task.eta, task.resultFile, task.originalFilePath, true)

    private fun observeAiTask(
        task: ceui.pixiv.ui.upscale.AiQueueItem,
        progress: androidx.lifecycle.LiveData<Float>,
        eta: androidx.lifecycle.LiveData<Float>?,
        resultFile: androidx.lifecycle.LiveData<File?>,
        originalPath: String,
        isUpscale: Boolean,
    ) {
        // 翻回同一页只重画状态，不重复注册 observer 或打开结果页。
        if (!observedAiTasks.add(task)) return
        val page = task.taskKey.substringAfterLast('_').toIntOrNull() ?: return
        fun isCurrent() = baseBind?.viewPager?.currentItem == page &&
            translationViewModel.running.value != true &&
            (if (isUpscale) UpscaleTaskPool.getTask(task.taskKey)
             else ceui.pixiv.ui.upscale.RembgTaskPool.getTask(task.taskKey)) === task
        task.status.observe(this) { status ->
            if (!isCurrent()) return@observe
            syncAiOverlayForPage(page)
            when (status) {
                UpscaleStatus.Done -> {
                    val result = resultFile.value
                    if (result != null && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                        openAiResult(result.absolutePath, originalPath, isUpscale)
                    }
                }
                UpscaleStatus.Failed -> Common.showToast(
                    if (isUpscale) R.string.string_ai_upscale_failed else R.string.string_ai_rembg_failed
                )
                else -> Unit
            }
        }
        fun refreshProgress() {
            if (isCurrent() && (task.status.value == UpscaleStatus.Running ||
                    task.status.value == UpscaleStatus.Queued)) syncAiOverlayForPage(page)
        }
        progress.observe(this) { refreshProgress() }
        eta?.observe(this) { refreshProgress() }
    }

    private fun openAiResult(resultPath: String?, originalPath: String?, isUpscale: Boolean) {
        if (resultPath == null || originalPath == null) return
        mIllust?.let { illust ->
            baseBind?.viewPager?.currentItem?.let { page ->
                ceui.pixiv.ui.upscale.IllustAiStore.get(illust.id, page)?.acknowledgeResult()
            }
        }
        startActivity(Intent(this, TemplateActivity::class.java).apply {
            putExtra(TemplateActivity.EXTRA_FRAGMENT,
                if (isUpscale) TemplateRoute.UPSCALE_COMPARE.key else TemplateRoute.REMBG_HIGHLIGHT.key)
            putExtra(if (isUpscale) "upscaled_path" else "rembg_path", resultPath)
            putExtra("original_path", originalPath)
        })
        findViewById<View>(R.id.ai_overlay_root)?.visibility = View.GONE
    }

    private fun syncAiOverlayForPage(page: Int) {
        val cur = baseBind?.viewPager?.currentItem ?: -1
        if (cur != page || translationViewModel.running.value == true) return

        val illust = mIllust ?: return
        val overlayRoot = findViewById<View>(R.id.ai_overlay_root) ?: return
        val loadingState = findViewById<View>(R.id.ai_loading_state)
        val doneState = findViewById<View>(R.id.ai_done_state)
        val doneTitle = findViewById<TextView>(R.id.ai_done_title)
        val viewCompare = findViewById<TextView>(R.id.ai_view_compare)
        val dismiss = findViewById<View>(R.id.ai_dismiss)
        val progressRing = findViewById<SeamlessCircularProgressIndicator>(R.id.ai_progress_ring)
        val progressText = findViewById<TextView>(R.id.ai_progress_text)
        val statusText = findViewById<TextView>(R.id.ai_status_text)
        val etaText = findViewById<TextView>(R.id.ai_eta_text)

        val aiState = ceui.pixiv.ui.upscale.IllustAiStore.get(illust.id, page)
        val upscaleTask = UpscaleTaskPool.getTask(UpscaleTask.illustKey(illust.id, page))
        val rembgTask = ceui.pixiv.ui.upscale.RembgTaskPool.getTask(ceui.pixiv.ui.upscale.RembgTask.illustKey(illust.id, page))

        val isWorking = aiState?.isWorking == true ||
            upscaleTask?.status?.value == UpscaleStatus.Running || upscaleTask?.status?.value == UpscaleStatus.Queued ||
            rembgTask?.status?.value == UpscaleStatus.Running || rembgTask?.status?.value == UpscaleStatus.Queued

        if (isWorking) {
            val isFirstShow = overlayRoot.visibility != View.VISIBLE
            overlayRoot.animate().cancel()
            overlayRoot.visibility = View.VISIBLE
            loadingState?.visibility = View.VISIBLE
            doneState?.visibility = View.GONE
            if (isFirstShow) {
                overlayRoot.animate().cancel()
                overlayRoot.alpha = 0f
                overlayRoot.animate().alpha(1f).setDuration(260L).start()
            } else {
                overlayRoot.alpha = 1f
            }
            statusText?.text = aiState?.currentStatusText(this)
            val progress = aiState?.currentProgress ?: 0f
            progressRing?.isIndeterminate = aiState?.isIndeterminate != false
            progressText?.visibility = if (aiState?.isIndeterminate == false) View.VISIBLE else View.GONE
            if (aiState?.isIndeterminate == false) {
                val p = (progress * 100).toInt()
                progressRing?.setProgressCompat(p, true)
                progressText?.text = getString(R.string.string_ai_task_percent, p)
            }
            val etaSec = ((aiState?.currentEta ?: 0f) + 0.5f).toInt()
            etaText?.text = if (etaSec > 0 && progress > 0f) getString(R.string.string_ai_task_eta_seconds, etaSec) else ""
            // 同页的两种任务都订阅，先完成一项后另一项仍能更新。
            // 新任务已入池时 status.postValue 可能还没派发，Idle 也须先接上订阅。
            if (upscaleTask != null && upscaleTask.status.value != UpscaleStatus.Done &&
                upscaleTask.status.value != UpscaleStatus.Failed) observeUpscaleTask(upscaleTask)
            if (rembgTask != null && rembgTask.status.value != UpscaleStatus.Done &&
                rembgTask.status.value != UpscaleStatus.Failed) observeRembgTask(rembgTask)
            return
        }

        if (aiState?.hasUnacknowledgedResult == true) {
            overlayRoot.animate().cancel()
            overlayRoot.visibility = View.VISIBLE
            loadingState?.visibility = View.GONE
            doneState?.visibility = View.VISIBLE
            overlayRoot.alpha = 1f
            if (aiState.hasUpscaleResult) {
                doneTitle?.setText(R.string.ai_upscaling_complete)
                viewCompare?.text = getString(R.string.action_view_comparison)
                viewCompare?.setOnClickListener {
                    openAiResult(aiState.upscaleResultPath, aiState.upscaleOriginalPath, true)
                }
            } else if (aiState.hasRembgResult) {
                doneTitle?.setText(R.string.string_ai_rembg_done)
                viewCompare?.text = getString(R.string.string_ai_rembg)
                viewCompare?.setOnClickListener {
                    openAiResult(aiState.rembgResultPath, aiState.rembgOriginalPath, false)
                }
            }
            dismiss?.setOnClickListener {
                aiState.acknowledgeResult()
                overlayRoot.visibility = View.GONE
            }
            return
        }

        if (translationViewModel.running.value != true) {
            overlayRoot.animate().cancel()
            overlayRoot.visibility = View.GONE
        }
    }

    override fun hideStatusBar(): Boolean {
        return true
    }

    companion object {
        /** 进场缩略图矩形(屏幕坐标 [left, top, right, bottom]),发起端可选携带;没带则居中淡入。 */
        const val EXTRA_ENTER_BOUNDS = "enter_bounds"
        const val EXTRA_ENTRY_LOCAL_URI = "entry_local_uri"
        internal const val EXTRA_SNAPSHOT_VIEWER_VISIBILITY = "snapshot_viewer_visibility"
    }
}
