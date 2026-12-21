package ceui.lisa.fragments

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.activities.ImageDetailActivity
import ceui.lisa.activities.ImageTranslationViewModel
import ceui.lisa.activities.Shaft
import ceui.lisa.databinding.FragmentImageDetailBinding
import ceui.lisa.download.IllustDownload
import ceui.lisa.helper.isAtInitialScale
import ceui.lisa.utils.Params
import ceui.lisa.utils.Settings
import ceui.lisa.view.DragDismissLayout
import ceui.pixiv.api.model.Illust
import ceui.pixiv.download.DownloadedPageIndex
import ceui.pixiv.imageloader.Disposable
import ceui.pixiv.imageloader.ImageLoadState
import ceui.pixiv.imageloader.ImageLoaderV3
import ceui.pixiv.imageloader.PageImageSource
import ceui.pixiv.imageloader.PageImageSourceResolver
import ceui.pixiv.imageloader.awaitFile
import ceui.pixiv.imageloader.observeState
import ceui.pixiv.plaza.ui.showPlazaError
import ceui.pixiv.snapshot.SNAPSHOT_LOCAL_URL_PREFIX
import ceui.pixiv.ui.common.deleteImageById
import ceui.pixiv.ui.common.getImageIdInGallery
import ceui.pixiv.ui.common.saveImageToGallery
import ceui.pixiv.ui.detail.UgoiraPlayerView
import ceui.pixiv.ui.translate.MangaBatchTranslateCenter
import ceui.pixiv.ui.translate.MangaOcrModel
import ceui.pixiv.ui.works.ToggleToolnarViewModel
import ceui.pixiv.utils.loadZoomImage
import ceui.pixiv.utils.setOnClick
import ceui.pixiv.witstudio.haptic.WitHaptics
import com.bumptech.glide.Glide
import com.github.panpf.zoomimage.ZoomImageView
import com.github.panpf.zoomimage.util.IntSizeCompat
import com.github.panpf.zoomimage.util.OffsetCompat
import com.github.panpf.zoomimage.util.isEmpty
import com.github.panpf.zoomimage.util.isNotEmpty
import com.github.panpf.zoomimage.view.zoom.OnViewLongPressListener
import com.github.panpf.zoomimage.view.zoom.OnViewTapListener
import com.github.panpf.zoomimage.view.zoom.ZoomableEngine
import com.github.panpf.zoomimage.zoom.GestureType
import com.github.panpf.zoomimage.zoom.ReadMode
import com.github.panpf.zoomimage.zoom.ScalesCalculator
import com.hjq.toast.Toaster
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

@AndroidEntryPoint
class FragmentImageDetail : BaseFragment<FragmentImageDetailBinding?>() {

    @Inject lateinit var mangaBatchTranslateCenter: MangaBatchTranslateCenter
    private var snapshotImageSeen = false

    /** 一旦本页出过画面，自动升级原图期间继续按可看处理。 */
    internal fun hasSnapshotImage(): Boolean {
        if (view == null) return false
        if (baseBind.image.drawable != null) snapshotImageSeen = true
        return snapshotImageSeen
    }

    private var ugoiraPlayer: UgoiraPlayerView? = null
    private val gestureImage: ZoomImageView
        get() = ugoiraPlayer?.imageView ?: baseBind.image

    private var index = 0
    private var url: String? = null
    private var saveName: String? = null
    private val viewModel by
        viewModels<ToggleToolnarViewModel>(ownerProducer = { requireActivity() })
    private val translationViewModel by
        viewModels<ImageTranslationViewModel>(ownerProducer = { requireActivity() })
    private var isAnimated: Boolean = false
    private var isScaleMax: Boolean = false

    /** 本页是否已向二级大图会话上报过「缩放过」；只观测，不做消费。 */
    private var viewerZoomReported = false

    /**
     * 上一次 ZoomImage 的 contentSize，用来判断「底图是不是换成了另一个尺寸」。
     *
     * 增量模式用 [isScaleMax] 记忆「已到最大」；baseScale 由 contentSize 决定：large 占位 （长边约 1200px）换成原图（数千
     * px）后，同一块可见区域对应的绝对倍率会整体缩小好几倍， 这个记忆值当场失真。所以 contentSize 一变就清记忆，避免下一次双击误判成「该缩回去」。
     *
     * 只在「真的换了尺寸」时清：[BaseFragment] 复用 rootView 时 StateFlow 会重放同一个值，那时画面上的 缩放和记忆仍然对得上，不能清（理由见
     * [onDestroyView] 的注释）。
     */
    private var lastZoomContentSize: IntSizeCompat = IntSizeCompat.Zero
    private var plazaLoadJob: Job? = null
    private var localLookupJob: Job? = null
    private var saveImageJob: Job? = null
    private var imageDisposable: Disposable? = null

    // large 占位任务的观察句柄：原图就绪后摘掉，避免晚到的 large 回盖已显示的原图。
    private var largeDisposable: Disposable? = null

    // 原图是否已显示（网络成功 / 本地直读）。large 占位仅在其为 false 时才铺，兜住 large/原图竞态。
    private var originalShown: Boolean = false

    // 本页当前展示会话是否已播放过原图加载收尾触感，避免滑走再滑回或重绑重复触发。
    private var originalReadyHapticPlayed: Boolean = false

    // 已铺到底图上的 large 占位文件：原图解码期间挂给 Glide thumbnail，避免切换时闪黑。
    private var shownLargePlaceholderFile: File? = null

    // 当前盖在图上的译图路径；非 null 时原图/large 的异步回调不再往上盖，取消「显示译图」时据此切回原图。
    private var shownTranslatedPath: String? = null

    // 不再放进 arguments / savedInstanceState，避免每个 Fragment 重复持久化 80KB Illust
    // 导致 TransactionTooLargeException。统一向 ImageDetailActivity 取。
    private val mIllust: Illust?
        get() = (activity as? ImageDetailActivity)?.mIllust

    private val isSnapshotMode: Boolean
        get() = (activity as? ImageDetailActivity)?.isSnapshotMode == true

