package ceui.lisa.adapters;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.RequestManager;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.engine.GlideException;
import com.bumptech.glide.load.resource.bitmap.BitmapTransitionOptions;
import com.bumptech.glide.load.resource.bitmap.Downsampler;
import com.bumptech.glide.request.RequestListener;
import com.bumptech.glide.request.target.Target;

import timber.log.Timber;

import ceui.lisa.R;
import ceui.lisa.activities.BaseActivity;
import ceui.lisa.activities.Shaft;
import ceui.lisa.databinding.RecyIllustDetailBinding;
import ceui.lisa.download.IllustDownload;
import ceui.pixiv.api.model.Illust;
import ceui.pixiv.download.ImageIntegrityValidator;
import ceui.lisa.transformer.BoundedCenterInsideDownsampleStrategy;
import ceui.lisa.utils.Common;
import ceui.lisa.utils.GlideUrlChild;
import ceui.lisa.utils.Params;
import ceui.lisa.utils.PixivOperate;
import ceui.pixiv.download.DownloadedPageIndex;
import ceui.pixiv.utils.ZoomImagePreloader;
import ceui.lisa.view.DynamicHeightImageView;
import ceui.lisa.view.PanoramaDragListener;
import ceui.lisa.view.PanoramaPan;
import ceui.lisa.utils.DensityUtil;
import ceui.pixiv.imageloader.Disposable;
import ceui.pixiv.imageloader.ImageLoadState;
import ceui.pixiv.imageloader.ImageLoadTask;
import ceui.pixiv.imageloader.ImageLoaderV3;
import ceui.pixiv.imageloader.ImageViewBindingKt;
import ceui.pixiv.ui.task.TaskStatus;
import ceui.pixiv.witstudio.haptic.WitHaptics;

public class IllustAdapter extends AbstractIllustAdapter<ViewHolder<RecyIllustDetailBinding>> {

