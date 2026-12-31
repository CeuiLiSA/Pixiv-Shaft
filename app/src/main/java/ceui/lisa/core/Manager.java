package ceui.lisa.core;


import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import ceui.pixiv.events.AppEventBus;

import com.google.gson.Gson;
import com.google.gson.JsonDeserializer;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import ceui.lisa.BuildConfig;
import ceui.lisa.R;
import ceui.lisa.activities.Shaft;
import ceui.lisa.database.AppDatabase;
import ceui.lisa.database.DownloadDao;
import ceui.lisa.database.DownloadEntity;
import ceui.lisa.database.DownloadingEntity;
import ceui.lisa.download.DownloadFileFactory;
import ceui.lisa.download.DownloadProgress;
import ceui.lisa.download.MediaStoreUtil;
import ceui.lisa.helper.Android10DownloadFactory22;
import ceui.lisa.helper.SAFactory;
import ceui.lisa.interfaces.Callback;
import ceui.lisa.model.Holder;
import ceui.lisa.utils.Common;
import ceui.lisa.utils.Dev;
import ceui.lisa.utils.DownloadLimitTypeUtil;
import ceui.lisa.utils.Params;
import ceui.lisa.utils.PixivOperate;
import ceui.pixiv.download.DownloadsRegistry;
import ceui.pixiv.api.model.Illust;
import ceui.pixiv.download.RecordedPageProbe;
import ceui.pixiv.download.StageStore;
import ceui.pixiv.download.StorageSpaceGuard;
import ceui.pixiv.download.aria2.Aria2Dispatcher;
import ceui.pixiv.download.toast.DownloadToastKind;
import ceui.pixiv.download.toast.DownloadToasts;
import ceui.pixiv.imageloader.ImageLoaderV3;
import ceui.pixiv.progress.ProgressTracker;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.ByteString;
import timber.log.Timber;

public class Manager {