    /**
     * 延迟派发过来的手势回调，现在还能不能安全地碰 fragment 的东西。
     *
     * 单击/长按都不是同步回调：自家的 [gestureDetector] 与 ZoomImage 的 UnifiedGestureDetector 都靠 Handler
     * 延后判定（onSingleTapConfirmed 要等完双击 判定窗 ~300ms，onLongPress 500ms）。用户点完立刻翻页/返回，这条消息照样会投递到 已经
     * detach 的 fragment 上 —— 此时 [viewModel] 的 lazy 首次取值走 `requireActivity()`，直接抛
     * `IllegalStateException: Fragment FragmentImageDetail{...} not attached to an activity.` （线上
     * Crashlytics）。baseBind / viewLifecycleOwner 同样已经失效。
     *
     * 手势的语义本来就是「作用在当前这一页上」，页面没了直接丢掉是正确行为，无需补偿。
     *
     * 注意这只是「该不该执行」的判断；「执行了会不会崩」由 [onAttach] 里预先兑现 lazy 兜底， 两者互不替代：漏了这个守卫最多是对着已离开的页面做一次无意义的
     * toggle，不会再崩。
     */
    private val isGestureTargetAlive: Boolean
        get() = isAdded && view != null

    /**
     * 在还 attach 着的时候把两个 activity 作用域的 VM lazy 兑现掉。
     *
     * [viewModel] / [translationViewModel] 的 ownerProducer 是 `requireActivity()`，只在 lazy
     * **首次**取值时执行一次；取到后 ViewModelLazy 缓存实例，之后再取不碰 attach 状态。崩溃的成因 正是「首次取值发生在 detach 之后」——
     * [translationViewModel] 在 onViewCreated 就被取过所以从没崩， [viewModel] 只被手势回调用到，首次取值就是那条延迟派发的消息本身。
     *
     * onAttach 时 host 已就绪，在这里取值把首次取值点钉死在生命周期内，之后无论什么延迟回调打进来 都只是拿缓存实例，不会再抛 ISE。
     */
    override fun onAttach(context: Context) {
        super.onAttach(context)
        viewModel
        translationViewModel
    }

    /**
     * view 没了就把 [isAnimated] 这把动画闩复位。
     *
     * [isAnimated] 的语义是「此刻有一条缩放协程正在跑」：[gestureDetector] 的 onDoubleTap 同步置 true， 复位只写在协程尾部，而中间的
     * `zoomable.scale(animated = true)` 是挂起等动画的。动画没跑完就翻页， viewLifecycleOwner 的 scope
     * 被取消，协程再也回不到那句复位 —— 闩就永久停在 true。
     *
     * 而 [gestureDetector] 与本字段都挂在 fragment 实例上，[BaseFragment] 又缓存 rootView 跨 view 复用，
     * 所以滑回这一页时旧闩还在：onDoubleTap 的 `if (isAnimated) return` 与 onLongPress 的 `if (!isAnimated)`
     * 双双短路，这一页的双击缩放和长按归位整场失效（仅「增量」双击缩放行为时这条路径生效）。
     *
     * scope 一取消就不可能再有协程把它置回 true，这里复位是安全的。 [isScaleMax] 是「当前这张图是否已到最大」的记忆，view 实例被复用、
     * 缩放状态也跟着留着，故意不动 —— 清了反而会和画面上真实的缩放对不上。
     */
    override fun onDestroyView() {
        isAnimated = false
        viewerZoomReported = false
        ugoiraPlayer?.let {
            it.recycle()
            resetZoomLevelMemory()
            lastZoomContentSize = IntSizeCompat.Zero
        }
        plazaLoadJob?.cancel()
        plazaLoadJob = null
        localLookupJob?.cancel()
        localLookupJob = null
        saveImageJob?.cancel()
        saveImageJob = null
        // 下次 onViewCreated 由译图观察重放重新判定,别让旧路径挡住新 view 上的译图
        shownTranslatedPath = null
        originalReadyHapticPlayed = false
        super.onDestroyView()
    }

