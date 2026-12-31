package ceui.lisa.activities;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;

import ceui.pixiv.utils.SystemBars;
import com.google.firebase.analytics.FirebaseAnalytics;
import com.google.gson.Gson;
import com.hjq.toast.Toaster;

import com.getkeepsafe.relinker.ReLinker;
import com.tencent.mmkv.MMKV;

import androidx.annotation.NonNull;

import ceui.lisa.BuildConfig;
import ceui.lisa.R;

import ceui.lisa.helper.ShortcutHelper;
import ceui.lisa.helper.ThemeHelper;
import ceui.lisa.notification.NetWorkStateReceiver;
import ceui.lisa.utils.Local;
import ceui.lisa.utils.SafeToastStrategy;
import ceui.lisa.utils.Settings;
import ceui.pixiv.services.ServicesProvider;
import ceui.pixiv.db.EntityWrapper;
import ceui.pixiv.debug.TimberFileLog;
import ceui.pixiv.session.SessionManager;
import ceui.pixiv.utils.NetworkStateManager;
import ceui.pixiv.progress.ProgressTracker;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import dagger.hilt.android.HiltAndroidApp;
import javax.inject.Inject;

import okhttp3.OkHttpClient;
import timber.log.Timber;

import static ceui.lisa.utils.Local.LOCAL_DATA;

import org.jetbrains.annotations.NotNull;

/**
 * Where the app code starts.
 *
 * <p>{@link HiltAndroidApp}：进程级服务由 Hilt 构造并注入本类，再经 {@link ServicesProvider}
 * 暴露给还没迁到注入的调用方。onCreate 只负责按顺序 <em>启动</em> 它们（start / install / bootstrap）。
 * EntityWrapper 仍在 onCreate 的固定位置手工构造（initialize 时机有讲究），不归 Hilt，
 * 经 {@link ceui.pixiv.services.ServicesModule} 桥接进图里。
 * */
@HiltAndroidApp
public class Shaft extends Application implements ServicesProvider, androidx.work.Configuration.Provider {

    public static Settings sSettings;
    public static Gson sGson;
    public static SharedPreferences sPreferences;
    protected NetWorkStateReceiver netWorkStateReceiver;
    @Inject NetworkStateManager networkStateManager;
    private OkHttpClient mOkHttpClient;
    private OkHttpClient imageLoadingOkHttpClient;
    /**
     * 图片 / 下载进度的订阅表，挂在 {@link #getOkHttpClient()} 的 network interceptor 上。
     * 进程内只此一份：拦截器装在哪个 client 上，订阅就得去同一个实例（见 GlideImageFetcher）。
     * 订阅者回调跑在下载线程上，它自己抛异常只记日志，不能把一次好端端的下载判成失败。
     */
    private final ProgressTracker downloadProgress = new ProgressTracker(
            ProgressTracker.DEFAULT_REFRESH_INTERVAL_MS,
            ceui.pixiv.progress.Clock.MONOTONIC,
            e -> {
                Timber.e(e, "download progress listener crashed");
                return kotlin.Unit.INSTANCE;
            });
    private static MMKV mmkv;
    // 进程级服务由 Hilt 以 @Singleton 构造，在 super.onCreate() 那一刻注入（Hilt 不能注入 private 字段）。
    // 构造契约见 ServicesProvider：廉价、不做 IO、不依赖本类 onCreate 里后续才就绪的状态。
    @Inject ceui.pixiv.ui.translate.MangaTranslateModels mangaTranslateModels;
    @Inject ceui.pixiv.ui.translate.MangaBatchTranslateCenter mangaBatchTranslateCenter;
    @Inject ceui.pixiv.ui.fanbox.FanboxWebBridge fanboxWebBridge;
    @Inject ceui.pixiv.ui.bulk.QueueDownloadManager queueDownloadManager;
    @Inject dagger.Lazy<ceui.pixiv.download.DownloadForeground> downloadForeground;
    @Inject ceui.pixiv.actions.PixivActionQueue pixivActionQueue;
    // 退到后台时释放不可见页面上的位图（Play Vitals 缓存态位图内存），见类注释。
    private final ceui.pixiv.cache.BackgroundBitmapReleaser bitmapReleaser =
            new ceui.pixiv.cache.BackgroundBitmapReleaser();
    // 进程级通信容器与动图变体 topic 均由 Hilt 以 @Singleton 构造并注入本类。
    @Inject ceui.pixiv.communication.CommunicationScope communicationScope;
    @Inject ceui.pixiv.communication.EventTopic<ceui.pixiv.ui.bulk.UgoiraVariantChanged> ugoiraVariantChangeTopic;
    @Inject ceui.pixiv.events.AppEventBus appEventBus;
    @Inject ceui.pixiv.db.discovery.ProfileManager profileManager;
    @Inject ceui.pixiv.db.discovery.DiscoveryPool discoveryPool;
    @Inject ceui.pixiv.actions.AccountOnlineReportOutbox accountOnlineReportOutbox;
    @Inject dagger.Lazy<ceui.pixiv.ui.history.HistorySync> historySync;
    @Inject dagger.Lazy<ceui.pixiv.sync.CloudSyncManager> cloudSyncManager;
    @Inject ceui.pixiv.db.BrowseHistoryImport browseHistoryImport;
    @Inject dagger.Lazy<ceui.pixiv.db.WatchLaterRepository> watchLaterRepository;
    @Inject ceui.pixiv.nana7mi.host.ShaftNana7miSession nana7miSession;
    @Inject ceui.pixiv.actions.Nana7miSearchTelemetry nana7miSearchTelemetry;
    @Inject ceui.pixiv.config.RemoteAppConfig remoteAppConfig;
    @Inject ceui.pixiv.shaftapi.RankTicketProvider rankTicketProvider;
    @Inject ceui.pixiv.events.EventReporter eventReporter;
    @Inject ceui.pixiv.shaftapi.WorkHarvester workHarvester;
    @Inject ceui.pixiv.chat.api.ShaftChatGateway chatGateway;
    @Inject ceui.pixiv.sticker.StickerRepository stickerRepository;
    @Inject ceui.pixiv.db.mirror.BookmarkMirrorService bookmarkMirror;
    @Inject ceui.pixiv.ui.novel.reader.settings.ReaderFontRepository readerFontRepository;
    @Inject ceui.lisa.update.ApkDownloadManager apkDownloadManager;
    @Inject ceui.pixiv.analytics.Analytics analytics;
    @Inject ceui.lisa.http.CfPreferredEdgeController cfPreferredEdgeController;
    @Inject ceui.lisa.http.CfEdgeDiscovery cfEdgeDiscovery;
    @Inject ceui.lisa.http.ImageEdgeRouteNotice imageEdgeRouteNotice;
    @Inject ceui.pixiv.db.DbStallRecordStore dbStallRecordStore;
    @Inject ceui.pixiv.db.DbStallBanner dbStallBanner;

    private EntityWrapper entityWrapper;

    @Override
    public @NotNull androidx.work.Configuration getWorkManagerConfiguration() {
        return new androidx.work.Configuration.Builder().build();
    }

    @Override
    public ceui.pixiv.communication.CommunicationScope getCommunicationScope() {
        return communicationScope;
    }

    @Override
    public @NotNull ceui.pixiv.events.AppEventBus getAppEventBus() {
        return appEventBus;
    }

    @Override
    public @NotNull ceui.pixiv.communication.EventPublisher<ceui.pixiv.ui.bulk.UgoiraVariantChanged> getUgoiraVariantChangePublisher() {
        return ugoiraVariantChangeTopic.getPublisher();
    }

    @Override
    public @NotNull ceui.pixiv.communication.EventSource<ceui.pixiv.ui.bulk.UgoiraVariantChanged> getUgoiraVariantChanges() {
        return ugoiraVariantChangeTopic.getSource();
    }

    /**
     * 主线程一直不 idle 时的兜底延时，只为「永远等不到 idle」这个病态情况存在。
     *
     * <p>取 5 秒是量出来的：Pixel 8 上首帧落在 ~1.2s，IdleHandler 紧跟其后回调，
     * 兜底根本不会触发。取过 1 秒，结果是兜底反而抢在首帧之前跑，等于没延迟——
     * 这个值必须明显大于首帧耗时，否则整个延迟批白做。
     */
    private static final long DEFERRED_INIT_BACKSTOP_MS = 5000L;
    /** 旧 widget 的 WorkManager 残留已清理过的标志，见 {@link #runDeferredInit()}。 */
    private static final String LEGACY_WIDGET_WORK_CLEARED_KEY = "legacy_widget_work_cleared_v1";

    /** 见 {@link #runDeferredInit()}。只在主线程读写。 */
    private boolean deferredInitDone = false;
    /**
     * 最近一个 created / resumed 的 Activity，仅供 {@link #runDeferredInit()} 里
     * InAppBanners 补装 banner 宿主用。onActivityDestroyed 里清掉，不会漏 Activity。
     */
    @SuppressLint("StaticFieldLeak")
    private Activity currentActivity;
    /** 存活的 Activity 栈（由 synchronized(aliveActivities) 保护），用于栈顶销毁时回退到次栈顶存活页。 */
    private final java.util.ArrayList<Activity> aliveActivities = new java.util.ArrayList<>();
    /** 前台可见的 Activity 数量，用于检测切入后台并触发轻量级落盘/上报冲刷（只在主线程读写）。 */
    private int startedActivityCount = 0;