    private final Context mContext = Shaft.getContext();
    /**
     * 下载列表。用 {@link CopyOnWriteArrayList}：写入（add/remove/clear）仍走
     * {@code synchronized (this)} 保证复合操作原子（去重 + add），但任何线程的遍历
     * （{@link #activeCount}/{@link #getFirstReady}/外部 {@link #getContent()}/
     * {@link #contentSnapshot()}）天然拿到一致快照，不会再撞
     * ConcurrentModificationException。列表规模是「进行中的 page 数」量级，
     * 写时拷贝的代价可忽略。
     */
    private List<DownloadItem> content = new CopyOnWriteArrayList<>();
    /**
     * 下载 IO 线程池（替代原先的 RxJava {@code Schedulers.io()}）：无界缓存池，空闲线程 60s
     * 回收，线程名 {@code shaft-dl-io-N}。restore / addTask 的 DB 写、传输 Body、传输完成后的
     * DB + finishWrite 收尾全在这里跑；UI mutation 一律 {@link #MAIN} post 回主线程。
     */
    private static final ExecutorService IO = Executors.newCachedThreadPool(new ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger(1);

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "shaft-dl-io-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    });
    /**
     * 专用于 {@code illust_downloading_table} 持久化的单线程队列。
     * 保证 {@link #safeAdd} / {@link #addTasks} / {@link #complete} / {@link #clearOne} /
     * {@link #clearAll} 全部离主线程且按 FIFO 顺序落库，避免主线程 {@code deleteAllDownloading}
     * 在 SQLite 写事务/incrVacuum 上触发 ANR，也避免并发 insert/delete 乱序复活已删任务。
     */
    private static final ExecutorService DB_IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shaft-dl-db");
        t.setDaemon(true);
        return t;
    });
    /**
     * 主线程投递（替代 {@code AndroidSchedulers.mainThread().scheduleDirect}）。永远 post、
     * 从不同步执行——哪怕当前已在主线程——保持 Rx 的排队语义（多处逻辑依赖"content.remove
     * 先入队、广播第二个 Runnable"这种 FIFO 顺序）。
     */
    private static final class MainHolder {
        // 惰性：JVM 单测里 Looper 未 mock，Manager 的静态工具方法（openStageStream 等）不能因此初始化失败。
        static final Handler MAIN = new Handler(Looper.getMainLooper());
    }

    private static void postMain(Runnable r) {
        MainHolder.MAIN.post(r);
    }
    /**
     * 多任务并发下载的运行句柄表（key = item.uuid），值是 {@link DownloadTask}（替代 Rx
     * {@code Disposable}）。旧设计是单一 handle（串行），现在支持 1-16 并发：每个正在传的
     * page 各占一个 entry。stopOne(uuid) 只 cancel 那一个；stopAll() cancel 全部。
     */
    private final Map<String, DownloadTask> handles = new ConcurrentHashMap<>();
    /**
     * 实例级限速主机短期记忆：某图源/镜像站一旦通过低速换连接实证存在按连接限速，
     * 短期内后续下载与分片直接建立全新连接，避免从共享连接池继承已耗尽突发额度的旧连接。
     */
    private final ceui.pixiv.download.HostThrottleMemory hostThrottleMemory =
            new ceui.pixiv.download.HostThrottleMemory();
    /**
     * 正在写的 stage key（= sha256(url)）集合。断点续传把 {@code .part} 按 url 命名，
     * url-key 不像 uuid 那样天然唯一（同一张图可能被重复入队），必须挡住两个传输
     * 同时 append 同一个 {@code .part}。{@code startDownloadChain} 抢占，onFinally 释放。
     */
    private final java.util.Set<String> activeStageKeys = ConcurrentHashMap.newKeySet();
    /**
     * "已经置 DOWNLOADING、但 [handles] 还没登记"的派发。暂停后立即恢复仍用同一 uuid，
     * 因此每次派发都要有独立的身份，旧的文件准备结果不能启动或终结新任务。
     *
     * {@link #pumpAvailableSlots} 里 {@code setState(DOWNLOADING)} 是同步的，而句柄要绕
     * IO 线程 + 主线程一跳才落到 [handles]（实测 19–161ms）。这段窗口里
     * {@link #resurrectIfStranded} 只看 [handles] 会把正在派发的 item 误判成 stranded
     * → 翻 INIT → 再派发一次 → 同 uuid 两条传输抢同一个 stage 文件 / targetUri。
     *
     * 生命周期：
     *   - {@link #pumpAvailableSlots} 置 DOWNLOADING 时登记；
     *   - 句柄登记（{@link #registerHandle}）时 remove —— 窗口到此为止；
     *   - 任务终结（{@link #complete}）时 remove —— 覆盖"派发失败、根本没建句柄"的路径；
     *   - {@link #stopAll()} 时整体 clear —— 停止后所有 item 都 paused，不参与误判。
     */
    private final Map<String, PendingDispatch> dispatching = new ConcurrentHashMap<>();

    final class PendingDispatch {
        private final String uuid;

        PendingDispatch(DownloadItem item) {
            uuid = item.getUuid();
            dispatching.put(uuid, this);
        }

        boolean isCurrent() {
            return dispatching.get(uuid) == this;
        }

        void post(Runnable action) {
            postMain(() -> {
                // 与暂停互斥，检查通过后到句柄登记前不能再出现无人负责的窗口。
                synchronized (Manager.this) {
                    if (isCurrent()) action.run();
                }
            });
        }
    }
    private boolean isRunning = false;
    /**
     * 全局泵关着（[isRunning] == false）时，用户在详情页 FAB 点名放行的作品 id（{@link #startIllust}）。
     *
     * 泵关着 = 「仅通过 Wi-Fi 下载」在蜂窝上（入列未自动启动 / {@link #parkForNetwork} 熄火）、
     * 模式 2、冷启动恢复：content 里其它作品的 INIT 项也都没暂停，只是没人 pump。这时若直接
     * {@code isRunning = true; pumpAvailableSlots()}，getFirstReady 会按 content 顺序先挑走
     * **别的**等待项，且每条完成后的 onFinally 再 pump 一轮 —— 整队都在蜂窝上跑起来。
     * 放进这里的作品单独享有派发资格，跑完（没有待派发 / 在传的页）由 pump 收回。
     */
    private final java.util.Set<Long> releasedIllusts = ConcurrentHashMap.newKeySet();

    /** 登记传输句柄，同时把 uuid 从 [dispatching] 摘掉（"正在派发"窗口到此为止）。 */
    private void registerHandle(String uuid, DownloadTask d) {
        handles.put(uuid, d);
        dispatching.remove(uuid);
    }

    /**
     * 下载专用 OkHttpClient —— **强制 HTTP/1.1**。
     *
     * 全局 {@code Shaft.getOkHttpClient()} 在非直连模式下默认 [H2, H1.1]，pixiv CDN
     * 选 H2 后所有并发下载流复用一条 TCP 连接 + H2 多路复用，**服务器端 stream
     * priority 严格串行**：stream 1 的 body 推完才发 stream 2/3 的 response headers，
     * `client.newCall(req).execute()` 在 2/3 上分别卡到 600ms+ / 几秒（实测 4.4s），
     * 用户视角"3 个 item 都标 DOWNLOADING 但只有第一个进度在跳"。
     *
     * 改用 H1.1：每个 sync 请求拿独立 TCP 连接（OkHttp ConnectionPool 默认
     * maxIdleConnections=5 够 5 并发用），各自独立 flow control，真正并行。
     *
     * `newBuilder()` 继承全局 client 的 DNS / SSL 等配置，移除图片显示用的 URL 进度
     * 拦截器：Manager 自己在 pumpBytes 上报进度，不能再把独立请求的进度混进显示任务。
     */
    private static final class CachedDownloadClient {
        final OkHttpClient base;
        final OkHttpClient client;

        CachedDownloadClient(OkHttpClient base, OkHttpClient client) {
            this.base = base;
            this.client = client;
        }
    }

    private volatile OkHttpClient mDownloadOkHttpClient;
    private volatile CachedDownloadClient mCachedDownloadClient;

    private OkHttpClient getDownloadOkHttpClient() {
        OkHttpClient injected = mDownloadOkHttpClient;
        CachedDownloadClient cached = mCachedDownloadClient;
        if (injected == null || cached == null || cached.client != injected) {
            return resolveDownloadOkHttpClient();
        }
        Shaft shaft = (Shaft) Shaft.getContext();
        OkHttpClient base = shaft.getImageLoadingOkHttpClient();
        if (cached.base == base) return cached.client;
        return resolveDownloadOkHttpClient();
    }

    private synchronized OkHttpClient resolveDownloadOkHttpClient() {
        OkHttpClient injected = mDownloadOkHttpClient;
        CachedDownloadClient cached = mCachedDownloadClient;
        // 单测可能通过反射直接注入 mDownloadOkHttpClient，未走 mCachedDownloadClient 时保留注入值。
        if (injected != null && (cached == null || cached.client != injected)) {
            return injected;
        }
        Shaft shaft = (Shaft) Shaft.getContext();
        OkHttpClient base = shaft.getImageLoadingOkHttpClient();
        if (cached != null && cached.base == base) {
            return cached.client;
        }
        cached = new CachedDownloadClient(
                base, buildDownloadOkHttpClient(base, shaft.getDownloadProgress()));
        mCachedDownloadClient = cached;
        mDownloadOkHttpClient = cached.client;
        return cached.client;
    }

    /**
     * 下载 client 的读超时（毫秒）—— 断流文案「已断流N/10s」的分母。
     *
     * 读超时来自全局 {@code Shaft.getOkHttpClient()}（{@code getImageLoadingOkHttpClient()} 与
     * {@code buildDownloadOkHttpClient()} 均不改变读超时）。未初始化下载 client 时直接读基础
     * client，避免 UI 主线程在 {@code ActiveListV3Fragment.onViewCreated} 里顺带触发 Cronet
     * 图片引擎初始化。
     */
    @SuppressWarnings("deprecation")
    public long getDownloadReadTimeoutMillis() {
        OkHttpClient cached = mDownloadOkHttpClient;
        if (cached != null) return cached.readTimeoutMillis();
        return ((Shaft) Shaft.getContext()).getOkHttpClient().readTimeoutMillis();
    }

    /**
     * 这次失败该不该「读超时静默重连一次」。
     *
     * 三条同时满足才重连：
     *   1. 原因是**读超时**（对端沉默），不是别的错 —— 见
     *      {@code NetworkFailureClassifier.isReadTimeoutFailure}；
     *   2. 用户把阈值**调小过**（当前值 ≠ 该模式默认值）。停在默认时读超时照旧算失败、行为与历史
     *      一致；只有主动调小的人是在用「更早断流」换「更快重连」，这一下读超时对他才是预期内的；
     *   3. 这条 item 还没用过这次额度（每条只给一次，避免对端真挂了时无限重连）。
     *
     * 副作用：判定通过时会把额度标记为已用，所以调用点只需看返回值。
     */
    private boolean shouldSilentlyRetryAfterReadTimeout(DownloadItem item, Throwable error) {
        if (item.isReadTimeoutRetryUsed()) return false;
        if (!ceui.lisa.http.NetworkFailureClassifierKt.isReadTimeoutFailure(error)) return false;
        if (Shaft.sSettings == null || !Shaft.sSettings.isImageReadTimeoutLowered()) return false;
        item.setReadTimeoutRetryUsed(true);
        return true;
    }

    static OkHttpClient buildDownloadOkHttpClient(OkHttpClient base, ProgressTracker displayProgress) {
        OkHttpClient.Builder builder = base.newBuilder()
                .protocols(java.util.Collections.singletonList(okhttp3.Protocol.HTTP_1_1));
        builder.networkInterceptors().remove(displayProgress.getInterceptor());
        return builder.build();
    }

    private Manager() {
        uuid = "";
        currentIllustID = 0;
    }

    /**
     * 后台分批读取全部未完成任务，不裁剪持久化队列。Cursor 每次只取一条 JSON，
     * 同作品多 P 共用一个 Illust，避免整库 JSON 和重复作品对象同时驻留内存。
     */
    private static final int RESTORE_BATCH_SIZE = 20;
    private boolean restoreStarted;
    private int restoreGeneration;
    // Guarded by this. Keep URLs even if their live tasks finish/get deleted during recovery.
    private java.util.Set<String> restoreLiveUrls;

    // 字节级限速已彻底删除（debug 调试可视化的 500KB/s 节流）。
    // 唯一保留的是 BulkObjectFetcher.RATE_LIMIT_MS（页间 API 间隔，防 pixiv 429）。

    public synchronized void restore() {
        if (restoreStarted) return;
        restoreStarted = true;
        final int generation = restoreGeneration;
        restoreLiveUrls = content.stream().map(DownloadItem::getUrl).collect(Collectors.toSet());
        IO.execute(() -> {
            boolean failed = false;
            try {
                List<DownloadItem> restored = readRestoredDownloads(
                        AppDatabase.getAppDatabase(mContext).downloadDao(), Shaft.sGson);
                if (restored.isEmpty()) return;
                synchronized (this) {
                    if (generation != restoreGeneration) return; // User cleared the queue.
                    restored.removeIf(item -> restoreLiveUrls.contains(item.getUrl()));
                    if (DownloadLimitTypeUtil.enqueueAsPaused()) {
                        // 「不自动下载」恢复出来的项同样没有自动唤醒源，与入列口径一致地呈现为
                        // 用户暂停；仅 Wi-Fi 的网络等待仍是 INIT（回 Wi-Fi 会唤醒）。
                        for (DownloadItem item : restored) {
                            item.setPaused(true);
                        }
                    }
                    restored.addAll(content); // Preserve work added while recovery was running.
                    content = new CopyOnWriteArrayList<>(restored);
                }
                ManagerReactive.invalidate();
                postMain(() ->
                        DownloadToasts.show(DownloadToastKind.RECORD_RESTORED, "下载记录恢复成功"));
            } catch (Throwable t) {
                failed = true;
                Common.showLog("Manager restore failed: " + t.getMessage());
            } finally {
                synchronized (this) {
                    if (generation == restoreGeneration) {
                        restoreLiveUrls = null;
                        if (failed) restoreStarted = false;
                    }
                }
            }
        });
    }

    static List<DownloadItem> readRestoredDownloads(DownloadDao dao, Gson gson) {
        // Match the complete metadata, not just the ID: an artwork may have been edited
        // between two downloads, with different pages or naming-template inputs.
        // Retain a compact digest rather than every artwork's additional JSON object tree.
        Map<ByteString, Illust> artworks = new HashMap<>();
        Gson restoringGson = gson.newBuilder().registerTypeAdapter(Illust.class,
                (JsonDeserializer<Illust>) (json, type, context) ->
                        artworks.computeIfAbsent(ByteString.encodeUtf8(json.toString()).sha256(),
                                key -> gson.fromJson(json, Illust.class))).create();
        List<DownloadItem> restored = new ArrayList<>();
        long after = 0;
        long through = dao.getDownloadingHighWaterMark();
        while (true) {
            try (Cursor cursor = dao.getDownloadingBatch(after, through, RESTORE_BATCH_SIZE)) {
                if (!cursor.moveToFirst()) return restored;
                do {
                    after = cursor.getLong(0);
                    try {
                        DownloadItem item = restoringGson.fromJson(cursor.getString(1), DownloadItem.class);
                        if (item != null && item.getIllust() != null) {
                            // 冷启动一律按 INIT 恢复。state 是"本次会话里跑到哪一步"的临时
                            // 产物，序列化它没有意义：落库那一刻它正被 pump 改成 DOWNLOADING
                            // 与否，取决于 persist 和 pump 谁先跑，于是同一次崩溃、不同 run
                            // 恢复出来的状态可能不同，冷启动行为不可复现。
                            // 统一成 INIT 之后，pump 直接就能挑走，也不必再靠
                            // resurrectIfStranded 去猜哪些是"看着在跑、其实没有句柄"的残留。
                            item.setState(DownloadItem.DownloadState.INIT);
                            item.setPaused(false);
                            restored.add(item);
                        }
                    } catch (Exception e) {
                        Common.showLog("Manager restore parse error: " + e.getMessage());
                    }
                } while (cursor.moveToNext());
            }
        }
    }

    public static Manager get() {
        return Manager.SingletonHolder.INSTANCE;
    }

    /** GA4 下载失败埋点（按页、带进程级配额，见 Analytics）。 */
    private static ceui.pixiv.analytics.Analytics analytics() {
        return ceui.pixiv.services.ServiceProviderKt.appServices(Shaft.getContext()).getAnalytics();
    }

    private static class SingletonHolder {
        private static final Manager INSTANCE = new Manager();
    }

    /**
     * 直接下载入列（详情页下载按钮 / 收藏后自动下载 / 单页下载）与批量队列补页共用入口。
     *
     * 是否立即开始由 {@link DownloadLimitTypeUtil#startTaskWhenCreate()} 决定；
     * 「不自动下载」时入列即置暂停态（{@link DownloadLimitTypeUtil#enqueueAsPaused()}）——
     * 等待态只属于「仅通过 Wi-Fi 下载」的网络暂缓。批量队列补页（silent）刻意不套这条：
     * 补页只发生在用户点了队列的「继续 / 重试失败」之后，那次点击本身就是手动启动；若这批页
     * 被置 paused，getFirstReady 永远挑不到它们 → 90s 停滞检测 → clearOne → 重拉，假失败循环。
     */
    public void addTask(DownloadItem bean) {
        // 纵深防御:null item 会在 safeAdd 里 null.getUuid() NPE(见 gif 走 buildDownloadItem
        // 返 null 的历史坑)。调用方本应先过滤,这里再兜一层,任何 null 直接忽略不崩。
        if (bean == null) {
            return;
        }
        synchronized (this) {
            if (content == null) {
                content = new CopyOnWriteArrayList<>();
            }

            boolean isTaskExist = false;
            for (DownloadItem item : content) {
                if (item.isSame(bean)) {
                    isTaskExist = true;
                }
            }

            if (!isTaskExist) {
                if (!bean.isSilent() && DownloadLimitTypeUtil.enqueueAsPaused()) {
                    bean.setPaused(true);
                }
                // content.add 必须同步(safeAdd 内)：triggerPump 的 getFirstReady 和
                // QueueDownloadManager.fillSlots 的 footprint 都靠 content 立刻变长。
                // 但 addTask 跑在主线程(详情页下载按钮),DownloadingEntity 的
                // Gson(~80KB)+Room insert 若同步执行,会卡在被并发
                // hasDownloadRecordByIllustId LIKE 全表扫描占满的 SQLite 连接池上 →
                // 主线程 ANR。故 safeAdd 内部只保证 add 同步、持久化挪后台。
                safeAdd(bean);
            }
            if(DownloadLimitTypeUtil.startTaskWhenCreate()){
                // 见 triggerPump 的 javadoc —— addTask 是连续调用 hot path
                // （fillSlots 一轮要 addTask N 次），绝不能走 startAll。
                triggerPump();
            }
        }
        ManagerReactive.invalidate();
    }

    /**
     * 给 [ManagerReactive.contentFlow] 用：返回 [content] 当前的浅拷贝快照。
     * synchronized 跟 addTask / safeAdd / clearAll 等写入路径互斥，避免拷贝
     * 时撞上 ConcurrentModificationException。
     */
    public List<DownloadItem> contentSnapshot() {
        synchronized (this) {
            return new ArrayList<>(content);
        }
    }

    /**
     * content.add 同步返回，DownloadingEntity 的持久化(Gson 序列化 + Room insert)丢后台。
     *
     * <p>唯一调用方 {@link #addTask} 在**主线程持锁**时调用：同步写 Room 会卡在被并发
     * hasDownloadRecordByIllustId LIKE 全表扫描占满的 SQLite 连接池上 → 主线程 ANR，
     * 而且持锁期间所有 {@link #contentSnapshot()} 都得排队。批量版 {@link #addTasks}
     * 不走这里——它自己在锁外整批持久化，避免每条 fan-out 一个 IO 任务。
     */
    private void safeAdd(DownloadItem item) {
        Common.showLog("Manager safeAdd " + item.getUuid());
        content.add(item);
        if (restoreLiveUrls != null) restoreLiveUrls.add(item.getUrl());
        final DownloadItem toPersist = item;
        DB_IO.execute(() -> {
            try {
                persistDownloading(toPersist);
            } catch (Throwable t) {
                Common.showLog("safeAdd persistDownloading failed: " + t.getMessage());
            }
        });
    }

    /**
     * 写 illust_downloading_table 的崩溃恢复记录 —— 只有 restore() 冷启动时读回,
     * 用来续未完成的下载。Gson(~80KB) + Room insert 都是重 IO,绝不能在主线程跑。
     */
    private void persistDownloading(DownloadItem item) {
        DownloadingEntity entity = new DownloadingEntity();
        entity.setFileName(item.getName());
        entity.setUuid(item.getUuid());
        entity.setTaskGson(Shaft.sGson.toJson(item));
        AppDatabase.getAppDatabase(Shaft.getContext()).downloadDao().insertDownloading(entity);
    }

    /**
     * 标记任务完成。可在任意线程调用。
     * 注意：content 列表修改不在此方法中，由调用方在主线程统一处理。
     */
    private void complete(DownloadItem item, boolean isDownloadSuccess) {
        // 任务有了终态，"正在派发"窗口随之关闭。派发中途失败（工厂建不出、命中跳过、
        // 空间不足等）根本没建句柄，靠这一行把 uuid 从 dispatching 摘掉，否则它会一直
        // 留在集合里，让这条 item 之后再也无法被 resurrectIfStranded 复位。
        dispatching.remove(item.getUuid());
        if (isDownloadSuccess) {
            item.setState(DownloadItem.DownloadState.SUCCESS);
            setCallback(uuid, null);

            final String fileName = item.getName() != null ? item.getName() : "";
            final String itemUuid = item.getUuid();
            final Context dbCtx = mContext;
            DB_IO.execute(() -> {
                try {
                    DownloadingEntity entity = new DownloadingEntity();
                    entity.setFileName(fileName);
                    entity.setUuid(itemUuid);
                    AppDatabase.getAppDatabase(dbCtx).downloadDao().deleteDownloading(entity);
                } catch (Throwable t) {
                    Common.showLog("complete deleteDownloading failed: " + t.getMessage());
                }
            });
        } else {
            item.setNonius(0);
            item.setState(DownloadItem.DownloadState.FAILED);
        }
        ManagerReactive.invalidate();
    }

    public void addTasks(List<DownloadItem> list) {
        if (Common.isEmpty(list)) return;

        // Gson 序列化 + DB INSERT 是重操作（172P 场景需序列化 ~13MB JSON + 172 次 INSERT），
        // 必须在后台线程执行，否则主线程卡死。
        IO.execute(() -> {
            long t0 = System.nanoTime();
            // 持久化**必须留在临界区外**：锁住的这段时间里，任何线程的 contentSnapshot()
            // 都得排队等——包括详情页 FAB 在主线程读队列那一下。把 172 次
            // Gson(~80KB)+Room insert 关在锁里，等于让主线程陪着这整批 IO 一起卡（ANR）。
            // 临界区只保留「去重 + content.add」这点纯内存操作，其余挪出去。
            List<DownloadItem> accepted = new ArrayList<>(list.size());
            boolean isPausedMode = DownloadLimitTypeUtil.enqueueAsPaused();
            synchronized (this) {
                if (content == null) {
                    content = new CopyOnWriteArrayList<>();
                }
                // 批量构建一个 HashSet 做 O(1) 去重，避免 O(n^2) 逐项扫描
                Set<String> existingUrls = new HashSet<>();
                for (DownloadItem existing : content) {
                    existingUrls.add(existing.getUrl());
                }
                for (DownloadItem item : list) {
                    // 与 addTask 对齐:跳过 null item(gif 走 buildDownloadItem 返 null 的历史坑),
                    // 否则 item.getUrl() 直接 NPE。调用方本应先过滤,这里兜底。
                    if (item != null && !existingUrls.contains(item.getUrl())) {
                        if (isPausedMode && !item.isSilent()) {
                            // 「不自动下载」入列即暂停态（等待态只属于仅 Wi-Fi 的网络暂缓）。
                            item.setPaused(true);
                        }
                        // content.add 必须同步:triggerPump 的 getFirstReady 靠 content 立刻变长。
                        content.add(item);
                        if (restoreLiveUrls != null) restoreLiveUrls.add(item.getUrl());
                        existingUrls.add(item.getUrl());
                        accepted.add(item);
                    }
                }
            }
            // 崩溃恢复记录:排进单线程 DB_IO 与 clearOne/clearAll 串行落盘，不与删除乱序，
            // 也不阻塞主线程或后续入队。
            if (!accepted.isEmpty()) {
                DB_IO.execute(() -> {
                    for (DownloadItem item : accepted) {
                        try {
                            persistDownloading(item);
                        } catch (Throwable t) {
                            Common.showLog("addTasks persistDownloading failed: " + t.getMessage());
                        }
                    }
                });
            }
            long totalMs = (System.nanoTime() - t0) / 1_000_000;
            Common.showLog("[PERF] addTasks total=" + list.size()
                    + " items, totalMs=" + totalMs);
            // batch 完一次 invalidate 即可（DROP_OLDEST 保证多次 tryEmit 自动合并，
            // 但仍是最佳实践：每个语义批次 emit 一次而不是每条 safeAdd 都 emit）
            ManagerReactive.invalidate();
            postMain(() -> {
                if (DownloadLimitTypeUtil.startTaskWhenCreate()) {
                    triggerPump();
                }
            });
        });
    }

    public void startAll() {
        Common.showLog("[DL-RACE] startAll (用户态 resume / 冷启动残留路径，走 resurrect)");
        // 用 snapshot 迭代：item.setPaused/state 是各自字段写入,跟 content 结构无关;
        // 直接 for-each live content 跟并发的 addTasks/safeAdd/remove 抢 modCount,CME。
        for (DownloadItem item : contentSnapshot()) {
            if (item != null && !item.isFailed()) {
                item.setPaused(false);
                resurrectIfStranded(item);
            }
        }
        isRunning = true;
        // 之前 isRunning=true 时会 short-circuit return，假设单线程串行用 onFinally
        // 自动驱动下一条；并发模式下需要每次都 pumpAvailableSlots() 来填满空闲槽位。
        pumpAvailableSlots();
        ManagerReactive.invalidate();
    }

    /**
     * 内部 dispatch trigger —— 等价于 {@code isRunning = true; pumpAvailableSlots();}，
     * 但 **不走 startAll 的 [resurrectIfStranded] 循环**。
     *
     * 用于"刚 addTask 一批 / fillSlots 末尾想 trigger pump"等场景：这时 content 里
     * 可能有刚 [pumpAvailableSlots] 抢占式 setState(DOWNLOADING) 但 [startDownloadChain]
     * 里 [handles].put(uuid) 还在 IO → 主线程 异步排队中的 in-flight item。
     * 走 startAll 会让 resurrectIfStranded 看到"DOWNLOADING && !handles.containsKey"
     * 误判 stranded → setState(INIT) + setNonius(0) → pump 又把它当 INIT 挑出来再
     * dispatch 一次，导致：
     *   - 同 uuid 两条传输任务抢同一个 stage 文件 / targetUri（实测出过两次 read-start）
     *   - UI 进度一会儿前进一会儿回到 0% 闪烁
     *
     * 用户态 "全部继续" 按钮 / 冷启动 restore 后的残留清理仍然走 [startAll]——
     * 那些场景 handles 是干净的（stopAll dispose 完或进程刚启动）不会撞到 race。
     */
    public synchronized void triggerPump() {
        Common.showLog("[DL-RACE] triggerPump (addTask / QueueDownloadManager.didAdd 路径，无 resurrect)");
        isRunning = true;
        pumpAvailableSlots();
    }

    /**
     * 单卡「开始」：只把被点的那一条推下去，不顺带放行其它等待项。
     *
     * <p>与 {@link #startAll} / {@link #triggerPump} 的差别是**范围**：那两个是全局动作，
     * 会把 content 里所有 INIT 项一起放行；这里是用户对**这一条**的意志。
     *
     * <p>历史上这里是 {@code isRunning = true; pumpAvailableSlots();} —— 在「仅通过 Wi-Fi
     * 下载」切到蜂窝时（{@link #parkForNetwork} 把在传的翻回 INIT 且**不置 paused**），
     * {@link #pumpAvailableSlots} 的 {@link #getFirstReady} 会把所有等待项一起挑走：用户
     * 「只想先下其中一个」，结果连带数量 = maxConcurrentDownloads，且每条完成后的 onFinally
     * 再 pump 一轮继续带走剩下的 —— 整队都在蜂窝上跑起来。改前的 stopAll() 语义
     * （paused=true）恰好把兄弟项挡在 getFirstReady 之外，是 parkForNetwork 换掉暂停语义
     * 之后暴露出来的。
     *
     * <p>现在只有全局泵本来就开着（模式 0 / 模式 1 且在 Wi-Fi —— 自动路径本来就该填满
     * 槽位）才顺带 pump；泵关着（{@link #parkForNetwork} 熄火、冷启动恢复、模式 2 入列）
     * 时一条都不带。口径见 {@link #fanOutOthersOnStartOne(boolean)}。
     *
     * <p>取舍：泵开着且槽位已满时，被点的那一条会立刻起（可能瞬时
     * maxConcurrentDownloads+1）—— 用户手动点的那一条优先于自动并发上限；自动路径
     * （pump）的并发上限不变。
     */
    public void startOne(String uuid) {
        DownloadItem target = null;
        for (DownloadItem downloadItem : contentSnapshot()) {
            if (downloadItem != null && downloadItem.getUuid().equals(uuid)) {
                downloadItem.setPaused(false);
                resurrectIfStranded(downloadItem);
                target = downloadItem;
                break;
            }
        }
        if (target == null) {
            // 目标已经不在了（被 clearOne / 清空全部拿掉）：什么都不做，尤其不能顺手
            // pump 把别的等待项带起来。
            ManagerReactive.invalidate();
            return;
        }
        Common.showLog("已开始 " + uuid);

        // 只派发这一条 —— 与 pumpAvailableSlots 共用同一段派发逻辑，并在同一把锁里做
        // 「state 检查 + 置 DOWNLOADING + 登记 dispatching」，避免和并发的 pump /
        // onFinally 抢同一条（同 pumpAvailableSlots 的 synchronized 理由）。
        synchronized (this) {
            if (target.getState() == DownloadItem.DownloadState.INIT && !target.isPaused()) {
                dispatchOne(target);
            }
        }

        // 泵本来就开着才顺带填满其它槽位；泵关着时保持关着 —— 这次放行只覆盖这一条。
        if (fanOutOthersOnStartOne(isRunning)) {
            pumpAvailableSlots();
        }
        ManagerReactive.invalidate();
    }

    /**
     * 单卡「开始」要不要顺带让全局泵填满其它等待项。纯函数，便于单测钉住口径。
     *
     * <p>只有全局泵本来就开着才顺带：模式 0 / 模式 1 且在 Wi-Fi 时，自动路径本来就该把
     * 并发槽位填满，单卡开始只是其中一次触发。泵关着（仅 Wi-Fi 在蜂窝上被
     * {@link #parkForNetwork} 熄火、冷启动恢复、模式 2 入列）时返回 false —— 否则
     * 「只想先下一个」会变成「整队都下」。
     */
    static boolean fanOutOthersOnStartOne(boolean pumpRunning) {
        return pumpRunning;
    }

    /**
     * 恢复/启动指定作品的所有未完成下载条目（用于详情页 FAB 从暂停态就地继续）。
     *
     * @return 队列里是否有该作品的条目；false = 还没入列（异步入列尚未落地），什么都没做。
     */
    public boolean startIllust(long illustId) {
        boolean found = false;
        for (DownloadItem downloadItem : contentSnapshot()) {
            if (downloadItem != null && downloadItem.getIllust() != null && downloadItem.getIllust().getId() == illustId) {
                downloadItem.setPaused(false);
                resurrectIfStranded(downloadItem);
                found = true;
            }
        }

        if (found) {
            Common.showLog("已开始作品 " + illustId);
            synchronized (this) {
                // 泵开着（模式 0 / Wi-Fi 下）照常排队填槽；泵关着只放行这一个作品，见 [releasedIllusts]。
                if (!isRunning) releasedIllusts.add(illustId);
                pumpAvailableSlots();
            }
            ManagerReactive.invalidate();
        }
        return found;
    }

    /**
     * 该作品未暂停的等待页会不会被派发出去：全局泵开着，或用户在详情页单独放行过它
     * （[releasedIllusts]）。false = 只能等用户点继续（或回到 Wi-Fi 自动接续）。
     * 详情页 FAB 据此区分「排队中」和「等你点继续」。
     */
    public synchronized boolean willDispatch(long illustId) {
        return isRunning || releasedIllusts.contains(illustId);
    }

    /** 移除已完成页后，写记录和 EXIF 可能仍在阻塞下一次 pump。只保留已经放行的队列。 */
    public synchronized boolean hasForegroundWork() {
        for (DownloadItem item : content) {
            if (isForegroundPage(item)) return true;
        }
        return false;
    }

    private boolean isForegroundPage(DownloadItem item) {
        return item.getState() == DownloadItem.DownloadState.DOWNLOADING
                || isDispatchable(item, isRunning, releasedIllusts);
    }

    public synchronized List<DownloadItem> foregroundPages() {
        List<DownloadItem> pages = new ArrayList<>();
        for (DownloadItem item : content) {
            if (isForegroundPage(item)) pages.add(item);
        }
        return pages;
    }

    // 主线程移除已完成页时记账，取消、清空、失败均不算成功。批量页单列供整队暂停时手动放行。
    private long completedPages;
    private long completedBatchPages;

    public long getCompletedPages() {
        return completedPages;
    }

    public long getCompletedBatchPages() {
        return completedBatchPages;
    }

    private synchronized boolean removeCompletedPage(DownloadItem item) {
        if (!content.remove(item)) return false;
        if (item.isSilent()) completedBatchPages++;
        else completedPages++;
        return true;
    }

    /**
     * 把"看似在跑但实际已经没有 disposable 在背后撑着"的 item 翻回 INIT，让
     * [pumpAvailableSlots] 重新挑选派发。两种来源：
     *
     *  1. **stopAll() 之后**：stopAll 把 paused=true、dispose 全部 handles，但
     *     **不动 state 字段**——getState() 在 paused=true 时直接返回 PAUSED，
     *     UI 也显示 PAUSED，没问题。但 startAll 的 paused=false 一翻，state 字段
     *     原值（DOWNLOADING）就暴露出来；这时 handles 已经空了，没人真在传。
     *     pumpAvailableSlots 的 activeCount() 把它们算进活跃数，getFirstReady 又
     *     只挑 INIT —— 槽位永远拉不到，下载彻底卡死（issue #873）。
     *
     * 冷启动 restore 带回的残留**不走这里**：readRestoredDownloads 已经把恢复出来的
     * item 状态统一归成 INIT（见那里的注释），恢复完就能直接被 pump 挑走，不需要先猜
     * 哪些"看着在跑、其实没有句柄"。
     *
     * FAILED 也一起翻 INIT，让 retry 自然走 pump 路径。
     *
     * 两类 item 绝不能动：
     *   - 真在跑的 page（[handles] 里有 uuid）；
     *   - 正在派发的 page（[dispatching] 里有 uuid）—— 它刚被置 DOWNLOADING，句柄还在
     *     IO → 主线程的路上；这时翻 INIT 会让 pump 再派发一次，同 uuid 两条传输抢同一个
     *     stage 文件 / targetUri（实测出过同 uuid 两次 read-start）。
     */
    private void resurrectIfStranded(DownloadItem item) {
        int s = item.getState();
        if (s == DownloadItem.DownloadState.FAILED) {
            // FAILED→INIT 是预期 retry 路径，常态会触发；DEBUG 级别看就行
            Common.showLog("[DL-RACE] resurrect FAILED→INIT uuid=" + item.getUuid()
                    + " nonius=" + item.getNonius());
            item.setState(DownloadItem.DownloadState.INIT);
            // 用户手动重试 = 一次全新的尝试：把「读超时静默重连」的额度也还给他。否则第二次重试
            // 再撞上读超时就直接失败了 —— 那条额度在上一次失败时已经被用掉。
            item.setReadTimeoutRetryUsed(false);
            return;
        }
        if (s == DownloadItem.DownloadState.DOWNLOADING
                && !handles.containsKey(item.getUuid())
                && !dispatching.containsKey(item.getUuid())) {
            // 只翻状态。**不再** setNonius(0) / setCurrentSize(0) —— 来这里的两种场景：
            //   - 用户 pause → resume：stage 文件仍在 cacheDir，下次 downloadOne 用
            //     stageFile.length() 做 Range 头续传，第一个 chunk 进度直接回到原值
            //     （比如 47%）。归零会让 UI 看到一瞬 "47% → 0% → 47%" 回弹（state
            //     翻 INIT 时 progress bar GONE 不可见，但 pumpAvailableSlots 立刻翻回
            //     DOWNLOADING，那一帧暴露的就是被归零的脏值，第一个 chunk callback
            //     才会更新成真实续传位置）。
            //   - 冷启动 restore 后 stranded：同理，stage 文件跨进程仍在。
            // 481b06e0 当初归零是想"UI 不留进度残影"，但 ActiveListV3Fragment 在 INIT
            // 状态 progress.visibility = GONE，根本不会显示残影；归零反而把脏值
            // 暴露在 re-dispatch 后那一帧。
            Common.showLog("[DL-RACE] resurrect DOWNLOADING→INIT uuid=" + item.getUuid()
                    + " nonius=" + item.getNonius() + " currentSize=" + item.getCurrentSize()
                    + " (preserving progress for stage-resume)");
            item.setState(DownloadItem.DownloadState.INIT);
        }
    }

    public synchronized void stopAll() {
        for (DownloadItem item : contentSnapshot()) {
            if (item != null && !item.isFailed()) {
                item.setPaused(true);
            }
        }
        isRunning = false;
        releasedIllusts.clear();
        // cancel 全部正在传输的下载（snapshot 防 CME）
        for (DownloadTask d : new ArrayList<>(handles.values())) {
            try { d.cancel(); } catch (Exception ignored) {}
        }
        handles.clear();
        // 停止后非 FAILED 的 item 都 paused（getState() 返回 PAUSED），不会再被误判成 stranded，
        // dispatching 里的残留也一并清掉，免得 resume 时把还没派发的 uuid 当成"在跑"。
        dispatching.clear();
        Common.showLog("[DL-RACE] stopAll (已经停止)");
        ManagerReactive.invalidate();
    }

    /**
     * 只对 FAILED 态的任务下发启动：把 FAILED 翻回 INIT，并触发 pumpAvailableSlots。
     * 其余非 FAILED 态（DOWNLOADING、INIT、PAUSED）的任务一律不碰。
     */
    public void retryAllFailed() {
        Common.showLog("[DL-RACE] retryAllFailed (只对 FAILED 态下发启动)");
        for (DownloadItem item : contentSnapshot()) {
            if (item != null && item.isFailed()) {
                item.setPaused(false);
                resurrectIfStranded(item);
            }
        }
        isRunning = true;
        pumpAvailableSlots();
        ManagerReactive.invalidate();
    }

    /**
     * 网络不可用时的「挂起」：把下载退回**等待态**，等网络恢复自动接续。
     *
     * 与 [stopAll] 的差别是语义，不是实现细节：
     *   - [stopAll] 是**用户暂停** —— 置 paused=true，之后必须用户手动「继续」；
     *   - 这里是**网络等待** —— 只取消在传的传输、把状态翻回 INIT，**不碰 paused**。
     *
     * 用于「仅通过 Wi-Fi 下载」离开 Wi-Fi 时（见 NetWorkStateReceiver）：用户设的是
     * 「只在 Wi-Fi 下下」，不是「暂停」。网络回来时 NetWorkStateReceiver 的
     * [triggerPump] 会把这些等待项自动接续 —— stage 文件仍在 cacheDir，走 Range 续传，
     * 不会从头重下（与 [resurrectIfStranded] 的续传口径一致，故也不 setNonius(0)）。
     *
     * 用户手动暂停过的项不动：paused=true 时 [DownloadItem.getState] 返回 PAUSED，
     * 天然被下面的判断跳过。
     *
     * 别把「不自动下载」也塞进这条路：它没有任何自动唤醒源（回到 Wi-Fi 也不会替它启动），
     * 入列时已按暂停态呈现（见 [DownloadLimitTypeUtil.enqueueAsPaused]），与本方法无关。
     */
    public synchronized void parkForNetwork() {
        // 先熄火再取消：cancel 触发的 onFinally 会调 pumpAvailableSlots，
        // isRunning=false 让那一轮直接 return，避免又派发出去。
        // 详情页单独放行的作品也一并收回：离开 Wi-Fi 后同样退回等待，要走流量需用户再点一次。
        isRunning = false;
        releasedIllusts.clear();
        dispatching.clear();
        for (DownloadTask d : new ArrayList<>(handles.values())) {
            try { d.cancel(); } catch (Exception ignored) {}
        }
        handles.clear();
        for (DownloadItem item : contentSnapshot()) {
            int s = item.getState();
            if (s == DownloadItem.DownloadState.DOWNLOADING || s == DownloadItem.DownloadState.INIT) {
                item.setState(DownloadItem.DownloadState.INIT);
            }
        }
        Common.showLog("[DL-NET] parkForNetwork: 下载退回等待态，等网络恢复后自动接续");
        ManagerReactive.invalidate();
    }

    public synchronized void stopOne(String uuid){
        PendingDispatch pending = dispatching.remove(uuid);
        for (DownloadItem item : contentSnapshot()) {
            if(item.getUuid().equals(uuid)){
                item.setPaused(true);
                Common.showLog("已暂停 " + uuid);
                break;
            }
        }
        DownloadTask d = handles.remove(uuid);
        if (d != null) {
            try { d.cancel(); } catch (Exception ignored) {}
        }
        // 尚未创建的句柄不会回调 onFinally，也要把空出来的槽位让给下一页。
        if (pending != null) postMain(this::pumpAvailableSlots);
        ManagerReactive.invalidate();
    }

    public void clearAll() {
        stopAll();
        synchronized (this) {
            restoreGeneration++;
            restoreLiveUrls = null;
            content.clear();
        }
        ManagerReactive.invalidate();
        final Context dbCtx = mContext;
        DB_IO.execute(() -> {
            try {
                AppDatabase.getAppDatabase(dbCtx).downloadDao().deleteAllDownloading();
            } catch (Throwable t) {
                Common.showLog("clearAll deleteAllDownloading failed: " + t.getMessage());
            }
        });
    }

    public void clearOne(String uuid) {
        stopOne(uuid);
        DownloadItem downloadItem;
        synchronized (this) {
            DownloadItem found = null;
            for (DownloadItem it : content) {
                if (it != null && uuid.equals(it.getUuid())) {
                    found = it;
                    break;
                }
            }
            if (found == null) return;
            content.remove(found);
            downloadItem = found;
        }
        ManagerReactive.invalidate();
        final String fileName = downloadItem.getName() != null ? downloadItem.getName() : "";
        final String itemUuid = downloadItem.getUuid();
        final Context dbCtx = mContext;
        DB_IO.execute(() -> {
            try {
                DownloadingEntity entity = new DownloadingEntity();
                entity.setFileName(fileName);
                entity.setUuid(itemUuid);
                AppDatabase.getAppDatabase(dbCtx).downloadDao().deleteDownloading(entity);
            } catch (Throwable t) {
                Common.showLog("clearOne deleteDownloading failed: " + t.getMessage());
            }
        });
    }

    /**
     * 每次有任务变化（startAll / 一条传输完成 / 用户改并发数）都调一次：把 INIT 队首
     * 拉出来，状态置 DOWNLOADING 后异步派发，直到正在传输的数量达到用户设置的
     * 并发数上限或没有 INIT 可用为止。
     *
     * synchronized 关键：state 检查 + 状态置 DOWNLOADING + 登记 [dispatching] 必须原子，
     * 否则两个 onFinally 同时回调可能挑到同一条 INIT 派发两次。
     *
     * public：用户改并发设置时希望"扩大槽位继续跑"但不希望像 startAll 那样
     * 把手动暂停的 item 也强制恢复 —— FragmentSettings 调这个。
     */
    public synchronized void pumpAvailableSlots() {
        if (!isRunning && releasedIllusts.isEmpty()) return;
        int max = ceui.pixiv.download.DownloadConcurrencyPolicy.effectiveConcurrency(
                Shaft.getContext(), Shaft.sSettings.getMaxConcurrentDownloads());

        int activeBefore = activeCount();
        int active = activeBefore;
        int dispatched = 0;
        while (active < max) {
            DownloadItem next = getFirstReady();
            if (next == null) break;
            dispatchOne(next);
            active++;
            dispatched++;
        }
        // 让用户能在 logcat 里直接核实"并发数设置真的生效"：
        //   [DL-PARALLEL] pump max=5 activeBefore=0 dispatched=5 activeAfter=5
        // → 一次 pump 起了 5 个并行；max 跟 Settings 里设的数字一致就是真在用。
        Common.showLog("[DL-PARALLEL] pump max=" + max
                + " activeBefore=" + activeBefore
                + " dispatched=" + dispatched
                + " activeAfter=" + active);

        if (active == 0 && getFirstReady() == null) {
            // 没活儿了
            isRunning = false;
            Common.showLog("Manager 已经全部下载完成");
        }
        // 单独放行的作品跑完（没有待派发 / 在传的页）就收回放行，下次再入列仍按泵的口径等待。
        if (!releasedIllusts.isEmpty()) {
            releasedIllusts.removeIf(id -> !hasPendingPage(id));
        }
        // dispatched > 0 说明刚刚把若干条 INIT 翻成 DOWNLOADING；invalidate 让
        // UI 立刻看到状态翻转（badge / 进度条）。哪怕 dispatched==0 也无所谓，
        // tryEmit 是 cheap idempotent 操作。
        ManagerReactive.invalidate();
    }

    /**
     * 派发一条 INIT 项：抢占式置 DOWNLOADING + 登记「正在派发」+ 异步起传输。
     *
     * <p><b>调用方必须持 {@code synchronized (this)}</b> —— 「state 检查 + 置 DOWNLOADING +
     * 登记 {@link #dispatching}」必须原子，否则两个 onFinally 同时回调可能挑到同一条 INIT
     * 派发两次（见 {@link #pumpAvailableSlots} 的注释）。
     *
     * <p>{@link #pumpAvailableSlots} 的补槽与 {@link #startOne} 的单条派发共用这一段，
     * 避免两套派发逻辑各自漂移（曾经 pump 里那 4 行就是单卡路径顺带放行整队的那把钥匙）。
     */
    private void dispatchOne(DownloadItem next) {
        // 抢占式置 DOWNLOADING：阻止下一次 pump 再挑到这条；progress callback
        // 进来再细化为带 nonius 的 DOWNLOADING（语义不变，只是同名状态）。
        next.setState(DownloadItem.DownloadState.DOWNLOADING);
        // 同一临界区内标记"正在派发"：句柄登记要绕 IO→主线程一跳才完成，这中间
        // resurrectIfStranded 不能把这条当成 stranded（详见 dispatching 字段注释）。
        PendingDispatch pending = new PendingDispatch(next);
        // 兼容字段：第一个进入的当前下载 = 老 API 返回的 currentIllustID/uuid
        currentIllustID = next.getIllust().getId();
        uuid = next.getUuid();
        downloadOne(mContext, next, pending);
    }

    /** 当前正在传输的 page 数（state=DOWNLOADING 且 !paused）。 */
    private int activeCount() {
        int n = 0;
        for (DownloadItem it : content) {
            if (!it.isPaused() && it.getState() == DownloadItem.DownloadState.DOWNLOADING) n++;
        }
        return n;
    }

    /** 找出可以 dispatch 的下一条：state=INIT、未暂停，且在派发范围内（见 [isDispatchable]）。 */
    private DownloadItem getFirstReady() {
        for (DownloadItem it : content) {
            if (isDispatchable(it, isRunning, releasedIllusts)) return it;
        }
        return null;
    }

    /**
     * 派发范围：泵开着时所有未暂停的 INIT 项；泵关着时只有 [releasedIllusts] 里作品的页。
     * 纯函数，便于单测钉住「详情页继续一个作品不带走整队」的口径。
     */
    static boolean isDispatchable(DownloadItem item, boolean pumpRunning, java.util.Set<Long> released) {
        if (item.isPaused() || item.getState() != DownloadItem.DownloadState.INIT) return false;
        return pumpRunning || (item.getIllust() != null && released.contains(item.getIllust().getId()));
    }

    /** 该作品是否还有待派发或在传的页（暂停的不算）。 */
    private boolean hasPendingPage(long illustId) {
        for (DownloadItem it : content) {
            if (it.isPaused() || it.getIllust() == null || it.getIllust().getId() != illustId) continue;
            int s = it.getState();
            if (s == DownloadItem.DownloadState.INIT || s == DownloadItem.DownloadState.DOWNLOADING) return true;
        }
        return false;
    }

    private void downloadOne(Context context, DownloadItem downloadItem, PendingDispatch pending) {
        Common.showLog("[DL-CACHE] downloadOne enter uuid=" + downloadItem.getUuid()
                + " name=" + downloadItem.getName() + " url=" + downloadItem.getUrl());
        // 这里刻意**不做**网络闸门：口径是「闸门只守自动启动」。能走到 downloadOne，
        // 说明上游已经放行（自动路径过了 startTaskWhenCreate，或用户在下载管理里手动继续）。
        // 旧实现在这里 canDownloadNow()==false 就 stopAll() 返回，把用户触发的下载也一并拦掉了 ——
        // 表现为切到蜂窝后「继续全部」也下不动。

        // aria2 远程下载模式（#692）：任务转发给远端 aria2（NAS），不在本地建文件。
        // 必须在 factory 创建之前拦截，否则会平白多出一条本地 MediaStore/SAF 行。
        // 动图（ugoira）不转发 —— zip 是本地播放/合成 GIF 的内部缓存下载，
        // 详见 Aria2Dispatcher.shouldDispatch。
        if (Aria2Dispatcher.shouldDispatch(downloadItem)) {
            dispatchToAria2(downloadItem);
            return;
        }

        // 空间不够就整体暂停，不往快满的盘上开新文件（pixez#1361）；aria2 落在远端，不受影响，
        // 所以放在它之后。这条保持 DOWNLOADING 且没有传输句柄，「全部继续」时由
        // resurrectIfStranded 复位重派。
        if (!StorageSpaceGuard.hasRoomForDownload(context)) {
            StorageSpaceGuard.pauseDownloadsForLowStorage(context);
            return;
        }

        Common.showLog("Manager 下载单个 当前进度" + downloadItem.getNonius());

        // SAF factory 创建、文件查询、insert 全部在 IO 线程执行，
        // 避免 172P 连续下载时 SAF 操作阻塞主线程。
        IO.execute(() -> {
            if (!pending.isCurrent()) return;
            DownloadFileFactory factory;
            try {
                // SAF 与否只认 V3 下载配置，不读遗留 downloadWay（#984）；
                // 两个 factory 反正都走下载 facade，这里只决定 gif 之外的壳。
                if (!DownloadsRegistry.isSaf() || downloadItem.getIllust().isGif()) {
                    factory = new Android10DownloadFactory22(context, downloadItem);
                } else {
                    factory = new SAFactory(context, downloadItem);
                }
            } catch (Exception e) {
                Common.showLog("[DL] factory init failed: " + e);
                e.printStackTrace();
                pending.post(() -> {
                    DownloadToasts.show(DownloadToastKind.STORAGE_UNAVAILABLE,
                            mContext.getString(R.string.string_365));
                    analytics().illustDownloadStorageFailed();
                    complete(downloadItem, false);
                    // 单条失败不再 stopAll —— 并发模式下其它正在传的 page 不应受牵连。
                    pumpAvailableSlots();
                });
                return;
            }

            boolean shouldSkip =
                    (factory instanceof Android10DownloadFactory22 && ((Android10DownloadFactory22) factory).isSkip())
                 || (factory instanceof SAFactory && ((SAFactory) factory).isSkip());

            // facade 的 skip 只按**当前模板**渲染出的路径查文件系统。用户升级前用的是
            // 别的命名规则、或记录是 DownloadImporter 从旧版命名的文件扫进来的
            // (issue #953)，那条路径上什么都没有 —— 明明盘上躺着同一张图还是会重下一份，
            // MediaStore 再给它加个 " (1)"。所以这里再按 (illustId, page) 问一次下载记录。
            // 只在策略确实是「已存在则跳过」时生效；Rename 是用户明确要新文件，
            // Replace 本来就要覆写，都不能被记录短路。gif 走的是 app cache 里的中间 zip，
            // 不参与。整段已经在 IO 线程池上，DB + fd 探测都安全。
            if (!shouldSkip && !downloadItem.getIllust().isGif()) {
                boolean skipPolicy =
                        (factory instanceof Android10DownloadFactory22 && ((Android10DownloadFactory22) factory).isSkipPolicy())
                     || (factory instanceof SAFactory && ((SAFactory) factory).isSkipPolicy());
                if (skipPolicy) {
                    shouldSkip = RecordedPageProbe.hasUsableRecord(
                            context,
                            downloadItem.getIllust().getId(),
                            downloadItem.getIndex());
                    if (shouldSkip) {
                        Common.showLog("[DL] skip by download record, illust="
                                + downloadItem.getIllust().getId() + " page=" + downloadItem.getIndex());
                    }
                }
            }

            if (shouldSkip) {
                Common.showLog("[DL] skip download (already exists), illust=" + downloadItem.getIllust().getId());
                pending.post(() -> {
                    complete(downloadItem, true);
                    removeCompletedPage(downloadItem);
                    ManagerReactive.invalidate();
                    pumpAvailableSlots();
                });
                return;
            }

            final String dlUrl = downloadItem.getUrl();
            // content:// 目标（MediaStore / SAF）走 staging + 断点续传：目标行延迟到 commit
            // 才建（见 startDownloadChain / runStagedTransfer）。file:// / gif 走直写。
            final boolean staged = shouldUseStaging(factory);

            final long passSize;
            final Uri targetUri;
            if (staged) {
                // staged：续传 offset 来自本地 stage（sha256(url) 命名，跨会话稳定），
                // 不看 MediaStore 现有长度；也不现在 insert（避免 0 字节 .pending 泄漏）。
                passSize = 0;
                targetUri = null;
            } else {
                // 直写路径先解析目标。GIF factory 每次派发都会重建，insert 前 query 尚无 Uri。
                long fileSize = MediaStoreUtil.length(factory.query(), context);
                if (!pending.isCurrent()) return;
                Uri opened;
                try {
                    opened = factory.insert();
                } catch (Exception e) {
                    Common.showLog("[DL] factory.insert() failed: " + e);
                    e.printStackTrace();
                    // insert() 内部已自带 cleanup（MediaStoreBackend 在 openOutputStream
                    // 失败时会先 delete row 再抛），但 factory 还可能维护额外状态 ——
                    // 调一次 abandonWrite 兜底，幂等 + 内部判空。
                    try { factory.abandonWrite(); } catch (Exception ignored) {}
                    pending.post(() -> {
                        DownloadToasts.show(DownloadToastKind.STORAGE_UNAVAILABLE,
                                mContext.getString(R.string.string_365));
                        analytics().illustDownloadStorageFailed();
                        complete(downloadItem, false);
                        pumpAvailableSlots();
                    });
                    return;
                }
                if (opened == null) {
                    Common.showLog("[DL] factory.insert() returned null targetUri");
                    try { factory.abandonWrite(); } catch (Exception ignored) {}
                    pending.post(() -> {
                        DownloadToasts.show(DownloadToastKind.STORAGE_UNAVAILABLE,
                                mContext.getString(R.string.string_365));
                        analytics().illustDownloadStorageFailed();
                        complete(downloadItem, false);
                        pumpAvailableSlots();
                    });
                    return;
                }
                targetUri = opened;
                if ("file".equals(opened.getScheme())) {
                    // GIF insert 只准备缓存路径，不截断已有 ZIP；暂停继续的偏移取实际文件长度。
                    fileSize = MediaStoreUtil.length(opened, context);
                }
                passSize = (!downloadItem.shouldStartNewDownload() && fileSize >= 0) ? fileSize : 0;
            }

            // 回主线程启动下载链（handle 赋值需要在一致的线程）
            pending.post(() ->
                startDownloadChain(context, downloadItem, factory, targetUri, dlUrl, passSize, staged));
        });
    }

    /**
     * aria2 远程下载（#692）：把 downloadItem 的 URL 通过 JSON-RPC 发给远端 aria2。
     * RPC 成功 = 这条任务完成（实际下载由远端 aria2 执行）；失败按普通下载失败
     * 处理（FAILED 留在列表里，用户可重试，重试会再次走到这里）。
     *
     * 结构刻意对齐 startDownloadChain：
     *   - disposable 进 handles —— stopAll/stopOne 能取消还没发出去的 RPC，
     *     resurrectIfStranded 也不会把 in-flight 的 RPC 误判成 stranded
     *   - 成功后 content.remove 排主线程 —— QueueDownloadManager.awaitIllustSettled
     *     靠"item 从 content 消失"判断 illust 完成，批量下载因此天然兼容
     *   - 不插 DownloadEntity（已完成 tab）—— 文件不在本地，点开会找不到；
     *     远端下载状态去 aria2 自己的前端（AriaNg 等）看
     */
    private void dispatchToAria2(DownloadItem downloadItem) {
        final String itemUuid = downloadItem.getUuid();
        DownloadTask d = DownloadTask.create(emitter -> {
            try {
                String gid = Aria2Dispatcher.dispatch(downloadItem);
                emitter.onNext(gid);
                emitter.onComplete();
            } catch (Exception e) {
                // 取消（disposed）后这个 error 静默丢弃，不会往外抛。
                emitter.tryOnError(e);
            }
        }, gid -> {
            Common.showLog("[ARIA2] dispatched uuid=" + itemUuid + " gid=" + gid
                    + " name=" + downloadItem.getName());
            // 与本地下载成功路径一致：content.remove 第一时间排上主线程
            postMain(() -> {
                removeCompletedPage(downloadItem);
                ManagerReactive.invalidate();
            });
            try { complete(downloadItem, true); } catch (Throwable t) { Common.showLog("[ARIA2] complete(success) failed: " + t); }
            if (!downloadItem.isSilent()) {
                postMain(() ->
                        DownloadToasts.show(DownloadToastKind.ARIA2,
                                mContext.getString(R.string.aria2_task_sent, downloadItem.getName())));
            }
        }, throwable -> {
            Common.showLog("[ARIA2] dispatch failed: " + throwable);
            if (!downloadItem.isSilent()) {
                DownloadToasts.show(DownloadToastKind.ARIA2, mContext.getString(
                        R.string.aria2_send_failed, String.valueOf(throwable.getMessage())));
            }
            complete(downloadItem, false);
        }, () -> {
            handles.remove(itemUuid);
            Common.showLog("[ARIA2] onFinally uuid=" + itemUuid);
            postMain(this::pumpAvailableSlots);
        });
        registerHandle(itemUuid, d);
        d.start(IO);
    }

    /** package-private：供同包单测直接驱动真实下载链。 */
    void startDownloadChain(Context context, DownloadItem downloadItem,
            DownloadFileFactory factory, Uri targetUri, String dlUrl,
            long passSize, boolean staged) {
        OkHttpClient client = getDownloadOkHttpClient();
        StagedDownloadEdge edge = null;
        if (staged) {
            okhttp3.HttpUrl sourceUrl = okhttp3.HttpUrl.parse(dlUrl);
            boolean directConnect = Shaft.sSettings != null && Shaft.sSettings.isDirectConnect();
            boolean useCloudflareEdge = sourceUrl != null
                    && "i.pximg.net".equals(sourceUrl.host())
                    && sourceUrl.encodedPath().startsWith("/img-original/")
                    && directConnect
                    && ceui.lisa.http.ImageHostManager.INSTANCE.isCloudflareEdgeMode();
            int maxSlices = StagedDownloadEdge.maxSlicesForConcurrency(Math.max(activeCount(), 1));
            edge = new StagedDownloadEdge(
                    client, directConnect, useCloudflareEdge, maxSlices, hostThrottleMemory);
        }
        final StagedDownloadEdge stagedEdge = edge;

        // 新一次传输尝试：把「最近读到字节」的时间戳清零。否则上一轮失败留下的旧戳，会让 UI 在
        // 新连接刚建好、还没收到首字节（甚至还在等共享文件 / 响应头）时就报出「已断流 N 秒」，
        // N 是两轮之间的间隔 —— 那不是断流，是换了条连接重来。
        downloadItem.setLastByteAtMs(0L);

        // ─── 断点续传 / staging 落点 ───
        // content:// 目标（MediaStore / SAF）一律走 staging（staged=true）：网络字节先写
        // cacheDir/staging_dl/{key}.part，直到 commit 才 factory.insert() 建目标行。好处：
        //   1) 暂停 / 失败 / 进程被杀都不会留下 0 字节 .pending 行 —— 目标行根本还没建；
        //   2) N 流并发写各自的 .part，不被 MediaProvider Binder pipe 串行化；
        //   3) .part 以 sha256(url) 命名（StageStore），跨「失败重试 / 冷启动」稳定可寻回，
        //      配 manifest 里的 validator + Content-Range 校验安全续传（见 runStagedTransfer）。
        // file:// 目标（gif zip / 用户纯路径）走直写路径（staged=false，行为不变）。
        final String itemUuid = downloadItem.getUuid();
        final java.io.File stageDir = staged
                ? new java.io.File(context.getCacheDir(), StageStore.STAGE_DIR_NAME) : null;
        final String stageKey = staged ? StageStore.keyForUrl(dlUrl) : null;
        final java.io.File stageFile = staged ? StageStore.partFile(stageDir, stageKey) : null;
        final java.io.File metaFile = staged ? StageStore.metaFile(stageDir, stageKey) : null;

        // 单主锁：同一个 url 不能有两个传输同时写同一个 .part（url-key 不像 uuid 那样
        // 天然唯一，必须挡住并发）。content 层已按 url 去重，这里是二道保险。抢不到就
        // 让本条失败，交给 pump / 队列重试 —— 那时另一条多半已 commit，record-probe 会 skip。
        final boolean acquiredStage;
        if (staged) {
            acquiredStage = activeStageKeys.add(stageKey);
            if (!acquiredStage) {
                Common.showLog("[STAGED-DL] stage key busy, defer uuid=" + itemUuid + " url=" + dlUrl);
                postMain(() -> {
                    complete(downloadItem, false);
                    pumpAvailableSlots();
                });
                return;
            }
        } else {
            acquiredStage = false;
        }

        DownloadTask d = DownloadTask.create(emitter -> {
            try {
                // 必须在可取消的 DownloadTask Body 内等待，不能占住主线程，也不能在
                // handles 注册前等待。staged 的本地复制会从 0 覆写，旧 partial 不会混入。
                File cachedFile = null;
                Timber.tag("SharedImageDownload").d("LOOKUP illustId=%d page=%d image=%s",
                        downloadItem.getIllust().getId(), downloadItem.getIndex(),
                        dlUrl.substring(dlUrl.lastIndexOf('/') + 1));
                if (!downloadItem.getIllust().isGif() && (staged || passSize == 0)) {
                    final int[] lastLoggedPercent = {-1};
                    cachedFile = ImageLoaderV3.awaitExistingFile(dlUrl, percent -> {
                        reportProgress(downloadItem, percent, 0L, 0L, false, emitter);
                        int bucket = percent / 10;
                        if (bucket != lastLoggedPercent[0]) {
                            lastLoggedPercent[0] = bucket;
                            Timber.tag("SharedImageDownload").d(
                                    "PROGRESS illustId=%d page=%d percent=%d",
                                    downloadItem.getIllust().getId(), downloadItem.getIndex(), percent);
                        }
                    });
                }
                if (emitter.isDisposed()) return;
                Timber.tag("SharedImageDownload").d(
                        "%s illustId=%d page=%d image=%s",
                        cachedFile != null ? "COPY_SHARED_FILE" : "USE_DOWNLOAD_TRANSFER",
                        downloadItem.getIllust().getId(), downloadItem.getIndex(),
                        dlUrl.substring(dlUrl.lastIndexOf('/') + 1));
                try {
                    if (staged) {
                        runStagedTransfer(context, downloadItem, factory, cachedFile, dlUrl,
                                stageDir, stageKey, stageFile, metaFile, client, emitter, true, stagedEdge, false);
                    } else {
                        runDirectTransfer(context, downloadItem, cachedFile, targetUri, dlUrl,
                                passSize, client, emitter);
                    }
                } catch (Exception e) {
                    // #1500：切后台时 TCP 被系统中止，GitHub 版允许从断点重连一次。
                    // 第二次传输在 catch 内直接执行，若再次断开就走原有失败路径。读超时仍单独受设置控制。
                    boolean aborted = !BuildConfig.IS_LITE
                            && ceui.lisa.http.NetworkFailureClassifierKt.isConnectionAborted(e);
                    // 就在这个传输任务里接着续传，不把状态翻回 INIT 再排队：泵关着时（行上单独
                    // 「重试」/「开始」、仅 Wi-Fi 下载离开 Wi-Fi）pump 不会再派发它，会卡在「等待中」。
                    // 留在同一个任务里，句柄、stage 单主锁、单独放行都还在；暂停 / 挂起取消了任务的话
                    // emitter 已 dispose，不会重连。不弹 toast、不发 DOWNLOAD_FAILED，对用户是"没发生过"。
                    boolean resumable = staged || "file".equals(targetUri.getScheme());
                    if (emitter.isDisposed() || !resumable
                            || (!aborted && !shouldSilentlyRetryAfterReadTimeout(downloadItem, e))) {
                        throw e;
                    }
                    Common.showLog("[DL-RETRY] " + (aborted ? "连接中止" : "读超时") + "静默重连 uuid=" + downloadItem.getUuid()
                            + " name=" + downloadItem.getName());
                    // 换了条连接：旧戳会让 UI 在等新响应头时接着读秒「已断流」。
                    downloadItem.setLastByteAtMs(0L);
                    if (staged) {
                        // stage 的 .part / manifest 原样保留，runStagedTransfer 按其长度带 Range 续传。
                        runStagedTransfer(context, downloadItem, factory, null, dlUrl,
                                stageDir, stageKey, stageFile, metaFile, client, emitter, true, stagedEdge, true);
                    } else {
                        // 直写路径从目标文件已写长度续传（append）。
                        runDirectTransfer(context, downloadItem, null, targetUri, dlUrl,
                                new File(targetUri.getPath()).length(), client, emitter);
                    }
                }
            } catch (Exception e) {
                if (!emitter.isDisposed()) {
                    emitter.onError(e);
                }
            }
        },
        // 完成回调保持在 IO 线程（DownloadTask 在 Body 跑完后同线程交付），Gson 序列化 +
        // DB 操作 + finishWrite 不阻塞主线程。只有 UI 通知（广播、Toast）和 pump 回主线程。
        s -> {
            Common.showLog("downloadOne " + s);

            // 字节写完还不等于发布成功。取消后 DownloadTask 可能跳过 onError，
            // 发布失败必须在这里清理目标；完整 stage 留给重试，异常继续向外传播。
            try {
                factory.finishWrite();
            } catch (Throwable failure) {
                try {
                    factory.abandonWrite();
                } catch (Throwable cleanupFailure) {
                    Common.showLog("[DL] publication cleanup failed: " + cleanupFailure);
                }
                throw failure;
            }
            if (staged) {
                StageStore.clear(stageDir, stageKey);
                StagedDownloadEdge.clearSlices(stageFile);
            }

            // 发布成功后立即安排移除。后续 DB / 元数据等附加动作独立容错，
            // 避免成品已发布却因附加动作失败而卡住批量队列。
            postMain(() -> {
                int sizeBefore;
                boolean removed;
                int sizeAfter;
                synchronized (Manager.this) {
                    sizeBefore = content.size();
                    removed = removeCompletedPage(downloadItem);
                    sizeAfter = content.size();
                }
                if (removed) ManagerReactive.invalidate();
                Common.showLog("[DL-REMOVE] remove=" + removed + " sizeBefore=" + sizeBefore
                        + " sizeAfter=" + sizeAfter + " name=" + downloadItem.getName());
            });

            if(downloadItem.getIllust().isGif()){
                Shaft.getMMKV().encode(Params.ILLUST_ID + "_" + downloadItem.getIllust().getId(), true);
                postMain(() ->
                    PixivOperate.unzipAndPlay(context, downloadItem.getIllust(), downloadItem.isAutoSave()));
            }

            // 下面各块独立 try/catch：单条失败别牵连其它。最关键的 content.remove
            // 已经在上面发出去了，这里都是"附加完成动作"，断了任意一条都不至于让
            // 整个 illust 的下载流程卡死。
            DownloadEntity downloadEntity = null;
            // 动图这条 DownloadItem 下的是 app cache 里的中间 zip
            // （Android10DownloadFactory22 → LegacyFile.gifZipFile），不是用户拿到的成品。
            // 把它记进「已完成」，卡片的 filePath 就指着一个压缩包，点开等于拿 zip 当图片
            // 解码 —— 一片黑（issue #920）。成品 GIF 由 UgoiraDownloadRecord 在真正编完
            // 落盘后自己记一行；zip 这里不写库、也不发完成广播。
            if (downloadItem.getIllust().isGif()) {
                Common.showLog("[DL] ugoira zip is an intermediate artefact, no 已完成 record");
            } else {
                // 重复下检测：写「已完成」之前先看这一页是不是早就有一条**文件还在**的记录。
                // 命中就说明同一张图被下了不止一次（重试路径重派、冷启动残留重派、或用户
                // 手动再下一次）。用 findUsableUri 而不是 hasUsableRecord，是为了把旧文件
                // 路径一起打出来，好判断到底是"重下覆盖"还是"多出一份 (1)"。
                // 探测是阻塞 DB + fd 校验，跑在 IO worker 上（本回调本来就在 IO 线程）。
                try {
                    Uri preexisting = RecordedPageProbe.findUsableUri(
                            Shaft.getContext(),
                            downloadItem.getIllust().getId(),
                            downloadItem.getIndex());
                    if (preexisting != null) {
                        Common.showLog("[DL-DUP] 落盘前已存在同 (illust,page) 的可用记录，疑似重复下载"
                                + " illust=" + downloadItem.getIllust().getId()
                                + " page=" + downloadItem.getIndex()
                                + " 旧=" + preexisting
                                + " 新=" + factory.getFileUri()
                                + " name=" + downloadItem.getName());
                    }
                } catch (Throwable t) {
                    Common.showLog("[DL-DUP] probe failed: " + t);
                }
                try {
                    downloadEntity = new DownloadEntity();
                    downloadEntity.setIllustGson(ceui.pixiv.download.model.DownloadRecordSlim.createIllustJson(downloadItem.getIllust()));
                    downloadEntity.setFileName(downloadItem.getName());
                    downloadEntity.setDownloadTime(System.currentTimeMillis());
                    downloadEntity.setFilePath(factory.getFileUri().toString());
                    // 已知 illust id，直接 set，insertDownload 就不必再解析 illustGson。
                    downloadEntity.setIllustId(downloadItem.getIllust().getId());
                    // v41 的 page 列：DownloadItem.index 就是 0 基页码。让「已存在则跳过」和
                    // 详情页复用本地文件能按 (illustId, page) 查，不依赖文件叫什么名字。
                    downloadEntity.setPage(downloadItem.getIndex());
                    AppDatabase.getAppDatabase(Shaft.getContext()).downloadDao().insertDownload(downloadEntity);
                    Common.showLog("[DL-CACHE] db inserted DownloadEntity fileName=" + downloadEntity.getFileName()
                            + " filePath=" + downloadEntity.getFilePath());
                    ManagerReactive.pokeDoneTable();
                } catch (Throwable t) {
                    Common.showLog("[DL] DownloadEntity insert failed (file already on disk, skipping 已完成 tab record): " + t);
                    downloadEntity = null;
                }
            }

            // 可选:把作品标签写进 JPEG 的 XMP 关键词(issue #938)。开关默认关,只处理 JPEG,
            // 内部包 try/catch —— 写元数据失败绝不影响这条已成功的下载。gif 会被扩展名过滤掉。
            // 开关前置判断:默认关时这条下载热路径零额外开销(不建 tag 列表、不读文件)。
            try {
                if (Shaft.sSettings.isWriteTagsToImageExif()) {
                    ceui.pixiv.api.model.Illust exifIllust = downloadItem.getIllust();
                    java.util.List<String> exifTags = (exifIllust != null && exifIllust.getTags() != null)
                            ? exifIllust.getTagNames()
                            : java.util.Collections.<String>emptyList();
                    ceui.pixiv.download.ExifKeywordWriter.writeIfEnabled(
                            Shaft.getContext(), factory.getFileUri(), downloadItem.getName(), exifTags);
                }
            } catch (Throwable t) { Common.showLog("[DL] exif keyword write failed: " + t); }
            try { complete(downloadItem, true); } catch (Throwable t) { Common.showLog("[DL] complete(success) failed: " + t); }

            // 广播放第二个 Runnable，跟 content.remove 顺序保留（main thread FIFO）。
            final DownloadEntity finalEntity = downloadEntity;
            postMain(() -> {
                if (!downloadItem.isSilent()) {
                    DownloadToasts.show(DownloadToastKind.DOWNLOAD_DONE,
                            downloadItem.getName() + mContext.getString(R.string.has_been_downloaded));
                }
                if (finalEntity != null) {
                    AppEventBus bus = AppEventBus.fromOrNull(Shaft.getContext());
                    if (bus != null) {
                        bus.publishDownloadFinished(finalEntity);
                    }
                }
            });
        }, throwable -> {
            //下载失败，处理相关逻辑
            Common.showLog("Manager download error: " + throwable.getMessage());

            if (!downloadItem.isSilent()) {
                DownloadToasts.show(DownloadToastKind.DOWNLOAD_FAILED,
                        "下载失败，原因：" + throwable.toString());
            }
            Common.showLog("下载失败，原因：" + throwable.toString());
            // issue #857：网络抖动 / 断链 → 进这里。之前只 complete + 广播，从不
            // 清理 factory.insert() 阶段创建的 MediaStore 行，导致用户的相册根
            // 目录里堆出大量 0 字节 `.pending-NNNN` 文件。abandonWrite 内部对
            // MediaStore 行做 delete、对 SAF 文件做 delete、对 legacy 文件做 delete
            // （只删自己刚创建的那条；pre-existing 文件不动）。
            try { factory.abandonWrite(); } catch (Exception ignored) {}
            analytics().illustDownloadFailed(throwable);
            complete(downloadItem, false);
            // 写到一半盘满了：剩下的任务照样会一条条失败，不如整体停下等用户清理（pixez#1361）。
            // 不只认 ENOSPC 原文——有的 provider 把它包成别的 IOException，所以再按余量复查一次。
            if (StorageSpaceGuard.isOutOfSpace(throwable)
                    || !StorageSpaceGuard.hasRoomForDownload(context)) {
                StorageSpaceGuard.pauseDownloadsForLowStorage(context);
            }
        }, () -> {
            handles.remove(itemUuid);
            Common.showLog("onFinally uuid=" + itemUuid);
            postMain(this::pumpAvailableSlots);
        }, () -> {
            // 暂停会先移除任务句柄，分片写入与断点保存结束后才能释放同源文件锁。
            if (acquiredStage) activeStageKeys.remove(stageKey);
        });
        // 先登记句柄、再启动：极快路径（stage 已完整，commit 不走网络）会在主线程执行到
        // 这一行之前就跑完 onFinally → handles.remove。先注册保证 remove 永远晚于 put，
        // 不会在表里留下一条已完成的死句柄（那会让 resurrectIfStranded 误以为"还在跑"，
        // 冷启动残留的 stranded 页永远不复位）。
        registerHandle(itemUuid, d);
        d.start(IO);
    }

    /**
     * staged（content://）传输：网络字节 → 本地 {@code .part} → commit 到目标行。
     *
     * 断点续传的全部安全性都在这里：
     *   1. {@code .part} 已有字节数 = 续传 offset。带 {@code Range: bytes=N-}；有
     *      validator（ETag/Last-Modified）再带 {@code If-Range}，让服务器一个来回内
     *      原子决定「资源没变→206 续传 / 变了→200 全量」。
     *   2. 拿到响应后先经 {@link StageStore#decideWrite} 判定，**绝不盲目 append**：
     *      - 200：服务器无视 Range（或首次），从 offset 0 覆写 {@code .part}；
     *      - 206 且 Content-Range 起点 == 已有字节：追加；
     *      - 206 起点对不上 / 416 字节矛盾：ABORT，弃 {@code .part} 整段重下；
     *      - 416 且已持有全部字节：直接提交现有 {@code .part}。
     *   3. commit 时才 {@link DownloadFileFactory#insert()} 建目标行 —— 中途暂停 / 失败
     *      不会留下 0 字节 {@code .pending}。{@code .part} + manifest 在订阅者侧
     *      {@code finishWrite()} 成功后才删（见 startDownloadChain 的 onNext 消费块）。
     *
     * 暂停 / 取消（{@code emitter.isDisposed()}）时**保留** {@code .part} + manifest，
     * 供下次续传；只有 finishWrite 成功或 ABORT 才清理。
     */
    /** package-private：供同包单测直接驱动真实 staged 传输逻辑。 */
    void runStagedTransfer(Context context, DownloadItem downloadItem,
            DownloadFileFactory factory, File cachedFile, String dlUrl,
            java.io.File stageDir, String stageKey, java.io.File stageFile, java.io.File metaFile,
            OkHttpClient client, DownloadEmitter emitter, boolean allowResume) throws Exception {
        runStagedTransfer(context, downloadItem, factory, cachedFile, dlUrl, stageDir, stageKey,
                stageFile, metaFile, client, emitter, allowResume, null, false);
    }

    private void runStagedTransfer(Context context, DownloadItem downloadItem,
            DownloadFileFactory factory, File cachedFile, String dlUrl,
            File stageDir, String stageKey, File stageFile, File metaFile,
            OkHttpClient client, DownloadEmitter emitter, boolean allowResume,
            StagedDownloadEdge edge, boolean retry) throws Exception {
        Response response = null;
        InputStream inputStream = null;
        OutputStream outputStream = null;
        // commit 前的完整性基线：本次落盘后 .part 理应有多少字节。-1 = 未知（chunked /
        // 无 Content-Length）时跳过校验。见下方 commit 前的 stageFile.length() 比对。
        long expectedTotal = -1L;
        long fullResponseBytes = -1L;
        try {
            if (cachedFile != null) {
                // 缓存命中：本地已有完整字节 → 从 0 覆写 stage（不续传），删旧 manifest。
                Common.showLog("[DL-CACHE] staged local copy, src=" + cachedFile.getAbsolutePath());
                runCatchingDelete(metaFile);
                inputStream = new java.io.FileInputStream(cachedFile);
                outputStream = openStageStream(stageFile, 0);
                expectedTotal = cachedFile.length();
                pumpBytes(inputStream, outputStream, downloadItem, 0L, expectedTotal, true, emitter);
                if (emitter.isDisposed()) return;
                closeQuietly(outputStream); outputStream = null;
                closeQuietly(inputStream); inputStream = null;
            } else {
                long existingLen = allowResume ? stageFile.length() : 0L;
                StageStore.Manifest mf = existingLen > 0 ? StageStore.readManifest(metaFile) : null;

                // 预检：manifest 已知总长时，不必发网络请求就能判断 partial 状态，省一次
                // 往返、也不依赖服务器 416 一定带 Content-Range。
                boolean skipNetwork = false;
                if (mf != null && mf.total >= 0) {
                    if (existingLen == mf.total) {
                        // 字节已齐（上次 commit 前断了 / commit 自身失败）→ 直接提交。
                        skipNetwork = true;
                        expectedTotal = mf.total;
                        Common.showLog("[STAGED-DL] stage already complete (" + existingLen + "B), commit without fetch");
                    } else if (existingLen > mf.total) {
                        // partial 比总长还大 = 脏数据，整段重下。
                        Common.showLog("[STAGED-DL] stage overshoot len=" + existingLen
                                + " > total=" + mf.total + ", reset");
                        StageStore.clear(stageDir, stageKey);
                        existingLen = 0;
                        mf = null;
                    }
                }

                java.util.function.BiConsumer<Long, Long> sliceProgress = edge == null
                        ? null : stagedSliceProgress(downloadItem, emitter);
                if (!skipNetwork && sliceProgress != null && allowResume && existingLen == 0 && !emitter.isDisposed()) {
                    expectedTotal = edge.resumeSlices(stagedImageRequest(dlUrl).build(),
                            dlUrl, stageFile, metaFile, retry, sliceProgress);
                    if (expectedTotal > 0) {
                        fullResponseBytes = expectedTotal;
                        skipNetwork = true;
                    }
                }
                if (emitter.isDisposed()) return;
                if (!skipNetwork) {
                    Request.Builder rb = stagedImageRequest(dlUrl);
                    if (existingLen > 0) {
                        rb.addHeader("Range", "bytes=" + existingLen + "-");
                        if (mf != null && mf.validator != null
                                && (StageStore.VALIDATOR_ETAG.equals(mf.validatorType)
                                    || StageStore.VALIDATOR_LASTMOD.equals(mf.validatorType))) {
                            rb.addHeader("If-Range", mf.validator);
                        }
                    }
                    Common.showLog("[STAGED-DL] fetch url=" + dlUrl + " existing=" + existingLen);
                    Timber.tag("SharedImageDownload").d("NETWORK illustId=%d page=%d resumeBytes=%d",
                            downloadItem.getIllust().getId(), downloadItem.getIndex(), existingLen);
                    if (edge == null || (existingLen > 0 && edge.isCloudflareEdge()
                            && (mf == null || mf.getImageEdgeIp() == null))) {
                        // 旧版或 OkHttp 已写下的前缀继续沿用原下载链路。
                        response = client.newCall(rb.build()).execute();
                    } else {
                        if (emitter.isDisposed()) return;
                        try {
                            response = edge.execute(rb.header("Accept-Encoding", "identity").build(),
                                    mf, existingLen, retry, emitter::isDisposed);
                        } catch (ceui.pixiv.download.ParallelRangeTransfer.InvalidImageRange rejected) {
                            StageStore.clear(stageDir, stageKey);
                            emitter.onError(rejected);
                            return;
                        }
                        if (response == null || emitter.isDisposed()) return;
                    }
                    int code = response.code();
                    // 416 也要放行进 decideWrite（可能意味着"字节已齐"）。
                    if (!response.isSuccessful() && code != 416) {
                        emitter.onError(new IOException("HTTP " + code));
                        return;
                    }
                    ResponseBody body = response.body();
                    long contentLength = body != null ? body.contentLength() : -1L;
                    StageStore.WriteDecision dec = StageStore.decideWrite(
                            code, response.header("Content-Range"), contentLength, existingLen);
                    Common.showLog("[STAGED-DL] code=" + code + " mode=" + dec.mode
                            + " startOffset=" + dec.startOffset + " total=" + dec.total);
                    // 没有 Content-Length 时把响应头打出来：chunked 和"okhttp 透明解压 gzip"
                    // 都会让 contentLength() 返回 -1，但两者修法完全不同，得能分开。
                    if (contentLength < 0) {
                        Common.showLog("[DL-HDR] contentLength=-1 transferEncoding="
                                + response.header("Transfer-Encoding")
                                + " contentEncoding=" + response.header("Content-Encoding")
                                + " server=" + response.header("Server")
                                + " via=" + response.header("Via")
                                + " name=" + downloadItem.getName());
                    }

                    if (dec.mode == StageStore.WriteMode.ABORT) {
                        // 无法安全续传：弃掉 partial + manifest，抛错让队列 retry 走整段重下。
                        StageStore.clear(stageDir, stageKey);
                        emitter.onError(new IOException("resume aborted (code=" + code + "), restart fresh"));
                        return;
                    }
                    // FRESH / APPEND / ALREADY_COMPLETE 落盘后 .part 理应等于 dec.total。
                    expectedTotal = dec.total;
                    long splitTotal = edge != null && allowResume && existingLen == 0
                            && dec.mode == StageStore.WriteMode.FRESH
                            ? edge.startSlices(response, dlUrl, stageFile, metaFile, sliceProgress) : -1L;
                    if (splitTotal > 0) {
                        fullResponseBytes = splitTotal;
                    } else if (dec.mode == StageStore.WriteMode.FRESH || dec.mode == StageStore.WriteMode.APPEND) {
                        if (body == null) {
                            emitter.onError(new IOException("Empty response body"));
                            return;
                        }
                        // 先落 manifest（validator + total）：哪怕这次中途断了，下次也能凭
                        // If-Range 安全续传。
                        StageStore.Manifest writtenManifest = StageStore.buildManifest(
                                dlUrl, response.header("ETag"), response.header("Last-Modified"),
                                dec.total, StagedDownloadEdge.responseIp(response));
                        StageStore.writeManifest(metaFile, writtenManifest);
                        boolean append = dec.mode == StageStore.WriteMode.APPEND;
                        long resumedTotal = -1L;
                        if (append && edge != null && dec.total > dec.startOffset) {
                            try {
                                resumedTotal = edge.resumePrefix(
                                        stagedImageRequest(dlUrl).header("Accept-Encoding", "identity").build(),
                                        response, writtenManifest, stageFile, dec.startOffset, dec.total,
                                        emitter::isDisposed, sliceProgress);
                            } catch (ceui.pixiv.download.ParallelRangeTransfer.InvalidImageRange rejected) {
                                StageStore.clear(stageDir, stageKey);
                                emitter.onError(rejected);
                                return;
                            }
                        }
                        if (resumedTotal < 0) {
                            inputStream = body.byteStream();
                            outputStream = openStageStream(stageFile, append ? dec.startOffset : 0);
                            long downloaded = pumpBytes(inputStream, outputStream, downloadItem,
                                    dec.startOffset, dec.total, false, emitter);
                            if (emitter.isDisposed()) return;  // 暂停 / 取消：保留 stage 续传
                            outputStream.close(); outputStream = null;
                            closeQuietly(inputStream); inputStream = null;
                            if (dec.mode == StageStore.WriteMode.FRESH) {
                                fullResponseBytes = downloaded;
                            }
                        } else if (emitter.isDisposed()) {
                            return;
                        }
                    }
                    // ALREADY_COMPLETE：字节已在 stage 里，直接进 commit。
                    closeQuietly(response); response = null;
                }
            }
            downloadItem.setLastByteAtMs(0L);

            // —— commit 前的完整性闸门 ——
            // .part 落盘长度必须等于已知总长，否则 commit 出去就是截断图。网络短读会被
            // OkHttp 的 premature-EOF 抛错拦在前面；这里兜住的是本地侧的隐性截断 ——
            // 典型：续传窗口内 cacheDir 被「清除缓存」/ 第三方清理软件抹掉 .part（目录还在），
            // openStageStream 的 append 模式会**静默重建一个空文件**只写 tail，字节数就少了
            // 前缀那一段。这类 .part 无法安全续传（不知道缺哪几段），直接清掉整段重下。
            // total 未知（chunked / 无 Content-Length，expectedTotal<0）时无从校验，放行。
            if (expectedTotal >= 0) {
                long stagedLen = stageFile.length();
                if (stagedLen != expectedTotal) {
                    Common.showLog("[STAGED-DL] length mismatch stagedLen=" + stagedLen
                            + " != expected=" + expectedTotal + ", reset + restart");
                    StageStore.clear(stageDir, stageKey);
                    emitter.onError(new IOException(
                            "stage length mismatch: " + stagedLen + " != " + expectedTotal));
                    return;
                }
            }

            // 完整性校验与 ECC 自愈门禁：commit 前检测脏数据/位翻转
            ceui.pixiv.download.ImageIntegrityValidator.IntegrityResult integrity =
                    ceui.pixiv.download.ImageIntegrityValidator.validateAndRepair(stageFile, fullResponseBytes);
            if (emitter.isDisposed()) return;
            if (integrity.needsFreshDownload && allowResume) {
                StageStore.clear(stageDir, stageKey);
                runStagedTransfer(context, downloadItem, factory, null, dlUrl,
                        stageDir, stageKey, stageFile, metaFile, client, emitter, false, edge, false);
                return;
            }
            if (!integrity.isValid) {
                Common.showLog("[STAGED-DL] integrity check failed: " + integrity.reason
                        + ", reset + restart");
                StageStore.clear(stageDir, stageKey);
                emitter.onError(new IOException("image integrity check failed: " + integrity.reason));
                return;
            }
            if (integrity.repaired) {
                Common.showLog("[STAGED-DL] " + integrity.reason);
                Timber.tag("SharedImageDownload").i("SELF_HEALED illustId=%d page=%d %s",
                        downloadItem.getIllust().getId(), downloadItem.getIndex(), integrity.reason);
            }

            // —— commit：延迟 insert 目标行，写 stage → 目标；成功后删 stage + manifest ——
            Uri targetUri = factory.insert();
            if (targetUri == null) {
                emitter.onError(new IOException("staging commit: factory.insert() returned null"));
                return;
            }
            commitStageToTarget(context, stageFile, targetUri, emitter);
            if (emitter.isDisposed()) {
                // 暂停 / 取消正好落在 commit 拷贝窗口内（insert() 已建目标行，但还没
                // finishWrite 清 IS_PENDING）。不收口的话这条 partial pending 行会一直
                // 悬挂到下次冷启动才被 cleanupPendingOrphans 扫掉 —— 现在就 abandonWrite
                // 删掉它（只删本次 insert 刚建的那条，pre-existing 不动）。stage .part
                // **不清**，留给续传：下次 stage 已齐 → skipNetwork → 重新 insert + commit。
                // 注：进程被杀（非 dispose）走不到这里，那种残留仍靠冷启动 cleaner 兜底。
                try { factory.abandonWrite(); } catch (Exception ignored) {}
                return;
            }
            // stage 的清理**不在这里做**：onNext 与订阅者消费块之间隔着一次 observeOn(io)
            // 调度跳变，dispose 落在这个窗口会把 onNext 静默丢掉 —— 若此时 stage 已清，
            // 这条 IS_PENDING=1 的目标行没人 finishWrite，下次冷启动被 cleanupPendingOrphans
            // 连文件一起删掉，一张已下完的图就白丢了。清理挪到订阅者侧 finishWrite 成功
            // 之后（见 startDownloadChain 的 onNext 消费块）：onNext 被丢弃时 stage 仍在，
            // 下次尝试走 skipNetwork → 重新 insert + commit，零字节浪费。
            emitter.onNext(targetUri.toString());
            emitter.onComplete();
        } finally {
            closeQuietly(outputStream);
            closeQuietly(inputStream);
            closeQuietly(response);
        }
    }

    /**
     * 直写（file:// / gif zip）传输：响应与 staged 路径共用续传决策。
     * 服务器忽略 Range 返回 200 时必须截断重写，只有校验过起点的 206 才能追加。
     */
    private void runDirectTransfer(Context context, DownloadItem downloadItem, File cachedFile,
            Uri targetUri, String dlUrl, long passSize, OkHttpClient client,
            DownloadEmitter emitter) throws Exception {
        Response response = null;
        InputStream inputStream = null;
        OutputStream outputStream = null;
        try {
            long writeOffset;
            long totalSize;
            boolean fromFullResponse = false;
            if (cachedFile != null) {
                Common.showLog("[DL-CACHE] direct local copy, src=" + cachedFile.getAbsolutePath()
                        + " dst=" + targetUri);
                inputStream = new java.io.FileInputStream(cachedFile);
                writeOffset = 0L;
                totalSize = cachedFile.length();
            } else {
                Request.Builder rb = new Request.Builder()
                        .url(ceui.lisa.http.ImageHostManager.INSTANCE.rewrite(dlUrl))
                        .addHeader(Params.MAP_KEY, Params.IMAGE_REFERER);
                if (passSize > 0) {
                    rb.addHeader("Range", "bytes=" + passSize + "-");
                }
                Timber.tag("SharedImageDownload").d("NETWORK illustId=%d page=%d resumeBytes=%d",
                        downloadItem.getIllust().getId(), downloadItem.getIndex(), passSize);
                response = client.newCall(rb.build()).execute();
                int code = response.code();
                if (!response.isSuccessful() && code != 416) {
                    emitter.onError(new IOException("HTTP " + response.code()));
                    return;
                }
                ResponseBody body = response.body();
                StageStore.WriteDecision decision = StageStore.decideWrite(
                        code, response.header("Content-Range"), body != null ? body.contentLength() : -1L, passSize);
                if (decision.mode == StageStore.WriteMode.ABORT) {
                    // 同 staged 路径：ABORT 一律弃掉 partial。GIF 每次派发都按现有 zip 长度续传，
                    // 留着前缀重试只会发同一个 Range、撞同一个 ABORT，永远下不完。
                    if ("file".equals(targetUri.getScheme())) {
                        runCatchingDelete(new File(targetUri.getPath()));
                    }
                    throw new IOException("invalid direct-download range, restart fresh");
                }
                writeOffset = decision.startOffset;
                totalSize = decision.total;
                fromFullResponse = decision.mode == StageStore.WriteMode.FRESH;
                if (decision.mode == StageStore.WriteMode.ALREADY_COMPLETE) {
                    // 暂停可能恰好落在末字节之后；416 也必须经过下面的落盘长度校验。
                    inputStream = new java.io.ByteArrayInputStream(new byte[0]);
                } else {
                    if (body == null) {
                        emitter.onError(new IOException("Empty response body"));
                        return;
                    }
                    inputStream = body.byteStream();
                }
            }

            if ("file".equals(targetUri.getScheme())) {
                outputStream = new java.io.FileOutputStream(targetUri.getPath(), writeOffset > 0);
            } else {
                outputStream = context.getContentResolver()
                        .openOutputStream(targetUri, writeOffset > 0 ? "wa" : "w");
            }
            if (outputStream == null) {
                emitter.onError(new IOException("Cannot open output stream for " + targetUri));
                return;
            }
            long downloaded = pumpBytes(inputStream, outputStream, downloadItem,
                    writeOffset, totalSize, cachedFile != null, emitter);
            if (emitter.isDisposed()) return;
            if (totalSize >= 0 && downloaded != totalSize) {
                throw new IOException("incomplete direct download: " + downloaded + "/" + totalSize);
            }
            // 成功路径上的 close 不能吞：盘快满时缓冲里最后一段可能到 close 才真正落盘失败，
            // 吞掉就会把截断的文件当成下载成功记进「已完成」（pixez#1361）。抛出去走 onError 清理。
            outputStream.close(); outputStream = null;

            if ("file".equals(targetUri.getScheme())) {
                java.io.File targetFile = new java.io.File(Objects.requireNonNull(targetUri.getPath()));
                long actualSize = targetFile.isFile() ? targetFile.length() : -1L;
                // append 可能在缓存被清理后新建空文件；逻辑计数仍含旧偏移，必须核对落盘长度。
                // 长度先于完整性门禁：缺前缀的文件不该再交给 ECC 去"修"。
                if (actualSize != downloaded) {
                    runCatchingDelete(targetFile);
                    throw new IOException("direct file length mismatch: " + actualSize + " != " + downloaded);
                }
                ceui.pixiv.download.ImageIntegrityValidator.IntegrityResult directIntegrity =
                        ceui.pixiv.download.ImageIntegrityValidator.validateAndRepair(
                                targetFile, fromFullResponse ? downloaded : -1L);
                if (emitter.isDisposed()) return;
                if (directIntegrity.needsFreshDownload && (cachedFile != null || passSize > 0L)) {
                    runCatchingDelete(targetFile);
                    closeQuietly(inputStream); inputStream = null;
                    closeQuietly(response); response = null;
                    runDirectTransfer(context, downloadItem, null, targetUri, dlUrl, 0L, client, emitter);
                    return;
                }
                if (!directIntegrity.isValid) {
                    Common.showLog("[DIRECT-DL] integrity check failed: " + directIntegrity.reason
                            + ", deleting target file");
                    targetFile.delete();
                    emitter.onError(new IOException("image integrity check failed: " + directIntegrity.reason));
                    return;
                }
                if (directIntegrity.repaired) {
                    Common.showLog("[DIRECT-DL] " + directIntegrity.reason);
                }
            }
            emitter.onNext(targetUri.toString());
            emitter.onComplete();
        } finally {
            closeQuietly(outputStream);
            closeQuietly(inputStream);
            closeQuietly(response);
        }
    }

    /**
     * 8KB buffer 拷贝主循环 + 节流进度上报。两条传输路径共用。
     *
     * {@code startOffset} 是已下字节基线（续传时 > 0）；进度按 {@code totalSize} 算，
     * {@code totalSize<=0}（chunked / 无 Content-Length）时 progress 留 0 但字节数照涨。
     * {@code emitter.isDisposed()}（暂停 / 取消）时**立即 return，不 flush** —— 已写进
     * {@code .part} 的字节留在盘上正是续传要的；调用方据 {@code isDisposed()} 跳过 commit。
     *
     * @return 实际写到的总字节数（含 startOffset）。
     */
    /** 单次 read 超过这个时长就记一笔 —— 对端不发数据的指纹（连接卡住 / 对端不响应）。 */
    private static final long READ_STALL_LOG_MS = 2000L;
    /** 整段传输超过这个时长、且均速低于 [SLOW_TRANSFER_MIN_KBPS] 时记一笔。 */
    private static final long SLOW_TRANSFER_MIN_MS = 5000L;
    private static final long SLOW_TRANSFER_MIN_KBPS = 300L;

    private static Request.Builder stagedImageRequest(String url) {
        // 只修改实际网络请求的 host，去重和暂存仍用原 URL。
        return new Request.Builder()
                .url(ceui.lisa.http.ImageHostManager.INSTANCE.rewrite(url))
                .addHeader(Params.MAP_KEY, Params.IMAGE_REFERER);
    }

    private java.util.function.BiConsumer<Long, Long> stagedSliceProgress(DownloadItem item, DownloadEmitter emitter) {
        return new java.util.function.BiConsumer<Long, Long>() {
            private long lastUpdateNs;
            private int lastPercent = -1;

            @Override
            public void accept(Long written, Long total) {
                if (emitter.isDisposed()) return;
                item.setLastByteAtMs(android.os.SystemClock.elapsedRealtime());
                int percent = (int) (written * 100 / total);
                long now = System.nanoTime();
                if (percent != lastPercent || now - lastUpdateNs >= 500_000_000L) {
                    lastPercent = percent;
                    lastUpdateNs = now;
                    reportProgress(item, percent, written, total, false, emitter);
                }
            }
        };
    }

    private long pumpBytes(InputStream in, OutputStream out, DownloadItem item,
            long startOffset, long totalSize, boolean localCopy, DownloadEmitter emitter) throws IOException {
        byte[] buffer = new byte[8192];
        long downloaded = startOffset;
        int lastProgress = 0;
        long lastUpdateNs = 0L;
        final long startedNs = System.nanoTime();
        while (true) {
            // read 和 write 必须分开计时。合成一个数分不清是"链路不吐数据"还是"本地写卡住"
            // —— 写慢会顶满 socket 接收缓冲，反过来让下一次 read 也变慢，两者症状一样。
            long readStart = System.nanoTime();
            int n = in.read(buffer);
            long readMs = (System.nanoTime() - readStart) / 1_000_000L;
            if (n == -1) {
                if (readMs >= READ_STALL_LOG_MS) {
                    Common.showLog("[DL-STALL] 收尾 read 停顿 " + readMs + "ms 已下=" + downloaded
                            + "/" + totalSize + " name=" + item.getName());
                }
                break;
            }
            if (emitter.isDisposed()) {
                return downloaded;
            }
            long writeStart = System.nanoTime();
            out.write(buffer, 0, n);
            long writeMs = (System.nanoTime() - writeStart) / 1_000_000L;
            if (readMs >= READ_STALL_LOG_MS || writeMs >= READ_STALL_LOG_MS) {
                Common.showLog("[DL-STALL] read=" + readMs + "ms write=" + writeMs + "ms 已下="
                        + downloaded + "/" + totalSize + " name=" + item.getName());
            }
            downloaded += n;
            // 断流计时起点：IO 线程上"真正读到字节"的时刻。UI 端读它算已断流秒数 —— 起点钉在源头，
            // 不受"进度回调要 postMain + 500ms 节流"影响，主线程再忙也不会让断流读秒偏晚。
            item.setLastByteAtMs(android.os.SystemClock.elapsedRealtime());
            long nowNs = System.nanoTime();
            int progress = totalSize > 0 ? (int) (downloaded * 100 / totalSize) : 0;
            boolean pctChanged = totalSize > 0 && progress != lastProgress;
            boolean timeElapsed = (nowNs - lastUpdateNs) > 500_000_000L; // 500ms
            if (pctChanged || timeElapsed) {
                lastProgress = progress;
                lastUpdateNs = nowNs;
                reportProgress(item, progress, downloaded, totalSize, localCopy, emitter);
            }
        }
        // 字节已读完，不再等对端：清掉断流戳。之后还有 commit（insert 建目标行、整段拷
        // stage → 目标），这段本地耗时期间行仍是 DOWNLOADING，不清就会被读成「已断流N/10s」。
        item.setLastByteAtMs(0L);
        out.flush();
        logIfSlowTransfer(item, startOffset, downloaded, totalSize, localCopy, startedNs);
        return downloaded;
    }

    /**
     * 整段传输偏慢时记一笔。
     *
     * 单次 read 的停顿阈值抓不到"每次 read 都很短、但整体就是慢"的形态：实测过一次
     * 续传 1.8MB 花了 10.4 秒（178 KB/s，同一份日志里的全新下载是 2–4 MB/s），那种
     * 情况每次 read 只有几十毫秒，只有"总时长 + 均速"能把它刻画出来。{@code localCopy}
     * 是本地文件复制，慢的原因不在这条链路上，跳过。
     */
    /**
     * 这次传输算不算"整段偏慢"。
     *
     * 抽成 static 是为了让阈值能被单测钉住，而不是只能靠读代码：本地复制不算（慢的原因
     * 不在这条链路上）、时长不够不算、没有有效字节不算、均速达标不算。均速用
     * {@code bytes/ms}，数值上就是 KB/s。
     */
    static boolean isSlowTransfer(long tookMs, long transferredBytes, boolean localCopy) {
        if (localCopy) return false;
        if (tookMs < SLOW_TRANSFER_MIN_MS) return false;
        if (transferredBytes <= 0) return false;
        return (transferredBytes / tookMs) < SLOW_TRANSFER_MIN_KBPS;
    }

    private void logIfSlowTransfer(DownloadItem item, long startOffset, long downloaded,
            long totalSize, boolean localCopy, long startedNs) {
        long tookMs = (System.nanoTime() - startedNs) / 1_000_000L;
        long bytes = downloaded - startOffset;
        if (!isSlowTransfer(tookMs, bytes, localCopy)) return;
        Common.showLog("[DL-SLOW] 整段偏慢 用时=" + tookMs + "ms 本次下=" + bytes
                + "B 进度=" + downloaded + "/" + totalSize + " 均速=" + (bytes / tookMs)
                + "KB/s name=" + item.getName());
    }

    private void reportProgress(DownloadItem item, int percent, long downloaded, long total,
            boolean localCopy, DownloadEmitter emitter) {
        if (emitter.isDisposed()) return;
        postMain(() -> {
            // 暂停/重试以后迟到的共享进度不能把旧任务重新标成 DOWNLOADING。
            if (emitter.isDisposed()) return;
            // 显示任务可能已到 99%；随后本地复制不能把下载列表的进度拉回 0%。
            int progress = localCopy ? Math.max(item.getNonius(), percent) : percent;
            item.setNonius(progress);
            item.setCurrentSize(downloaded);
            item.setTotalSize(total);
            item.setState(DownloadItem.DownloadState.DOWNLOADING);
            ManagerReactive.invalidateProgress();
            try {
                Callback<DownloadProgress> callback = getCallback(item.getUuid());
                if (callback != null) callback.doSomething(new DownloadProgress(progress, downloaded, total));
            } catch (Exception e) {
                Common.showLog("Manager progress callback error: " + e.getMessage());
            }
        });
    }

    /**
     * stage → 目标 Uri 一次性串行 copy。读循环已走完，不再有 TCP 反压；commit 串行
     * 只是几十 ms。{@code emitter.isDisposed()} 时中途 return（不删 stage，留给续传）。
     */
    private void commitStageToTarget(Context context, java.io.File stageFile, Uri targetUri,
            DownloadEmitter emitter) throws IOException {
        long t0 = System.nanoTime();
        java.io.FileInputStream stageIn = null;
        OutputStream mediaOut = null;
        try {
            stageIn = new java.io.FileInputStream(stageFile);
            mediaOut = context.getContentResolver().openOutputStream(targetUri, "w");
            if (mediaOut == null) {
                throw new IOException("staging commit: openOutputStream null for " + targetUri);
            }
            byte[] copyBuf = new byte[64 * 1024];
            int n;
            while ((n = stageIn.read(copyBuf)) != -1) {
                if (emitter.isDisposed()) return;
                mediaOut.write(copyBuf, 0, n);
            }
            mediaOut.flush();
            // 同 runDirectTransfer：close 失败 = 目标文件没写全，必须让 commit 失败而不是悄悄吞掉。
            mediaOut.close();
            mediaOut = null;
        } finally {
            closeQuietly(mediaOut);
            closeQuietly(stageIn);
        }
        Common.showLog("[STAGED-DL] commit done ms=" + (System.nanoTime() - t0) / 1_000_000L
                + " dst=" + targetUri);
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try { c.close(); } catch (Exception ignored) {}
        }
    }

    private static void runCatchingDelete(java.io.File f) {
        if (f != null) {
            try { f.delete(); } catch (Exception ignored) {}
        }
    }

    /**
     * 判定本次下载是否走本地 staging（先落 {@code .part}，commit 时才 {@link DownloadFileFactory#insert()}）：
     * 仅由目标是否 {@code content://} 语义决定，与并发数无关 —— 单流 content:// 同样走 staging，
     * 避免暂停/失败留下 0 字节 {@code .pending} 行并提供统一续传落点；{@code file://} 与动图 zip 走直写。
     *
     * package-private 供同包单测直接校验生产判定口径。
     */
    static boolean shouldUseStaging(DownloadFileFactory factory) {
        return factory != null && factory.targetIsContent();
    }

    /**
     * 打开 staging .part 文件做写入，兜底 cacheDir 被外部抹掉的情形。
     *
     * Android 在低存储时会主动清 app 的 cacheDir，用户也能从「设置→应用→
     * 清除缓存」一键清掉，第三方清理软件、StorageManager.allocateBytes 触发
     * 的回收同理。批量队列在 PENDING 排队若干分钟到几小时是常态（issue #885
     * 截图里 34 条 PENDING），等真正调度到时 staging_dl 子目录大概率已经被
     * 抹掉。FileOutputStream 不会递归建目录 → ENOENT 直接抛，整批 FAILED。
     *
     * 这里捕到 FNF 后看 effectivePassSize:
     *   - == 0：从头下，request 没带 Range 头。重建父目录后开新文件，零数据
     *     损失。即便 mkdirs 又失败（权限 / 磁盘满），原 FNF 照 throw，外层
     *     onError 走标 FAILED 流程，不会比修前更差。
     *   - >  0：续传，request 已经带 Range:bytes={N}- 头让服务器跳过前 N
     *     字节。父目录没了 = stage 前 N 字节也没了，重建空目录硬接着写会
     *     落出一张 (totalSize - N) 字节的损坏图、commit 进相册。不能救，
     *     直接 throw 让 retry path 再进来一次 —— 下次 stageFile.length()==0
     *     自然走整段重下。
     *
     * package-private 是给同包测试 (ManagerStagingConcurrencyTest) 直接调，
     * 不暴露给外部。
     */
    static java.io.FileOutputStream openStageStream(
            java.io.File stageFile, long effectivePassSize) throws IOException {
        final boolean append = effectivePassSize > 0;
        try {
            return new java.io.FileOutputStream(stageFile, append);
        } catch (java.io.FileNotFoundException fnf) {
            if (append) throw fnf;
            java.io.File parent = stageFile.getParentFile();
            if (parent != null && (parent.isDirectory() || parent.mkdirs())) {
                return new java.io.FileOutputStream(stageFile, false);
            }
            throw fnf;
        }
    }

    private String uuid;
    private long currentIllustID;

    public long getCurrentIllustID() {
        return currentIllustID;
    }

    public String getUuid() {
        return uuid;
    }

    private final Map<String, Callback<DownloadProgress>> mCallback = new HashMap<>();

    public Callback<DownloadProgress> getCallback(String uuid) {
        return mCallback.getOrDefault(uuid, null);
    }

    public void clearCallback() {
        mCallback.clear();
    }

    public void setCallback(Callback<DownloadProgress> callback) {
        mCallback.put("", callback);
    }

    public void setCallback(String uuid, Callback<DownloadProgress> callback) {
        mCallback.put(uuid, callback);
    }

    public List<DownloadItem> getContent() {
        return content;
    }

    /**
     * 是否有这个 uuid 的活动 disposable。QueueDownloadManager 的 retry path 用这个
     * 区分"冷启动 Manager.restore 带回的 stranded DOWNLOADING（无 handle，应翻 INIT
     * 重发）"vs"真在跑的 DOWNLOADING（有 handle，**绝不能**翻 INIT，否则 pump 会
     * 再 dispatch 一条传输任务，跟原 chain 抢同一个 stage 文件 / targetUri）"。
     *
     * 正在派发（[dispatching]：已置 DOWNLOADING、句柄还在 IO → 主线程路上）同样算在跑，
     * 跟 {@link #resurrectIfStranded} 的判据保持一致，否则 retry path 会在这段窗口里
     * 把它翻 INIT，复现同 uuid 两条传输。
     */
    public boolean isRunningHandle(String uuid) {
        return handles.containsKey(uuid) || dispatching.containsKey(uuid);
    }

    /**
     * 队列外写同一张图的入口（大图页「保存这一张」）借用 {@link #activeStageKeys} 的同 url
     * 单主锁，免得和这里的传输同时写同一个模板目标（#1312）。抢到返回 true，用完必须
     * {@link #releaseUrlWrite}。占着期间这条 url 开传会走「stage key busy」判失败：QueueDownloadManager
     * 派的页由队列自动重试，直接 addTask(s) 进来的（详情页「下载全部」）停在 FAILED 等用户重试。
     */
    public boolean tryAcquireUrlWrite(String url) {
        return activeStageKeys.add(StageStore.keyForUrl(url));
    }

    public void releaseUrlWrite(String url) {
        activeStageKeys.remove(StageStore.keyForUrl(url));
    }
}