    // 自定义双击手势（仅增量模式使用）：
    // PR#900 的 scaleBy 增量放大 + 长按归位。
    // 「默认」和「三级」都走库自带双击缩放，不经过这里。
    private val gestureDetector by lazy {
        GestureDetector(
            requireContext(),
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (!isGestureTargetAlive) return true
                    if (isAnimated) return true
                    isAnimated = true
                    val zoomable = gestureImage.zoomable
                    val contentPoint = zoomable.touchPointToContentPointF(OffsetCompat(e.x, e.y))
                    viewLifecycleOwner.lifecycleScope.launch {
                        if (isScaleMax) {
                            if (viewModel.isFullscreenMode.value == true) {
                                viewModel.toggleFullscreen()
                            }
                            val minScale = zoomable.minScaleState.value
                            zoomable.scale(
                                targetScale = minScale,
                                centroidContentPointF = contentPoint,
                                animated = true,
                            )
                            isScaleMax = false
                        } else {
                            if (viewModel.isFullscreenMode.value == false) {
                                viewModel.toggleFullscreen()
                            }
                            zoomable.scaleBy(
                                addScale = Shaft.sSettings.customZoomAddScale,
                                centroidContentPointF = contentPoint,
                                animated = true,
                            )
                            val afterScale = zoomable.transformState.value.scaleX
                            val maxScale = zoomable.maxScaleState.value
                            if (afterScale >= maxScale - MAX_SCALE_EPSILON) {
                                when (Shaft.sSettings.getLongPressBehavior()) {
                                    Settings.LONG_PRESS_BEHAVIOR_NONE -> {
                                        isScaleMax = true
                                        Toaster.showShort(R.string.double_tap_zoom_max_reached2)
                                    }
                                    Settings.LONG_PRESS_BEHAVIOR_SHRINK_ONE_LEVEL -> {
                                        Toaster.showShort(
                                            R.string.double_tap_zoom_max_reached_shrink
                                        )
                                        if (viewModel.isFullscreenMode.value == true) {
                                            viewModel.toggleFullscreen()
                                        }
                                    }
                                    else -> {
                                        Toaster.showShort(R.string.double_tap_zoom_max_reached)
                                        if (viewModel.isFullscreenMode.value == true) {
                                            viewModel.toggleFullscreen()
                                        }
                                    }
                                }
                            }
                        }
                        isAnimated = false
                    }
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    if (!isGestureTargetAlive) return
                    val behavior = Shaft.sSettings.getLongPressBehavior()
                    if (isAnimated || behavior == Settings.LONG_PRESS_BEHAVIOR_NONE) return
                    val zoomable = gestureImage.zoomable
                    val minScale = zoomable.minScaleState.value
                    val targetScale = longPressTargetScale(zoomable, behavior, minScale)
                    val contentPoint =
                        zoomable.touchPointToContentPointF(OffsetCompat(e.x, e.y))
                    // 落到初始缩放才退出全屏；只退一档时保持全屏，跟双击放大的语义对齐。
                    if (viewModel.isFullscreenMode.value == true &&
                        isAtMinScale(targetScale, minScale)
                    ) {
                        viewModel.toggleFullscreen()
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        zoomable.scale(
                            targetScale = targetScale,
                            centroidContentPointF = contentPoint,
                            animated = true,
                        )
                        isScaleMax = false
                    }
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (!isGestureTargetAlive) return true
                    viewModel.toggleFullscreen()
                    return true
                }
            },
        )
    }

    /**
     * 供大图页 DragDismissLayout 判定能否起竖向拖拽关闭手势。 无论当前缩放倍率，到顶后可继续下拉，到底后可继续上推； 图片还能沿当前方向平移时仍归
     * ZoomImage。圈选翻译框选层、AI 进度层这些浮层由宿主统一闸口先拦，不在这里判。
     */
    fun canSwipeToDismiss(direction: DragDismissLayout.Direction): Boolean {
        if (view == null || baseBind == null) return false
        // 「放大大图后禁用拖动退出」：开启后只有初始缩放时才允许起手退出，
        // 放大状态下的上下拖留给画面平移，避免误触退出。
        if (Shaft.sSettings.isViewerDismissOnlyAtMinScale && !gestureImage.isAtInitialScale()) return false
        val scrollDirection =
            when (direction) {
                DragDismissLayout.Direction.UP -> 1
                DragDismissLayout.Direction.DOWN -> -1
            }
        return !gestureImage.canScrollVertically(scrollDirection)
    }

    /**
     * 圈选翻译框选层是否正亮着。供宿主（大图页）的统一闸口查询，决定是否拦下拖动退出 ——
     * 框选层亮着时手势归它，不该穿透下去把整页拖走。
     */
    fun isManualSelectionActive(): Boolean {
        if (view == null || baseBind == null) return false
        return baseBind.manualSelectionOverlay.visibility == View.VISIBLE
    }

    public override fun initBundle(bundle: Bundle) {
        url = bundle.getString(Params.URL)
        index = bundle.getInt(Params.INDEX)
        saveName = bundle.getString(Params.TITLE)
    }

    public override fun initLayout() {
        mLayoutID = R.layout.fragment_image_detail
    }

    override fun bindView(root: View): FragmentImageDetailBinding = FragmentImageDetailBinding.bind(root)

    @SuppressLint("ClickableViewAccessibility")
    override fun initView() {
        if (mIllust?.isGif() == true && ugoiraPlayer == null) {
            baseBind.image.visibility = View.GONE
            ugoiraPlayer = UgoiraPlayerView(requireContext()).also { player ->
                (baseBind.root as ViewGroup).addView(
                    player,
                    0,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                )
            }
        }
        baseBind.emptyActionButton.setOnClickListener { v: View? -> loadImage() }
        // 插画二级详情保持屏幕常亮
        if (Shaft.sSettings.isIllustDetailKeepScreenOn) {
            baseBind.root.keepScreenOn = true
        }
        when (Shaft.sSettings.getDoubleTapZoomMode()) {
            Settings.DOUBLE_TAP_ZOOM_MODE_THREE_LEVEL -> {
                // 三级继续走库原生 switchScale，只通过自定义 ScalesCalculator 修正 mediumScale，
                // 避免库原生跳档逻辑在大间距时从最小档直接跳到最大档。
                gestureImage.zoomable.setThreeStepScale(true)
                gestureImage.zoomable.setScalesCalculator(NoSkipThreeStepScalesCalculator())
                gestureImage.onViewTapListener = OnViewTapListener { _, _ ->
                    if (!isGestureTargetAlive) return@OnViewTapListener
                    viewModel.toggleFullscreen()
                }
                setupLibraryLongPressReset()
            }
            Settings.DOUBLE_TAP_ZOOM_MODE_INCREMENTAL -> {
                // PR#900 路径：禁用 ZoomImage 自带双击缩放，改走自家 GestureDetector
                gestureImage.zoomable.setThreeStepScale(false)
                gestureImage.zoomable.setScalesCalculator(ScalesCalculator.Dynamic)
                gestureImage.zoomable.setDisabledGestureTypes(
                    gestureImage.zoomable.disabledGestureTypesState.value or
                        GestureType.DOUBLE_TAP_SCALE
                )
                setupCustomDoubleTapTouchListener()
            }
            else -> {
                // 默认路径：onViewTapListener → setReadMode 的顺序与改前完全一致
                gestureImage.zoomable.setThreeStepScale(false)
                gestureImage.zoomable.setScalesCalculator(ScalesCalculator.Dynamic)
                gestureImage.onViewTapListener = OnViewTapListener { _, _ ->
                    // 线上崩溃点：ZoomImage 的 onSingleTapConfirmed 经 Handler 延迟派发，
                    // 打到已 detach 的 fragment 上时 viewModel 会走 requireActivity() 抛 ISE。
                    if (!isGestureTargetAlive) return@OnViewTapListener
                    viewModel.toggleFullscreen()
                }
                setupLibraryLongPressReset()
            }
        }
        // 仅对竖向长图启用阅读模式（自动填满宽度、从顶部开始，无需手动双击放大再滑动）。
        // 不用 ReadMode.Default：它同时包含 SIZE_TYPE_HORIZONTAL，在 20:9 竖屏上会把 21:9 等宽屏横图
        // 误判为横向长卷，打开即按屏高放大并贴紧最左侧。
        gestureImage.zoomable.setReadMode(if (ugoiraPlayer == null) VERTICAL_READ_MODE else null)

        // large 占位切 original 时，保留用户已经做的缩放/平移，避免原图到位后被弹回 fit
        gestureImage.zoomable.setKeepTransformWhenSameAspectRatioContentSizeChanged(true)
    }

    /** 增量模式自定义双击路径的触摸分发：单指交给 GestureDetector，多指交回 ZoomImage。 */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupCustomDoubleTapTouchListener() {
        gestureImage.setOnTouchListener { v, event ->
            // 还是要阻止可能存在误触打断到动画的
            if (event.pointerCount == 1) {
                gestureDetector.onTouchEvent(event)
            } else {
                // 多指（双指缩放/拖拽）：取消 gestureDetector 的待处理长按事件
                // 通过发送一个 ACTION_CANCEL 来阻止长按触发
                val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                gestureDetector.onTouchEvent(cancel)
                cancel.recycle()
                v.onTouchEvent(event)
            }
        }
    }

    /**
     * 默认/三级共用：让库自带长按也支持「优先缩小一级 / 复原至初始缩放」。
     *
     * 选「无」时必须**整个不挂**这个 listener，不能挂上去再在回调里判空跑：ZoomImage 的 TouchHelper 只要发现 onViewLongPressListener
     * 非 null，长按一触发就把 longPressExecuted 置 true，而 onGestureCallback / onEndCallback 都是 `if
     * (longPressExecuted) return`—— 于是「按住不动超过 500ms 再拖」这一整串手势的平移、双指缩放、抬手后的 fling / 回弹全被吞掉。
     * 挂空回调等于给选了「无」的人白白砍掉一种拖动方式。
     */
    private fun setupLibraryLongPressReset() {
        if (Shaft.sSettings.getLongPressBehavior() == Settings.LONG_PRESS_BEHAVIOR_NONE) return
        gestureImage.onViewLongPressListener = OnViewLongPressListener { _, offset ->
            if (!isGestureTargetAlive) return@OnViewLongPressListener
            val behavior = Shaft.sSettings.getLongPressBehavior()
            if (behavior == Settings.LONG_PRESS_BEHAVIOR_NONE) return@OnViewLongPressListener
            val zoomable = gestureImage.zoomable
            val minScale = zoomable.minScaleState.value
            val targetScale = longPressTargetScale(zoomable, behavior, minScale)
            val contentPoint = zoomable.touchPointToContentPointF(offset)
            // 落到初始缩放才退出全屏；只退一档时保持全屏，跟双击放大的语义对齐。
            if (viewModel.isFullscreenMode.value == true &&
                isAtMinScale(targetScale, minScale)
            ) {
                viewModel.toggleFullscreen()
            }
            viewLifecycleOwner.lifecycleScope.launch {
                zoomable.scale(
                    targetScale = targetScale,
                    centroidContentPointF = contentPoint,
                    animated = true,
                )
            }
        }
    }

    /**
     * 长按「优先缩小一级」的落点倍率：优先找比当前倍率小的最近一级，找不到就落到初始缩放（最小兜底）。
     *
     * 一级的来源按双击缩放行为分三种：
     * - 默认：库算出来的两档 [最小, 中档]；
     * - 三级：库算出来的三档 [最小, 中档, 最大]；
     * - 增量：没有固定档位表，按「除以缩放增量值」折算，与双击的乘 k 互逆。
     */
    private fun longPressTargetScale(
        zoomable: ZoomableEngine,
        behavior: Int,
        minScale: Float,
    ): Float {
        if (behavior != Settings.LONG_PRESS_BEHAVIOR_SHRINK_ONE_LEVEL) return minScale
        val currentScale = zoomable.transformState.value.scaleX
        if (Shaft.sSettings.getDoubleTapZoomMode() == Settings.DOUBLE_TAP_ZOOM_MODE_INCREMENTAL) {
            val target = currentScale / Shaft.sSettings.customZoomAddScale
            // 不足一档（已经贴着初始缩放，或除以 k 会低于初始缩放）就直接落初始缩放兜底。
            return if (isAtMinScale(target, minScale)) minScale else target
        }
        val levels =
            if (zoomable.threeStepScaleState.value) {
                floatArrayOf(
                    minScale,
                    zoomable.mediumScaleState.value,
                    zoomable.maxScaleState.value,
                )
            } else {
                floatArrayOf(minScale, zoomable.mediumScaleState.value)
            }
        // 当前正好停在某一档上时不能再落回自己，留相对容差挡掉浮点误差。
        val threshold = currentScale * (1f - LONG_PRESS_LEVEL_EPSILON)
        return levels.filter { it < threshold }.maxOrNull() ?: minScale
    }

    /** 落点是否就是初始缩放（含相对容差），用来决定要不要退出全屏。 */
    private fun isAtMinScale(targetScale: Float, minScale: Float): Boolean =
        targetScale <= minScale * (1f + LONG_PRESS_LEVEL_EPSILON)

    /** 清掉「已到最大」的记忆，避免 contentSize 变化后增量双击误判。 */
    private fun resetZoomLevelMemory() {
        isScaleMax = false
    }

    /**
     * 二级大图会话的「本页是否缩放过」观测：只观测，不做消费。
     *
     * 判据是「当前倍率显著高于**这张底图刚打开时**的倍率」，基准在底图尺寸每次变化后重取。
     * 三条被否掉的基准（照搬都会误判，别再改回去）：
     * - `minScaleState`：长图 ReadMode 下初始是 fillScale，本来就大于 min；
     * - `userTransformState`：ReadMode 的初始增量本身就记在 userTransform 里（`readModeTransform - baseTransform`），
     *   长图一打开 scaleX 就 > 1；
     * - 直接算初始缩放再比：与库自身基准的微小数值差会被当成用户缩放（本次实测 3/3 会话「看过的页 == 缩放过的页」）。
     *
     * 判据见 [ZOOM_SCALE_RATIO]：双击（含增量 1.1–3.0 全范围）/ 三档 / 双指捏合放大都算。
     * 每页只需上报一次，上报后停掉本页收集。
     * 只在「插画/漫画自动生成快照」开启时采集，与行为库的开关契约一致。
     */
    private fun observeViewerZoom() {
        if (!Shaft.sSettings.isAutoSnapshotOnIllustManga) return
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val zoomable = gestureImage.zoomable
                var baselineContent: IntSizeCompat? = null
                var baselineScale = 0f
                zoomable.transformState.collect { transform ->
                    if (viewerZoomReported || !isGestureTargetAlive) return@collect
                    val content = zoomable.contentSizeState.value
                    if (content.isEmpty()) return@collect
                    if (content != baselineContent) {
                        // 底图刚就绪 / 换了尺寸（large 占位 → 原图、译图）：把这一刻的倍率定成基准。
                        baselineContent = content
                        baselineScale = transform.scaleX
                        return@collect
                    }
                    if (transform.scaleX < baselineScale * ZOOM_SCALE_RATIO) return@collect
                    viewerZoomReported = true
                    Timber.d(
                        "[ImageDetail] viewer zoom index=%d, scale=%.3f, baseline=%.3f, min=%.3f, max=%.3f, user=%.3f",
                        index,
                        transform.scaleX,
                        baselineScale,
                        zoomable.minScaleState.value,
                        zoomable.maxScaleState.value,
                        zoomable.userTransformState.value.scaleX,
                    )
                    (activity as? ImageDetailActivity)?.onViewerPageZoomed(index)
                }
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        snapshotImageSeen = false
        // 翻远再翻回会复用 ZoomImageView，但分块解码需要跟随新建的视图生命周期。
        gestureImage.subsampling.setLifecycle(viewLifecycleOwner.lifecycle)
        // 换底图（large 占位 → 原图 / 译图）会改变 contentSize，增量模式记的绝对倍率随之失真，
        // 见 [lastZoomContentSize]。默认/三级都走库自带双击，没有这类记忆，不必挂这个观察。
        if (Shaft.sSettings.getDoubleTapZoomMode() == Settings.DOUBLE_TAP_ZOOM_MODE_INCREMENTAL) {
            viewLifecycleOwner.lifecycleScope.launch {
                viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    gestureImage.zoomable.contentSizeState.collect { size ->
                        if (!size.isNotEmpty()) return@collect
                        if (lastZoomContentSize.isNotEmpty() && size != lastZoomContentSize) {
                            resetZoomLevelMemory()
                        }
                        lastZoomContentSize = size
                    }
                }
            }
        }
        loadImage()
        observeViewerZoom()
        // 监听"翻译漫画"产出 + 「显示译图」勾选:本页有要显示的译图就换上,取消勾选则切回原图
        translationViewModel.displayedTranslatedPaths.observe(viewLifecycleOwner) { map ->
            val path = map[index]?.takeIf { File(it).exists() }
            when {
                path != null -> {
                    if (path == shownTranslatedPath) return@observe
                    shownTranslatedPath = path
                    baseBind.progressCircular.visibility = View.GONE
                    baseBind.image.loadZoomImage(File(path), requestManager = Glide.with(this))
                }
                shownTranslatedPath != null -> {
                    shownTranslatedPath = null
                    loadImage()
                }
            }
        }
        // 「圈选翻译」请求:命中本页 index 才进圈选模式,进完立刻消费防重复触发
        translationViewModel.manualSelectionRequest.observe(viewLifecycleOwner) { req ->
            if (req != null && req == index) {
                translationViewModel.consumeManualSelectionRequest()
                enterManualSelection()
            }
        }
    }

    /** 进圈选模式:亮出框选层接管触摸,画完一框就退出并交给 VM 翻译。 */
    private fun enterManualSelection() {
        if (
            translationViewModel.running.value == true ||
            mangaBatchTranslateCenter.isRunning
        ) {
            Toaster.showShort(R.string.string_ai_translate_in_progress)
            return
        }
        val box = baseBind.selectionBoxView
        box.reset()
        box.onSelected = { rect ->
            exitManualSelection()
            handleSelectedBox(rect)
        }
        box.onCancelled = { exitManualSelection() }
        baseBind.manualSelectionCancel.setOnClick { exitManualSelection() }
        val overlay = baseBind.manualSelectionOverlay
        overlay.alpha = 0f
        overlay.visibility = View.VISIBLE
        overlay.animate().alpha(1f).setDuration(200).start()
    }

    private fun exitManualSelection() {
        val overlay = baseBind.manualSelectionOverlay
        if (overlay.visibility != View.VISIBLE) return
        overlay
            .animate()
            .alpha(0f)
            .setDuration(200)
            .withEndAction {
                overlay.visibility = View.GONE
            }
            .start()
    }

    /**
     * 把框选层吐回的「View 坐标系矩形」用 zoomimage 的 transform 换算成「内容坐标」, 再除以 contentSize 归一化到 [0,1] ——
     * 这样与显示图实际分辨率、当前缩放都无关, VM 拿到归一化矩形按底图分辨率还原即可。最后解析原图 File 交给 VM 翻译。
     */
    private fun handleSelectedBox(screenRect: RectF) {
        val illust = mIllust ?: return
        val zoomable = baseBind.image.zoomable
        val size = zoomable.contentSizeState.value
        if (size.width <= 0 || size.height <= 0) {
            Toaster.showShort(R.string.string_ai_manga_translate_failed)
            return
        }
        // 选区太小(细长误触)直接拦下,免得 OCR 拿到一条线
        val minPx = 16f * resources.displayMetrics.density
        if (screenRect.width() < minPx || screenRect.height() < minPx) {
            Toaster.showShort(R.string.string_ai_manga_manual_too_small)
            return
        }
        val tl = zoomable.touchPointToContentPointF(OffsetCompat(screenRect.left, screenRect.top))
        val br =
            zoomable.touchPointToContentPointF(OffsetCompat(screenRect.right, screenRect.bottom))
        val l = (minOf(tl.x, br.x) / size.width).coerceIn(0f, 1f)
        val t = (minOf(tl.y, br.y) / size.height).coerceIn(0f, 1f)
        val r = (maxOf(tl.x, br.x) / size.width).coerceIn(0f, 1f)
        val b = (maxOf(tl.y, br.y) / size.height).coerceIn(0f, 1f)

        val imageUrl =
            IllustDownload.getUrl(illust, index, Params.IMAGE_RESOLUTION_ORIGINAL)
                ?: IllustDownload.getUrl(illust, index, Params.IMAGE_RESOLUTION_LARGE)
        // 圈选松手那一刻不能把用户丢进静默等待：只认本地（已缓存 / 已下载 / 本地 URL），
        // allowNetwork = false 保证一个网络动作都不发，未命中就立刻给结果。
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context ?: return@launch
            val file =
                PageImageSourceResolver.resolve(ctx, illust, index, imageUrl, allowNetwork = false)
                    .awaitFile(ctx)
                    ?: if (!isSnapshotMode) {
                        withContext(Dispatchers.IO) {
                            DownloadedPageIndex.currentDestination(ctx, illust, index)
                        }?.let { uri ->
                            val directFile =
                                if (uri.scheme == "file") uri.path?.let(::File)?.takeIf { it.isFile } else null
                            PageImageSource.Local(uri, directFile, PageImageSource.Origin.Downloaded)
                                .awaitFile(ctx)
                        }
                    } else {
                        null
                    }
            if (file == null) {
                Toaster.showShort(R.string.string_ai_image_not_ready)
                return@launch
            }
            val started =
                translationViewModel.startManualRegion(
                    file,
                    index,
                    l,
                    t,
                    r,
                    b,
                    MangaOcrModel.MANGA_OCR_BASE,
                )
            if (!started) {
                Toaster.showShort(R.string.string_ai_translate_in_progress)
            }
        }
    }

    /**
     * 快照和显式本地 URI 直接交给 GlideZoomImageView。普通作品先用入口传来的下载文件，
     * 再由 [DownloadedPageIndex.pageForDisplay] 查询记录和当前下载位置。
     * 未找到下载文件时由原图任务复用缓存或下载，缓存命中时无需启动 large 占位。
     */
    private fun loadImage() {
        baseBind.emptyFrame.visibility = View.GONE
        localLookupJob?.cancel()
        imageDisposable?.dispose()
        imageDisposable = null
        // 重新加载（重试 / onViewCreated 再进）时复位「large 占位 → 原图」竞态状态。
        originalShown = false
        originalReadyHapticPlayed = false
        shownLargePlaceholderFile = null
        largeDisposable?.dispose()
        largeDisposable = null
        val plazaSource = (activity as? ImageDetailActivity)?.plazaImageSource
        if (plazaSource != null) {
            loadPlazaImage(plazaSource)
            return
        }
        val animatedIllust = mIllust?.takeIf { it.isGif() }
        if (animatedIllust != null) {
            ugoiraPlayer?.bind(
                viewLifecycleOwner,
                animatedIllust,
                maxHeight = 0,
                fitToViewport = true,
                offline = (activity as? ImageDetailActivity)?.snapshotUgoira,
            )
            return
        }
        val isUrlMode = mIllust == null && !TextUtils.isEmpty(url)
        val imageUrl: String? =
            if (isUrlMode) {
                url
            } else {
                IllustDownload.getUrl(mIllust, index, Params.IMAGE_RESOLUTION_ORIGINAL)
            }

        val shortUrl = imageUrl?.substringAfterLast('/') ?: "null"
        Timber.d("[ImageDetail] loadImage index=$index, isUrlMode=$isUrlMode, url=$shortUrl")

        // 快照 URL 先解析为本地 File：GlideZoomImageView 分块解码需要真实本地 File，原图任务也只接受 HTTP(S)。
        if (imageUrl?.startsWith(SNAPSHOT_LOCAL_URL_PREFIX) == true) {
            val source = PageImageSourceResolver.resolveCheap(imageUrl) ?: return
            originalShown = true
            baseBind.progressCircular.visibility = View.GONE
            if (shownTranslatedPath == null) {
                baseBind.image.loadZoomImage(source.renderModel, requestManager = Glide.with(this))
            }
            return
        }

        // content:// / file:// URI（下载完成页的 SAF 路径、本地漫画 OCR 翻译选图）直接走本地加载，
        // 不走 ImageLoaderV3 网络任务，由 Glide ContentResolver + ZoomImage ContentImageSource 直读。
        if (imageUrl != null && (imageUrl.startsWith("content://") || imageUrl.startsWith("file://"))) {
            originalShown = true
            baseBind.progressCircular.visibility = View.GONE
            if (shownTranslatedPath == null) {
                baseBind.image.loadZoomImage(
                    model = Uri.parse(imageUrl),
                    requestManager = Glide.with(this),
                    onError = {
                        if (shownTranslatedPath == null && isGestureTargetAlive) {
                            baseBind.emptyFrame.visibility = View.VISIBLE
                        }
                    },
                )
            }
            return
        }

        // 一级详情已确认本页有可读的下载文件，点击进来就直接显示，免去再查一次下载库的空态等待。
        val entryIntent = (activity as? ImageDetailActivity)?.intent
        val entryLocalUri = entryIntent
            ?.takeIf { !isSnapshotMode && !isUrlMode && it.getIntExtra("index", -1) == index }
            ?.getStringExtra(ImageDetailActivity.EXTRA_ENTRY_LOCAL_URI)
        if (!entryLocalUri.isNullOrEmpty()) {
            loadFromLocal(Uri.parse(entryLocalUri), imageUrl, isUrlMode)
            return
        }

        val illust = mIllust
        if (!isSnapshotMode && illust != null) {
            // 先找下载文件和原图缓存，落空才启动占位图和原图请求。
            localLookupJob = viewLifecycleOwner.lifecycleScope.launch {
                val localUri = DownloadedPageIndex.pageForDisplay(requireContext(), illust, index)
                if (shownTranslatedPath != null) return@launch
                if (localUri != null) {
                    Timber.d("[ImageDetail] local download HIT index=$index uri=$localUri")
                    loadFromLocal(localUri, imageUrl, isUrlMode)
                } else if (!imageUrl.isNullOrEmpty()) {
                    if (ImageLoaderV3.peekFile(imageUrl, isOriginal = true) == null) {
                        showLargePlaceholder(illust, imageUrl)
                    }
                    loadFromNetwork(imageUrl, isUrlMode)
                }
            }
            return
        }

        if (!imageUrl.isNullOrEmpty()) loadFromNetwork(imageUrl, isUrlMode)
    }

    /**
     * 原图下好前，先把一级详情页 B 已加载的 large 秒铺到底图 —— large 的字节已在 Glide 磁盘缓存里， 经 [ImageLoaderV3]（= Glide
     * asFile）取回时命中缓存即回，不额外走一次网络。原图 [ImageLoadState.Success] 后会 loadImage(原图) 盖掉本占位。[originalShown]
     * 兜住竞态：原图先到时， 晚到的 large 不再往上盖，避免用 large 覆盖已显示的原图导致清晰度回退。
     *
     * @param originalUrl 本页原图 url，仅用来和 large 比对：single-page 无 meta 时两者会回退到同一张， 此时占位无意义、直接跳过。
     */
    private fun showLargePlaceholder(illust: Illust, originalUrl: String) {
        val largeUrl = IllustDownload.getUrl(illust, index, Params.IMAGE_RESOLUTION_LARGE)
        if (largeUrl.isNullOrEmpty() || largeUrl == originalUrl) return

        val largeTask = ImageLoaderV3.obtain(largeUrl)
        // 已在缓存（B 显过 large）→ 直接秒铺，不必再挂观察。原图仍在后台下，进度条照旧盖在
        // large 上显示原图下载进度（与一级详情页 B 的 large + 进度环体验一致），Success 后再换原图。
        val cached = largeTask.currentFile
        if (cached != null) {
            if (!originalShown && shownTranslatedPath == null) {
                shownLargePlaceholderFile = cached
                baseBind.image.loadZoomImage(cached, requestManager = Glide.with(this))
            }
            return
        }
        largeDisposable?.dispose()
        largeDisposable =
            largeTask.observeState(viewLifecycleOwner) { state ->
                if (state is ImageLoadState.Success && !originalShown && shownTranslatedPath == null) {
                    shownLargePlaceholderFile = state.file
                    baseBind.image.loadZoomImage(state.file, requestManager = Glide.with(this))
                }
            }
    }

    /**
     * 直接由 GlideZoomImageView 读已下载的本地文件（content:// 或 file://），不走网络下载。
     * 读失败（文件被移动/删除/无权限）就回退网络路径重新下，行为与 IllustAdapter 一致。
     */
    private fun loadFromLocal(localUri: Uri, imageUrl: String?, isUrlMode: Boolean, isRetry: Boolean = false) {
        val owner = viewLifecycleOwner
        fun fallback() {
            if (imageUrl.isNullOrEmpty()) {
                baseBind.emptyFrame.visibility = View.VISIBLE
            } else {
                loadFromNetwork(imageUrl, isUrlMode)
            }
        }
        // 本地已有原图，直读即最终图 —— 摘掉 large 占位观察，别让晚到的 large 回盖已显示的原图。
        originalShown = true
        largeDisposable?.dispose()
        baseBind.progressCircular.visibility = View.GONE
        if (shownTranslatedPath != null) return
        val loadStartMs = SystemClock.elapsedRealtime()
        baseBind.image.loadZoomImage(
            model = localUri,
            requestManager = Glide.with(this),
            skipMemoryCache = isRetry,
            onSuccess = { dataSource ->
                Timber.d("[ImageDetail] local image READY index=$index ms=${SystemClock.elapsedRealtime() - loadStartMs} source=$dataSource")
            },
            onError = { error ->
                // 捕获发起请求的 owner，晚到的解码失败不能再向已销毁的 View 索取 owner；
                // 使用非 immediate 的 Dispatchers.Main 切到下一帧再触发重试/回退，避免在 Glide
                // RequestListener 回调栈内同步启动新加载抛 IllegalStateException。
                owner.lifecycleScope.launch(Dispatchers.Main) {
                    if (shownTranslatedPath != null) return@launch
                    if (!isRetry) {
                        Timber.w(error, "[ImageDetail] local file load FAIL uri=$localUri, try ECC self-healing")
                        val ctx = context ?: Shaft.getContext()
                        val healed = withContext(Dispatchers.IO) {
                            ceui.pixiv.download.ImageIntegrityValidator.repairUriIfPossible(ctx, localUri)
                        }
                        if (shownTranslatedPath != null) return@launch
                        if (healed) {
                            Timber.i("[ImageDetail] local file ECC repaired successfully: %s", localUri)
                            loadFromLocal(localUri, imageUrl, isUrlMode, isRetry = true)
                        } else {
                            Timber.w("[ImageDetail] local file ECC unrepairable, fall back to network")
                            fallback()
                        }
                    } else {
                        Timber.w("[ImageDetail] local file load failed after ECC retry, fall back to network")
                        fallback()
                    }
                }
            },
        )
    }

    private fun loadPlazaImage(source: ceui.pixiv.plaza.ui.PlazaImageSource) {
        plazaLoadJob?.cancel()
        baseBind.progressCircular.visibility = View.VISIBLE
        baseBind.image.contentDescription =
            getString(R.string.plaza_image_zoom_accessibility, index + 1)
        plazaLoadJob =
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val file = source.file(requireContext(), index)
                    originalShown = true
                    baseBind.image.loadZoomImage(
                        model = file,
                        requestManager = Glide.with(this@FragmentImageDetail),
                        onSuccess = { notifyOriginalLoadedHaptic() },
                    )
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val message = ceui.pixiv.plaza.ui.plazaError(error)
                    baseBind.emptyTitle.text = message.resolve(requireContext())
                    baseBind.emptyFrame.visibility = View.VISIBLE
                    if (isResumed) requireContext().showPlazaError(message)
                } finally {
                    if (isActive) baseBind.progressCircular.visibility = View.GONE
                }
            }
    }

    private fun loadFromNetwork(imageUrl: String, isUrlMode: Boolean) {
        val owner = viewLifecycleOwner
        // 同一轮展示最多自动恢复一次。下载成功不代表该设备一定能解码，不能无限重下。
        var recoveryAttempted = false
        val shortUrl = imageUrl.substringAfterLast('/')
        // V3 imageloader：同一 url 与一级详情页 IllustAdapter 共享同一个进程级任务/进度/结果，不各下一次。
        val task = ImageLoaderV3.obtainOriginal(imageUrl, autoStart = false)
        task.retainForView(owner)
        // 上一次(可能在一级详情)失败的话，打开大图时重来一次——对齐旧 TaskPool「取到 errored 任务即换新重下」。
        if (task.state.value is ImageLoadState.Error) task.retry()
        // 仅当本次真正经历了网络加载等待（非打开即命中内存/原图磁盘缓存），原图渲染到位时才播放收尾触感。
        var waitedForOriginal =
            task.state.value !is ImageLoadState.Success &&
                ImageLoaderV3.peekFile(imageUrl, isOriginal = true) == null
        Timber.d(
            "[ImageDetail] task acquired. state=${task.state.value}, hasResult=${task.currentFile != null}, url=$shortUrl"
        )

        fun renderOriginal(file: File, skipMemoryCache: Boolean = false) {
            baseBind.image.loadZoomImage(
                model = file,
                requestManager = Glide.with(this),
                skipMemoryCache = skipMemoryCache,
                thumbnailModel = shownLargePlaceholderFile,
                onSuccess = {
                    if (waitedForOriginal) {
                        notifyOriginalLoadedHaptic()
                    }
                },
                onError = { error ->
                    owner.lifecycleScope.launch(Dispatchers.Main) {
                        if (shownTranslatedPath != null) return@launch
                        // 共享任务也可能直接返回快照/本地源文件；这些不是可删除的网络缓存。
                        if (recoveryAttempted ||
                            isSnapshotMode ||
                            !(imageUrl.startsWith("https://") || imageUrl.startsWith("http://"))
                        ) {
                            Timber.w(error, "[ImageDetail] cached original file load FAIL (final): ${file.absolutePath}")
                            baseBind.emptyFrame.visibility = View.VISIBLE
                            return@launch
                        }
                        recoveryAttempted = true
                        Timber.w(error, "[ImageDetail] cached original file load FAIL: ${file.absolutePath}, try ECC")
                        val result = withContext(Dispatchers.IO) {
                            ceui.pixiv.download.ImageIntegrityValidator.repairIfPossible(file)
                        }
                        if (shownTranslatedPath != null) return@launch
                        if (result.repaired) {
                            Timber.i("[ImageDetail] cached original file repaired, reload: ${file.absolutePath}")
                            renderOriginal(file, skipMemoryCache = true)
                        } else {
                            Timber.w("[ImageDetail] cached file ECC unrepairable, deleting cache and retrying")
                            withContext(Dispatchers.IO) { file.delete() }
                            task.retry()
                        }
                    }
                },
            )
        }

        // 复用观察前先摘掉上一次（重试等重复调用），避免观察者叠加。
        imageDisposable?.dispose()
        imageDisposable =
            task.observeState(owner) { state ->
                when (state) {
                    ImageLoadState.Idle -> {
                        // 对齐旧 setUpWithTaskStatus 的 NotStart：先亮出进度条(0)，别留空白。
                        baseBind.progressCircular.isIndeterminate = false
                        baseBind.progressCircular.progress = 0
                        baseBind.progressCircular.visibility = View.VISIBLE
                    }
                    is ImageLoadState.Loading -> {
                        waitedForOriginal = true
                        // large 占位下，进度条照旧盖在图上显示原图下载进度（与一级详情页 B 一致）。
                        val indeterminate = state.totalBytes <= 0
                        baseBind.progressCircular.isIndeterminate = indeterminate
                        if (!indeterminate) {
                            baseBind.progressCircular.progress = state.percent
                        }
                        baseBind.progressCircular.visibility = View.VISIBLE
                    }
                    is ImageLoadState.Success -> {
                        baseBind.progressCircular.visibility = View.GONE
                        // 原图就绪：标记 + 摘掉 large 占位观察，晚到的 large 不再回盖。
                        originalShown = true
                        largeDisposable?.dispose()
                        val file = state.file
                        Timber.d(
                            "[ImageDetail] result callback. file=${file.absolutePath}, size=${file.length()}, url=$shortUrl"
                        )
                        if (shownTranslatedPath == null) {
                            renderOriginal(file, skipMemoryCache = recoveryAttempted)
                        }
                        if (isUrlMode) {
                            baseBind.downloadButton.visibility = View.VISIBLE
                            baseBind.downloadButton.setOnClick {
                                if (saveImageJob?.isActive == true) return@setOnClick
                                val ext = imageUrl.substringAfterLast('.', "jpg")
                                val displayName =
                                    if (!saveName.isNullOrEmpty()) {
                                        "$saveName.$ext"
                                    } else {
                                        imageUrl.substringAfterLast('/')
                                    }
                                val ctx = requireActivity().applicationContext
                                val button = baseBind.downloadButton
                                button.isEnabled = false
                                saveImageJob = viewLifecycleOwner.lifecycleScope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            val imageId = getImageIdInGallery(ctx, displayName)
                                            if (imageId != null) {
                                                deleteImageById(ctx, imageId)
                                            }
                                            saveImageToGallery(ctx, file, displayName)
                                        }
                                    } finally {
                                        button.isEnabled = true
                                    }
                                }
                            }
                        }
                    }
                    is ImageLoadState.Error -> {
                        baseBind.progressCircular.visibility = View.GONE
                    }
                }
            }
    }

    /**
     * 仅当前前台展示的这一页 Fragment 才允许响应原图就绪触感，严格排除 ViewPager 隔壁预加载页。
     */
    private fun isCurrentActiveFragment(): Boolean {
        if (!isAdded || view == null || !isResumed) return false
        val host = activity ?: return false
        if (!host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        return if (host is ImageDetailActivity) {
            host.isCurrentImageFragment(this)
        } else {
            true
        }
    }

    private fun notifyOriginalLoadedHaptic() {
        if (originalReadyHapticPlayed || shownTranslatedPath != null || !isCurrentActiveFragment()) return
        originalReadyHapticPlayed = true
        WitHaptics.contentSettled(baseBind.image) { isCurrentActiveFragment() }
    }

    companion object {
        // PR#900 自定义双击放大：每次乘 1.8f；浮点误差判最大倍数容差 0.01f
        // private const val CUSTOM_ZOOM_ADD_SCALE = 1.8f
        private const val MAX_SCALE_EPSILON = 0.01f

        /**
         * 「缩放过」的判定倍率：当前倍率要达到打开时基准的这么多倍才算。
         *
         * 取 1.1 是因为它正好是**最小**的「有意缩放」：增量双击的增量可配 1.1–3.0（设置页，默认 1.8），
         * 再高就会误杀把增量调到 1.1 / 1.2 的用户；默认 / 三级双击走库档位（步进 ×3），双指捏合通常更大。
         *
         * 已知残留：ZoomImage 的 ONE_FINGER_SCALE（双击后单指上下滑缩放，库默认开启，App 从未关过）
         * 竖向拖约 20px 就能到 1.1。实测（vivo-V2361A 2026-10-03）用户那几次拖动都只有 10–15px
         * （1.05–1.07），已被 1.1 挡掉；若之后再误报，`[ImageDetail] viewer zoom` 日志里的
         * scale / baseline 能直接反推拖了多远。
         */
        private const val ZOOM_SCALE_RATIO = 1.1f

        // 长按退档的相对容差：当前倍率落在某一档 2% 以内就算「停在这一档」，不能再落回自己。
        private const val LONG_PRESS_LEVEL_EPSILON = 0.02f

        // 仅对竖向长图/条漫启用阅读模式，避免宽屏横图或全景插画被误按屏高放大并贴到屏幕最左侧。
        private val VERTICAL_READ_MODE = ReadMode(sizeType = ReadMode.SIZE_TYPE_VERTICAL)

        // Illust 由 ImageDetailActivity 持有，Fragment 运行时读取，避免放进 Bundle
        @JvmStatic
        fun newInstance(index: Int): FragmentImageDetail {
            val args = Bundle()
            args.putInt(Params.INDEX, index)
            val fragment = FragmentImageDetail()
            fragment.arguments = args
            return fragment
        }

        @JvmStatic
        @JvmOverloads
        fun newInstance(pUrl: String?, pSaveName: String? = null): FragmentImageDetail {
            val args = Bundle()
            args.putString(Params.URL, pUrl)
            if (pSaveName != null) {
                args.putString(Params.TITLE, pSaveName)
            }
            val fragment = FragmentImageDetail()
            fragment.arguments = args
            return fragment
        }
    }
}