    /**
     * feed 里可能同时创建很多 adapter；每个实例各起一条 Thread 会在线程栈和调度上产生
     * 尖峰。两个低优先级 worker 足够覆盖 Room + SAF 的阻塞读取，也不会挤占图片解码。
     */
    private static final ExecutorService LOCAL_SCAN_EXECUTOR = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "illust-local-scan");
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    /** Reports per-page LoadTask status changes to the host (used by V3's retry-all banner). */
    public interface PageStatusListener {
        void onStatusChanged(int position, @NonNull TaskStatus status);
    }

    private final int maxHeight;
    private final FragmentActivity mActivity;
    private final Fragment mFragment;
    /**
     * 构造时 Fragment 一定已 attach，在这里拿到并复用其 RequestManager。View 销毁后的晚到
     * recycle 只允许 clear 旧请求，不能再调用 Glide.with(fragment) 重新检索——Fragment 已
     * detach 时后者会直接抛 IllegalArgumentException。
     */
    private final RequestManager fragmentRequestManager;
    private static final boolean longPressDownload = Shaft.sSettings.isIllustLongPressDownload();

    @Nullable
    private PageStatusListener pageStatusListener;
    @Nullable
    private Runnable localPagesChangedListener;
    private volatile boolean released = false;

    /**
     * 页码 -> 已下载文件 Uri。后台扫一次 illust_download_table，命中的页在绑定时
     * 直接 Glide 读本地文件，免得详情页(尤其多图「展开」后)又回 pixiv 重新下。
     * 见用户反馈：未展开时下载，展开后第二张及之后被重新加载。
     */
    private final Map<Integer, Uri> localPageUris = new ConcurrentHashMap<>();
    // 未登记表示待查，false 表示查询中，true 表示已经查完。
    private final Map<Integer, Boolean> destinationChecks = new HashMap<>();
    private volatile boolean localScanRunning = false;
    // 首次绑定先等构造时启动的本地扫描，避免已下载页抢先发起原图网络任务。
    private boolean initialLocalScanPending = true;
    private boolean deferredInitialBind = false;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /**
     * 页码 -> 该页展示 ratio(= 高/宽)。{@link ceui.lisa.view.DynamicHeightImageView} 在
     * {@code onMeasure} 里用真实测量宽 × ratio 算高,故 ratio 一确定,该页首帧就量在终值上,
     * 不再有「兜底高→自然高」的跳。ratio 三种来源,越早越好:
     * <ul>
     *   <li>P1:{@link Illust#getWidth()}/{@code getHeight()},绑定即知;</li>
     *   <li>多 P 第 2 张起:{@link #seedPageDimensions} 用网页 ajax 的每页真尺寸提前预置;</li>
     *   <li>兜底(无 cookie / 精简 bean 无尺寸):图片解码后由 {@link #rememberDecodedRatio}
     *       用位图宽高定下。</li>
     * </ul>
     * ajax 缺失时,多 P 后续页还会先用 P1 宽高当「先验占位」过渡(见
     * {@link #applyRatioOrPlaceholder},先验高超 maxHeight 时退回旧全高占位):
     * 只设展示盒、不落本表,解码校正照常发生。
     * 缓存进此表 → 滑走再回、回收重绑时首帧直接套用,消除抖动;{@link #release()} 时清空。
     */
    private final Map<Integer, Float> pageRatio = new ConcurrentHashMap<>();

    /**
     * 已用原图真尺寸校准过展示盒的页码。原图落盘后尺寸不变,故每页只需在 {@link #renderOverlay} 里
     * 「只读宽高」一次;{@code stateObserver} 的 sticky LiveData 会在每次 rebind 重投 Success → renderOverlay
     * 反复触发,若不去重就是每次回绑都在主线程重读一遍文件头。{@link #release()} 时清空。
     */
    private final Set<Integer> overlaySizedPages = ConcurrentHashMap.newKeySet();

    /**
     * 已成功显示过一次底图的页码,用于区分「首次显示 / 回收重绑」(#963):首显带 crossFade 淡入,
     * 避免深色模式下从暗占位硬切到亮图闪眼;回收重绑(滑走再滑回)则 dontAnimate 直接贴图,
     * 保住 d66956e3 消掉的「重绑从灰底淡入一闪」。{@link #release()} 时清空。
     */
    private final Set<Integer> shownPages = ConcurrentHashMap.newKeySet();

    /**
     * 当前绑定的页 binding（含 V3 回收池里保留的 p0），用于不重绑直接回填缓存原图。
     * 存 binding 而不是 ViewHolder：外层 renderer 每次 onBind/onRecycle 都 new 一个 ViewHolder 壳。
     */
    private final Map<Integer, RecyIllustDetailBinding> boundBindings = new ConcurrentHashMap<>();

    /** 本次绑定实际使用的本地文件；无记录表示网络图。与扫描后来发现的文件分开比较。 */
    private final Map<RecyIllustDetailBinding, Uri> boundLocalPageUris = new HashMap<>();

    /** 等待当前下载位置查询的 binding 原本算出的 changeSize，避免单 P 扁图被误重算或异步尺寸被吞掉。 */
    private final Map<RecyIllustDetailBinding, Boolean> pendingDestinationChangeSizes = new HashMap<>();

    /**
     * 顶层 {@code illust_hd} 淡入完成后延迟释放被完全遮挡的底层 {@code illust} 位图的待执行任务。
     * 按 binding 记录以便在回收/重绑/release 时取消，避免清掉新一轮绑定的底图。
     */
    private final Map<RecyIllustDetailBinding, Runnable> pendingBaseClears = new HashMap<>();

    /** 与 Glide 默认 crossFade 时长（300ms）对齐，留 50ms 余量避免淡入尾帧露底。 */
    private static final long OVERLAY_CROSSFADE_CLEAR_DELAY_MS = 350L;

    /**
     * Android 10+ (CDD 7.1.4.1 / GLES 3.0+) GPU 最大纹理尺寸保底下限。
     * 在尚未从硬件加速 Canvas 观察到真实单边上限前，仅对预计双边不超过此阈值的图启用 HARDWARE 位图，
     * 防止在 4096 纹理上限设备上解码 8192px 全景图或超长竖图时 AHardwareBuffer 分配失败。
     */
    private static final int SAFE_HARDWARE_BITMAP_EDGE = 4096;

    /** 已对当前 holder 显示过缓存原图 overlay 的页码，避免 onResume 重复触发淡入。 */
    private final Set<Integer> cachedOriginalShownPages = ConcurrentHashMap.newKeySet();

    /** 本 adapter 生命周期内已播过原图就绪收尾触感的页码，避免滑走重绑重复震动。 */
    private final Set<Integer> originalHapticPlayedPages = ConcurrentHashMap.newKeySet();

    private long lastOriginalHapticUptimeMs = 0L;
    private static final long ORIGINAL_HAPTIC_COOLDOWN_MS = 650L;

    /**
     * V3 详情页的常驻槽位数：只有 p0。
     *
     * 「收起」只在 p ≥ 3 时才存在（见 CollapsibleIllustAdapter.shouldCollapse），所以 p0 一定有；
     * 而收起的落点恒为 p0（两枚展开胶囊也硬判 position == 0），留住它就够了，p1 按普通页走。
     */
    public static final int PINNED_PAGE_COUNT = 1;

    /**
     * 是否启用常驻槽位。只有 V3 详情页开：它的 p0 独占一个 viewType（见 ArtworkPinnedFirstPageItem），
     * 槽位不会被别页复用。legacy 详情页是同一个 adapter 的另一个使用方，那里不开。
     */
    private boolean keepPinnedPages = false;

    public void setKeepPinnedPages(boolean keepPinnedPages) {
        this.keepPinnedPages = keepPinnedPages;
    }

    /**
     * 常驻槽位入口。holder 上留着的正是这一页 → 返回 true，调用方整条绑定都不用走；留的是别页 →
     * 先把那张图丢掉再返回 false，免得新图到位前亮出上一页的画面。
     *
     * 为什么安全：回收时**不清 Glide 请求**，资源就一直挂在 target 上、引用计数不为 0，Glide
     * 不会回收这张位图。自己另存一份裸 Bitmap 引用是错的 —— 那条路会在 draw 阶段撞上已回收的位图。
     */
    public boolean tryKeepPinnedPage(ViewHolder<RecyIllustDetailBinding> holder, int position) {
        if (!keepPinnedPages || released) {
            return false;
        }
        Object kept = holder.itemView.getTag(R.id.tag_kept_page_index);
        if (kept instanceof Integer && ((Integer) kept) == position
                && position < PINNED_PAGE_COUNT
                && boundBindings.get(position) == holder.baseBind
                && Objects.equals(localPageUris.get(position), boundLocalPageUris.get(holder.baseBind))
                && holder.baseBind.reload.getVisibility() != View.VISIBLE
                && (holder.baseBind.illust.getDrawable() != null
                || holder.baseBind.illustHd.getVisibility() == View.VISIBLE)) {
            // 只消费一次回收标记，后续显式 notifyItemChanged（重试等）必须可以全量重绑。
            // boundBindings 同时证明 holder 属于本 adapter，不能复用「加载原图」前的旧实例。
            holder.itemView.setTag(R.id.tag_kept_page_index, null);
            return true;
        }
        if (kept != null) {
            // 槽位被别页借走了：留着的那张图必须立刻丢掉。
            fragmentRequestManager.clear(holder.baseBind.illust);
            holder.baseBind.illust.setImageDrawable(null);
            holder.itemView.setTag(R.id.tag_kept_page_index, null);
        }
        return false;
    }

    /**
     * 全景页(超宽图)集合。这种图按宽度缩后自然高只剩一条缝(17300×1750 在手机上约 110px,还压在
     * 状态栏底下),FIT_CENTER 塞进大黑盒也只是把缝挪个位置。全景页改为:盒高固定
     * {@link #panoramaBoxHeight},图放大到盒高、横向可拖(见 {@link DynamicHeightImageView#setPanorama});
     * 并且**强制走原图**——pixiv 的 large 是 600×1200 内缩略,这种图的 large 只有 600×60,放大后是一片糊。
     * 判定统一在 {@link #applyRatio}:自然高不足盒高的 {@link #PANORAMA_MIN_GAIN} 分之一才算,
     * 正常横图(4:3、16:9)自然高远高于阈值,原样不动。
     */
    private final Set<Integer> panoramaPages = ConcurrentHashMap.newKeySet();
    /** 各全景页的横向偏移,按页持有:回收重绑后拖到哪还是哪。 */
    private final Map<Integer, PanoramaPan> panoramaPans = new ConcurrentHashMap<>();
    /** 全景页的画面高度(px):280dp,不超过 maxHeight。 */
    private final int panoramaBoxHeight;
    /** 全景判定:自然高 < 盒高 × 0.6(即放大至少 1.67 倍才值得进全景)。 */
    private static final float PANORAMA_MIN_GAIN = 0.6f;
    private static final int PANORAMA_BOX_HEIGHT_DP = 280;
    /**
     * 全景页解码位图的宽度上限。盒高 280dp 在 3x 屏上是 840px,17300×1750 要解成 8300×840;
     * 再宽的图(如 30:1)按此上限解码后靠矩阵放大。8192 是现役 GPU 纹理尺寸的普遍下限,
     * 现有竖长漫画路径解出的位图早已超过 4096 高,不必更保守。
     */
    private static final int PANORAMA_MAX_BITMAP_WIDTH = 8192;

    public IllustAdapter(FragmentActivity activity, Fragment fragment, Illust illustsBean, int maxHeight, boolean isForceOriginal) {
        Common.showLog("IllustAdapter maxHeight " + maxHeight);
        mActivity = activity;
        mContext = fragment.requireContext();
        allIllust = illustsBean;
        this.maxHeight = maxHeight;
        imageSize = mContext.getResources().getDisplayMetrics().widthPixels;
        int panoramaDefault = DensityUtil.dp2px(PANORAMA_BOX_HEIGHT_DP);
        panoramaBoxHeight = maxHeight > 0 ? Math.min(panoramaDefault, maxHeight) : panoramaDefault;
        this.isForceOriginal = isForceOriginal;
        this.mFragment = fragment;
        this.fragmentRequestManager = Glide.with(fragment);
        scanLocalDownloads();
    }

    public void setPageStatusListener(@Nullable PageStatusListener listener) {
        this.pageStatusListener = listener;
    }

    /**
     * delegate 模式（ArtworkV3 feeds）下本 adapter 没直接挂 RecyclerView，自己的
     * notifyDataSetChanged 不会让外层 FeedAdapter 重绑；由宿主通过此回调提交一次条目更新。
     */
    public void setLocalPagesChangedListener(@Nullable Runnable listener) {
        this.localPagesChangedListener = listener;
    }

    /**
     * 某一页当前绑着的 binding（没有则 null）。
     *
     * 折叠覆盖层要用：程序化展开时 p0 的「展开剩余 X 张」覆盖层必须立刻收掉，但那一格可能
     * 已经滑出屏幕 —— 缓存窗口（setItemViewCacheSize）与常驻槽位都替它留着 binding，所以
     * 得从这里取，而不是去 RecyclerView 里找 child。只读，不动任何绑定状态。
     */
    @Nullable
    public RecyIllustDetailBinding boundBinding(int position) {
        return boundBindings.get(position);
    }

    /** 当前绑定在屏上能看到的画面，以及手动请求原图是否仍在等待。 */
    public float snapshotPageWeight(@NonNull RecyIllustDetailBinding binding, int position) {
        boolean overlayReady = binding.illustHd.getVisibility() == View.VISIBLE
                && binding.illustHd.getDrawable() != null;
        boolean localPage = boundLocalPageUris.containsKey(binding);
        boolean baseReady = binding.illust.getDrawable() != null
                && (localPage || showsPageImage(binding, position));
        if (!overlayReady && !baseReady) return 0f;

        boolean waitingForManualOriginal = isForceOriginal
                && !Shaft.sSettings.isShowOriginalPreviewImage()
                && !panoramaPages.contains(position)
                && !overlayReady
                && !localPage
                && binding.reload.getVisibility() != View.VISIBLE;
        return waitingForManualOriginal ? 0.5f : 1f;
    }

    @Nullable
    @Override
    protected Uri entryLocalUri(int position) {
        return localPageUris.get(position);
    }

    /** 快照模式用：直接把某一页指向快照库里的本地文件，绑定时优先读本地、不走网络。 */
    public void putLocalPageUri(int page, @NonNull android.net.Uri uri) {
        localPageUris.put(page, uri);
    }

    /**
     * 不重绑列表，直接把当前仍绑定在屏上的这一页升级为缓存原图。
     * 仅处理进程内已缓存 ORIGINAL 的页；未绑定或已显示过则 no-op。
     */
    public void showCachedOriginalOverlay(int position) {
        if (released || snapshotId != null || cachedOriginalShownPages.contains(position)) return;
        if (Shaft.sSettings.isShowOriginalPreviewImage() || isForceOriginal) return;
        RecyIllustDetailBinding binding = boundBindings.get(position);
        if (binding == null || localPageUris.containsKey(position)
                || binding.illustHd.getVisibility() == View.INVISIBLE) return;
        if (binding.illustHd.getVisibility() == View.VISIBLE && binding.illustHd.getDrawable() != null) {
            cachedOriginalShownPages.add(position);
            return;
        }
        String originalUrl = IllustDownload.getUrl(allIllust, position, Params.IMAGE_RESOLUTION_ORIGINAL);
        String largeUrl = IllustDownload.getUrl(allIllust, position, Params.IMAGE_RESOLUTION_LARGE);
        if (originalUrl == null || originalUrl.equals(largeUrl)) return;
        if (largeUrl == null || !largeUrl.equals(binding.illust.getTag(R.id.tag_image_url))) return;
        File file = ImageLoaderV3.peekFile(originalUrl, true);
        if (file == null) return;
        renderCachedOriginalOverlay(new ViewHolder<>(binding), file, largeUrl, position, null);
    }

    /**
     * 对当前作品所有已绑定页执行缓存原图回填，未绑定页留到下次绑定时自动走缓存检查。
     * 快照模式 / 已开启原图模式 / 已 forceOriginal 时内部直接 no-op。
     */
    public void showCachedOriginalOverlays() {
        if (released || snapshotId != null) return;
        if (Shaft.sSettings.isShowOriginalPreviewImage() || isForceOriginal) return;
        if (allIllust == null || allIllust.isGif()) return;
        int pageCount = Math.max(allIllust.getPage_count(), 1);
        for (int position = 0; position < pageCount; position++) {
            showCachedOriginalOverlay(position);
        }
    }

    /** View 生命周期结束时断开回调，避免后台下载记录扫描把旧 Fragment/View 留到扫描完成。 */
    public void release() {
        released = true;
        pageStatusListener = null;
        localPagesChangedListener = null;
        // 回收池不会再次回调已经回收的 p0；必须在 view 结束或更换 adapter 时主动释放它。
        // 只动池里那一格（带回收标记）：屏上的页还在显示，「加载原图」换 adapter 时清掉它们的图，
        // 原图模式不发 large 的后续页会一直灰底到原图下完。它们由新 adapter 重绑 / 正常回收接管。
        for (RecyIllustDetailBinding binding : new ArrayList<>(boundBindings.values())) {
            if (binding.getRoot().getTag(R.id.tag_kept_page_index) != null) {
                onViewRecycled(new ViewHolder<>(binding));
            }
        }
        pageRatio.clear();
        overlaySizedPages.clear();
        shownPages.clear();
        boundBindings.clear();
        boundLocalPageUris.clear();
        pendingDestinationChangeSizes.clear();
        clearAllPendingBaseClears();
        cachedOriginalShownPages.clear();
        originalHapticPlayedPages.clear();
        lastOriginalHapticUptimeMs = 0L;
        destinationChecks.clear();
        mainHandler.removeCallbacksAndMessages(null);
    }

    /**
     * 后台扫描该作品已下载的页 → 本地文件 Uri。命中后回主线程刷新，绑定时优先走本地。
     * 调两次：构造时(覆盖「打开前就下好了」)、展开时(覆盖「未展开时下载，再展开」)。
     *
     * 两段式规则（v41 复合索引 + fileName 主键兜底）**不在这里**，收在
     * {@link DownloadedPageIndex} 一份里；本方法只负责三件属于这个类的事：增量复用、回主线程
     * 提交、以及生命周期守卫。
     *
     * 扫描不再中途响应 released —— 结果由 post 回主线程时按 released 丢弃。一趟扫描是毫秒级，
     * 不值得为它单开一条取消通道。
     */
    public void scanLocalDownloads() {
        final Illust illust = allIllust;
        if (released || illust == null || localScanRunning || illust.isGif()) {
            return;
        }
        // 快照模式:每页固定读快照目录里的那一份文件(宿主已用 putLocalPageUri 预置),
        // 下载记录里的同 ID 文件一律不参与——否则「某一刻的存档」会被当前下载的版本顶掉。
        if (snapshotId != null) {
            return;
        }
        final int pageCount = Math.max(illust.getPage_count(), 1);
        final long illustId = illust.getId();
        localScanRunning = true;
        LOCAL_SCAN_EXECUTOR.execute(() -> {
            if (released) return;
            // 展开时会再扫一次，以发现“构造后新下载”的页。已经验过可读的页直接复用，
            // 避免多 P 作品重复 openFileDescriptor —— 快照一份传进去，别把活视图带过线程边界。
            final Set<Integer> alreadyKnown = new HashSet<>(localPageUris.keySet());
            Map<Integer, Uri> scanned = Collections.emptyMap();
            try {
                scanned = DownloadedPageIndex.pagesBlocking(mContext, illust, pageCount, alreadyKnown);
            } catch (Throwable t) {
                Timber.w(t, "[IllustAdapter] scanLocalDownloads failed, id=%d", illustId);
            }
            if (released) return;
            final Map<Integer, Uri> found = scanned;
            mainHandler.post(() -> {
                if (released) return;
                localScanRunning = false;
                // snapshotId 由宿主在构造后的同一个主线程消息里赋值,而扫描是构造函数里就
                // 发出去的:这条 post 一定排在它之后,所以在这里判定是可靠的(构造期那次
                // 提前 return 拦不住已经在飞的这一趟)。
                if (snapshotId != null) return;
                boolean changed = false;
                for (Map.Entry<Integer, Uri> en : found.entrySet()) {
                    if (localPageUris.put(en.getKey(), en.getValue()) == null) {
                        changed = true;
                    }
                }
                boolean refreshDeferred = deferredInitialBind;
                deferredInitialBind = false;
                initialLocalScanPending = false;
                if (changed || refreshDeferred) {
                    notifyDataSetChanged();
                    Runnable listener = localPagesChangedListener;
                    if (listener != null) listener.run();
                }
            });
        });
    }

    @NonNull
    @Override
    public ViewHolder<RecyIllustDetailBinding> onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        // recy_illust_detail 已从 DataBinding 改为 ViewBinding：DataBindingUtil.inflate 的返回类型
        // 上界是 ViewDataBinding，这里改用 ViewBinding 自己的 inflate。
        return new ViewHolder<>(RecyIllustDetailBinding.inflate(
                LayoutInflater.from(mContext), parent, false
        ));
    }

    @Override
    public void onViewRecycled(@NonNull ViewHolder<RecyIllustDetailBinding> holder) {
        super.onViewRecycled(holder);
        // 普通页解除绑定；p0 独占槽位保留绑定和原图观察，直到 release 或下次完整绑定。
        // ⚠️ 这里只有 boundBindings 一个来源，别拿 holder.getAbsoluteAdapterPosition() 兜底：传进来的
        // holder 是 renderer 在 recycle lambda 里新建的**薄壳**（ViewHolder(cell.binding)），
        // mBindingAdapter / mOwnerRecyclerView 都是 null，那个 API 只会返回 NO_POSITION。
        Integer recycledPosition = boundBindings.entrySet().stream()
                .filter(e -> e.getValue() == holder.baseBind)
                .map(Map.Entry::getKey)
                .findFirst().orElse(null);
        if (!released && keepPinnedPages && recycledPosition != null && recycledPosition < PINNED_PAGE_COUNT) {
            // large 已显示时原图可能仍在下载。保留图也必须保留这一个 holder 的观察者，
            // 否则复用早退后进度不再更新、下载完成也不会显示原图。数量固定为一页，
            // 完整重绑会先 detachTaskObservers，release 则连同 Glide 请求一起释放。
            holder.itemView.setTag(R.id.tag_kept_page_index, recycledPosition);
            return;
        }
        if (recycledPosition != null) {
            boundBindings.remove(recycledPosition);
            cachedOriginalShownPages.remove(recycledPosition);
        }
        // Detach this holder's LoadTask observers (see loadIllust) so they don't outlive
        // the bind and pile up on the per-URL task's LiveData.
        detachTaskObservers(holder);
        cancelPendingBaseClear(holder.baseBind);
        boundLocalPageUris.remove(holder.baseBind);
        pendingDestinationChangeSizes.remove(holder.baseBind);
        holder.itemView.setTag(R.id.tag_kept_page_index, null);
        // Cancel any in-flight Glide load targeting these ImageViews so a late-arriving
        // bitmap from the previous bind can't leak into the recycled holder.
        fragmentRequestManager.clear(holder.baseBind.illust);
        fragmentRequestManager.clear(holder.baseBind.illustHd);
        holder.baseBind.illust.setImageDrawable(null);
        holder.baseBind.illustHd.setImageDrawable(null);
        holder.baseBind.illustHd.setVisibility(View.GONE);
        holder.baseBind.illust.setTag(R.id.tag_image_url, null);
    }

    /**
     * Remove the status/result observers registered by the previous {@link #loadIllust} on
     * this holder, if any. The observers are attached to the fragment's viewLifecycleOwner
     * (not the holder), so without this they would survive every rebind and accumulate
     * unbounded on the shared, per-URL {@link ImageLoadTask} LiveData — each progress tick then
     * fans out to all of them, and the leaked lambdas pin recycled holders/bitmaps. On a
     * 50–60 page artwork that compounds into severe scroll jank. See issue #912.
     */
    private void detachTaskObservers(@NonNull ViewHolder<RecyIllustDetailBinding> holder) {
        Object prev = holder.itemView.getTag(R.id.tag_task_observers);
        if (prev instanceof Runnable) {
            ((Runnable) prev).run();
            holder.itemView.setTag(R.id.tag_task_observers, null);
        }
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder<RecyIllustDetailBinding> holder, int position) {
        super.onBindViewHolder(holder, position);
        holder.itemView.setTag(R.id.tag_kept_page_index, null);
        // 在更新绑定归属前检查；更新后再查会把换页/换 adapter 误认成同页重绑。
        boolean samePage = boundBindings.get(position) == holder.baseBind
                && holder.baseBind.illust.getTag(R.id.tag_image_url) != null
                && Objects.equals(localPageUris.get(position), boundLocalPageUris.get(holder.baseBind));
        if (!samePage) {
            cancelPendingBaseClear(holder.baseBind);
            fragmentRequestManager.clear(holder.baseBind.illustHd);
            holder.baseBind.illustHd.setImageDrawable(null);
            holder.baseBind.illustHd.setVisibility(View.GONE);
            cachedOriginalShownPages.remove(position);
        }
        boundBindings.entrySet().removeIf(e -> e.getValue() == holder.baseBind);
        boundBindings.put(position, holder.baseBind);
        // 快照只读：长按下载会拿 shaftsnap:// 当远程地址去下,还可能顺带触发「下载即收藏」
        // 发出真实的收藏请求 —— 这一页所有写操作都该是哑的(V3 侧 renderer 已经把长按置空)。
        if(longPressDownload && snapshotId == null && mActivity instanceof BaseActivity<?>){
            holder.itemView.setOnLongClickListener(v -> {
                WitHaptics.prepareLongClick(v);
                IllustDownload.downloadIllustCertainPage(allIllust, position, (BaseActivity<?>) mActivity);
                if(Shaft.sSettings.isAutoPostLikeWhenDownload() && !allIllust.isBookmarked()){
                    PixivOperate.postLikeDefaultStarType(allIllust);
                }
                return true;
            });
        }

        // 回收重绑先退出全景(scaleType / 触摸监听还原),再由下面的尺寸判定决定要不要重新进。
        resetPanorama(holder);
        boolean fitViewport = (Shaft.sSettings != null && Shaft.sSettings.isIllustDetailFitViewport())
                || "illust".equals(allIllust.getType());
        holder.baseBind.illust.setFitPortraitInViewport(fitViewport);
        holder.baseBind.illustHd.setFitPortraitInViewport(fitViewport);
        // FIT_CENTER preserves the composition, including side margins when the
        // detail pane caps image height to its viewport. Manga keeps natural height
        // unless the user explicitly enables full-viewport fit (#1498).
        holder.baseBind.illust.setScaleType(ImageView.ScaleType.FIT_CENTER);

        boolean changeSize; // = ratio 未知,需等图解码后由 rememberDecodedRatio 定 ratio
        if (position == 0 && allIllust.getWidth() > 0 && allIllust.getHeight() > 0) {
            // 第一张:宽高来自 Illust。单 P 扁图垫 maxHeight 居中、其余按真 ratio(见 applyPixelSize)。
            applyPixelSize(holder, position, allIllust.getWidth(), allIllust.getHeight());
            changeSize = false;
        } else {
            // 多 P 第 2 张起:ratio 已知(网页 ajax 预置 / 上次解码缓存)→ 首帧就量在终值;未知 → 占位高,
            // 等图解码后 rememberDecodedRatio 定 ratio。DynamicHeightImageView 用真实宽算高,回收重绑不抖。
            changeSize = applyRatioOrPlaceholder(holder, position);
        }

        Timber.tag("V3MultiP").d(
            "[IllustAdapter.bind pos=%d] illustId=%d, page_count=%d, ratio=%s, changeSize=%b, adapterClass=%s",
            position, allIllust.getId(), allIllust.getPage_count(), pageRatio.get(position),
            changeSize, this.getClass().getSimpleName()
        );
        loadIllust(holder, position, changeSize);
    }

    /**
     * ratio 已知就套用(首帧即终值),未知时先试 P1 先验占位,再退回占位高({@code maxHeight} 或
     * 布局默认)并返回 {@code changeSize=true} —— 让 {@link #loadIllust} 走「解码后定 ratio」的兜底路径。
     *
     * <p>多 P 后续页在 ajax 尺寸缺失(无 cookie / R18 / 受限 / 精简 bean)时,原先一律拿整屏高
     * {@code maxHeight} 当空白容器,图一到再从全高跳到自然高,首帧跳幅度最大。这里改用
     * {@link Illust} 的 P1 宽高当先验比例:同画布作品占位 ≈ 自然高,首帧跳基本归零;
     * 混比作品也由解码校正一帧内回真值。
     *
     * <p>先验高超过 {@code maxHeight}(P1 为超长竖图)时退回旧的全高占位——把「先验过高」这个
     * 最坏分支直接还原成旧行为,保证改动不劣于旧版;长条作品维持既有体验,不做放大跳变的冒险。
     *
     * <p>先验只是过渡,不是真值:不写 {@link #pageRatio},仍返回 {@code changeSize=true}。
     * 两层 {@code illust}/{@code illust_hd} 同时设 ratio,保持同盒同框(回收重绑时
     * {@code illust_hd} 可能残留上一轮的 ratio,单设 {@code illust} 会让原图 overlay 短暂错位)。
     *
     * @return changeSize:true 表示 ratio 未知、需解码后定。
     */
    private boolean applyRatioOrPlaceholder(ViewHolder<RecyIllustDetailBinding> holder, int position) {
        Float ratio = pageRatio.get(position);
        if (ratio != null && ratio > 0f) {
            applyRatio(holder, position, ratio);
            return false;
        }
        // 多 P 后续页:P1 宽高(bean 必有)当先验比例占位,替代 maxHeight 全高空白容器。
        // 先验高不超过 maxHeight 才生效:P1 超长竖图退回旧占位,把混比作品的最坏跳变限制在旧行为量级。
        if (position > 0 && allIllust.getWidth() > 0 && allIllust.getHeight() > 0) {
            float prior = (float) allIllust.getHeight() / allIllust.getWidth();
            int priorHeight = Math.round((float) imageSize * prior);
            if (maxHeight <= 0 || priorHeight <= maxHeight) {
                if (isPanoramaRatio(prior)) {
                    // P1 是全景图,这一页多半也是:先按全景盒高占位,免得先缩成一条缝再跳到盒高。
                    setFixedHeight(holder, panoramaBoxHeight);
                } else {
                    holder.baseBind.illust.setHeightRatio(prior);
                    holder.baseBind.illustHd.setHeightRatio(prior);
                }
                return true;
            }
        }
        int placeholder = maxHeight > 0 ? maxHeight : holder.baseBind.illust.getLayoutParams().height;
        setFixedHeight(holder, placeholder);
        return true;
    }

    /** 关掉 ratio 自measure、改用固定像素高(扁图垫底 / 尺寸未知的占位)。FIT_CENTER 居中不裁。 */
    private void setFixedHeight(ViewHolder<RecyIllustDetailBinding> holder, int height) {
        holder.baseBind.illust.setHeightRatio(0f);
        // 固定高盒子里 illust_hd 也关 ratio,靠 RelativeLayout 四边对齐跟随 illust,避免残留旧 ratio 错位。
        holder.baseBind.illustHd.setHeightRatio(0f);
        ViewGroup.LayoutParams params = holder.baseBind.illust.getLayoutParams();
        if (params != null && height > 0 && params.height != height) {
            params.height = height;
            holder.baseBind.illust.setLayoutParams(params);
        }
    }

    /**
     * 按该页真实像素宽高定展示盒,套到底层 {@code illust} 与顶层 {@code illust_hd}(布局四边对齐 illust、
     * 同盒同比):pos0 单 P 扁图(自然高 < maxHeight)垫 maxHeight 居中,其余按真 ratio(高/宽)并存
     * {@link #pageRatio} 供回收重绑首帧直接用。两处调用同一口径:绑定时用 {@link Illust} 的宽高;
     * {@link #renderOverlay} 贴原图前用「只读宽高」解码出的原图真尺寸再校准一次。
     * <p>protected:CollapsibleIllustAdapter 覆写它给多 P 封面补「极端宽图兜高」——兜高必须挂在
     * 这个统一入口上。若只在绑定后补一次,renderOverlay 的原图校准会重设自然 ratio 把兜高清掉,
     * 而校准按页去重、rebind 不再触发 → 首进与滚走再滚回的封面高度不一致。
     */
    protected void applyPixelSize(ViewHolder<RecyIllustDetailBinding> holder, int position, int w, int h) {
        if (w <= 0 || h <= 0) {
            return;
        }
        float ratio = (float) h / w;
        int naturalHeight = Math.round((float) imageSize * ratio);
        if (applyPanoramaIfNeeded(holder, position, ratio)) {
            return;
        }
        if (position == 0 && allIllust.getPage_count() == 1 && maxHeight > 0 && naturalHeight < maxHeight) {
            setFixedHeight(holder, maxHeight);
        } else {
            holder.baseBind.illust.setHeightRatio(ratio);
            holder.baseBind.illustHd.setHeightRatio(ratio);
            pageRatio.put(position, ratio);
        }
    }

    /** 已知该页真实 ratio(高/宽)时的统一入口:全景优先,否则按 ratio 自 measure。 */
    private void applyRatio(ViewHolder<RecyIllustDetailBinding> holder, int position, float ratio) {
        if (applyPanoramaIfNeeded(holder, position, ratio)) {
            return;
        }
        holder.baseBind.illust.setHeightRatio(ratio);
        holder.baseBind.illustHd.setHeightRatio(ratio);
    }

    /** 是否为全景页;CollapsibleIllustAdapter 的封面兜高遇到全景页要让路(盒高已由全景定下)。 */
    protected boolean isPanoramaPage(int position) {
        return panoramaPages.contains(position);
    }

    private boolean isPanoramaRatio(float ratio) {
        return isPanoramaRatio(ratio, imageSize, panoramaBoxHeight);
    }

    private static boolean isPanoramaRatio(float ratio, int imageWidth, int boxHeight) {
        if (ratio <= 0f || boxHeight <= 0) {
            return false;
        }
        return imageWidth * ratio < boxHeight * PANORAMA_MIN_GAIN;
    }

    /**
     * 按宽高预判这张图进详情页会不会走全景(横向可拖)。给瀑布流缩略图的「W」角标用:
     * 和详情页同一套阈值,角标亮 = 点进去真能左右拖。盒高取默认 280dp(详情页的 maxHeight
     * 是列表高度,实际都高于它)。只看得到首页宽高,多 P 的后续页不在判定内。
     */
    public static boolean isPanoramaSize(@NonNull Resources res, int width, int height) {
        if (width <= 0 || height <= 0) {
            return false;
        }
        return isPanoramaRatio((float) height / width,
                res.getDisplayMetrics().widthPixels, DensityUtil.dp2px(PANORAMA_BOX_HEIGHT_DP));
    }

    /**
     * 按 ratio 判定并进入/退出全景。返回 true 表示这一页是全景、盒子已经定好;false 表示按普通路径走。
     * 原图校准(renderOverlay)给出的真尺寸可能把一页从全景改判回普通(bean 宽高错了),此时要把
     * 全景态整体撤掉,否则 MATRIX scaleType 会残留在普通页上。
     */
    private boolean applyPanoramaIfNeeded(ViewHolder<RecyIllustDetailBinding> holder, int position, float ratio) {
        if (!isPanoramaRatio(ratio)) {
            if (panoramaPages.remove(position)) {
                resetPanorama(holder);
            }
            return false;
        }
        panoramaPages.add(position);
        pageRatio.put(position, ratio);
        PanoramaPan pan = panoramaPans.computeIfAbsent(position, k -> new PanoramaPan());
        DynamicHeightImageView base = holder.baseBind.illust;
        DynamicHeightImageView hd = holder.baseBind.illustHd;
        // 每次 bind 都先 resetPanorama,所以此刻已在全景 = 同一页在本 holder 上的二次判定
        //(原图落地后的真尺寸校准)。盒高与 pan 不变,拖动监听也不能换:惯性进行中换一个新的
        // OverScroller,旧的一帧帧还在推、新的按下又拦不住它。
        boolean alreadyPanorama = base.isPanorama();
        // 首图同样从顶部贴顶、顶栏浮在图上,与普通作品一致;不另留净空(用户反馈:顶部空一块很突兀)。
        setFixedHeight(holder, panoramaBoxHeight);
        base.setPanorama(pan);
        hd.setPanorama(pan);
        if (!alreadyPanorama) {
            holder.itemView.setOnTouchListener(new PanoramaDragListener(pan, Arrays.asList(base, hd)));
        }
        return true;
    }

    private void resetPanorama(ViewHolder<RecyIllustDetailBinding> holder) {
        holder.baseBind.illust.setPanorama(null);
        holder.baseBind.illustHd.setPanorama(null);
        holder.itemView.setOnTouchListener(null);
    }

    /** 这一页要不要拿原图:设置开 / 宿主强制 / 全景页(large 只有 600px 宽,放大后没法看)。 */
    private boolean wantsOriginal(int position) {
        return Shaft.sSettings.isShowOriginalPreviewImage() || isForceOriginal || panoramaPages.contains(position);
    }

    /**
     * 统一配置详情页位图解码参数：
     * <ul>
     *   <li>{@code dontTransform() + BoundedCenterInsideDownsampleStrategy}：避免自定义
     *       {@code BitmapTransformation} 触发 Glide 回退到 {@code CENTER_OUTSIDE}（在单 P 横图垫高盒
     *       1080×1680 里把横图解成 3920×1680）并禁用 {@code Bitmap.Config.HARDWARE}；同时在解码期
     *       硬限单边 8192px 与 50MB 上限，防超长竖图爆显存或触发 Canvas 绘制上限崩溃；</li>
     *   <li>显式 {@code override(targetWidth, targetHeight)}：绕开 {@code illust} 布局固定
     *       {@code layout_height="240dp"} 与复用 holder 残留旧高导致 {@code ViewTarget} 传错目标高；</li>
     *   <li>本地文件 / Uri 关闭 Glide 磁盘缓存，避免重复压缩落盘或触发 HARDWARE 位图 GPU 回读。</li>
     * </ul>
     */
    private RequestBuilder<Bitmap> configureDetailRequest(
            RequestBuilder<Bitmap> request,
            int position,
            @NonNull RecyIllustDetailBinding binding,
            @NonNull DynamicHeightImageView targetView,
            boolean localSource) {
        request = request
                .dontTransform()
                .downsample(BoundedCenterInsideDownsampleStrategy.INSTANCE);
        if (localSource) {
            request = request.diskCacheStrategy(DiskCacheStrategy.NONE);
        }
        int targetWidth;
        int targetHeight;
        if (panoramaPages.contains(position)) {
            targetWidth = PANORAMA_MAX_BITMAP_WIDTH;
            targetHeight = panoramaBoxHeight;
        } else {
            targetWidth = resolveDecodeTargetWidth(targetView);
            targetHeight = targetView.resolveDecodeMaxHeight(
                    targetWidth, BoundedCenterInsideDownsampleStrategy.DEFAULT_MAX_EDGE);
        }
        if (canUseHardwareBitmap(position, binding, targetWidth, targetHeight)) {
            // Glide 4.16 中 Downsampler.ALLOW_HARDWARE_CONFIG 默认值为 false，且 DecodeJob 在
            // 读到非 null 的 false 时不会自动放开；在 API 29+ 且预计尺寸不超 GPU 纹理上限时显式开启
            // 零拷贝 HARDWARE 位图，避免大图占双份内存并挤爆 Skia GPU 纹理缓存。
            request = request.set(Downsampler.ALLOW_HARDWARE_CONFIG, true);
        }
        if (targetWidth > 0 && targetHeight > 0) {
            return request.override(targetWidth, targetHeight);
        }
        return request;
    }

    private boolean canUseHardwareBitmap(
            int position,
            @NonNull RecyIllustDetailBinding binding,
            int targetWidth,
            int targetHeight) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || targetWidth <= 0 || targetHeight <= 0) {
            return false;
        }
        int hardwareLimit = binding.illust.getHardwareCanvasMaxEdge();
        if (hardwareLimit <= 0) {
            hardwareLimit = binding.illustHd.getHardwareCanvasMaxEdge();
        }
        if (hardwareLimit <= 0) {
            hardwareLimit = SAFE_HARDWARE_BITMAP_EDGE;
        }
        if (panoramaPages.contains(position)) {
            return targetWidth <= hardwareLimit && targetHeight <= hardwareLimit;
        }
        if (targetWidth > hardwareLimit) {
            return false;
        }
        // BoundedCenterInsideDownsampleStrategy 硬限双边 <= DEFAULT_MAX_EDGE；
        // 当 GPU 单边上限覆盖该阈值（现代 8192/16384 GPU）时，任意比例都安全。
        int boundedMaxHeight = Math.min(targetHeight, BoundedCenterInsideDownsampleStrategy.DEFAULT_MAX_EDGE);
        if (boundedMaxHeight <= hardwareLimit) {
            return true;
        }
        int estimatedHeight = estimateDecodedHeight(position, targetWidth);
        return estimatedHeight > 0 && estimatedHeight <= hardwareLimit;
    }

    /** 根据已知宽高比估算解码高度；未知返回 -1（在 4096 纹理上限设备上保守回退软件位图以允许 Skia 分块）。 */
    private int estimateDecodedHeight(int position, int targetWidth) {
        Float ratio = pageRatio.get(position);
        if (ratio != null && ratio > 0f) {
            return Math.round(targetWidth * ratio);
        }
        if (position == 0 && allIllust != null && allIllust.getWidth() > 0 && allIllust.getHeight() > 0) {
            return Math.round(targetWidth * ((float) allIllust.getHeight() / allIllust.getWidth()));
        }
        return -1;
    }

    private int resolveDecodeTargetWidth(@NonNull DynamicHeightImageView targetView) {
        int contentWidth = targetView.getWidth() - targetView.getPaddingLeft() - targetView.getPaddingRight();
        return contentWidth > 0 ? contentWidth : imageSize;
    }

    private void cancelPendingBaseClear(@NonNull RecyIllustDetailBinding binding) {
        Runnable pending = pendingBaseClears.remove(binding);
        if (pending != null) {
            mainHandler.removeCallbacks(pending);
        }
    }

    private void clearAllPendingBaseClears() {
        for (Runnable pending : pendingBaseClears.values()) {
            mainHandler.removeCallbacks(pending);
        }
        pendingBaseClears.clear();
    }

    /**
     * 顶层原图（{@code illust_hd}）完全盖住底层占位图（{@code illust}）后释放底层位图与 Glide 请求：
     * 避免每页同时驻留两份大图纹理（双倍显存 + 双倍 GPU 过绘）。
     * 保留 {@code illust} 的 {@code View.VISIBLE} 与 {@code tag_image_url}，维持
     * RelativeLayout 四边对齐及 {@link ceui.pixiv.ui.detail.ArtworkAutoSnapshotTracker} 的视口可见性统计。
     */
    private void scheduleClearOccludedBase(
            @NonNull ViewHolder<RecyIllustDetailBinding> holder,
            int position,
            @NonNull String guardUrl,
            long delayMs) {
        RecyIllustDetailBinding binding = holder.baseBind;
        cancelPendingBaseClear(binding);
        Runnable clearTask = () -> {
            pendingBaseClears.remove(binding);
            if (released || boundBindings.get(position) != binding) {
                return;
            }
            if (!guardUrl.equals(binding.illust.getTag(R.id.tag_image_url))) {
                return;
            }
            if (binding.illustHd.getVisibility() != View.VISIBLE || binding.illustHd.getDrawable() == null) {
                return;
            }
            // 不因 binding.illust.getDrawable() == null 早退：若顶层原图命中内存缓存先到位，
            // 底层 renderBase 可能仍在后台解码，必须清掉在飞 Glide 请求防止稍后把底图又贴回来。
            fragmentRequestManager.clear(binding.illust);
            if (binding.illust.getDrawable() != null) {
                binding.illust.setImageDrawable(null);
            }
        };
        pendingBaseClears.put(binding, clearTask);
        if (delayMs > 0L) {
            mainHandler.postDelayed(clearTask, delayMs);
        } else {
            mainHandler.post(clearTask);
        }
    }

    /**
     * 只读文件头拿宽高、不分配像素({@link BitmapFactory.Options#inJustDecodeBounds}=true,几乎零开销)。
     * 返回 {@code {width, height}};读不出(文件缺失 / 非图 / 已损坏)返回 null。
     */
    @Nullable
    private static int[] readImageBounds(@Nullable File file) {
        if (file == null || !file.exists()) {
            return null;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            return null;
        }
        return new int[]{options.outWidth, options.outHeight};
    }

    /**
     * 详情页取图分流。**有意不走 PageImageSourceResolver** —— 这里的判定与那套四规则等价，而重写它要动
     * 回收池、#912 观察者解绑、多 P 省流量策略与 boundLocalPageUris 那套「记录真正用于取图的来源」的
     * 簿记，收益只是流程形状统一，不划算。逐条对应关系（改这里前请先核对还成立）：
     *
     * <ul>
     *   <li>{@code localPageUris} 命中 ＝ 规则 3（批量形状：scanLocalDownloads 一次 IN 查询覆盖全作品）</li>
     *   <li>{@code loadFromNetwork} 里 {@code peekFile(originalUrl)} 的 bonus 覆盖 ＝ 规则 2</li>
     *   <li>快照模式由宿主 {@code putLocalPageUri} 预置的本地页 ＝ 规则 1</li>
     *   <li>其余 {@code obtain} ＝ 规则 4</li>
     * </ul>
     *
     * <p>首次绑定若早于异步下载库扫描结果，先等扫描回主线程再重绑。这样已下载页不会
     * 抢先进入网络分支；未下载页扫描结束后照常加载。
     *
     * @param holder
     * @param position
     * @param changeSize 是否自动计算宽高
     */
    private void loadIllust(ViewHolder<RecyIllustDetailBinding> holder, int position, boolean changeSize) {
        // Drop observers left over from a previous bind of this recycled holder before
        // registering new ones. Prevents unbounded observer accumulation across rebinds. #912
        detachTaskObservers(holder);

        // 命中已下载的本地文件就直读，跳过网络 LoadTask —— 详情页展开多图复用下载结果。
        Uri localUri = localPageUris.get(position);
        // 记录真正用于取图的来源。仅清回收标记不够：扫描到文件后的异步 diff 会把
        // mCachedViews 里的旧 holder 再回收一次，重新写回那个标记，但旧图仍是网络预览。
        if (localUri != null) {
            pendingDestinationChangeSizes.remove(holder.baseBind);
            boundLocalPageUris.put(holder.baseBind, localUri);
            loadFromLocalFile(holder, position, changeSize, localUri);
            return;
        }
        boundLocalPageUris.remove(holder.baseBind);
        if (snapshotId == null && !allIllust.isGif()) {
            if (initialLocalScanPending) {
                deferredInitialBind = true;
                waitForLocalLookup(holder, position);
                return;
            }
            Boolean checked = destinationChecks.putIfAbsent(position, false);
            if (checked == null) checkCurrentDestination(position);
            if (!Boolean.TRUE.equals(checked)) {
                pendingDestinationChangeSizes.put(holder.baseBind, changeSize);
                waitForLocalLookup(holder, position);
                return;
            }
        }
        pendingDestinationChangeSizes.remove(holder.baseBind);
        loadFromNetwork(holder, position, changeSize);
    }

    private void checkCurrentDestination(int position) {
        Illust illust = allIllust;
        Context context = mContext.getApplicationContext();
        LOCAL_SCAN_EXECUTOR.execute(() -> {
            if (released) return;
            Uri uri = DownloadedPageIndex.currentDestination(context, illust, position);
            mainHandler.post(() -> {
                if (released || snapshotId != null || mFragment == null || mFragment.getView() == null) return;
                destinationChecks.put(position, true);
                if (uri != null) localPageUris.putIfAbsent(position, uri);
                RecyIllustDetailBinding binding = boundBindings.get(position);
                if (binding != null) {
                    Boolean pendingChangeSize = pendingDestinationChangeSizes.remove(binding);
                    boolean changeSize = pendingChangeSize != null
                            ? pendingChangeSize
                            : !(position == 0 && allIllust.getWidth() > 0 && allIllust.getHeight() > 0)
                                    && !pageRatio.containsKey(position);
                    loadIllust(new ViewHolder<>(binding), position, changeSize);
                }
            });
        });
    }

    private void waitForLocalLookup(ViewHolder<RecyIllustDetailBinding> holder, int position) {
        // 换清晰度时保留仍属于本页的底图，回收后若是上一页的内容则清掉。
        if (showsPageImage(holder.baseBind, position)) return;
        cancelPendingBaseClear(holder.baseBind);
        fragmentRequestManager.clear(holder.baseBind.illust);
        holder.baseBind.illust.setImageDrawable(null);
        holder.baseBind.illust.setTag(R.id.tag_image_url, null);
        holder.baseBind.reload.setVisibility(View.GONE);
        holder.baseBind.progressLayout.donutProgress.setIndeterminate(false);
        holder.baseBind.progressLayout.donutProgress.setProgress(0);
        holder.baseBind.progressLayout.donutProgress.setVisibility(View.VISIBLE);
    }

    private boolean showsPageImage(RecyIllustDetailBinding binding, int position) {
        Object shownUrl = binding.illust.getTag(R.id.tag_image_url);
        boolean hasDrawable = binding.illust.getDrawable() != null
                || (binding.illustHd.getVisibility() == View.VISIBLE && binding.illustHd.getDrawable() != null);
        return shownUrl != null && hasDrawable
                && (shownUrl.equals(IllustDownload.getUrl(allIllust, position, Params.IMAGE_RESOLUTION_LARGE))
                || shownUrl.equals(IllustDownload.getUrl(allIllust, position, Params.IMAGE_RESOLUTION_ORIGINAL)));
    }

    private void loadFromNetwork(ViewHolder<RecyIllustDetailBinding> holder, int position, boolean changeSize) {
        boolean loadOriginal = wantsOriginal(position);
        final String largeUrl = IllustDownload.getUrl(allIllust, position, Params.IMAGE_RESOLUTION_LARGE);
        final String originalUrl = IllustDownload.getUrl(allIllust, position, Params.IMAGE_RESOLUTION_ORIGINAL);
        // 关闭原图预览时仍优先解码现成的原图，只有本地解码失败才加载 LARGE。
        final File cachedOriginalFile = (!loadOriginal && snapshotId == null && originalUrl != null)
                ? ImageLoaderV3.peekFile(originalUrl, true)
                : null;
        final String targetUrl = loadOriginal ? originalUrl : largeUrl;

        // tag = 本次 bind 想显示的「最终」url;所有回调据此判 stale,复用时旧回调自动变 no-op(#912)。
        holder.baseBind.illust.setTag(R.id.tag_image_url, targetUrl);
        holder.baseBind.reload.setVisibility(View.GONE);
        holder.baseBind.reload.setOnClickListener(v -> loadIllust(holder, position, changeSize));

        // Restricted/deleted or web-derived records can legitimately have no usable image URL.
        // Both V2's CollapsibleIllustAdapter and V3 delegate here; never dereference the nullable
        // result (the old lastIndexOf call crashed both detail implementations). Keep the page
        // alive and expose the existing retry affordance in case a later full-detail refresh fills
        // the URLs.
        if (targetUrl == null) {
            IllegalStateException error = new IllegalStateException(
                    "No usable image URL for illust=" + allIllust.getId() + ", page=" + position);
            holder.baseBind.progressLayout.donutProgress.setVisibility(View.GONE);
            holder.baseBind.reload.setVisibility(View.VISIBLE);
            Timber.w(error, "[IllustAdapter] skip image bind: all URL resolutions are missing");
            reportPageStatus(position, new TaskStatus.Error(error));
            return;
        }

        holder.baseBind.progressLayout.donutProgress.setIndeterminate(false);
        holder.baseBind.progressLayout.donutProgress.setProgress(0);
        holder.baseBind.progressLayout.donutProgress.setVisibility(View.VISIBLE);

        if (!loadOriginal) {
            Runnable loadLarge = () -> renderBase(holder, position, changeSize,
                    new GlideUrlChild(largeUrl), targetUrl, /*isFinal=*/true);
            if (cachedOriginalFile != null) {
                renderCachedOriginalOverlay(holder, cachedOriginalFile, targetUrl, position, loadLarge);
            } else {
                loadLarge.run();
            }
            return;
        }

        // 原图模式:large 只是占位,且【只有首图 pos 0】的 large 被外面瀑布流预热进缓存、能真正秒显。
        // 展开的多 P 页(pos>0)的 large 从没在列表出现过、不在缓存,拿它当占位既不能秒显、下好又被原图
        // 立刻盖掉 → 白下一轮 large,纯浪费流量与时延。所以多 P 一律【不发 large 请求】,直接等原图。
        // 连 pos 0 也在 renderBase 里走 onlyRetrieveFromCache:真命中才秒显,极少见的没命中(如 deeplink
        // 直进详情、large 未预热)也直接等原图、不白下 large。
        if (position == 0) {
            boolean hdAlreadyShowing = holder.baseBind.illustHd.getVisibility() == View.VISIBLE
                    && holder.baseBind.illustHd.getDrawable() != null;
            if (!hdAlreadyShowing) {
                renderBase(holder, position, changeSize, new GlideUrlChild(largeUrl), targetUrl, /*isFinal=*/false);
            }
        }

        // 设置开了 → 加载原图(imageloader 共享任务,与大图页 C 复用同一次下载/进度/结果):pos 0 盖在
        // large 占位之上,多 P 则直接盖在灰底占位上。原图下好淡入 illust_hd,底层从不被清 → 零闪烁。
        String shortUrl = targetUrl.substring(targetUrl.lastIndexOf('/') + 1);
        ImageLoadTask task = ImageLoaderV3.obtainOriginal(targetUrl, false);
        task.retainForView(mFragment.getViewLifecycleOwner(), false);
        // 已失败的任务在(重新)绑定时强制重来一次(对齐旧 TaskPool「rebind 即重下」+ 让重试横幅生效)。
        if (task.getState().getValue() instanceof ImageLoadState.Error) {
            task.retry();
        }
        // 仅当本次经历了真实网络加载等待或用户主动点击「加载原图」，原图上屏时才给温润收尾触感。
        final boolean[] waitedForOriginal = new boolean[]{
                isForceOriginal || (!(task.getState().getValue() instanceof ImageLoadState.Success)
                        && ImageLoaderV3.peekFile(targetUrl, true) == null)
        };
        Timber.d("[IllustAdapter] loadIllust original pos=%d, state=%s, url=%s",
                position, task.getState().getValue(), shortUrl);

        Disposable observation = ImageViewBindingKt.observeState(task, mFragment.getViewLifecycleOwner(), holder.itemView, state -> {
            if (!targetUrl.equals(holder.baseBind.illust.getTag(R.id.tag_image_url))) {
                return kotlin.Unit.INSTANCE;
            }
            if (state instanceof ImageLoadState.Loading) {
                waitedForOriginal[0] = true;
                ImageLoadState.Loading loading = (ImageLoadState.Loading) state;
                int percent = loading.getPercent();
                boolean indeterminate = loading.getTotalBytes() <= 0;
                holder.baseBind.progressLayout.donutProgress.setIndeterminate(indeterminate);
                if (!indeterminate) {
                    holder.baseBind.progressLayout.donutProgress.setProgress(percent);
                }
                holder.baseBind.progressLayout.donutProgress.setVisibility(View.VISIBLE);
                reportPageStatus(position, new TaskStatus.Executing(percent));
            } else if (state instanceof ImageLoadState.Success) {
                // 原图就绪 → 加载进「顶层」illust_hd，就绪后淡入盖住底层 large(large 从不被清 → 零闪烁)。
                renderOverlay(holder, ((ImageLoadState.Success) state).getFile(), targetUrl, position, waitedForOriginal[0]);
                reportPageStatus(position, TaskStatus.Finished.INSTANCE);
            } else if (state instanceof ImageLoadState.Error) {
                holder.baseBind.progressLayout.donutProgress.setVisibility(View.GONE);
                holder.baseBind.reload.setVisibility(View.VISIBLE);
                Throwable cause = ((ImageLoadState.Error) state).getCause();
                Timber.w(cause, "[IllustAdapter] original load failed, showing reload. pos=%d, url=%s", position, shortUrl);
                reportPageStatus(position, new TaskStatus.Error(
                        (cause instanceof Exception) ? (Exception) cause : new Exception(cause)));
            }
            return kotlin.Unit.INSTANCE;
        });

        holder.itemView.setTag(R.id.tag_task_observers, (Runnable) observation::dispose);
    }

    /**
     * large → 底层 {@code illust}(带动态 resize)。{@code isFinal=true}(仅 large 模式,large 即最终图)时,
     * 其成功/失败负责收进度环 / 亮重载按钮;{@code isFinal=false}(large 只是原图的占位)不碰进度环。
     * 回调按 {@code guardUrl}(=tag)判 stale,复用时自动 no-op。
     */
    private void renderBase(ViewHolder<RecyIllustDetailBinding> holder, int position, boolean changeSize,
                            Object model, String guardUrl, boolean isFinal) {
        cancelPendingBaseClear(holder.baseBind);
        String shortUrl = guardUrl.substring(guardUrl.lastIndexOf('/') + 1);
        RequestManager requestManager = fragmentRequestManager != null ? fragmentRequestManager : Glide.with(mContext);
        // 首显 crossFade、重绑 dontAnimate(#963):首次显示从深色占位淡入,避免暗环境下亮图硬切闪眼;
        // 滑走再滑回的回收重绑(shownPages 已记录)直接贴图,保住 d66956e3 消掉的「重绑从灰底淡入一闪」。
        // 内存缓存命中时 Glide 的 crossFade 工厂本就返回 NoTransition(同帧出图、无闪),秒显不受影响。
        boolean firstShow = !shownPages.contains(position);
        RequestBuilder<Bitmap> request = configureDetailRequest(
                requestManager.asBitmap().load(model),
                position,
                holder.baseBind,
                holder.baseBind.illust,
                /*localSource=*/false)
                // isFinal=false 时 large 只是原图占位(调用点已保证仅 pos 0 才走到这里,多 P 根本不发 large)
                // → onlyRetrieveFromCache:只在 large 已被外面瀑布流预热进内存/磁盘缓存时秒显,没命中就立即
                // 失败、不为占位单独走网络下 large(兜住「pos 0 但 large 未预热」的极少数入口)。
                // isFinal=true(仅 large 模式,large 就是最终图)→ 允许走网络,必须真正下下来展示。
                .onlyRetrieveFromCache(!isFinal);
        request = firstShow
                ? request.transition(BitmapTransitionOptions.withCrossFade())
                : request.dontAnimate();
        request
                .listener(new RequestListener<Bitmap>() {
                    @Override
                    public boolean onLoadFailed(@Nullable GlideException e, Object m, Target<Bitmap> target, boolean isFirstResource) {
                        if (!guardUrl.equals(holder.baseBind.illust.getTag(R.id.tag_image_url))) return false;
                        if (isFinal) {
                            // 缓存原图与 LARGE 是并行加载的：原图已经成功盖上后，迟到的
                            // LARGE 失败只是底层占位失败，不能再把清晰原图改成错误态。
                            if (cachedOriginalShownPages.contains(position)) {
                                Timber.d("[IllustAdapter] base(large) FAIL ignored after cached-original success pos=%d, url=%s",
                                        position, shortUrl);
                                return false;
                            }
                            Timber.w(e, "[IllustAdapter] base(large) FAIL pos=%d, url=%s", position, shortUrl);
                            holder.baseBind.reload.setVisibility(View.VISIBLE);
                            holder.baseBind.progressLayout.donutProgress.setVisibility(View.GONE);
                            // isFinal=true 时 large 就是最终图,它的成败**就是**这一页的成败,必须上报:
                            // 否则默认设置(isShowOriginalPreviewImage=false)下宿主的
                            // PageLoadRetryController 永远收不到任何页面状态,failedCount 恒为 0,
                            // 「重试全部」横幅出不来、联网后也不会自动重试(只有原图模式在上报)。
                            reportPageStatus(position, new TaskStatus.Error(
                                    e != null ? e : new IllegalStateException(
                                            "large load failed for page " + position)));
                        } else {
                            // 占位 large 缓存未命中是预期路径(原图正在下、下好即盖上),不算错误、不亮重载、不动进度环。
                            Timber.d("[IllustAdapter] base(large) cache-miss placeholder skipped pos=%d, url=%s", position, shortUrl);
                        }
                        return false;
                    }

                    @Override
                    public boolean onResourceReady(Bitmap resource, Object m, Target<Bitmap> target, DataSource dataSource, boolean isFirstResource) {
                        if (!guardUrl.equals(holder.baseBind.illust.getTag(R.id.tag_image_url))) return false;
                        Timber.d("[IllustAdapter] base(large) OK pos=%d, isFinal=%b, ds=%s, url=%s", position, isFinal, dataSource.name(), shortUrl);
                        shownPages.add(position);
                        holder.baseBind.reload.setVisibility(View.GONE);
                        if (isFinal) {
                            holder.baseBind.progressLayout.donutProgress.setVisibility(View.GONE);
                            reportPageStatus(position, TaskStatus.Finished.INSTANCE);
                        }
                        rememberDecodedRatio(holder, position, changeSize, resource);
                        return false;
                    }
                })
                .into(holder.baseBind.illust);
    }

    /**
     * 兜底路径:该页 ratio 事先未知(无网页 ajax 尺寸、精简 bean 无有效 meta 宽高)时,图片解码完成后
     * 用位图宽高定下并缓存该页展示 ratio,并即时套到 {@link ceui.lisa.view.DynamicHeightImageView}。
     * 缓存进 {@link #pageRatio} → 回收重绑首帧直接套用,不再「占位高→自然高」跳。仅 {@code changeSize}
     * (ratio 未知)页生效;ratio 已知的页高度绑定时就摆正,不进此路径。
     */
    private void rememberDecodedRatio(ViewHolder<RecyIllustDetailBinding> holder, int position,
                                      boolean changeSize, Bitmap resource) {
        if (!changeSize || resource == null || resource.getWidth() <= 0 || resource.getHeight() <= 0) {
            return;
        }
        float ratio = (float) resource.getHeight() / resource.getWidth();
        if (ratio <= 0f) {
            return;
        }
        pageRatio.put(position, ratio);
        boolean wasOriginal = wantsOriginal(position);
        boolean wasPanorama = panoramaPages.contains(position);
        applyRatio(holder, position, ratio);
        // 解码完才知道是全景：本地/快照路径先前按普通宽解码需按全景尺寸重解；网络路径仅在先前未请求原图时
        // 补一轮原图（若已开原图模式，obtainOriginal 已在飞，renderOverlay 会在贴图前校准并按全景解码）。
        // Glide 禁止在回调里起新请求，下一拍再来；那时 ratio 已知(changeSize=false)，不会再进本路径。
        boolean needsPanoramaReload = !wasPanorama && panoramaPages.contains(position)
                && (boundLocalPageUris.containsKey(holder.baseBind) || (!wasOriginal && snapshotId == null));
        if (needsPanoramaReload) {
            Uri boundLocal = boundLocalPageUris.get(holder.baseBind);
            String guardUrl = (String) holder.baseBind.illust.getTag(R.id.tag_image_url);
            holder.baseBind.illust.post(() -> {
                if (released || mFragment == null || mFragment.getView() == null) return;
                if (boundLocal != null) {
                    if (!isBoundLocalPage(holder, position, boundLocal)) return;
                } else if (guardUrl == null || !guardUrl.equals(holder.baseBind.illust.getTag(R.id.tag_image_url))) {
                    return;
                }
                loadIllust(holder, position, false);
            });
        }
    }

    /**
     * 用网页 ajax {@code /ajax/illust/{id}/pages} 拿到的「每 P 真实原图宽高」预置各页展示 ratio。
     * <p>多 P 第 2 张起 ratio 本来要等图片解码完才由 {@link #rememberDecodedRatio} 定(先按占位高
     * 布局、图一到再跳);这里提前把真尺寸换算成 ratio(高/宽)塞进 {@link #pageRatio}。折叠页展开 /
     * 后续页首次绑定时,{@link ceui.lisa.view.DynamicHeightImageView} 用真实宽 × ratio 算高,首帧就量
     * 在终值上,消除那一跳。ratio 与解码兜底同一套口径,不会二次跳。
     * <p>{@code dims} 按页序:{@code dims.get(i) = {width, height}} 对应第 i 页。cookie 缺失 / 接口
     * 失败时上层根本不会调用它 → 保持解码后定 ratio 的兜底行为。<b>静默写表、不 notify</b>:已在屏的页
     * 保留各自的解码兜底(强行 rebind 会闪),尚未绑定的页(折叠 3P+ 展开、上滑新上屏)自然读表命中——
     * 正是首帧跳最明显的场景。
     */
    public void seedPageDimensions(@Nullable List<int[]> dims) {
        if (released || dims == null || dims.isEmpty()) {
            return;
        }
        for (int i = 0; i < dims.size(); i++) {
            int[] wh = dims.get(i);
            if (wh == null || wh.length < 2) {
                continue;
            }
            int w = wh[0];
            int h = wh[1];
            if (w <= 0 || h <= 0) {
                continue;
            }
            pageRatio.put(i, (float) h / w);
        }
    }

    /**
     * 原图 → 顶层 {@code illust_hd},就绪后设为可见 + crossfade 淡入,盖住底层 large。底层 large 全程不被清、
     * 不共享/回收 bitmap → 大图换原图零闪烁。尺寸随底层 illust(布局四边对齐)。原图失败则保留底层 large、亮重载。
     */
    private void renderOverlay(ViewHolder<RecyIllustDetailBinding> holder, File file, String guardUrl, int position, boolean playOriginalHaptic) {
        // 仅对首图(pos 0,点进去最常打开的那张)且「详情展示原图」设置开启时,把原图预热进 Glide 内存缓存,
        // 让二级大图页 C 首次打开秒开不黑屏。只挂 pos 0 是为避免翻多图时每页都多解一遍原图的性能开销。
        if (position == 0 && Shaft.sSettings.isShowOriginalPreviewImage()) {
            ZoomImagePreloader.warm(mContext, file);
        }
        // 真正贴图前:首次为该页拿原图真尺寸(bounds-only 解码),把展示盒 ratio 同步到原图真比。
        // 磁盘读取与 Skia PNG/JPEG 头解析必须在后台线程完成（异常大/畸形 PNG 的 decodeBounds
        // 会在主线程触发 png_push_save_buffer 阻塞 ANR）；已校准过的页直接走主线程贴图。
        if (overlaySizedPages.contains(position)) {
            startOverlayGlide(holder, file, guardUrl, position, playOriginalHaptic);
            return;
        }
        final RecyIllustDetailBinding targetBinding = holder.baseBind;
        LOCAL_SCAN_EXECUTOR.execute(() -> {
            if (released) return;
            int[] bounds = readImageBounds(file);
            mainHandler.post(() -> {
                if (released || boundBindings.get(position) != targetBinding) return;
                if (mFragment != null && !mFragment.isAdded()) return;
                if (mActivity != null && (mActivity.isFinishing() || mActivity.isDestroyed())) return;
                if (!guardUrl.equals(targetBinding.illust.getTag(R.id.tag_image_url))) return;
                if (overlaySizedPages.add(position) && bounds != null) {
                    applyPixelSize(holder, position, bounds[0], bounds[1]);
                }
                startOverlayGlide(holder, file, guardUrl, position, playOriginalHaptic);
            });
        });
    }

    private void startOverlayGlide(ViewHolder<RecyIllustDetailBinding> holder, File file, String guardUrl, int position, boolean playOriginalHaptic) {
        String shortUrl = guardUrl.substring(guardUrl.lastIndexOf('/') + 1);
        // 关键:若尚未显示原图，先置 INVISIBLE(不是 GONE)。GONE 视图不参与 measure/layout,尺寸为 0,Glide 的 ViewTarget
        // 拿不到尺寸会一直等、onResourceReady 永不触发;INVISIBLE 照常布局(拿得到 illust 的尺寸)、只是不绘制,
        // 底层 large 依旧透出来。就绪后再置 VISIBLE 淡入盖上。若原图已在显示，严禁先置 INVISIBLE 露底闪烁，且不再重播 crossFade。
        boolean alreadyShowing = holder.baseBind.illustHd.getVisibility() == View.VISIBLE && holder.baseBind.illustHd.getDrawable() != null;
        if (!alreadyShowing) {
            holder.baseBind.illustHd.setVisibility(View.INVISIBLE);
        }
        RequestManager requestManager = fragmentRequestManager != null ? fragmentRequestManager : Glide.with(mContext);
        RequestBuilder<Bitmap> overlayReq = configureDetailRequest(
                requestManager.asBitmap().load(file),
                position,
                holder.baseBind,
                holder.baseBind.illustHd,
                /*localSource=*/true);
        overlayReq = alreadyShowing
                ? overlayReq.dontAnimate()
                : overlayReq.transition(BitmapTransitionOptions.withCrossFade());
        overlayReq
                .listener(new RequestListener<Bitmap>() {
                    @Override
                    public boolean onLoadFailed(@Nullable GlideException e, Object m, Target<Bitmap> target, boolean isFirstResource) {
                        if (!guardUrl.equals(holder.baseBind.illust.getTag(R.id.tag_image_url))) return false;
                        Timber.w(e, "[IllustAdapter] overlay(original) FAIL pos=%d, url=%s", position, shortUrl);
                        holder.baseBind.reload.setVisibility(View.VISIBLE);
                        holder.baseBind.progressLayout.donutProgress.setVisibility(View.GONE);
                        return false;
                    }

                    @Override
                    public boolean onResourceReady(Bitmap resource, Object m, Target<Bitmap> target, DataSource dataSource, boolean isFirstResource) {
                        if (!guardUrl.equals(holder.baseBind.illust.getTag(R.id.tag_image_url))) return false;
                        Timber.d("[IllustAdapter] overlay(original) OK pos=%d, %dx%d, cfg=%s, ds=%s, url=%s",
                                position, resource.getWidth(), resource.getHeight(), resource.getConfig(), dataSource.name(), shortUrl);
                        holder.baseBind.reload.setVisibility(View.GONE);
                        holder.baseBind.progressLayout.donutProgress.setVisibility(View.GONE);
                        holder.baseBind.illustHd.setVisibility(View.VISIBLE);
                        Shaft.getMMKV().encode(guardUrl, true);
                        long clearDelayMs = (alreadyShowing || dataSource == DataSource.MEMORY_CACHE)
                                ? 0L : OVERLAY_CROSSFADE_CLEAR_DELAY_MS;
                        scheduleClearOccludedBase(holder, position, guardUrl, clearDelayMs);
                        if (playOriginalHaptic && !alreadyShowing) {
                            maybePlayOriginalReadyHaptic(holder.baseBind.illustHd, position);
                        }
                        return false;
                    }
                })
                .into(holder.baseBind.illustHd);
    }

    /**
     * 校验当前宿主是否为唯一前台 RESUMED 的详情页 Fragment（VActivity 的 LazyFragmentStatePagerAdapter
     * 将隔壁预加载页压在 STARTED/CREATED，因此隔壁 Fragment 不会触发原图就绪触感）。
     */
    private boolean isCurrentResumedHost() {
        return !released
                && mFragment != null
                && mFragment.isResumed()
                && mFragment.getView() != null
                && mActivity != null
                && mActivity.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED);
    }

    private void maybePlayOriginalReadyHaptic(@NonNull View target, int position) {
        if (!isCurrentResumedHost()) return;
        if (!target.isAttachedToWindow() || !target.getGlobalVisibleRect(new Rect())) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastOriginalHapticUptimeMs < ORIGINAL_HAPTIC_COOLDOWN_MS) return;
        if (!originalHapticPlayedPages.add(position)) return;
        lastOriginalHapticUptimeMs = now;
        WitHaptics.contentSettled(target, this::isCurrentResumedHost);
    }

    /**
     * 详情页关闭原图预览时，已有原图仍可直接解码。首次绑定只在失败后才加载 LARGE；
     * 从大图返回补上的原图解码失败时保留已加载的底图。
     */
    private void renderCachedOriginalOverlay(ViewHolder<RecyIllustDetailBinding> holder, File file,
                                            String guardUrl, int position, @Nullable Runnable onFailure) {
        // 防御：快照模式 / 已开启原图模式时本 bonus 路径完全不跑。
        if (released || snapshotId != null) return;
        // 全景页本就走原图路径,bonus 覆盖只会重复解一次大位图。
        if (wantsOriginal(position)) return;
        // 首次为该页在后台线程拿原图真尺寸，校准展示盒；与 renderOverlay 同一套去重，避免主线程解码阻塞。
        if (overlaySizedPages.contains(position)) {
            startCachedOriginalOverlayGlide(holder, file, guardUrl, position, onFailure);
            return;
        }
        final RecyIllustDetailBinding targetBinding = holder.baseBind;
        LOCAL_SCAN_EXECUTOR.execute(() -> {
            if (released) return;
            int[] bounds = readImageBounds(file);
            mainHandler.post(() -> {
                if (released || snapshotId != null || wantsOriginal(position)) return;
                if (boundBindings.get(position) != targetBinding) return;
                if (localPageUris.containsKey(position)) return;
                if (mFragment != null && !mFragment.isAdded()) return;
                if (mActivity != null && (mActivity.isFinishing() || mActivity.isDestroyed())) return;
                if (!guardUrl.equals(targetBinding.illust.getTag(R.id.tag_image_url))) return;
                if (overlaySizedPages.add(position) && bounds != null) {
                    applyPixelSize(holder, position, bounds[0], bounds[1]);
                }
                startCachedOriginalOverlayGlide(holder, file, guardUrl, position, onFailure);
            });
        });
    }

    private void startCachedOriginalOverlayGlide(ViewHolder<RecyIllustDetailBinding> holder, File file,
                                                 String guardUrl, int position, @Nullable Runnable onFailure) {
        boolean alreadyShowing = holder.baseBind.illustHd.getVisibility() == View.VISIBLE && holder.baseBind.illustHd.getDrawable() != null;
        if (!alreadyShowing) {
            holder.baseBind.illustHd.setVisibility(View.INVISIBLE);
        }
        RequestManager requestManager = fragmentRequestManager != null ? fragmentRequestManager : Glide.with(mContext);
        // 上面的校准可能刚把这一页改判成全景(bean 宽高不准),解码尺寸按当下的判定走。
        RequestBuilder<Bitmap> cachedReq = configureDetailRequest(
                requestManager.asBitmap().load(file),
                position,
                holder.baseBind,
                holder.baseBind.illustHd,
                /*localSource=*/true);
        cachedReq = alreadyShowing
                ? cachedReq.dontAnimate()
                : cachedReq.transition(BitmapTransitionOptions.withCrossFade());
        cachedReq
                .listener(new RequestListener<Bitmap>() {
                    @Override
                    public boolean onLoadFailed(@Nullable GlideException e, Object m, Target<Bitmap> target, boolean isFirstResource) {
                        if (!guardUrl.equals(holder.baseBind.illust.getTag(R.id.tag_image_url)))
                            return false;
                        // bonus：失败就退回 LARGE，不亮 reload、不干扰已成功的大图。
                        Timber.w(e, "[IllustAdapter] cached-original overlay FAIL pos=%d", position);
                        cachedOriginalShownPages.remove(position);
                        holder.baseBind.illustHd.setImageDrawable(null);
                        holder.baseBind.illustHd.setVisibility(View.GONE);
                        if (onFailure != null) {
                            mainHandler.post(() -> {
                                if (!released && mFragment != null && mFragment.getView() != null
                                        && boundBindings.get(position) == holder.baseBind
                                        && !localPageUris.containsKey(position)
                                        && guardUrl.equals(holder.baseBind.illust.getTag(R.id.tag_image_url))) {
                                    onFailure.run();
                                }
                            });
                        }
                        return false;
                    }

                    @Override
                    public boolean onResourceReady(Bitmap resource, Object m, Target<Bitmap> target, DataSource dataSource, boolean isFirstResource) {
                        if (!guardUrl.equals(holder.baseBind.illust.getTag(R.id.tag_image_url)))
                            return false;
                        Timber.d("[IllustAdapter] cached-original overlay OK pos=%d, %dx%d, cfg=%s, ds=%s",
                                position, resource.getWidth(), resource.getHeight(), resource.getConfig(), dataSource.name());
                        holder.baseBind.reload.setVisibility(View.GONE);
                        holder.baseBind.progressLayout.donutProgress.setVisibility(View.GONE);
                        holder.baseBind.illustHd.setVisibility(View.VISIBLE);
                        cachedOriginalShownPages.add(position);
                        long clearDelayMs = (alreadyShowing || dataSource == DataSource.MEMORY_CACHE)
                                ? 0L : OVERLAY_CROSSFADE_CLEAR_DELAY_MS;
                        scheduleClearOccludedBase(holder, position, guardUrl, clearDelayMs);
                        // 缓存原图救回了这一页(LARGE 可能已经先失败并上报过 Error):这里补一次
                        // Finished 把它从「失败」里摘掉,否则横幅会为一张明明已经显示的图催重试。
                        reportPageStatus(position, TaskStatus.Finished.INSTANCE);
                        return false;
                    }
                })
                .into(holder.baseBind.illustHd);
    }

    private void reportPageStatus(int position, @NonNull TaskStatus status) {
        if (pageStatusListener != null) {
            pageStatusListener.onStatusChanged(position, status);
        }
    }

    /**
     * 直接 Glide 读已下载的本地文件（content:// 或 file://），不走 LoadTask 网络下载。
     * 读失败（文件被移动/删除/无权限）就忘掉这页的本地映射、回退网络。observer 由
     * 上层 detachTaskObservers 统一清理，本路径不挂 LiveData observer，不会累积(#912)。
     */
    private void loadFromLocalFile(ViewHolder<RecyIllustDetailBinding> holder, int position, boolean changeSize, Uri localUri) {
        loadFromLocalFile(holder, position, changeSize, localUri, false);
    }

    private boolean isBoundLocalPage(ViewHolder<RecyIllustDetailBinding> holder, int position, Uri uri) {
        return !released && boundBindings.get(position) == holder.baseBind
                && uri.equals(boundLocalPageUris.get(holder.baseBind));
    }

    private void loadFromLocalFile(ViewHolder<RecyIllustDetailBinding> holder, int position, boolean changeSize, Uri localUri, boolean isRetry) {
        cancelPendingBaseClear(holder.baseBind);
        boolean isLoadOriginalImage = wantsOriginal(position);
        final String imageUrl = IllustDownload.getUrl(allIllust, position,
                isLoadOriginalImage ? Params.IMAGE_RESOLUTION_ORIGINAL : Params.IMAGE_RESOLUTION_LARGE);
        // 与网络路径一致地打 tag，让后续 stale 回调判定、reload 重试逻辑共用一套。
        holder.baseBind.illust.setTag(R.id.tag_image_url, imageUrl);
        holder.baseBind.reload.setVisibility(View.GONE);
        holder.baseBind.progressLayout.donutProgress.setVisibility(View.GONE);
        holder.baseBind.reload.setOnClickListener(v -> loadIllust(holder, position, changeSize));

        RequestManager requestManager = fragmentRequestManager != null ? fragmentRequestManager : Glide.with(mContext);
        // 与 renderBase 同一口径(#963):首显 crossFade 淡入(硬盘直读等待期间眼睛已适应暗底,
        // 硬切最刺眼的正是本路径),回收重绑 dontAnimate 直接贴图不从灰底淡入。
        boolean firstShow = !shownPages.contains(position);
        RequestBuilder<Bitmap> request = configureDetailRequest(
                requestManager.asBitmap().load(localUri),
                position,
                holder.baseBind,
                holder.baseBind.illust,
                /*localSource=*/true);
        request = firstShow
                ? request.transition(BitmapTransitionOptions.withCrossFade())
                : request.dontAnimate();
        request
                .listener(new RequestListener<Bitmap>() {
                    @Override
                    public boolean onLoadFailed(@Nullable GlideException e, Object model, Target<Bitmap> target, boolean isFirstResource) {
                        if (!isBoundLocalPage(holder, position, localUri)) return false;
                        if (!isRetry && snapshotId == null) {
                            Timber.w(e, "[IllustAdapter] local file load FAIL pos=%d, try ECC repair: %s", position, localUri);
                            LOCAL_SCAN_EXECUTOR.execute(() -> {
                                Context ctx = mContext != null ? mContext : Shaft.getContext();
                                boolean healed = ImageIntegrityValidator.repairUriIfPossible(ctx, localUri);
                                holder.baseBind.illust.post(() -> {
                                    if (released || mFragment == null || mFragment.getView() == null) return;
                                    if (!isBoundLocalPage(holder, position, localUri)) return;
                                    if (healed) {
                                        Timber.i("[IllustAdapter] local file ECC healed, retry loading pos=%d", position);
                                        loadFromLocalFile(holder, position, changeSize, localUri, true);
                                    } else {
                                        Timber.w("[IllustAdapter] local file ECC unrepairable pos=%d, fall back to network", position);
                                        localPageUris.remove(position);
                                        loadIllust(holder, position, changeSize);
                                    }
                                });
                            });
                            return true;
                        }
                        Timber.w(e, "[IllustAdapter] local file load FAIL after ECC retry pos=%d, fall back to network", position);
                        localPageUris.remove(position);
                        // Glide forbids starting/clearing a load from inside a Target/RequestListener
                        // callback. loadFromNetwork() observes the per-URL task's *sticky* result
                        // LiveData, which can dispatch synchronously and call Glide.into() — that
                        // clears this very request while it's still in onLoadFailed and throws
                        // "You can't start or clear loads in ... callbacks". Defer to the next main-
                        // loop tick so this callback unwinds first.
                        holder.baseBind.illust.post(() -> {
                            // By the next tick the fragment's view may be gone (user navigated
                            // away). loadFromNetwork() reads mFragment.getViewLifecycleOwner(),
                            // which throws once getView()==null (after onDestroyView). Bail first.
                            if (mFragment == null || mFragment.getView() == null) return;
                            if (!isBoundLocalPage(holder, position, localUri)) return;
                            loadIllust(holder, position, changeSize);
                        });
                        return true; // 已接管，网络路径会重新填图
                    }

                    @Override
                    public boolean onResourceReady(Bitmap resource, Object model, Target<Bitmap> target, DataSource dataSource, boolean isFirstResource) {
                        if (!isBoundLocalPage(holder, position, localUri)) return false;
                        Timber.d("[IllustAdapter] local OK pos=%d, %dx%d, cfg=%s, ds=%s",
                                position, resource.getWidth(), resource.getHeight(), resource.getConfig(), dataSource.name());
                        shownPages.add(position);
                        holder.baseBind.reload.setVisibility(View.GONE);
                        holder.baseBind.progressLayout.donutProgress.setVisibility(View.GONE);
                        reportPageStatus(position, TaskStatus.Finished.INSTANCE);
                        rememberDecodedRatio(holder, position, changeSize, resource);
                        if (position == 0 && snapshotId == null) {
                            ZoomImagePreloader.warmUri(mContext, localUri);
                        }
                        return false;
                    }
                })
                .into(holder.baseBind.illust);
    }
}