    /**
     * 全局context
     */
    @SuppressLint("StaticFieldLeak")
    private static Context sContext = null;

    public static Context getContext() {
        return sContext;
    }

    /**
     * 当前前台 Activity（onActivityCreated / onActivityResumed 记，onActivityDestroyed 清）。
     *
     * 给「没有 View 上下文也要弹窗」的进程级提示用 —— 目前是
     * {@link ceui.pixiv.db.DbCallTracker} 的库卡顿提示。可能为 null（刚启动、页面正在销毁），
     * 调用方必须自己判空并检查 isFinishing / isDestroyed。
     */
    public static Activity getCurrentActivity() {
        // sContext 就是本 Application（Application.getApplicationContext() 返回自身），
        // 但签名上是 Context，这里显式判一次类型，别让调用方各自 cast。
        if (!(sContext instanceof Shaft)) return null;
        Shaft app = (Shaft) sContext;
        Activity top = app.currentActivity;
        if (top != null && !top.isFinishing() && !top.isDestroyed()) {
            return top;
        }
        synchronized (app.aliveActivities) {
            for (int i = app.aliveActivities.size() - 1; i >= 0; i--) {
                Activity candidate = app.aliveActivities.get(i);
                if (!candidate.isFinishing() && !candidate.isDestroyed()) {
                    return candidate;
                }
            }
        }
        return top;
    }

    /**
     * 静默关闭除 [keep] 之外所有存活的 Activity（零退场动画）。
     *
     * <p>供账号切换无缝转场使用：新 {@link MainActivity} 同栈启动并在首帧画出不透明跃迁幕布后调用，
     * 在不触发 {@code FLAG_ACTIVITY_CLEAR_TASK} 系统开屏启动窗（日间亮天蓝 {@code #10B7F5}）的前提下，
     * 干净清掉上一账号残留的任务栈。
     */
    public void finishActivitiesExcept(@NonNull Activity keep) {
        final java.util.List<Activity> snapshot;
        synchronized (aliveActivities) {
            snapshot = new java.util.ArrayList<>(aliveActivities);
        }
        for (Activity act : snapshot) {
            if (act == keep || act.isFinishing() || act.isDestroyed()) {
                continue;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                act.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0);
            }
            act.finish();
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                act.overridePendingTransition(0, 0);
            }
        }
    }

    /**
     * 在 super.attachBaseContext 之前：预热 SharedPreferences（见 [prefetchPreferences]）、
     * init MMKV，再用 [AppLocales.wrapWithSavedLocale] 包出正确 locale 的 base context。
     *
     * 三者顺序有意义：预热排最前，它只是「起个后台加载线程」，紧随其后的 MMKV native 初始化
     * 和 locale 包装正好用来盖住那次磁盘读。
     *
     * 影响：Application Context 的 Resources 从进程启动就是正确 locale —— 任何走
     * `Shaft.sApplicationContext.getString(...)` / `Common.showToast(...)` 之类的代码路径在
     * Application Context 上拿 string 都直接是用户选定的语言，不需要等下次冷启再补。
     *
     * MMKV.initialize 提前到 attachBaseContext 是 OK 的：onCreate 里那次重复调用幂等无害；
     * Pixiv-Shaft 的 ContentProvider 只有 androidx FileProvider，不依赖 MMKV，无时序冲突。
     *
     * 出错绝对吞掉 —— attachBaseContext 抛异常会让整个进程起不来。
     */
    @Override
    protected void attachBaseContext(Context base) {
        try {
            prefetchPreferences(base);
        } catch (Throwable ignored) {
            // onCreate 里有 null 兜底，纯预热失败不该影响启动。
        }
        try {
            // sGson 从 onCreate 提前到这里：下面要起后台线程预热 Settings 的 Gson 适配器链，
            // 那一步必须有一个已经在位的 Gson 实例（Gson 的适配器缓存是按实例存的）。
            // new Gson() 只是建个空壳，很便宜。
            sGson = new Gson();
            warmSettingsAdapter();
        } catch (Throwable ignored) {
            // 预热失败不影响正确性：onCreate 里的 getSettings 会走同步路径。
        }
        try {
            initMMKV(base);
        } catch (Throwable ignored) {
            // Application.onCreate 里还会再 init 一次兜底。
        }
        super.attachBaseContext(ceui.pixiv.i18n.AppLocales.INSTANCE.wrapWithSavedLocale(base));
    }

    /**
     * 尽可能早地把 local_data 这份 SharedPreferences 建出来，只为触发它的后台加载。
     *
     * <p>{@code SharedPreferencesImpl} 的构造函数里就会起线程去读、解析 XML，而所有
     * getter 都要在一个 latch 上等它读完。实测 {@code Local.getSettings()} 里那次
     * {@code getString} 有 ~42ms 花在等这个 latch 上（Gson 解析本身只占 ~15ms）——
     * 也就是说主线程绝大部分时间是在干等磁盘，不是在算。
     *
     * <p>提到 attachBaseContext 最前面，加载线程就能和后面的 MMKV native 初始化、
     * locale 包装、Gson 类加载并行跑，等主线程真的要读时 latch 多半已经放开。
     *
     * <p>拿 {@code base} 取和之后拿 Application 取的是同一个对象：
     * {@code SharedPreferencesImpl} 缓存是 ContextImpl 里按「包名 + 文件」索引的静态表，
     * 同进程同包必然命中同一份，这里预热的正是稍后要用的那个实例。
     */
    private static void prefetchPreferences(Context base) {
        sPreferences = base.getSharedPreferences(LOCAL_DATA, Context.MODE_PRIVATE);
    }

    /** 后台预热 Settings 适配器链的完成信号；null = 没预热（走同步路径）。 */
    private static volatile CountDownLatch settingsWarmLatch;

    /** 等预热的上限。预热在 attachBaseContext 起跑，主线程 200ms+ 之后才读 Settings。 */
    private static final long SETTINGS_WARM_TIMEOUT_MS = 200L;

    /**
     * 后台预热 Settings 的 Gson 适配器链（配 {@link #awaitSettingsWarm()} 用）。
     *
     * <p>冷启动实测 {@code Local.getSettings()} 里的 {@code gson.fromJson(Settings.class)}
     * 花 ~46ms，其中 ~15ms 是 {@code getAdapter} 反射扫字段、构建整条 TypeAdapter 链。
     * 那一步只读类元数据、不碰数据，可以提前到后台跑——建好的适配器会进 Gson 自己的
     * typeTokenCache，主线程的 fromJson 直接命中，省下这 15ms。
     *
     * <p>注意：这里只能预热适配器，<b>不能</b>顺手解析数据。{@code attachBaseContext} 阶段
     * {@code sContext} 尚未就绪，且后台线程不应触发 {@code Settings} 的 {@code <clinit>}；
     * {@code getAdapter} 只用反射扫字段、不实例化类，所以不会触发 {@code <clinit>}，是安全的。
     */
    private static void warmSettingsAdapter() {
        final CountDownLatch latch = new CountDownLatch(1);
        settingsWarmLatch = latch;
        try {
            new Thread(() -> {
                try {
                    sGson.getAdapter(Settings.class);
                } catch (Throwable ignored) {
                    // 预热失败不影响正确性：主线程的 fromJson 会自己建适配器。
                } finally {
                    latch.countDown();
                }
            }, "shaft-settings-warm").start();
        } catch (Throwable t) {
            // 起不了线程（极端内存压力）就退化成同步路径。
            latch.countDown();
        }
    }

    /**
     * 等 Settings 适配器预热跑完；已经跑完就立即返回。
     *
     * <p>有上限兜底：万一预热线程没被调度，主线程最多等
     * {@link #SETTINGS_WARM_TIMEOUT_MS} 就自己往下走，绝不把启动焊死。
     */
    public static void awaitSettingsWarm() {
        final CountDownLatch latch = settingsWarmLatch;
        if (latch == null) {
            return;
        }
        try {
            latch.await(SETTINGS_WARM_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 用 ReLinker 兜底加载 libmmkv.so。部分华为等 OEM 上系统默认 lib 路径里 dlopen 会报
     * "libmmkv.so not found"（应用分身/存储清理把解压出来的 .so 弄没了、或安装时未正确解压），
     * 直接 MMKV.initialize 抛 UnsatisfiedLinkError 把启动整崩。ReLinker 先走正常 System.loadLibrary，
     * 失败才从 APK 抠出 .so 复制到私有目录按绝对路径加载——健康设备零行为变化，坏设备能救回来。
     */
    private static void initMMKV(Context context) {
        MMKV.initialize(context, libName -> ReLinker.loadLibrary(context, libName));
    }

    private static boolean hasStackFrame(Throwable t, String classNamePrefix) {
        for (StackTraceElement frame : t.getStackTrace()) {
            if (frame.getClassName().startsWith(classNamePrefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Initialize the whole application.
     * */
    /**
     * 给「试验性 · 日志文件」包一层默认崩溃处理器：先把致命崩溃栈**同步**写进日志文件，
     * 再原样交回原来的 handler，崩溃行为本身一点不变（Crashlytics 也在这条链上：它由
     * FirebaseInitProvider 在 Application.onCreate 之前装好，所以这里捕获到的就是它）。
     *
     * **只在开关打开时才装**：关着的时候这一层对用户是纯负担 —— 多一层 lambda 不说，
     * 更要紧的是 TimberFileLog 这个 object 会**等到崩溃那一刻**才第一次类初始化（建线程池 +
     * 主线程 Handler），而崩溃现场（尤其 OOM）正是最不该再去申请资源的时候。
     *
     * 装得晚也不损失任何能力：日志文件是 maybeStart() 之后才异步打开的，在那之前
     * logCrashNow 本来就是空操作。
     */
    private static void installCrashLogHandler() {
        final Thread.UncaughtExceptionHandler originalCrashHandler =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                TimberFileLog.INSTANCE.logCrashNow(thread.getName(), throwable);
            } catch (Throwable ignored) {
            }
            if (originalCrashHandler != null) {
                originalCrashHandler.uncaughtException(thread, throwable);
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();

        // Keep the main Looper alive across the GMS "Unknown calling package name"
        // SecurityException. GMS delivers it on the main thread's Handler, which
        // otherwise unwinds Looper.loop() and kills the process. Re-entering the
        // loop from a catch block is the only way to actually suppress it — a
        // Thread.defaultUncaughtExceptionHandler runs too late.
        new Handler(Looper.getMainLooper()).postAtFrontOfQueue(() -> {
            while (true) {
                try {
                    Looper.loop();
                    return;
                } catch (Throwable t) {
                    if (t instanceof SecurityException
                            && t.getMessage() != null
                            && t.getMessage().contains("Unknown calling package name")) {
                        Timber.w(t, "Suppressed GMS SecurityException on main thread");
                        continue;
                    }
                    // 另一类 GMS 主线程 SecurityException：某些 ROM 上 Play Services
                    // 内部去注册 PermissionManager.OnPermissionsChangedListener，需要系统级
                    // OBSERVE_GRANT_REVOKE_PERMISSIONS 权限，普通应用拿不到，于是 GMS 在
                    // BaseGmsClient 的 onReportServiceBinding 回调里直接把它抛到主线程
                    // Handler，host app 没有任何 API 能阻止。permission 名字够独特，但仍要求
                    // stack 里有 GMS 帧才放过，否则会吞掉应用自己抛的 SecurityException。
                    if (t instanceof SecurityException
                            && t.getMessage() != null
                            && t.getMessage().contains("OBSERVE_GRANT_REVOKE_PERMISSIONS")
                            && hasStackFrame(t, "com.google.android.gms")) {
                        Timber.w(t, "Suppressed GMS permission-listener SecurityException on main thread");
                        continue;
                    }
                    if (t instanceof RuntimeException
                            && t.getMessage() != null
                            && t.getMessage().contains("trying to draw too large")) {
                        Timber.w(t, "Suppressed oversized bitmap draw on main thread");
                        continue;
                    }
                    // Glide GifDrawable race: GifFrameLoader 回收上一帧 bitmap 后，
                    // ImageView 还在用旧的 GifDrawable 跑一次 onDraw，于是
                    // canvas.drawBitmap(null,...) → BaseCanvas.throwIfCannotDraw NPE。
                    // 上游 issue 长期未修，丢一帧好过崩进程。stack 里必须有
                    // GifDrawable 帧才放过，否则会吞掉无关的 NPE。
                    if (t instanceof NullPointerException
                            && t.getMessage() != null
                            && t.getMessage().contains("Bitmap.isRecycled()")
                            && hasStackFrame(t, "com.bumptech.glide.load.resource.gif.GifDrawable")) {
                        Timber.w(t, "Suppressed Glide GifDrawable null-bitmap draw on main thread");
                        continue;
                    }
                    // android.widget.Magnifier.getPosition() NPE：读 selectable/editable
                    // TextView 时长按拖动选择手柄会弹出系统文本放大镜（Magnifier）。拖动过程中
                    // view 被 detach / 布局重算，框架内部的 source Rect 变 null，下一帧放大镜位置
                    // 更新（走主线程 Handler 回调，正是本处重入的 Looper.loop）就在 getPosition()
                    // 里读 Rect.left NPE。小说阅读器 ReaderTextBlockView / NovelScrollReaderView
                    // 开了 setTextIsSelectable(true)，是唯一触发路径；放大镜是框架内部对象，host app
                    // 没有公开 API 能按 view 关掉它，也无法阻止这个 race。丢一帧放大镜好过崩进程——
                    // 下次拖动会重建。用 stack 帧判定而非 message：ART 的 helpful-NPE 文案随 API
                    // 版本变，而 android.widget.Magnifier 里绝不会跑应用自己的代码，帧判定既稳又
                    // 绝不会吞掉 app 自身的 NPE。
                    if (t instanceof NullPointerException
                            && hasStackFrame(t, "android.widget.Magnifier")) {
                        Timber.w(t, "Suppressed text-selection Magnifier NPE on main thread");
                        continue;
                    }
                    // RecyclerView "Inconsistency detected. Invalid view holder adapter
                    // position"：predictive-animation 预布局(dispatchLayoutStep1)在
                    // SmartRefreshLayout + ViewPager 快速滑动 / 重入布局下，RecyclerView 内部
                    // 把 pending insert 和 scrap holder 的偏移对不上时抛的 IOOBE。我们的
                    // notifyItemRangeInserted 计数(beforeLoadSize→afterLoadSize 差值)是对的，
                    // host app 在数据层无法阻止这个框架内部 bug。它会自愈：坏的这帧布局回退后，
                    // 下一帧 Choreographer 重新 onLayout 会按 getItemCount() 干净重建。丢一帧好过
                    // 崩进程。message 文本是 AOSP RecyclerView 写死的，且要求 stack 里有
                    // RecyclerView 帧，绝不会吞掉应用自己抛的 IndexOutOfBoundsException。
                    if (t instanceof IndexOutOfBoundsException
                            && t.getMessage() != null
                            && t.getMessage().contains("Inconsistency detected")
                            && hasStackFrame(t, "androidx.recyclerview.widget.RecyclerView")) {
                        Timber.w(t, "Suppressed RecyclerView layout inconsistency on main thread");
                        continue;
                    }
                    // "Drag shadow dimensions must be positive"：文本选择的拖拽。长按落在
                    // 已选中的文字上时，framework 的 Editor.performLongClick 会走
                    // startDragAndDrop，拖影由 Editor.getTextThumbnailBuilder 现场 inflate 一个
                    // 纯 TextView、setText(选中段) 再 measure 得到；选区只剩换行 / 只剩宽度为 0
                    // 的 span（小说阅读器 ReaderTextBlockView 会往段落间插 '\n' 并挂
                    // ParagraphGapLineHeightSpan、LeadingMarginSpan）时量出来是 0，View
                    // .startDragAndDrop 直接抛 IllegalStateException。和上面的 Magnifier NPE
                    // 同源——都是 setTextIsSelectable(true) 才有的框架内部路径，而
                    // View.startDragAndDrop / startDrag 都是 final，子类没法拦，host app 也无法
                    // 阻止这个 measure 结果。丢掉这一次拖拽好过崩进程，选区本身还在。
                    // 全仓没有任何一处调用拖拽 API（grep startDragAndDrop / DragShadowBuilder
                    // 零命中），这句文案又是 AOSP 写死的，所以按 message 判定不会吞掉自家异常。
                    if (t instanceof IllegalStateException
                            && t.getMessage() != null
                            && t.getMessage().contains("Drag shadow dimensions must be positive")) {
                        Timber.w(t, "Suppressed text-selection drag shadow ISE on main thread");
                        continue;
                    }
                    // android.app.RemoteServiceException$CrashedByAdbException：adb 的
                    // `am crash <pkg>` 或某些 OEM 侧 shell-induced 信号会通过
                    // ActivityThread$H 投递。这条异常的 class 是 @hide，没法 instanceof，
                    // 用 message 文本判定（"shell-induced crash" 是 AOSP 写死的）。
                    // 不能拿 RemoteServiceException 类型粗筛 —— 它的兄弟类
                    // ForegroundServiceDidNotStartInTimeException 等是真 bug，必须照常崩。
                    if (t.getMessage() != null
                            && t.getMessage().contains("shell-induced crash")) {
                        Timber.w(t, "Suppressed shell-induced crash on main thread");
                        continue;
                    }
                    Thread.UncaughtExceptionHandler h =
                            Thread.getDefaultUncaughtExceptionHandler();
                    if (h != null) {
                        h.uncaughtException(Thread.currentThread(), t);
                    }
                    return;
                }
            }
        });

        //初始化context
        sContext = this;
        // sGson 已提前到 attachBaseContext —— 那里要起后台线程预热 Settings 的
        // Gson 适配器链，需要一个已经在位的实例（见 warmSettingsAdapter）。

        // 正常路径下 attachBaseContext 的 prefetchPreferences 已经赋过值（且后台加载
        // 早就在跑了），这里只兜住它抛异常的情况。
        if (sPreferences == null) {
            sPreferences = getSharedPreferences(LOCAL_DATA, Context.MODE_PRIVATE);
        }

        if (BuildConfig.IS_DEBUG_MODE) {
            Timber.plant(new Timber.DebugTree());
        }

        initMMKV(this);
        sSettings = Local.getSettings();
        applyLiquidGlassQuality(sSettings.getLiquidGlassQuality());
        applyHapticSettings(sSettings);

        if (sSettings.isLogFileEnabled()) {
            TimberFileLog.INSTANCE.maybeStart(this);
            installCrashLogHandler();
        }

        // issue #865: 图片加速代理。在 mOkHttpClient 构建前把持久化的模式/自定义 host
        // 灌进 ImageHostManager —— requiresStandardClient() 靠它决定是否给图片客户端
        // 装直连覆盖，运行期 GlideUrlChild.rewrite 也读它。设置页改了只写 Settings，
        // 下次启动经此 hydrate 生效（图片客户端启动时一次性构建，跟直连开关同款限制）。
        ceui.lisa.http.ImageHostManager.INSTANCE.setModeOrdinal(sSettings.getImageHostMode());
        ceui.lisa.http.ImageHostManager.INSTANCE.setCustomHost(sSettings.getCustomImageHost());

        // 语言：迁旧字段 + 首启 fallback。必须在任何 UI 拉起前。
        ceui.pixiv.i18n.AppLocalesBootstrap.INSTANCE.bootstrap(sSettings);

        // 动图 AI 补帧开关已从 Settings 搬到设备本地（RifePrefs，见其类注释）：把老 JSON 里的
        // ugoiraRifeEnable 一次性迁走，并借这次重新序列化把它从本地 prefs 里挤掉，
        // 于是它不会再进备份 / 云端。必须在 sSettings 赋值之后、任何 UI 拉起之前。
        ceui.pixiv.ui.interpolate.RifePrefs.migrateLegacy(
                sPreferences.getString(Local.SETTINGS, ""), this);

        entityWrapper = new EntityWrapper(this, watchLaterRepository);
        entityWrapper.initialize();

        SessionManager.INSTANCE.initialize();
        browseHistoryImport.start();

        // 批量下载持久化队列（v33）：冷启动恢复 + 单并发消费循环。
        //
        // ⚠️ 不能挪进延迟批：init 内部在发现有 PENDING 行时会调
        // promptResumeOnFirstActivity，那东西是靠注册 ActivityLifecycleCallbacks 等
        // 「下一次 onActivityResumed」来弹恢复确认框的。放到 idle 里注册就晚于首个
        // Activity 的 onResume，恢复弹窗不会出现在首屏，而是等用户下次跳页/切回前台时
        // 突然冒出来。init 自身只有 ~3ms（同步部分只是赋 context + launch）。
        queueDownloadManager.start();

        // 自托管的应用更新下载器（进程级）。必须在这里恢复：
        // 1) 冷启动要把「上次被系统杀掉时还在跑」的记录落成 PAUSED，而不是等用户
        //    打开 sheet 才发现状态还写着 RUNNING；
        // 2) 「下载完成但当时没有 sheet」的 banner 要等前台，它注册的
        //    ActivityLifecycleCallbacks 得早于第一个 Activity 的 onResume。
        // 本身只读一条 MMKV + stat 几个文件，不进延迟批。
        apkDownloadManager.install();

        // v38 illustId 索引列的一次性存量回填：把老下载记录的 illustId 补上，让
        // “这幅画下过没” 从 illustGson blob 全表 LIKE 扫描（2GB+ 卡）转成走索引。
        // 后台跑、跑完置标志、幂等；跑完前 hasDownloadRecord 用旧 LIKE 兜底。
        ceui.lisa.database.DownloadIdBackfill.runIfNeeded(this);

        // v41 page 列的一次性存量回填（issue #953）：从老记录的 fileName 反解出页码，
        // 让「已存在则跳过」和详情页复用本地文件能按 (illustId, page) 命中老记录，
        // 而不是只对之后新下载的生效。同样后台跑、跑完置标志、幂等。
        ceui.lisa.database.DownloadPageBackfill.runIfNeeded(this);

        // v50 cardKey 列的一次性后台分批回填：避免在开库迁移里整表 UPDATE 重写数 GB 数据。
        ceui.lisa.database.DownloadCardKeyBackfill.runIfNeeded(this);

        // 库「死锁 / 长排队」监测：量的是**真实调用**的耗时（见 DbCallTracker / DbTimingHelperFactory），
        // 不是定时探针 —— 没有调用在飞时一条定时器都不挂。单次调用超过 2s 就在当前页面弹一个
        // 不可取消的提示（带「复制日志」），库恢复后自动关闭。
        ceui.pixiv.db.DbCallTracker.install(dbStallRecordStore, dbStallBanner);

        // 服务端基础配置（pixshaft-api /v1/config）：目前只有借号搜索总开关，让它出问题时
        // 能不发版关掉。拉取全在后台，读到的永远是内存里的最后一个已知值。
        // 安全顺序：必须在 MMKV.initialize 之后（读缓存）、SessionManager.initialize 之后
        // （uid 是灰度分桶键）。
        remoteAppConfig.start();

        // 列表作品元数据两阶段采集（pixshaft-api /v1/works/harvest/{probe,ingest}）。
        // 必须在首个 Activity 拉首页推荐前置位（仅启动一条 IO 协程，主线程零磁盘 IO），
        // 避免冷启动首屏首页+排行榜约 60 条作品在 runDeferredInit 之前被静默丢弃；
        // 默认关闭，由 RemoteAppConfig 下发阈值与开关（GitHub 与 Lite 均参与）。
        workHarvester.start();

        // 「屏蔽此作品」名单预热：判定跑在列表 bind 的热路径上（同步读内存 Set），名单本身来自
        // Room，这里提前读好，免得首屏第一次 bind 在主线程查库。顺带把老 MMKV 遮罩名单
        // 迁进 Room（一次性，见 MutedWorkStore）。warmUp 自己排到 store 的落库线程上跑，
        // 不用在这里另起一条。
        ceui.pixiv.ui.common.MutedWorkStores.warmUp();

        // 「这件作品有没有离线快照」索引预热：瀑布流卡片 bind 时只读内存 Map（滚动热路径，
        // 不能碰磁盘），这里把整库 manifest 的扫描排到后台线程，扫完自己 bump 版本号让
        // 已绑好的卡片补上快照标记。列表页建视图时还会再调一次兜底（幂等）。
        ceui.pixiv.snapshot.SnapshotIndex.INSTANCE.ensureLoaded(this);

        // 小说阅读进度索引预热：小说卡片 bind 时只读内存 Map（滚动热路径零 IO），
        // 提前把 MMKV 里的进度扫进内存，免得首屏绑定触发主线程 MMKV 初始化。
        ceui.pixiv.ui.novel.reader.ReaderProgressStore.INSTANCE.ensureLoaded();

        updateTheme();

        ThemeHelper.applyTheme(null, sSettings.getThemeType());

        // 标签原文辨识度：两条存在设备本地 MMKV（TagLegibilityPrefs），witstudio 不依赖 :app、
        // 读不到它，只能在启动时把强度单向推过去。设置页改动后会再推一次。
        ceui.pixiv.ui.settings.TagLegibilityPrefs.applyToWitStudio();

        // Toast 必须同步初始化：Common.showToast 遍布全 app，首帧路径上（未登录提示、
        // deep link 解析失败等）就可能弹，晚于它初始化就是一次没人看见的 toast。
        // 自身只有 ~2ms，不值得为它冒这个险。
        // 用 SafeToastStrategy 兜底 Android 11+ 无前台 Activity 时 SystemToast 的 setView 崩溃。
        Toaster.init(this, new SafeToastStrategy(this));
        int bottomOffset = SystemBars.navBarHeight() + (int) (48 * getResources().getDisplayMetrics().density);
        Toaster.setGravity(Gravity.BOTTOM, 0, bottomOffset);

        // :feeds 列表框架的宿主装配（主题配色 / 空态插画 / 错误文案 / Toast / 网络恢复）。
        // 必须在第一个列表页创建之前——晚了的话先建出来的页面会拿框架的 AOSP 默认配色。
        // 只是给一个 static 字段赋个无状态单例，成本可忽略，不进延迟批。
        // 排在 Toaster.init 之后：showMessage 直接转给 Toaster。
        ceui.pixiv.feeds.host.ShaftFeedHost.INSTANCE.install();

        // Activity 会直接读这个 static，必须在第一个 Activity 之前就位。三个空
        // ConcurrentHashMap，成本可忽略。

        // GA4 页面浏览改为手动上报（manifest 关了 SDK 的自动 screen_view，好按逻辑页面名记），
        // lifecycle callback 必须在第一个 Activity resume 之前挂上，否则丢冷启动首屏。只注册回调，
        // 不碰 FirebaseAnalytics（它在延迟批里 attach，之前的事件先攒着）。
        analytics.install();

        // 应用锁(issue #1197,默认关闭):冷启动 / 从后台回来时盖上锁屏页。必须在第一个 Activity
        // resume 之前注册;依赖 attachBaseContext 里的 MMKV.initialize。锁屏页跟随用户主题色。
        ceui.pixiv.applock.AppLock.install(this, AppThemeStyle::applyTo);
        ceui.lisa.http.HttpDns.installLifecycleObserver(this);

        // 「翻译整部」悬浮小窗(issue #925):每个 Activity 观察 app 级任务状态,有任务才 inflate。
        // 必须在第一个 Activity 创建前注册,否则首屏收不到。
        registerActivityLifecycleCallbacks(new ceui.pixiv.ui.translate.MangaBatchFloatInstaller(mangaBatchTranslateCenter));

        // 「预测性返回」开关:关闭时给 manifest 里声明了
        // enableOnBackInvokedCallback 的 Activity 挂常开返回回调,让系统放弃预测动画。
        // 必须在这里注册——onActivityPreCreated 要早于 Fragment 自己注册返回拦截,
        // 晚一步优先级就反了,草稿保护/退出确认会被全局回调抢先吃掉。
        registerActivityLifecycleCallbacks(new ceui.lisa.helper.PredictiveBackSuppressor());

        // 要跟踪全部 Activity，所以和上面一样放在首个 Activity 之前。
        bitmapReleaser.install(this);

        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(@NonNull Activity activity, Bundle savedInstanceState) {
                // 延迟批里 InAppBanners.bootstrap 要拿它补装 banner 宿主，见 runDeferredInit。
                synchronized (aliveActivities) {
                    aliveActivities.remove(activity);
                    aliveActivities.add(activity);
                }
                currentActivity = activity;
                if (Timber.treeCount() > 0) {
                    StringBuilder sb = new StringBuilder();
                    sb.append("CREATE ").append(activity.getClass().getSimpleName());
                    if (activity.getIntent() != null && activity.getIntent().getExtras() != null) {
                        Bundle extras = activity.getIntent().getExtras();
                        // 外部持有的 PendingIntent（widget、通知）会带着旧版本写入的 Serializable 跨升级回来，
                        // R8 混淆名一变就反序列化失败；这里只是日志，读不出来就记下原因，别让它把页面带崩。
                        try {
                            for (String key : extras.keySet()) {
                                Object val = extras.get(key);
                                sb.append("\n    ").append(key).append(" = ").append(val);
                            }
                        } catch (RuntimeException e) {
                            sb.append("\n    <extras unreadable: ").append(e).append('>');
                        }
                    }
                    Timber.tag("ActivityTracker").d(sb.toString());
                    // [DEBUG-568] recreated=true 表示这个 Activity 是被销毁后重建的（issue #568 复现关键标记）
                    Timber.tag("DEBUG-568").w("CREATE %s@%s recreated=%s | %s",
                            activity.getClass().getSimpleName(),
                            Integer.toHexString(System.identityHashCode(activity)),
                            savedInstanceState != null,
                            memorySnapshot());
                }
            }

            @Override
            public void onActivityStarted(@NonNull Activity activity) {
                startedActivityCount++;
            }

            @Override
            public void onActivityResumed(@NonNull Activity activity) {
                synchronized (aliveActivities) {
                    aliveActivities.remove(activity);
                    aliveActivities.add(activity);
                }
                currentActivity = activity;
                Timber.tag("ActivityTracker").d("RESUME %s", activity.getClass().getSimpleName());
                if (!BuildConfig.IS_LITE) downloadForeground.get().onActivityResumed();
                ceui.pixiv.ui.novel.reader.export.RecentNovelExportTracker.checkAndShowToast(activity);
            }

            @Override
            public void onActivityPaused(@NonNull Activity activity) {}

            @Override
            public void onActivityStopped(@NonNull Activity activity) {
                startedActivityCount = Math.max(0, startedActivityCount - 1);
                if (startedActivityCount == 0 && !activity.isChangingConfigurations()) {
                    workHarvester.flushNow(true);
                }
                // [DEBUG-568] STOPPED 的后台 Activity 才是系统 releaseSomeActivities 的销毁候选
                Timber.tag("DEBUG-568").w("STOP %s@%s",
                        activity.getClass().getSimpleName(),
                        Integer.toHexString(System.identityHashCode(activity)));
            }

            @Override
            public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {
                // [DEBUG-568] 系统准备销毁该 Activity（或进程）前会先保存状态
                Timber.tag("DEBUG-568").w("SAVE_STATE %s@%s",
                        activity.getClass().getSimpleName(),
                        Integer.toHexString(System.identityHashCode(activity)));
            }

            @Override
            public void onActivityDestroyed(@NonNull Activity activity) {
                Activity fallback;
                synchronized (aliveActivities) {
                    aliveActivities.remove(activity);
                    fallback = aliveActivities.isEmpty()
                            ? null
                            : aliveActivities.get(aliveActivities.size() - 1);
                }
                if (currentActivity == activity) {
                    currentActivity = fallback;
                }
                if (Timber.treeCount() > 0) {
                    Timber.tag("ActivityTracker").d("DESTROY %s", activity.getClass().getSimpleName());
                    // [DEBUG-568] 三种销毁情形的区分（issue #568 的核心证据）：
                    //   isFinishing=true                                  → 用户正常返回/关闭
                    //   isFinishing=false + isChangingConfigurations=true → 配置变化（转屏等），ViewModel 存活，不会网络重载
                    //   isFinishing=false + isChangingConfigurations=false→ ★系统主动销毁（内存压力），ViewModel 被清，
                    //                                                        返回时必然触发网络重载 = issue #568 的症状
                    boolean systemKilled = !activity.isFinishing() && !activity.isChangingConfigurations();
                    Timber.tag("DEBUG-568").w("DESTROY %s@%s isFinishing=%s isChangingConfigurations=%s%s | %s",
                            activity.getClass().getSimpleName(),
                            Integer.toHexString(System.identityHashCode(activity)),
                            activity.isFinishing(),
                            activity.isChangingConfigurations(),
                            systemKilled ? " ★★★系统销毁了后台Activity(issue#568触发点)★★★" : "",
                            memorySnapshot());
                }
            }
        });

        scheduleDeferredInit();
    }

    /**
     * 把「首帧不需要」的初始化排到主线程空闲之后。
     *
     * IdleHandler 在首帧画完、消息队列排空的那一刻回调，是「用户已经看到界面」和
     * 「还没有任何交互」之间的窗口，正好用来还这些债。兜底的 postDelayed 是防
     * 主线程一直不 idle（首帧带持续动画、或有人在狂投消息）：那种情况下遥测、
     * 聊天 WS 不能就此永远不启动。两条路都走 {@link #runDeferredInit()}，
     * 里头有幂等标志，谁先到算谁的。
     */
    private void scheduleDeferredInit() {
        Looper.myQueue().addIdleHandler(() -> {
            runDeferredInit();
            return false;   // 只跑一次
        });
        new Handler(Looper.getMainLooper())
                .postDelayed(this::runDeferredInit, DEFERRED_INIT_BACKSTOP_MS);
    }

    /**
     * 延迟批。只在主线程跑（IdleHandler / main Handler 都是），所以 {@link #deferredInitDone}
     * 不需要同步。
     *
     * <p><b>组内顺序仍然有意义</b>，和它们原先在 onCreate 里的相对顺序一致：
     * EventReporter 先于 PixivActionQueue（后者埋点）和 ShaftChatGateway
     * （签 WS URL 要 currentClientId）；ShaftChatGateway 先于 InAppBanners
     * （ChatBannerBridge 订阅 gateway.incoming）。
     *
     * <p>跨组的前置条件（MMKV、SessionManager）在 onCreate 里就已经同步做完，
     * 延迟到这里只会让它们更晚发生，不会更早。
     *
     * <p><b>每一步都过 {@link #step}</b>。原先这些直接写在 onCreate 里，谁抛异常谁把启动
     * 崩掉——响亮、必现、能被崩溃上报抓到。挪进 IdleHandler 之后性质变了：
     * {@code MessageQueue.next()} 自己把 {@code queueIdle()} 包在 try/catch 里，只留一条
     * {@code Log.wtf} 就继续跑（见 AOSP MessageQueue），进程不会崩。也就是说不接住的话，
     * 一次失败会静默吞掉它**后面所有**的初始化（聊天、banner、快捷方式、发现池……），
     * 而 {@link #deferredInitDone} 已经置位，兜底那条路也不会补跑——用户只会觉得
     * 「这些功能今天不见了」，日志里什么都没有。逐个隔离 + 打 error 日志，
     * 让失败既不扩散也不隐身。
     */
    private void step(String name, Runnable body) {
        try {
            body.run();
        } catch (Throwable t) {
            Timber.e(t, "Deferred init step failed: %s", name);
        }
    }

    private void runDeferredInit() {
        if (deferredInitDone) {
            return;
        }
        deferredInitDone = true;

        // WorkManager 已从 App Startup 摘除（避免冷启首帧前唤醒 Room 库与线程池）。
        // 首帧之后在后台线程按需唤醒：
        //  1) 旧 widget 残留清理：磁盘根本没有 androidx.work.workdb 的新装机直接置位，不再为清理建空库；
        //  2) 磁盘已有 workdb（用户开启了 WebDAV 定期备份、桌面小组件或有未完结任务）：
        //     唤醒 WorkManager.getInstance(this)，确保覆盖安装/强杀后 ForceStopRunnable 照常重调度周期任务。
        step("WorkManager.deferred", () -> {
            final boolean needLegacyCleanup = !getMMKV().decodeBool(LEGACY_WIDGET_WORK_CLEARED_KEY, false);
            new Thread(() -> {
                try {
                    boolean hasWorkDb = getDatabasePath("androidx.work.workdb").exists();
                    if (needLegacyCleanup) {
                        if (hasWorkDb) {
                            androidx.work.WorkManager wm = androidx.work.WorkManager.getInstance(this);
                            wm.cancelUniqueWork("illust_grid_widget_work");
                            wm.cancelUniqueWork("illust_grid_widget_work_once");
                        }
                        getMMKV().encode(LEGACY_WIDGET_WORK_CLEARED_KEY, true);
                    } else if (hasWorkDb) {
                        androidx.work.WorkManager.getInstance(this);
                    }
                    ceui.pixiv.workmeta.WorkMetadataMaintenance.schedule(this);
                } catch (Throwable t) {
                    Timber.w(t, "Failed to run deferred WorkManager maintenance");
                }
            }, "shaft-wm-deferred").start();
        });

        // 动图 RIFE 补帧的中间帧目录(cache/rife_work_*)残留清扫。正常路径由播放引擎的
        // finally 兜底删除，但补帧是分钟级满载 GPU，正是最容易被系统杀后台的窗口，被杀就
        // 留下几百 MB 中间 PNG 且没有任何东西会去收。后台跑、失败静默。
        step("UgoiraEngine.sweep", () -> ceui.pixiv.ui.bulk.UgoiraEngine.sweepStaleRifeWork(this));

        step("OriginalImageCache.sweep", () -> ceui.pixiv.cache.OriginalImageCacheManager.sweepAndTrim(this));

        // 社区榜单事件上报（shaft-api-v2）。完全 fire-and-forget，失败静默，
        // 任何崩溃都被它自己捕获。安全顺序：必须在 MMKV.initialize 之后。
        step("EventReporter", eventReporter::start);

        // 收藏/关注的持久化限流队列。这类写操作原本是点一次发一次，连点或批量操作
        // 很容易被 pixiv 429；现在统一排队串行发送，撞限流整队冷却并自动重试，
        // 进程被杀后下次启动继续把没发完的发出去。
        // 安全顺序：必须在 SessionManager.initialize 之后（gate 读登录态）、
        // EventReporter.start 之后（PixivActions 会埋点）。
        step("PixivActionQueue", pixivActionQueue::start);

        // Nana7mi 搜索遥测使用独立的 ActionQueue 数据库和消费循环：同样具备落盘/重试，
        // 但服务端或遥测自身故障绝不能拖慢收藏、关注等用户业务动作。Lite 虽隔离借号流程，
        // 但仍需上报号主自身搜索负载（OwnSearchLoadInterceptor），因此同样需要启动。
        step("Nana7miSearchTelemetry", nana7miSearchTelemetry::start);

        // AccountResponse 上报使用独立的全局 outbox：它不属于当前登录用户，切账号或
        // 登出后也必须继续补报刚 refresh 出来的新 token。Lite 渠道同样需要上报
        // /v1/account/online（仅隔离借号流程本身）。
        step("AccountOnlineReportOutbox", accountOnlineReportOutbox::start);

        step("HistorySync", () -> {
            if (sSettings.isCloudHistorySync() && sSettings.isCloudHistoryConsentShown()) {
                historySync.get();
            }
        });

        // shaft-api-v2 chat WebSocket gateway. App-scoped — 一个 WebSocketManager
        // 全局复用,生命周期与进程一致(匿名协议没有"退登")。必须在
        // EventReporter.start 之后,因为 ShaftHmacAuthProvider 要靠
        // currentClientId() 签 URL,init 同步把 clientId 写好。
        step("ShaftChatGateway", chatGateway::bootstrap);

        // In-app banner system. 必须在 ShaftChatGateway.bootstrap 之后,
        // ChatBannerBridge 订阅 gateway.incoming。
        // 传 currentActivity：它注册的两个 lifecycle callback 现在才挂上，首个 Activity
        // 的 created/resumed 早过去了，不补这一下首屏整场都没有 banner 宿主。
        step("InAppBanners", () -> {
            ceui.pixiv.banner.host.InAppBanners.INSTANCE.bootstrap(
                    this,
                    currentActivity,
                    networkStateManager,
                    chatGateway,
                    apkDownloadManager,
                    dbStallBanner
            );
            // 冷启动时首个 onResume 早于 banner 系统就绪，那条「更新包已下好」的
            // 提示会在 onResume 里被跳过；这里补一次，免得它一直欠到用户下次切页。
            apkDownloadManager.onBannerReady();
            if (imageEdgeRouteNotice != null) imageEdgeRouteNotice.onBannerReady();
        });

        // 网络变化时停掉下载队列。CONNECTIVITY_ACTION 只与下载有关，首帧不需要。
        step("NetWorkStateReceiver", () -> {
            if (netWorkStateReceiver == null) {
                netWorkStateReceiver = new NetWorkStateReceiver();
            }
            IntentFilter filter = new IntentFilter();
            filter.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
            registerReceiver(netWorkStateReceiver, filter);
        });

        try {
            FirebaseAnalytics.getInstance(this).setAnalyticsCollectionEnabled(
                    sSettings.isFirebaseEnable()
            );
        } catch (Exception e) {
            Timber.w(e, "Failed to initialize Firebase Analytics");
        }
        // 接上 SDK、补发首帧前攒下的事件、同步用户属性。必须在上面的 setAnalyticsCollectionEnabled 之后。
        step("Analytics", analytics::attach);

        // 跨端云同步 V2（独立 :sync 模块与 pixiv_sync.db；总开关关闭时零网络请求）。
        step("CloudSyncManager", () -> cloudSyncManager.get().start(currentActivity));

        // Cloudflare 优选域名冷启动复核（仅 github 渠道；若解析结果不在 CF IPv4 段内则禁用并提示无效）。
        step("CfPreferredEdge", cfPreferredEdgeController::startColdStartCheck);

        // 动态快捷方式：getDynamicShortcuts 是一次 binder IPC，O+ 还要现画一张
        // adaptive icon 位图。只有用户长按启动图标才看得到，没有任何理由抢首帧。
        step("ShortcutHelper", ShortcutHelper::addAppShortcuts);

        // 收藏镜像引擎。启动只是把限速循环挂起来等信号：**没有任何一个书架被注册过的设备，
        // 它一个请求都不会发**（书架只在用户真的打开某个收藏页时才注册，见
        // BookmarkMirrorService.ensureShelf）。已注册的书架会从上次落盘的断点续上，
        // 每 5 秒一页，静默地把没拉完的部分拉完。
        // 安全顺序：必须在 SessionManager.initialize 之后（要读登录 uid）。
        step("BookmarkMirror", bookmarkMirror::start);

        // 初始化发现池 + 异步构建用户画像
        step("DiscoveryPool", () -> {
            Timber.d("Discovery/Init >>> initializing DiscoveryPool");
            discoveryPool.initialize();
            Timber.d("Discovery/Init >>> starting ProfileManager.buildProfile on background thread");
            new Thread(() -> {
                try {
                    profileManager.buildProfile();
                    Timber.d("Discovery/Init <<< ProfileManager.buildProfile completed");
                } catch (Exception e) {
                    Timber.e(e, "Discovery/Init <<< ProfileManager.buildProfile FAILED");
                }
            }).start();
        });

        // 冷启动后拉一次 /v1/user/me/state（账号状态）。纯 fire-and-forget：只发一次、
        // IO 线程、内部四重防线吞掉一切异常（见 SelfProfileWarmup）。安全顺序：必须在
        // SessionManager.initialize 之后（onCreate 已同步做完），否则读不到登录态白发一次。
        step("SelfProfileWarmup", ceui.pixiv.session.SelfProfileWarmup::trigger);

        // 贴纸资源预热。**只读本地**：没装过就什么都不做（不发一个请求、不下一个字节），
        // 已经装好的则在这里把校验跑完，免得用户第一次点开贴纸面板要干等几秒。
        step("StickerWarmUp", () -> ceui.pixiv.sticker.StickerWarmUp.trigger(stickerRepository));

        // 同义词词典内置数据自动导入（issue #904）：启动 15 秒后后台静默导入，只导一次
        // （flag 记 MMKV 设备本地，不随 Settings 同步）。合并导入不覆盖用户已有词典。
        // 一次性去重清理（issue #905）：已导入旧版冗余词典的设备，清掉大小写重复/与目标同名的同义词。
        // 双重前置条件：功能总开关打开（默认关闭，普通用户无感知）且本设备有待办（未导入/未清理）——
        // 两个 flag 都已置位的设备不排任务不起线程，保持零开销。
        step("SynonymBuiltinDict", () -> {
            if (sSettings.isSynonymDictEnabled()
                    && (!ceui.pixiv.ui.synonym.SynonymBuiltinDict.isImported()
                            || !ceui.pixiv.ui.synonym.SynonymBuiltinDict.isDeduped())) {
                new Handler(Looper.getMainLooper()).postDelayed(() ->
                        new Thread(() -> {
                            // 先导入后去重：保证旧设备「导入冗余版 → 清理」一次启动内完成
                            ceui.pixiv.ui.synonym.SynonymBuiltinDict.autoImportIfNeeded(this);
                            ceui.pixiv.ui.synonym.SynonymBuiltinDict.dedupeIfNeeded(this);
                        }).start(), 15_000);
            }
        });
    }

    /**
     * [DEBUG-568] 内存快照：Java 堆 + native 堆 + 系统可用内存。
     * 用于把"系统销毁后台 Activity"和"内存压力"在时间线上对齐。
     */
    private static String memorySnapshot() {
        try {
            Runtime rt = Runtime.getRuntime();
            long javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / 1024 / 1024;
            long javaMaxMb = rt.maxMemory() / 1024 / 1024;
            long nativeMb = android.os.Debug.getNativeHeapAllocatedSize() / 1024 / 1024;
            android.app.ActivityManager am = (android.app.ActivityManager)
                    sContext.getSystemService(Context.ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return "mem[java=" + javaUsedMb + "/" + javaMaxMb + "MB native=" + nativeMb
                    + "MB sysAvail=" + (mi.availMem / 1024 / 1024) + "MB lowMemory=" + mi.lowMemory + "]";
        } catch (Throwable t) {
            return "mem[unavailable]";
        }
    }

    /**
     * [DEBUG-568] 把 trim level 翻译成可读名称。
     * RUNNING_CRITICAL(15) 是关键：收到它说明系统内存极度紧张，
     * framework 会顺带销毁本进程的后台 Activity（= issue #568 的触发器）。
     */
    private static String trimLevelName(int level) {
        switch (level) {
            case TRIM_MEMORY_RUNNING_MODERATE: return "RUNNING_MODERATE(5)";
            case TRIM_MEMORY_RUNNING_LOW: return "RUNNING_LOW(10)";
            case TRIM_MEMORY_RUNNING_CRITICAL: return "RUNNING_CRITICAL(15)";
            case TRIM_MEMORY_UI_HIDDEN: return "UI_HIDDEN(20)";
            case TRIM_MEMORY_BACKGROUND: return "BACKGROUND(40)";
            case TRIM_MEMORY_MODERATE: return "MODERATE(60)";
            case TRIM_MEMORY_COMPLETE: return "COMPLETE(80)";
            default: return "UNKNOWN(" + level + ")";
        }
    }

    @Override
    public void onTrimMemory(int level) {
        // 必须先于 super：super 会分发给 Glide / Sketch 的 trim，先把页面上的位图还回去，它们才清得掉。
        bitmapReleaser.onTrimMemory(level);
        super.onTrimMemory(level);
        // [DEBUG-568] 内存压力回调时间线（无 Timber tree 时跳过 ActivityManager Binder IPC）
        if (Timber.treeCount() > 0) {
            Timber.tag("DEBUG-568").w("onTrimMemory %s | %s", trimLevelName(level), memorySnapshot());
        }
        // 字段在 onCreate 里构造；onCreate 中途抛异常时系统仍可能回调这里，判空兜底。
        if (level >= TRIM_MEMORY_BACKGROUND) {
            if (fanboxWebBridge != null) fanboxWebBridge.release();
            if (mangaBatchTranslateCenter != null) mangaBatchTranslateCenter.releaseModelsIfIdle();
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        // [DEBUG-568]
        if (Timber.treeCount() > 0) {
            Timber.tag("DEBUG-568").w("onLowMemory | %s", memorySnapshot());
        }
    }

    /**
     * 图片 / 下载共用的 OkHttp 客户端，首次取用时才构建。
     *
     * <p>两个调用方都不在启动关键路径上：{@code GlideConfiguration.registerComponents}
     * 由 Glide 首次加载图片时触发，{@code Manager} 只在有下载任务时派生。而构建本身在
     * 直连模式下要新建 {@code SSLContext}（拉起 Conscrypt provider），放在 onCreate
     * 里等于让所有用户替「可能永远不加载图片的那一帧」买单。
     *
     * <p>synchronized：Glide 的 registry 初始化不保证在主线程，两个调用方可能并发首次
     * 触发，构建两个 client 会让连接池 / 进度拦截器各存一份。
     */
    public synchronized OkHttpClient getOkHttpClient() {
        if (mOkHttpClient == null) {
            mOkHttpClient = buildOkHttpClient();
        }
        return mOkHttpClient;
    }

    /**
     * 图片 / 动图 / 下载 / 壁纸共用的统一图片客户端。
     *
     * <p>直连且处于 {@code PIXIV_CF}（Cloudflare CDN）模式时，在 {@link #getOkHttpClient()} 之上挂载
     * {@link ceui.lisa.http.CronetInterceptor#installOnImageLoading}（Cronet H3 / ECH / 优选边缘）；
     * 其余模式直接返回 {@link #getOkHttpClient()}，共享同一连接池与 DNS/TLS 配置。
     * 凡请求 {@code i.pximg.net} 媒体资源（含原图、缩略图、动图 zip、壁纸）的链路都应由此派生。
     */
    public synchronized OkHttpClient getImageLoadingOkHttpClient() {
        OkHttpClient base = getOkHttpClient();
        if (sSettings == null || !sSettings.isDirectConnect()
                || !ceui.lisa.http.ImageHostManager.INSTANCE.isCloudflareEdgeMode()) {
            return base;
        }
        if (imageLoadingOkHttpClient == null) {
            OkHttpClient.Builder builder = base.newBuilder();
            ceui.lisa.http.CronetInterceptor.installOnImageLoading(builder, this);
            imageLoadingOkHttpClient = builder.build();
        }
        return imageLoadingOkHttpClient;
    }

    /** 见 {@link #downloadProgress}。要在 {@link #getOkHttpClient()} 那条 client 上发的请求才有进度。 */
    public ProgressTracker getDownloadProgress() {
        return downloadProgress;
    }

    public void trackApiActivity(OkHttpClient.Builder builder) {
        if (cfEdgeDiscovery != null) {
            cfEdgeDiscovery.track(builder, true);
        }
    }

    public void observeImageEdgeDisplay(com.bumptech.glide.GlideBuilder builder) {
        if (imageEdgeRouteNotice == null || sSettings == null || sSettings.isDirectConnect()
                || !ceui.lisa.http.ImageHostManager.INSTANCE.isCloudflareEdgeMode()) return;
        builder.addGlobalRequestListener(imageEdgeRouteNotice.displayListener(
                this::getOkHttpClient,
                () -> cfEdgeDiscovery != null && cfEdgeDiscovery.hasActiveTraffic()));
    }

    private static final int MAX_IDLE_IMAGE_CONNECTIONS = Math.max(24, Settings.MAX_CONCURRENT_DOWNLOADS);
    private static final int MAX_IMAGE_REQUESTS = 128;
    private static final int MAX_IMAGE_REQUESTS_PER_HOST = Math.max(24, Settings.MAX_CONCURRENT_DOWNLOADS);
    private static final long IMAGE_CONNECTION_KEEP_ALIVE_MINUTES = 30L;

    private OkHttpClient buildOkHttpClient() {
        // 退回 H1.1 后同款 AIOOBE 仍在线上复现（栈里已经是 Http1ExchangeCodec.writeRequest），
        // 说明成因不是 H2 帧缓冲，而是一条连接被两个 exchange 同时拿去写请求头。okhttp 连接池
        // 那层改不动，这里兜住崩溃形态：把非 IOException 包成 IOException，让 okhttp 拆掉坏连接、
        // 走 onFailure 而不是从 dispatcher 线程 uncaught 崩进程。详见该类注释。
        // 必须是 network interceptor，且要挂在最外层才能连进度追踪自己的 body 包装一起盖住
        // ——ProgressTracker.install() 内部就是 addNetworkInterceptor，所以得先加自己再交给它。
        // 下载(Manager)、ugoira 由本 client newBuilder() 派生，自动继承；聊天 WebSocket 是独立 client，不在内。
        // Glide 缩略图、原图加载(ResumableOkHttpFetcher)与下载共享同一个 24 槽连接池，
        // 避免列表滑完点进详情时第一张原图遇到空池被迫冷握手；同时放宽 Dispatcher 的
        // maxRequestsPerHost（OkHttp 默认仅 5），给高并发下载与图片加载留足余量。
        okhttp3.Dispatcher imageDispatcher = new okhttp3.Dispatcher();
        imageDispatcher.setMaxRequests(MAX_IMAGE_REQUESTS);
        imageDispatcher.setMaxRequestsPerHost(MAX_IMAGE_REQUESTS_PER_HOST);
        OkHttpClient.Builder glideBuilder = downloadProgress.install(
                new OkHttpClient.Builder()
                        .dispatcher(imageDispatcher)
                        .connectionPool(new okhttp3.ConnectionPool(
                                MAX_IDLE_IMAGE_CONNECTIONS,
                                IMAGE_CONNECTION_KEEP_ALIVE_MINUTES,
                                java.util.concurrent.TimeUnit.MINUTES))
                        .addNetworkInterceptor(new ceui.lisa.http.BufferCorruptionGuardInterceptor()));
        if (cfEdgeDiscovery != null) {
            cfEdgeDiscovery.track(glideBuilder, false);
        } else {
            glideBuilder.eventListener(ceui.pixiv.download.ImageRangeRequestTiming.LISTENER);
        }
        // 图片客户端一律强制 HTTP/1.1。Glide 加载缩略图网格会在单条 H2 连接上并发开大量
        // stream，okhttp 的 Http2Writer 共享帧缓冲在这种高并发下会被写坏，抛出
        // ArrayIndexOutOfBoundsException(okio checkOffsetAndCount / AsyncTimeout.write)导致崩溃。
        // 下载(Manager)、ugoira 早已各自退回 H1.1，这里统一在源头兜住，非直连模式同样生效。
        glideBuilder.protocols(java.util.Collections.singletonList(okhttp3.Protocol.HTTP_1_1));
        // 图片加载(Glide) + 下载(Manager 经 newBuilder() 派生)共用的读超时(秒)。分直连 / 非直连两种
        // 模式，各自默认 = 该模式上界(非直连 10s / 直连 30s)，可在「网络设置 → 图片读超时」里调小，
        // 让对端静默时更早触发超时 → 断点续传重连(「断流立即重连」)。下载 client 继承同源值，UI 的
        // 「已断流N/Ms」分母(Manager.getDownloadReadTimeoutMillis)也随之跟随。
        glideBuilder.readTimeout(
                sSettings.getImageReadTimeoutSeconds(), java.util.concurrent.TimeUnit.SECONDS);
        // issue #865: 直连覆盖(HttpDns 硬编码 210.140.139.x + 无 SNI 的 TLS)只对
        // 原始 i.pximg.net 有效，会打死 pixiv.cat / 自定义反代。所以非 PIXIV 模式下
        // 图片客户端退回系统 DNS + 标准 TLS。API 客户端(Retro/Client 的 Cronet 直连)
        // 与本客户端相互独立，不受影响。
        if (ceui.lisa.http.ImageHostManager.INSTANCE.isCloudflareEdgeMode()) {
            // 图片固定走边缘地址。显式代理仍由 OkHttp 按系统设置处理。
            if (sSettings.isDirectConnect()) {
                glideBuilder.dns(ceui.lisa.http.CfPreferredDns.cloudflareImageEdgeDns());
            } else {
                glideBuilder.dns(ceui.lisa.http.CfPreferredDns.cloudflareImageEdgeDns(okhttp3.Dns.SYSTEM));
            }
        } else if (sSettings.isDirectConnect() && !ceui.lisa.http.ImageHostManager.INSTANCE.requiresStandardClient()) {
            // 官方源保持 HTTP/1.1，使用自定义 DNS 和无 SNI 的 TLS。
            try {
                ceui.lisa.http.TrustAllCertManager trustManager = new ceui.lisa.http.TrustAllCertManager();
                glideBuilder.sslSocketFactory(new ceui.lisa.http.RubySSLSocketFactory(), trustManager);
                glideBuilder.hostnameVerifier((hostname, session) -> true);
            } catch (Exception e) {
                Timber.e(e, "Direct-connect SSL init error");
            }
            glideBuilder.dns(ceui.lisa.http.HttpDns.getInstance());
            glideBuilder.connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS);
        }
        return glideBuilder.build();
    }

    /**
     * Update the theme according to the setting.
     * */
    private void updateTheme() {
        AppThemeStyle.applyTo(this);
    }

    /**
     * 当前主题色的 #RRGGBB。色值收口在 {@link ceui.pixiv.ui.settings.ThemeColorCatalog}——
     * 「主题色彩」列表页读的是同一份，以前这里的 switch 是第二份硬编码，已经和列表页漂了
     * （6 号一处 #F44336 一处 #f44336，Color.parseColor 大小写不敏感所以没人发现）。
     * 越界回落 0 号，与 updateTheme 的 default 分支一致。
     *
     * <p>自定义档（issue #1014）在预设目录之外，所以从
     * {@link ceui.pixiv.ui.settings.CustomThemeColor#currentHex()} 出——它自己负责「自定义没
     * 生效就回落预设目录」，两条路的回落规则保持同义。
     */
    public static String getThemeColor() {
        return ceui.pixiv.ui.settings.CustomThemeColor.currentHex();
    }

    @Override
    public void unbindService(ServiceConnection conn) {
        try {
            super.unbindService(conn);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static MMKV getMMKV() {
        if (mmkv == null) {
            mmkv = MMKV.defaultMMKV();
        }
        return mmkv;
    }

    @Override
    public @NotNull MMKV getPrefStore() {
        return getMMKV();
    }

    @Override
    public @NotNull NetworkStateManager getNetworkStateManager() {
        return networkStateManager;
    }

    @Override
    public @NotNull EntityWrapper getEntityWrapper() {
        return entityWrapper;
    }

    @Override
    public @NotNull ceui.pixiv.ui.translate.MangaTranslateModels getMangaTranslateModels() {
        return mangaTranslateModels;
    }

    @Override
    public @NotNull ceui.pixiv.ui.translate.MangaBatchTranslateCenter getMangaBatchTranslateCenter() {
        return mangaBatchTranslateCenter;
    }

    @Override
    public @NotNull ceui.pixiv.ui.fanbox.FanboxWebBridge getFanboxWebBridge() {
        return fanboxWebBridge;
    }

    @Override
    public @NotNull ceui.pixiv.ui.bulk.QueueDownloadManager getQueueDownloadManager() {
        return queueDownloadManager;
    }

    @Override
    public @NotNull ceui.pixiv.actions.PixivActionQueue getPixivActionQueue() {
        return pixivActionQueue;
    }

    @Override
    public @NotNull ceui.pixiv.db.discovery.ProfileManager getProfileManager() {
        return profileManager;
    }

    @Override
    public @NotNull ceui.pixiv.db.discovery.DiscoveryPool getDiscoveryPool() {
        return discoveryPool;
    }

    @Override
    public @NotNull ceui.pixiv.db.mirror.BookmarkMirrorService getBookmarkMirror() {
        return bookmarkMirror;
    }

    @Override
    public @NotNull ceui.pixiv.actions.AccountOnlineReportOutbox getAccountOnlineReportOutbox() {
        return accountOnlineReportOutbox;
    }

    @Override
    public @NotNull ceui.pixiv.nana7mi.host.ShaftNana7miSession getNana7miSession() {
        return nana7miSession;
    }

    @Override
    public @NotNull ceui.pixiv.actions.Nana7miSearchTelemetry getNana7miSearchTelemetry() {
        return nana7miSearchTelemetry;
    }

    @Override
    public @NotNull ceui.pixiv.config.RemoteAppConfig getRemoteAppConfig() {
        return remoteAppConfig;
    }

    @Override
    public @NotNull ceui.pixiv.shaftapi.RankTicketProvider getRankTicketProvider() {
        return rankTicketProvider;
    }

    @Override
    public @NotNull ceui.pixiv.events.EventReporter getEventReporter() {
        return eventReporter;
    }

    @Override
    public @NotNull ceui.pixiv.shaftapi.WorkHarvester getWorkHarvester() {
        return workHarvester;
    }

    @Override
    public @NotNull ceui.pixiv.chat.api.ShaftChatGateway getChatGateway() {
        return chatGateway;
    }

    @Override
    public @NotNull ceui.pixiv.sticker.StickerRepository getStickerRepository() {
        return stickerRepository;
    }

    @Override
    public @NotNull ceui.pixiv.ui.novel.reader.settings.ReaderFontRepository getReaderFontRepository() {
        return readerFontRepository;
    }

    @Override
    public @NotNull ceui.lisa.update.ApkDownloadManager getApkDownloadManager() {
        return apkDownloadManager;
    }

    @Override
    public @NotNull ceui.pixiv.analytics.Analytics getAnalytics() {
        return analytics;
    }

    public static void applyLiquidGlassQuality(int qualityOrdinal) {
        ceui.pixiv.witstudio.widget.WitLiquidGlassQuality.setDefaultQuality(
                ceui.pixiv.witstudio.widget.WitLiquidGlassQuality.fromOrdinal(qualityOrdinal)
        );
    }

    public static void applyHapticSettings(@androidx.annotation.Nullable Settings settings) {
        if (settings == null) return;
        ceui.pixiv.witstudio.haptic.WitHaptics.configure(
                settings.isHapticControlsEnable(),
                settings.isHapticGesturesEnable(),
                settings.isHapticContentSettledEnable(),
                settings.isHapticOutcomesEnable(),
                settings.isScrollEdgeHapticEnable(),
                settings.isLikeHapticEnable()
        );
    }
}
