package ceui.lisa.http;

import android.content.Context;
import android.util.Log;
import ceui.lisa.BuildConfig;
import ceui.lisa.activities.Shaft;
import ceui.lisa.core.GlideImageTraceId;
import ceui.lisa.utils.Settings;
import ceui.pixiv.imageloader.ImageReadPause;
import timber.log.Timber;

import org.chromium.net.CronetEngine;
import org.chromium.net.CronetException;
import org.chromium.net.UrlRequest;
import org.chromium.net.UrlResponseInfo;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.ProtocolException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.Call;
import okhttp3.Headers;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSink;
import okio.Okio;
import timber.log.Timber;

/**
 * OkHttp Interceptor 将请求通过 Cronet (QUIC/HTTP3) 发送。
 * GFW 对 pixiv SNI 做了 TCP RST，QUIC 走 UDP 可绕过。
 *
 * 边缘 IP 选择、域名映射规则与失败容灾由 {@link CronetEdgeRouter} 统一管理：
 * 所有通过 {@link #installOn(OkHttpClient.Builder, Context)} 安装的客户端共享同一份
 * 活跃边缘引擎，容灾切换后全应用立即可用，无需重启或重建客户端。
 */
public class CronetInterceptor implements Interceptor {

    private static final String TAG = "CronetInterceptor";
    private static final String IMAGE_READ_TAG = "PixivImageCronetRead";
    private static final String IMAGE_STALL_TAG = "PixivImageBodyStall";
    private static final long IMAGE_STALL_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long IMAGE_STALL_REPEAT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final int IMAGE_READ_BUFFER_BYTES = 32 * 1024;
    private static final int MAX_RESPONSE_BYTES = 10 * 1024 * 1024; // 10MB
    private static final long FILE_SPOOL_UPLOAD_THRESHOLD_BYTES = 2L * 1024L * 1024L; // 2MB
    private static final long STALE_UPLOAD_SPOOL_MAX_AGE_MS = TimeUnit.HOURS.toMillis(1L);
    private static final long CANCEL_POLL_MILLIS = 100L;
    private static final long REQUEST_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(30L);

    // Cloudflare Anycast IPs for Pixiv API — shared with HttpDns
    public static final String CF_IP_PRIMARY = "104.18.42.239";
    public static final String CF_IP_SECONDARY = "172.64.145.17";

    private static volatile CronetEdgeRouter sRouter;
    private static final ExecutorService sExecutor = Executors.newFixedThreadPool(4);
    private static final ExecutorService sImageExecutor = Executors.newFixedThreadPool(8);
    private static final Map<String, Integer> sImageCallsByEdge = new ConcurrentHashMap<>();
    private static final ScheduledThreadPoolExecutor sImageStallWatcher = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "pixiv-image-stall");
        thread.setDaemon(true);
        return thread;
    });
    private static final ScheduledThreadPoolExecutor sImageThrottleScheduler = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "pixiv-image-throttle");
        thread.setDaemon(true);
        return thread;
    });

    static {
        sImageStallWatcher.setRemoveOnCancelPolicy(true);
        sImageThrottleScheduler.setRemoveOnCancelPolicy(true);
    }

    /** 边缘探活取消回调（避免依赖高 API level 的函数式接口）。 */
    public interface CancelSignal {
        boolean isCanceled();
    }

    /** 边缘节点探活结果摘要（暴露给网络诊断等调用方，隐藏内部引擎细节）。 */
    public static final class EdgeProbeSummary {
        public final String previousIp;
        public final String selectedIp;
        public final boolean switched;
        public final String protocol;
        public final int httpCode;
        public final long elapsedMs;
        public final boolean engineUnavailable;
        public final List<String> attemptLogs;

        EdgeProbeSummary(
                String previousIp,
                String selectedIp,
                boolean switched,
                String protocol,
                int httpCode,
                long elapsedMs,
                boolean engineUnavailable,
                List<String> attemptLogs
        ) {
            this.previousIp = previousIp;
            this.selectedIp = selectedIp;
            this.switched = switched;
            this.protocol = protocol;
            this.httpCode = httpCode;
            this.elapsedMs = elapsedMs;
            this.engineUnavailable = engineUnavailable;
            this.attemptLogs = attemptLogs;
        }
    }

    /**
     * 直连开启时给 client 挂上 Cronet。引擎不可用时，自动模式退回 OkHttp，
     * 指定 ALPN 时由拦截器报告失败，避免把其他协议当成测试成功。
     */
    public static void installOn(OkHttpClient.Builder builder, Context context) {
        installOn(builder, context, getRouter(context));
    }

    public static void installOnImageLoading(OkHttpClient.Builder builder, Context context) {
        installOn(builder, context, getRouter(context).imageLoadingRouter());
    }

    private static void installOn(OkHttpClient.Builder builder, Context context, CronetEdgeRouter router) {
        CronetEdgeRouter.ManagedEngine handle = router.acquireActiveEngine();
        if (handle != null) {
            handle.release();
        }
        if (handle != null || router.isImageLoadingRouter() || router.getAlpnMode() != CronetAlpnMode.AUTO) {
            File cacheDir = context != null ? context.getApplicationContext().getCacheDir() : null;
            builder.addInterceptor(new CronetInterceptor(router, cacheDir));
        }
    }

    static CronetEdgeRouter getRouter(Context context) {
        CronetEdgeRouter current = sRouter;
        if (current == null) {
            synchronized (CronetInterceptor.class) {
                current = sRouter;
                if (current == null) {
                    current = CronetEdgeRouter.createDefault(context);
                    sRouter = current;
                }
            }
        }
        return current;
    }

    private final CronetEngine fixedEngine;
    private final CronetEdgeRouter router;
    private final File uploadSpoolDir;
    private final CronetAlpnMode alpnMode;

    public CronetInterceptor(CronetEngine engine) {
        this(engine, CronetAlpnMode.AUTO);
    }

    CronetInterceptor(CronetEngine engine, CronetAlpnMode alpnMode) {
        this.fixedEngine = engine;
        this.router = null;
        this.uploadSpoolDir = null;
        this.alpnMode = alpnMode;
    }

    CronetInterceptor(CronetEdgeRouter router) {
        this(router, null);
    }

    CronetInterceptor(CronetEdgeRouter router, File uploadSpoolDir) {
        this.fixedEngine = null;
        this.router = router;
        this.uploadSpoolDir = uploadSpoolDir;
        this.alpnMode = router.getAlpnMode();
    }

    public static CronetAlpnMode getActiveAlpnMode(Context context) {
        return getRouter(context).getAlpnMode();
    }

    public static boolean shouldInterceptHost(String host) {
        if (host == null) {
            return false;
        }
        String lower = host.toLowerCase(Locale.US);
        return CronetEdgeRouter.DIRECT_CONNECT_HOSTS.contains(lower)
                || (ImageHostManager.INSTANCE.isCloudflareEdgeMode()
                        && CronetEdgeRouter.PXIMG_I_HOST.equals(lower));
    }

    /** 当前直连活跃的边缘 IP；尚未初始化引擎时读取已持久化的优选 IP（不触发原生库加载）。 */
    public static String getActiveEdgeIp() {
        CronetEdgeRouter current = sRouter;
        return current != null ? current.getActiveEdgeIp() : CronetEdgeRouter.peekDiscoveredEdgeIp(false);
    }

    static boolean hasActiveRequests() {
        CronetEdgeRouter current = sRouter;
        CronetEdgeRouter image = current != null ? current.initializedImageRouter() : null;
        return current != null && (current.hasActiveRequests() || (image != null && image.hasActiveRequests()));
    }

    public static String getActiveImageEdgeIp() {
        CronetEdgeRouter current = sRouter;
        CronetEdgeRouter image = current != null ? current.initializedImageRouter() : null;
        return image != null ? image.getActiveEdgeIp() : CronetEdgeRouter.peekDiscoveredEdgeIp(true);
    }

    /** 网络切换后清空容灾冷却，让新网络可以立即触发探活切换。 */
    public static void onNetworkChanged() {
        CronetEdgeRouter current = sRouter;
        if (current != null) {
            current.onNetworkChanged();
            CronetEdgeRouter image = current.initializedImageRouter();
            if (image != null) image.onNetworkChanged();
        }
    }

    /** 用户优选 CF 域名/IP 变更或冷启动失效时同步更新活跃边缘 IP。 */
    public static void onPreferredEdgeChanged(Context context) {
        syncEdgeSelection(true, true);
    }

    static void syncEdgeSelection(boolean apiChanged, boolean imageChanged) {
        CronetEdgeRouter current = sRouter;
        if (current != null) {
            if (apiChanged) current.syncUserPreferredEdge();
            CronetEdgeRouter image = current.initializedImageRouter();
            if (imageChanged && image != null) image.syncUserPreferredEdge();
        }
    }

    /** 设置页切换「尝试 ECH」开关后同步原生 ECH 状态并按需重建引擎。 */
    public static void onTryEchChanged(Context context) {
        CronetEdgeRouter current = sRouter;
        if (current != null) {
            current.onTryEchChanged();
            CronetEdgeRouter image = current.initializedImageRouter();
            if (image != null) image.onTryEchChanged();
        }
    }

    /** 当前直连 ECH 运行时状态摘要（供网络诊断与日志读取）。 */
    public static final class EchStatusSummary {
        public final boolean tryEchEnabled;
        public final boolean nativeHooksAvailable;
        public final boolean activeForQuic;
        public final boolean fallbackPlainQuic;
        public final String configSource;
        public final int configBytesLength;
        public final long tcpAcceptedCount;
        public final long tcpRejectedCount;
        public final long quicAcceptedCount;
        public final long quicRejectedCount;
        public final boolean lastAccepted;
        public final boolean lastIsQuic;

        EchStatusSummary(CronetEchCoordinator.StatusSummary summary) {
            this.tryEchEnabled = summary.getTryEchEnabled();
            this.nativeHooksAvailable = summary.getNativeHooksAvailable();
            this.activeForQuic = summary.getActiveForQuic();
            this.fallbackPlainQuic = summary.getFallbackPlainQuic();
            this.configSource = summary.getConfigSource();
            this.configBytesLength = summary.getConfigBytesLength();
            this.tcpAcceptedCount = summary.getTcpAcceptedCount();
            this.tcpRejectedCount = summary.getTcpRejectedCount();
            this.quicAcceptedCount = summary.getQuicAcceptedCount();
            this.quicRejectedCount = summary.getQuicRejectedCount();
            this.lastAccepted = summary.getLastAccepted();
            this.lastIsQuic = summary.getLastIsQuic();
        }
    }

    public static EchStatusSummary getEchStatusSummary(Context context) {
        CronetEdgeRouter current = sRouter;
        if (current == null && context != null) {
            current = getRouter(context);
        }
        if (current == null) {
            return null;
        }
        CronetEchCoordinator.StatusSummary summary = current.getEchStatusSummary();
        return summary != null ? new EchStatusSummary(summary) : null;
    }

    /**
     * 主动探活并尝试切换到可用边缘节点（供网络诊断页或显式恢复调用）。
     * {@code force} 为 true 时跳过冷却期，优先探测当前节点之外的候选地址。
     */
    public static EdgeProbeSummary probeAndSwitchEdgeIp(Context context, boolean force) {
        return probeAndSwitchEdgeIp(context, force, null);
    }

    public static EdgeProbeSummary probeAndSwitchEdgeIp(
            Context context,
            boolean force,
            CancelSignal cancelSignal
    ) {
        return probeAndSwitchRouter(getRouter(context), force, cancelSignal);
    }

    public static EdgeProbeSummary probeAndSwitchImageEdgeIp(
            Context context,
            boolean force,
            CancelSignal cancelSignal
    ) {
        return probeAndSwitchRouter(getRouter(context).imageLoadingRouter(), force, cancelSignal);
    }

    private static EdgeProbeSummary probeAndSwitchRouter(
            CronetEdgeRouter router,
            boolean force,
            CancelSignal cancelSignal
    ) {
        CronetEdgeRouter.ProbeOutcome outcome = router.probeAndSwitch(
                force,
                () -> cancelSignal != null && cancelSignal.isCanceled()
        );
        List<String> logs = new ArrayList<>();
        for (CronetEdgeRouter.ProbeAttempt a : outcome.getAttempts()) {
            if (a.getHttpCode() != null) {
                String proto = a.getProtocol() != null ? a.getProtocol() : "-";
                logs.add(a.getIp() + " -> HTTP " + a.getHttpCode() + " (" + proto + ", " + a.getElapsedMs() + "ms)");
            } else {
                logs.add(a.getIp() + " -> 失败 (" + (a.getError() != null ? a.getError() : "unknown")
                        + ", " + a.getElapsedMs() + "ms)");
            }
        }
        CronetEdgeRouter.ProbeAttempt best = outcome.getSelectedAttempt();
        return new EdgeProbeSummary(
                outcome.getPreviousIp(),
                outcome.getSelectedIp(),
                outcome.getSwitched(),
                best != null ? best.getProtocol() : null,
                best != null && best.getHttpCode() != null ? best.getHttpCode() : -1,
                best != null ? best.getElapsedMs() : 0L,
                outcome.getEngineUnavailable(),
                Collections.unmodifiableList(logs)
        );
    }

    static long requestTimeoutMillis() {
        return REQUEST_TIMEOUT_MILLIS;
    }

    static String buildHostResolverRules(String edgeIp) {
        return CronetEdgeRouter.buildHostResolverRules(edgeIp);
    }

    /** 仅用于仪器化测试模拟当前边缘节点黑洞故障。 */
    static boolean forceEdgeIpForTest(Context context, String edgeIp) {
        return getRouter(context).forceEdgeIpForTest(edgeIp);
    }

    private static boolean isIdempotentMethod(String method) {
        return "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
    }

    private static boolean isCfEdgeIpRestrictedResponse(Response response) {
        if (response == null
                || !CfBlockDetector.mayBeCfEdgeIpRestricted(response.code(), response.headers())) {
            return false;
        }
        try {
            String snippet = response.peekBody(CfBlockDetector.EDGE_RESTRICTED_BODY_PEEK_BYTES).string();
            return CfBlockDetector.isCfEdgeIpRestricted(response.code(), response.headers(), snippet);
        } catch (IOException ignored) {
            return false;
        }
    }

    /** Local request metadata propagated from the original GET to its Range requests. */
    public static final class ImageEdgeAffinity {
        public final String ip;
        public final CronetAlpnMode mode;

        public ImageEdgeAffinity(String ip) {
            this(ip, null);
        }

        public ImageEdgeAffinity(String ip, CronetAlpnMode mode) {
            this.ip = ip;
            this.mode = mode;
        }
    }

    public static ImageEdgeAffinity selectOriginalImageRecovery(Response response) {
        return selectOriginalImageRecovery(response, Collections.emptySet(), response.protocol());
    }

    public static ImageEdgeAffinity selectOriginalImageRecovery(Response response, Set<String> excludeIps) {
        return selectOriginalImageRecovery(response, excludeIps, response.protocol());
    }

    public static ImageEdgeAffinity selectOriginalImageRecovery(
            Response response, Set<String> excludeIps, Protocol protocol) {
        CronetEdgeRouter image = originalImageRecoveryRouter(response);
        if (image == null) return null;
        ImageEdgeAffinity affinity = response.request().tag(ImageEdgeAffinity.class);
        return image.selectImageRecovery(affinity.ip, protocol, excludeIps);
    }

    private static CronetEdgeRouter originalImageRecoveryRouter(Response response) {
        CronetEdgeRouter current = sRouter;
        ImageEdgeAffinity affinity = response.request().tag(ImageEdgeAffinity.class);
        if (current == null || affinity == null || !response.request().url().encodedPath().startsWith("/img-original/")) {
            Timber.tag("PixivImageRanges").i("original edge jump unavailable reason=request affinity=%s path=%s",
                    affinity != null, response.request().url().encodedPath());
            return null;
        }
        CronetEdgeRouter image = current.initializedImageRouter();
        if (image == null) {
            Timber.tag("PixivImageRanges").i("original edge jump unavailable reason=no-image-router");
            return null;
        }
        return image;
    }

    private static Request withImageEdge(Request request, String ip) {
        return request.newBuilder().tag(ImageEdgeAffinity.class, new ImageEdgeAffinity(ip)).build();
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        if (!shouldInterceptHost(request.url().host())) {
            return chain.proceed(request);
        }

        if (fixedEngine != null) {
            return executeWithEngine(chain, request, fixedEngine, null, null);
        }

        CronetEdgeRouter activeRouter = this.router;
        if (activeRouter == null) {
            return chain.proceed(request);
        }

        boolean technicalProbe = request.tag(TechnicalEdgeProbe.class) != null;
        boolean image = activeRouter.isImageLoadingRouter() && isStreamingImageRequest(request);
        ImageEdgeAffinity affinity = image ? request.tag(ImageEdgeAffinity.class) : null;
        boolean recoverImageHeaders = image && affinity == null && request.header("Range") == null
                && !technicalProbe && activeRouter.allowsImageHeaderFailover();
        String imageIp = affinity != null ? affinity.ip
                : image ? activeRouter.selectImageEdge(request.url().toString(), recoverImageHeaders) : null;
        if (imageIp != null) {
            CronetAlpnMode mode = affinity != null && affinity.mode != null ? affinity.mode : alpnMode;
            CronetEdgeRouter.ManagedEngine handle = activeRouter.acquireImageEngine(imageIp, mode);
            if (handle != null) {
                try {
                    Request routed = affinity != null ? request : withImageEdge(request, imageIp);
                    Response imageResponse = recoverImageHeaders
                            ? executeWithImageHeaderFailover(chain, activeRouter, request, handle)
                            : executeWithEngine(chain, routed, handle.getEngine(), imageIp, handle);
                    if (!technicalProbe && isCfEdgeIpRestrictedResponse(imageResponse)) {
                        ImageEdgeAffinity used = imageResponse.request().tag(ImageEdgeAffinity.class);
                        String restrictedIp = used != null ? used.ip : imageIp;
                        activeRouter.onEdgeIpRestricted(restrictedIp, () -> chain.call().isCanceled());
                        if (affinity == null && !chain.call().isCanceled()) {
                            imageResponse.close();
                        } else {
                            return imageResponse;
                        }
                    } else {
                        return imageResponse;
                    }
                } catch (IOException failure) {
                    if (affinity != null || failure instanceof ImageHeaderRetryFailure
                            || chain.call().isCanceled() || !CronetEdgeRouter.isFailoverTrigger(failure)) {
                        throw failure;
                    }
                }
            } else if (affinity != null) {
                throw new IOException("Cronet image edge unavailable: " + imageIp);
            }
        }

        int recoveryRetries = 0;
        boolean usedEchHop = false;
        boolean retriedRestrictedEdge = false;
        while (true) {
            CronetEdgeRouter.ManagedEngine handle = activeRouter.acquireActiveEngine();
            if (handle == null) {
                if (recoveryRetries == 0 && alpnMode == CronetAlpnMode.AUTO) {
                    return chain.proceed(request);
                }
                throw new IOException("Cronet engine unavailable for ALPN " + alpnMode.getId());
            }

            String edgeIp = handle.getEdgeIp();
            long quicEchRejectedBefore = activeRouter.snapshotQuicEchRejectedCount();
            IOException attemptError = null;
            Response response = null;
            try {
                Request routedRequest = image ? withImageEdge(request, edgeIp) : request;
                response = recoverImageHeaders
                        ? executeWithImageHeaderFailover(chain, activeRouter, request, handle)
                        : executeWithEngine(chain, routedRequest, handle.getEngine(), edgeIp, handle);
            } catch (IOException e) {
                attemptError = e;
            }

            if (attemptError == null) {
                ImageEdgeAffinity usedEdge = response.request().tag(ImageEdgeAffinity.class);
                String effectiveEdgeIp = usedEdge != null ? usedEdge.ip : edgeIp;
                if (!technicalProbe && isCfEdgeIpRestrictedResponse(response)) {
                    CronetEdgeRouter.FailoverOutcome failover = activeRouter.onEdgeIpRestricted(
                            effectiveEdgeIp,
                            () -> chain.call().isCanceled()
                    );
                    RequestBody reqBody = request.body();
                    boolean canRetryBody = reqBody == null || !reqBody.isOneShot();
                    if (!retriedRestrictedEdge
                            && failover.getShouldRetryIdempotent()
                            && !effectiveEdgeIp.equals(failover.getActiveIp())
                            && canRetryBody
                            && !chain.call().isCanceled()) {
                        retriedRestrictedEdge = true;
                        recoveryRetries++;
                        Timber.tag(TAG).w(
                                "↻ CF Error 1034 on edge %s, evicted and retrying %s %s via %s",
                                effectiveEdgeIp,
                                request.method(),
                                request.url().encodedPath(),
                                failover.getActiveIp()
                        );
                        response.close();
                        continue;
                    }
                    return response;
                }
                activeRouter.onRequestSucceeded(effectiveEdgeIp,
                        response.protocol() != Protocol.QUIC);
                return response;
            }

            boolean echRejected = activeRouter.snapshotQuicEchRejectedCount() > quicEchRejectedBefore;
            int maxRetries = (echRejected || usedEchHop) ? 2 : 1;
            if (attemptError instanceof ImageHeaderRetryFailure || recoveryRetries >= maxRetries
                    || chain.call().isCanceled()
                    || (!echRejected && !CronetEdgeRouter.isFailoverTrigger(attemptError))) {
                throw attemptError;
            }

            CronetEdgeRouter.FailoverOutcome failover = activeRouter.onTransportFailureWithEch(
                    edgeIp,
                    echRejected,
                    () -> chain.call().isCanceled()
            );
            if (!failover.getShouldRetryIdempotent()
                    || !isIdempotentMethod(request.method())
                    || request.body() != null
                    || chain.call().isCanceled()) {
                throw attemptError;
            }

            recoveryRetries++;
            if (echRejected || failover.getEchRecovered()) {
                usedEchHop = true;
            }
            Timber.tag(TAG).i(
                    "↻ retry #%d %s %s via edge %s (from %s, echRejected=%s, echRecovered=%s)",
                    recoveryRetries,
                    request.method(),
                    request.url().encodedPath(),
                    failover.getActiveIp(),
                    edgeIp,
                    echRejected,
                    failover.getEchRecovered()
            );
        }
    }

    private static boolean isStreamingImageRequest(Request request) {
        return "GET".equalsIgnoreCase(request.method())
                && CronetEdgeRouter.PXIMG_I_HOST.equalsIgnoreCase(request.url().host());
    }

    private static final long IMAGE_HEADER_SWITCH_MS = 2_500L;

    private static final class ImageHeadersTimeout extends SocketTimeoutException {
        ImageHeadersTimeout(long timeoutMillis) {
            super("Cronet image response headers timed out after " + timeoutMillis + "ms");
        }
    }

    private static final class ImageHeaderRetryFailure extends IOException {
        ImageHeaderRetryFailure(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    private Response executeWithImageHeaderFailover(
            Chain chain, CronetEdgeRouter router, Request request, CronetEdgeRouter.ManagedEngine primary
    ) throws IOException {
        String ip = primary.getEdgeIp();
        String alternate = router.alternateImageHeaderEdge(ip);
        try {
            Response response = executeStreamingImage(chain, withImageEdge(request, ip), primary.getEngine(),
                    ip, primary, alternate == null ? 0L : IMAGE_HEADER_SWITCH_MS);
            router.onImageHeadersReceived(ip);
            return response;
        } catch (ImageHeadersTimeout timeout) {
            if (chain.call().isCanceled()) throw timeout;
            router.onImageHeaderTimeout(ip);
            if (alternate == null) throw timeout;
            alternate = router.alternateImageHeaderEdge(ip);
            if (alternate == null) throw timeout;
            CronetEdgeRouter.ManagedEngine backup = router.acquireImageEngine(alternate, alpnMode);
            if (backup == null) throw timeout;
            Timber.tag(TAG).i("Image response headers stalled, retry %s on %s from %s",
                    request.url().encodedPath(), alternate, ip);
            try {
                Response response = executeStreamingImage(chain, withImageEdge(request, alternate),
                        backup.getEngine(), alternate, backup, 0L);
                router.onImageHeadersReceived(alternate);
                return response;
            } catch (IOException failure) {
                if (failure instanceof ImageHeadersTimeout && !chain.call().isCanceled()) {
                    router.onImageHeaderTimeout(alternate);
                }
                throw new ImageHeaderRetryFailure(failure);
            }
        }
    }

    private boolean rejectUnexpectedProtocol(UrlRequest request, UrlResponseInfo info, Throwable[] error) {
        return rejectUnexpectedProtocol(request, info, error, alpnMode);
    }

    private static boolean rejectUnexpectedProtocol(
            UrlRequest request, UrlResponseInfo info, Throwable[] error, CronetAlpnMode mode) {
        String protocol = info.getNegotiatedProtocol();
        if (mode.accepts(protocol)) return false;
        error[0] = new ProtocolException(mode.mismatchMessage(protocol));
        request.cancel();
        return true;
    }

    private Response executeWithEngine(
            Chain chain,
            Request request,
            CronetEngine engine,
            String edgeIp,
            CronetEdgeRouter.ManagedEngine managedHandle
    ) throws IOException {
        if (isStreamingImageRequest(request)) {
            return executeStreamingImage(chain, request, engine, edgeIp, managedHandle, 0L);
        }
        AtomicBoolean handleReleased = new AtomicBoolean(false);
        final File[] uploadSpoolFile = {null};
        Runnable releaseHandleOnce = () -> {
            if (handleReleased.compareAndSet(false, true)) {
                if (managedHandle != null) {
                    managedHandle.release();
                }
                File spool = uploadSpoolFile[0];
                if (spool != null) {
                    //noinspection ResultOfMethodCallIgnored
                    spool.delete();
                }
            }
        };

        boolean requestStarted = false;
        try {
            String url = request.url().toString();
            String method = request.method();
            String path = request.url().encodedPath();
            String query = request.url().encodedQuery();
            String shortUrl = path + (query != null ? "?" + query : "");
            String edgeSuffix = edgeIp != null ? " @" + edgeIp : "";

            long startTime = System.nanoTime();
            Log.d(TAG, "──→ " + method + " " + request.url().host() + shortUrl + edgeSuffix);

            CountDownLatch latch = new CountDownLatch(1);
            // Written only on sExecutor until the latch opens; then this thread takes ownership.
            Buffer responseBuffer = new Buffer();
            final Throwable[] error = {null};
            final UrlResponseInfo[] responseInfo = {null};
            final long[] ttfb = {0};

            UrlRequest.Builder builder = engine.newUrlRequestBuilder(url, new UrlRequest.Callback() {
                @Override
                public void onRedirectReceived(UrlRequest req, UrlResponseInfo info, String newUrl) {
                    if (rejectUnexpectedProtocol(req, info, error)) return;
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    Log.d(TAG, "  ↳ redirect [" + elapsed + "ms] → " + newUrl);
                    req.followRedirect();
                }

                @Override
                public void onResponseStarted(UrlRequest req, UrlResponseInfo info) {
                    if (rejectUnexpectedProtocol(req, info, error)) return;
                    responseInfo[0] = info;
                    ttfb[0] = (System.nanoTime() - startTime) / 1_000_000;
                    Log.d(TAG, "  ↳ response started [TTFB " + ttfb[0] + "ms] "
                            + info.getHttpStatusCode() + " " + info.getNegotiatedProtocol() + edgeSuffix);
                    req.read(ByteBuffer.allocateDirect(32768));
                }

                @Override
                public void onReadCompleted(UrlRequest req, UrlResponseInfo info, ByteBuffer buf) {
                    try {
                        if (!appendResponseBytes(responseBuffer, buf, MAX_RESPONSE_BYTES)) {
                            error[0] = new IOException("Response exceeds " + MAX_RESPONSE_BYTES + " bytes");
                            req.cancel();
                            return;
                        }
                    } catch (IOException e) {
                        error[0] = e;
                        req.cancel();
                        return;
                    }
                    req.read(buf);
                }

                @Override
                public void onSucceeded(UrlRequest req, UrlResponseInfo info) {
                    latch.countDown();
                    releaseHandleOnce.run();
                }

                @Override
                public void onFailed(UrlRequest req, UrlResponseInfo info, CronetException e) {
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    Log.e(TAG, "  ✗ failed [" + elapsed + "ms]" + edgeSuffix + " " + e.getMessage());
                    if (error[0] == null) error[0] = e;
                    latch.countDown();
                    releaseHandleOnce.run();
                }

                @Override
                public void onCanceled(UrlRequest req, UrlResponseInfo info) {
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    Log.w(TAG, "  ✗ cancelled [" + elapsed + "ms]" + edgeSuffix);
                    if (error[0] == null) {
                        error[0] = new IOException("Request cancelled");
                    }
                    latch.countDown();
                    releaseHandleOnce.run();
                }
            }, sExecutor);

            // 转发 OkHttp headers（过滤 RFC 9113/9114 禁止的逐跳头，如低速重连附带的 Connection: close）
            copyRequestHeaders(request.headers(), builder::addHeader);

            // 设置 HTTP method 和 body
            RequestBody requestBody = request.body();
            if (requestBody != null) {
                MediaType contentType = requestBody.contentType();
                long bodyLength = requestBody.contentLength();
                if (shouldSpoolUploadToFile(bodyLength)) {
                    // 大请求体（如多图投稿 /v2/upload/illust）落临时文件并交给 Cronet 原生 File provider
                    // 零堆内存流式读取，避免在 Java 堆上双倍拷贝 60–200MB 导致 OOM，同时保留 rewind 能力。
                    File spool = spoolRequestBodyToTempFile(requestBody, uploadSpoolDir);
                    uploadSpoolFile[0] = spool;
                    builder.setUploadDataProvider(
                            org.chromium.net.UploadDataProviders.create(spool),
                            sExecutor
                    );
                } else {
                    Buffer requestBuf = new Buffer();
                    requestBody.writeTo(requestBuf);
                    // Cronet slices this ByteBuffer and rewinds it with position(0) on retry.
                    builder.setUploadDataProvider(
                            org.chromium.net.UploadDataProviders.create(requestBuf.readByteString().asByteBuffer()),
                            sExecutor
                    );
                }
                if (contentType != null) {
                    builder.addHeader("Content-Type", contentType.toString());
                }
                builder.setHttpMethod(method);
            } else if (!"GET".equals(method)) {
                builder.setHttpMethod(method);
            }

            UrlRequest urlRequest = builder.build();
            urlRequest.start();
            requestStarted = true;

            // Keep the existing 30-second Cronet floor, and honor extended OkHttp per-path budgets
            // (such as /v2/upload/illust multi-image uploads) when the caller widens write/read timeouts.
            long chainBudgetMillis = (long) chain.writeTimeoutMillis() + (long) chain.readTimeoutMillis();
            long timeoutMillis = Math.max(requestTimeoutMillis(), chainBudgetMillis);
            long deadlineNanos = startTime + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (latch.getCount() != 0L) {
                if (chain.call().isCanceled()) {
                    urlRequest.cancel();
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    Log.w(TAG, "←── " + method + " " + shortUrl + " CANCELLED [" + elapsed + "ms]" + edgeSuffix);
                    throw new IOException("Canceled");
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    urlRequest.cancel();
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    Log.e(TAG, "←── " + method + " " + shortUrl + " TIMEOUT [" + elapsed + "ms]" + edgeSuffix);
                    throw new SocketTimeoutException("Cronet request timed out after " + timeoutMillis + "ms");
                }
                long waitMillis = Math.min(
                        CANCEL_POLL_MILLIS,
                        Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos))
                );
                try {
                    latch.await(waitMillis, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    urlRequest.cancel();
                    Thread.currentThread().interrupt();
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    Log.e(TAG, "←── " + method + " " + shortUrl + " INTERRUPTED [" + elapsed + "ms]" + edgeSuffix);
                    InterruptedIOException interrupted =
                            new InterruptedIOException("Cronet request interrupted");
                    interrupted.initCause(e);
                    throw interrupted;
                }
            }

            if (chain.call().isCanceled()) {
                urlRequest.cancel();
                throw new IOException("Canceled");
            }
            if (error[0] != null) {
                long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                Log.e(TAG, "←── " + method + " " + shortUrl + " FAILED [" + elapsed + "ms]"
                        + edgeSuffix + " " + error[0].getMessage());
                throw new IOException("Cronet failed: " + error[0].getMessage(), error[0]);
            }

            if (responseInfo[0] == null) {
                long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                Log.e(TAG, "←── " + method + " " + shortUrl + " NO_RESPONSE [" + elapsed + "ms]" + edgeSuffix);
                throw new IOException("No response received");
            }

            long totalTime = (System.nanoTime() - startTime) / 1_000_000;

            // 构建 OkHttp Response
            UrlResponseInfo info = responseInfo[0];
            Headers.Builder responseHeaders = new Headers.Builder();
            for (Map.Entry<String, List<String>> entry : info.getAllHeaders().entrySet()) {
                String key = entry.getKey();
                if ("content-encoding".equalsIgnoreCase(key) || "content-length".equalsIgnoreCase(key)) {
                    continue;
                }
                for (String value : entry.getValue()) {
                    responseHeaders.add(key, value);
                }
            }

            String protocol = info.getNegotiatedProtocol();
            Protocol okProtocol;
            if (CronetEdgeRouter.isQuicProtocol(protocol)) {
                okProtocol = Protocol.QUIC;
            } else if ("h2".equalsIgnoreCase(protocol)) {
                okProtocol = Protocol.HTTP_2;
            } else {
                okProtocol = Protocol.HTTP_1_1;
            }

            long bodyReadTime = totalTime - ttfb[0];
            Log.d(TAG, "←── " + method + " " + shortUrl + " " + info.getHttpStatusCode()
                    + " " + protocol + edgeSuffix + " [total " + totalTime + "ms | TTFB " + ttfb[0]
                    + "ms | body " + bodyReadTime + "ms | " + responseBuffer.size() + " bytes]");

            return new Response.Builder()
                    .request(request)
                    .protocol(okProtocol)
                    .code(info.getHttpStatusCode())
                    .message(info.getHttpStatusText() != null ? info.getHttpStatusText() : "")
                    .headers(responseHeaders.build())
                    .body(bodyOf(responseBuffer, contentTypeOf(info)))
                    .build();
        } finally {
            // 只有在请求未能启动时才在这里兜底释放；一旦已 start，由 UrlRequest 终态回调
            // (onSucceeded / onFailed / onCanceled) 精确释放，防止在途请求尚未排空时触发 shutdown。
            if (!requestStarted) {
                releaseHandleOnce.run();
            }
        }
    }

    /**
     * Streams `i.pximg.net` GET responses as soon as headers arrive instead of buffering the entire
     * body before returning. Uses a dedicated callback pool so large images cannot stall app-api.
     */
    private Response executeStreamingImage(
            Chain chain,
            Request request,
            CronetEngine engine,
            String edgeIp,
            CronetEdgeRouter.ManagedEngine managedHandle,
            long headerDeadlineMillis
    ) throws IOException {
        AtomicBoolean handleReleased = new AtomicBoolean(false);
        final boolean technicalProbe = request.tag(TechnicalEdgeProbe.class) != null;
        ImageEdgeAffinity affinity = request.tag(ImageEdgeAffinity.class);
        final CronetAlpnMode expectedMode = affinity == null || affinity.mode == null ? alpnMode : affinity.mode;
        final String trackedEdge = technicalProbe ? null : edgeIp;
        boolean trackingStarted = false;
        Runnable releaseHandleOnce = () -> {
            if (managedHandle != null && handleReleased.compareAndSet(false, true)) {
                managedHandle.release();
            }
        };
        boolean requestStarted = false;
        try {
            String url = request.url().toString();
            String path = request.url().encodedPath();
            String query = request.url().encodedQuery();
            String shortUrl = path + (query != null ? "?" + query : "");
            String edgeSuffix = edgeIp != null ? " @" + edgeIp : "";
            long startTime = System.nanoTime();
            Log.d(TAG, "──→ GET " + request.url().host() + shortUrl + edgeSuffix);

            CountDownLatch headersLatch = new CountDownLatch(1);
            final Throwable[] headerError = {null};
            final UrlResponseInfo[] responseInfo = {null};
            final long[] ttfb = {0};
            final StreamState stream = new StreamState(
                    shortUrl, edgeSuffix, startTime, ttfb, chain.call(), chain.readTimeoutMillis(),
                    request, trackedEdge);

            UrlRequest.Builder builder = engine.newUrlRequestBuilder(url, new UrlRequest.Callback() {
                @Override
                public void onRedirectReceived(UrlRequest req, UrlResponseInfo info, String newUrl) {
                    if (rejectUnexpectedProtocol(req, info, headerError, expectedMode)) return;
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    Log.d(TAG, "  ↳ redirect [" + elapsed + "ms] → " + newUrl);
                    req.followRedirect();
                }

                @Override
                public void onResponseStarted(UrlRequest req, UrlResponseInfo info) {
                    if (rejectUnexpectedProtocol(req, info, headerError, expectedMode)) return;
                    responseInfo[0] = info;
                    ttfb[0] = (System.nanoTime() - startTime) / 1_000_000;
                    Log.d(TAG, "  ↳ response started [TTFB " + ttfb[0] + "ms] "
                            + info.getHttpStatusCode() + " " + info.getNegotiatedProtocol() + edgeSuffix);
                    stream.logHeaders(request, info);
                    headersLatch.countDown();
                    if (stream.closed.get()) {
                        req.cancel();
                        return;
                    }
                    stream.startReading();
                }

                @Override
                public void onReadCompleted(UrlRequest req, UrlResponseInfo info, ByteBuffer buf) {
                    buf.flip();
                    stream.onData(buf);
                }

                @Override
                public void onSucceeded(UrlRequest req, UrlResponseInfo info) {
                    stream.finish(info, null);
                    headersLatch.countDown();
                    releaseHandleOnce.run();
                }

                @Override
                public void onFailed(UrlRequest req, UrlResponseInfo info, CronetException e) {
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    if (!technicalProbe) Log.e(TAG, "  ✗ failed [" + elapsed + "ms]" + edgeSuffix + " " + e.getMessage());
                    if (responseInfo[0] == null && headerError[0] == null) {
                        headerError[0] = e;
                    }
                    stream.finish(info, e);
                    headersLatch.countDown();
                    releaseHandleOnce.run();
                }

                @Override
                public void onCanceled(UrlRequest req, UrlResponseInfo info) {
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    if (stream.closed.get()) {
                        Log.d(TAG, "  ↳ cancelled by caller [" + elapsed + "ms]" + edgeSuffix);
                    } else {
                        if (!technicalProbe) Log.w(TAG, "  ✗ cancelled [" + elapsed + "ms]" + edgeSuffix);
                    }
                    IOException canceled = new IOException("Request cancelled");
                    if (responseInfo[0] == null && headerError[0] == null) {
                        headerError[0] = canceled;
                    }
                    stream.finish(info, canceled);
                    headersLatch.countDown();
                    releaseHandleOnce.run();
                }
            }, sImageExecutor);

            // 过滤逐跳头（如低速重连的 Connection: close），避免透传到 Cronet H2/H3。
            copyRequestHeaders(request.headers(), builder::addHeader);

            UrlRequest urlRequest = builder.build();
            stream.request = urlRequest;
            if (trackedEdge != null) {
                sImageCallsByEdge.merge(trackedEdge, 1, Integer::sum);
                trackingStarted = true;
            }
            urlRequest.start();
            requestStarted = true;

            long chainBudgetMillis = (long) chain.writeTimeoutMillis() + (long) chain.readTimeoutMillis();
            long timeoutMillis = Math.max(requestTimeoutMillis(), chainBudgetMillis);
            if (headerDeadlineMillis > 0) timeoutMillis = Math.min(timeoutMillis, headerDeadlineMillis);
            long deadlineNanos = startTime + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (headersLatch.getCount() != 0L) {
                if (chain.call().isCanceled()) {
                    stream.close();
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    if (!technicalProbe) Log.w(TAG, "←── GET " + shortUrl + " CANCELLED [" + elapsed + "ms]" + edgeSuffix);
                    throw new IOException("Canceled");
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    stream.close();
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    if (!technicalProbe) Log.e(TAG, "←── GET " + shortUrl + " TIMEOUT [" + elapsed + "ms]" + edgeSuffix);
                    throw new ImageHeadersTimeout(timeoutMillis);
                }
                long waitMillis = Math.min(
                        CANCEL_POLL_MILLIS,
                        Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos))
                );
                try {
                    headersLatch.await(waitMillis, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    stream.close();
                    Thread.currentThread().interrupt();
                    InterruptedIOException interrupted =
                            new InterruptedIOException("Cronet request interrupted");
                    interrupted.initCause(e);
                    throw interrupted;
                }
            }

            if (chain.call().isCanceled()) {
                stream.close();
                throw new IOException("Canceled");
            }
            if (headerError[0] != null) {
                long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                if (!technicalProbe) Log.e(TAG, "←── GET " + shortUrl + " FAILED [" + elapsed + "ms]"
                        + edgeSuffix + " " + headerError[0].getMessage());
                throw new IOException("Cronet failed: " + headerError[0].getMessage(), headerError[0]);
            }
            UrlResponseInfo info = responseInfo[0];
            if (info == null) {
                throw new IOException("No response received");
            }

            boolean identityEncoding = true;
            for (Map.Entry<String, List<String>> entry : info.getAllHeaders().entrySet()) {
                if ("content-encoding".equalsIgnoreCase(entry.getKey())) {
                    for (String value : entry.getValue()) {
                        if (value != null && !"identity".equalsIgnoreCase(value.trim())) {
                            identityEncoding = false;
                        }
                    }
                }
            }

            Headers.Builder responseHeaders = new Headers.Builder();
            long contentLength = -1L;
            for (Map.Entry<String, List<String>> entry : info.getAllHeaders().entrySet()) {
                String key = entry.getKey();
                if (!identityEncoding && ("content-encoding".equalsIgnoreCase(key)
                        || "content-length".equalsIgnoreCase(key))) {
                    continue;
                }
                for (String value : entry.getValue()) {
                    responseHeaders.add(key, value);
                    if (identityEncoding && "content-length".equalsIgnoreCase(key) && value != null) {
                        try {
                            contentLength = Long.parseLong(value.trim());
                        } catch (NumberFormatException ignored) {
                            contentLength = -1L;
                        }
                    }
                }
            }

            String protocol = info.getNegotiatedProtocol();
            Protocol okProtocol;
            if (CronetEdgeRouter.isQuicProtocol(protocol)) {
                okProtocol = Protocol.QUIC;
            } else if ("h2".equalsIgnoreCase(protocol)) {
                okProtocol = Protocol.HTTP_2;
            } else {
                okProtocol = Protocol.HTTP_1_1;
            }

            MediaType mediaType = contentTypeOf(info);
            return new Response.Builder()
                    .request(request)
                    .protocol(okProtocol)
                    .code(info.getHttpStatusCode())
                    .message(info.getHttpStatusText() != null ? info.getHttpStatusText() : "")
                    .headers(responseHeaders.build())
                    .body(new StreamingImageBody(stream, mediaType, contentLength))
                    .build();
        } finally {
            if (!requestStarted) {
                if (trackingStarted) untrackImageCall(trackedEdge);
                releaseHandleOnce.run();
            }
        }
    }

    private static void untrackImageCall(String edgeIp) {
        if (edgeIp != null) {
            sImageCallsByEdge.computeIfPresent(edgeIp, (ip, count) -> count <= 1 ? null : count - 1);
        }
    }

    public static final class StreamingImageBody extends ResponseBody {
        private final StreamState stream;
        private final MediaType mediaType;
        private final long length;
        private final okio.BufferedSource source;

        private StreamingImageBody(StreamState stream, MediaType mediaType, long length) {
            this.stream = stream;
            this.mediaType = mediaType;
            this.length = length;
            this.source = Okio.buffer(Okio.source(stream.asInputStream()));
        }

        @Override
        public MediaType contentType() {
            return mediaType;
        }

        @Override
        public long contentLength() {
            return length;
        }

        @Override
        public okio.BufferedSource source() {
            return source;
        }

        /** Returns false if the original stream already reached the proposed split point. */
        public boolean pausePrefetchAt(long offset) {
            return stream.pausePrefetchAt(offset);
        }

        public void resumePrefetch() {
            stream.resumePrefetch();
        }
    }

    private static final class StreamChunk {
        final byte[] data;
        final Throwable error;

        StreamChunk(byte[] data, Throwable error) {
            this.data = data;
            this.error = error;
        }
    }

    private static final class StreamState {
        final BlockingQueue<StreamChunk> queue = new LinkedBlockingQueue<>();
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicBoolean finished = new AtomicBoolean(false);
        final AtomicLong bytesRead = new AtomicLong(0);
        final AtomicInteger readSequence = new AtomicInteger();
        final String shortUrl;
        final String edgeSuffix;
        final long startTime;
        final String streamId;
        final boolean readLogEnabled;
        final long[] ttfb;
        final Call call;
        final int readTimeoutMillis;
        final ImageReadPause readPause;
        final String trackedEdge;
        final String range;
        final boolean watchBodyStalls;
        volatile UrlRequest request;
        private ByteBuffer readBuffer;
        private boolean readPending;
        private boolean throttleWakePending;
        private long prefetchLimit = Long.MAX_VALUE;
        private ScheduledFuture<?> stallWatcher;
        private long pendingReadAt;
        private long lastDataAt;
        private long lastStallLogAt;
        private String negotiatedProtocol;

        StreamState(String shortUrl, String edgeSuffix, long startTime, long[] ttfb, Call call,
                    int readTimeoutMillis, Request httpRequest, String trackedEdge) {
            this.shortUrl = shortUrl;
            this.edgeSuffix = edgeSuffix;
            this.startTime = startTime;
            Settings settings = Shaft.sSettings;
            this.readLogEnabled = BuildConfig.IS_DEBUG_MODE && settings != null && settings.isCronetImageReadLogEnabled();
            this.streamId = Long.toString(startTime, 36);
            this.ttfb = ttfb;
            this.call = call;
            this.readTimeoutMillis = readTimeoutMillis;
            this.readPause = httpRequest.tag(ImageReadPause.class);
            this.trackedEdge = trackedEdge;
            this.range = httpRequest.header("Range");
            this.watchBodyStalls = httpRequest.url().encodedPath().startsWith("/img-original/")
                    && httpRequest.tag(TechnicalEdgeProbe.class) == null;
        }

        void logHeaders(Request httpRequest, UrlResponseInfo info) {
            negotiatedProtocol = info.getNegotiatedProtocol();
            if (readLogEnabled) {
                GlideImageTraceId trace = httpRequest.tag(GlideImageTraceId.class);
                String range = httpRequest.header("Range");
                String ifRange = httpRequest.header("If-Range");
                String cl = firstHeaderIgnoreCase(info, "content-length");
                String ce = firstHeaderIgnoreCase(info, "content-encoding");
                String cr = firstHeaderIgnoreCase(info, "content-range");
                String te = firstHeaderIgnoreCase(info, "transfer-encoding");
                String ar = firstHeaderIgnoreCase(info, "accept-ranges");
                String cf = firstHeaderIgnoreCase(info, "cf-cache-status");
                String ct = firstHeaderIgnoreCase(info, "content-type");
                String ray = firstHeaderIgnoreCase(info, "cf-ray");
                logReadEvent("headers", " trace=" + (trace == null ? "-" : trace.getValue())
                        + " range=" + (range == null ? "-" : range)
                        + " ifRange=" + (ifRange == null ? "-" : ifRange)
                        + " code=" + info.getHttpStatusCode()
                        + " cl=" + (cl == null ? "-" : cl)
                        + " ce=" + (ce == null ? "-" : ce)
                        + " cr=" + (cr == null ? "-" : cr)
                        + " te=" + (te == null ? "-" : te)
                        + " ar=" + (ar == null ? "-" : ar)
                        + " cf=" + (cf == null ? "-" : cf)
                        + " ct=" + (ct == null ? "-" : ct)
                        + " ray=" + (ray == null ? "-" : ray)
                        + " protocol=" + info.getNegotiatedProtocol() + " path=" + httpRequest.url().encodedPath());
            }
        }

        private static String firstHeaderIgnoreCase(UrlResponseInfo info, String name) {
            for (Map.Entry<String, List<String>> entry : info.getAllHeaders().entrySet()) {
                if (name.equalsIgnoreCase(entry.getKey()) && entry.getValue() != null && !entry.getValue().isEmpty()) {
                    return entry.getValue().get(0);
                }
            }
            return null;
        }

        synchronized void startReading() {
            if (watchBodyStalls && !closed.get() && !finished.get()) {
                stallWatcher = sImageStallWatcher.scheduleWithFixedDelay(
                        this::checkBodyStall, 1, 1, TimeUnit.SECONDS);
            }
            readBuffer = ByteBuffer.allocateDirect(IMAGE_READ_BUFFER_BYTES);
            readIfNeeded();
        }

        synchronized boolean pausePrefetchAt(long offset) {
            if (bytesRead.get() >= offset) return false;
            prefetchLimit = offset;
            if (readLogEnabled) logReadEvent("prefetch_limit", " limit=" + offset);
            return true;
        }

        synchronized void resumePrefetch() {
            if (prefetchLimit == Long.MAX_VALUE) return;
            prefetchLimit = Long.MAX_VALUE;
            logReadEvent("prefetch_resume", "");
            readIfNeeded();
        }

        // Called with the stream monitor held. The single direct buffer belongs to Cronet
        // until the next data or terminal callback.
        private void readIfNeeded() {
            long remaining = prefetchLimit - bytesRead.get();
            if (readPause != null && readPause.isPaused()) return;
            if (readPending || readBuffer == null || remaining <= 0 || closed.get() || finished.get() || request.isDone()) {
                return;
            }
            int limit = (int) Math.min(remaining, readBuffer.capacity());
            if (readPause != null && limit > 0) {
                int budget = readPause.acquireReadBudget(limit);
                if (budget <= 0) {
                    scheduleThrottledRead(readPause.nextReadDelayMs());
                    return;
                }
                limit = budget;
            }
            readBuffer.clear();
            readBuffer.limit(limit);
            readPending = true;
            if (watchBodyStalls) pendingReadAt = System.nanoTime();
            if (readLogEnabled) {
                readSequence.incrementAndGet();
                logReadEvent("read", "");
            }
            try {
                request.read(readBuffer);
            } catch (IllegalStateException failure) {
                if (!closed.get() && !request.isDone()) {
                    finish(null, failure);
                    request.cancel();
                }
            }
        }

        private void scheduleThrottledRead(long delayMs) {
            if (throttleWakePending) return;
            throttleWakePending = true;
            sImageThrottleScheduler.schedule(() -> {
                synchronized (StreamState.this) {
                    throttleWakePending = false;
                    readIfNeeded();
                }
            }, Math.max(10L, delayMs), TimeUnit.MILLISECONDS);
        }

        synchronized void onData(ByteBuffer buffer) {
            int count = buffer.remaining();
            if (watchBodyStalls && count > 0) {
                long now = System.nanoTime();
                if (readPending && !closed.get() && (lastStallLogAt != 0
                        || (now - pendingReadAt >= IMAGE_STALL_NANOS && !isReadPaused()))) {
                    logBodyStall("data", now, count);
                }
                lastDataAt = now;
            }
            readPending = false;
            lastStallLogAt = 0;
            bytesRead.addAndGet(count);
            if (readLogEnabled) logReadEvent("data", " bytes=" + count);
            if (closed.get()) {
                request.cancel();
                return;
            }
            if (count > 0) {
                byte[] copy = new byte[count];
                buffer.get(copy);
                queue.offer(new StreamChunk(copy, null));
            }
            readIfNeeded();
        }

        private boolean isReadPaused() {
            return readPause != null && (readPause.isPaused() || readPause.isThrottled());
        }

        private synchronized void checkBodyStall() {
            if (!readPending || closed.get() || finished.get() || isReadPaused()) return;
            long now = System.nanoTime();
            if (now - pendingReadAt < IMAGE_STALL_NANOS
                    || (lastStallLogAt != 0 && now - lastStallLogAt < IMAGE_STALL_REPEAT_NANOS)) return;
            logBodyStall("waiting", now, 0);
            lastStallLogAt = now;
        }

        // Called with the stream monitor held. receivedBytes is the offset before this callback.
        private void logBodyStall(String event, long now, int chunkBytes) {
            Log.d(IMAGE_STALL_TAG, "event=" + event + " stream=" + streamId
                    + " method=" + (range == null ? "GET" : "Range")
                    + " range=" + (range == null ? "-" : range)
                    + " path=" + shortUrl + edgeSuffix + " protocol=" + negotiatedProtocol
                    + " receivedBytes=" + bytesRead.get() + " chunkBytes=" + chunkBytes
                    + " pendingReadMs=" + TimeUnit.NANOSECONDS.toMillis(now - pendingReadAt)
                    + " sinceDataMs=" + (lastDataAt == 0 ? "-" : TimeUnit.NANOSECONDS.toMillis(now - lastDataAt))
                    + " edgeInFlight=" + (trackedEdge == null ? "-" : sImageCallsByEdge.getOrDefault(trackedEdge, 0))
                    + " queuedChunks=" + queue.size());
        }

        private void logReadEvent(String event, String detail) {
            if (readLogEnabled) {
                long now = System.nanoTime();
                Log.d(IMAGE_READ_TAG, "stream=" + streamId + " event=" + event + " readSeq=" + readSequence.get()
                        + " atNs=" + now + " elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(now - startTime)
                        + " receivedBytes=" + bytesRead.get() + detail);
            }
        }

        synchronized void finish(UrlResponseInfo info, Throwable error) {
            if (!finished.compareAndSet(false, true)) return;
            if (stallWatcher != null) stallWatcher.cancel(false);
            if (lastStallLogAt != 0 && readPending) {
                logBodyStall(error == null ? "eof" : "terminated", System.nanoTime(), 0);
            }
            untrackImageCall(trackedEdge);
            if (readLogEnabled) {
                if (error == null) {
                    logReadEvent("eof", "");
                } else {
                    logReadEvent("terminated", " reason=" + error.getClass().getSimpleName() + " closed=" + closed.get());
                }
            }
            queue.offer(new StreamChunk(null, error));
            if (info != null && error == null) {
                long totalTime = (System.nanoTime() - startTime) / 1_000_000;
                long bodyTime = Math.max(0L, totalTime - ttfb[0]);
                Log.d(TAG, "←── GET " + shortUrl + " " + info.getHttpStatusCode()
                        + " " + info.getNegotiatedProtocol() + edgeSuffix
                        + " [total " + totalTime + "ms | TTFB " + ttfb[0]
                        + "ms | body " + bodyTime + "ms | " + bytesRead.get() + " bytes]");
            }
        }

        void close() {
            if (closed.compareAndSet(false, true)) {
                UrlRequest req = request;
                if (req != null) {
                    req.cancel();
                }
                queue.clear();
                queue.offer(new StreamChunk(null, new IOException("Stream closed")));
            }
        }

        private void checkCanceled() throws IOException {
            if (closed.get() || call.isCanceled()) {
                close();
                throw new IOException("Canceled");
            }
        }

        private StreamChunk awaitChunk() throws IOException {
            long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(readTimeoutMillis);
            long waitStartedAt = System.nanoTime();
            while (true) {
                checkCanceled();
                boolean paused = readPause != null && readPause.isPaused();
                boolean throttled = readPause != null && readPause.isThrottled();
                if (paused || throttled) {
                    // Drain bytes already delivered by Cronet without requesting another block.
                    waitStartedAt = System.nanoTime();
                }
                if (!paused && readPause != null) {
                    // An in-flight read may have completed while prefetch was paused; throttled streams
                    // still need readIfNeeded() to resume under their token-bucket budget.
                    synchronized (this) {
                        readIfNeeded();
                    }
                }
                long remainingNanos = timeoutNanos - (System.nanoTime() - waitStartedAt);
                if (!paused && !throttled && readTimeoutMillis != 0 && remainingNanos <= 0) {
                    close();
                    throw new SocketTimeoutException("Cronet image body read timed out");
                }
                long pollNanos = TimeUnit.MILLISECONDS.toNanos(CANCEL_POLL_MILLIS);
                try {
                    StreamChunk chunk = queue.poll(
                            paused || readTimeoutMillis == 0 ? pollNanos : Math.min(pollNanos, remainingNanos),
                            TimeUnit.NANOSECONDS);
                    if (chunk != null) return chunk;
                } catch (InterruptedException e) {
                    close();
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Cronet stream read interrupted");
                }
            }
        }

        InputStream asInputStream() {
            return new InputStream() {
                private byte[] current;
                private int offset;
                private boolean eof;

                @Override
                public int read() throws IOException {
                    byte[] single = new byte[1];
                    int n = read(single, 0, 1);
                    return n == -1 ? -1 : (single[0] & 0xFF);
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (len == 0) {
                        return 0;
                    }
                    if (eof) {
                        return -1;
                    }
                    checkCanceled();
                    if (current == null || offset == current.length) {
                        StreamChunk chunk = awaitChunk();
                        if (chunk.error != null) {
                            eof = true;
                            if (chunk.error instanceof IOException) {
                                throw (IOException) chunk.error;
                            }
                            throw new IOException("Cronet stream failed: " + chunk.error.getMessage(), chunk.error);
                        }
                        if (chunk.data == null) {
                            eof = true;
                            return -1;
                        }
                        current = chunk.data;
                        offset = 0;
                    }
                    int count = Math.min(len, current.length - offset);
                    System.arraycopy(current, offset, b, off, count);
                    offset += count;
                    return count;
                }

                @Override
                public void close() {
                    StreamState.this.close();
                }
            };
        }
    }

    /**
     * Copies Cronet's filled {@link ByteBuffer} into {@code out}. Returns false without
     * writing if {@code maxBytes} would be exceeded. The buffer is flipped and cleared
     * only on success. {@code out} must not be read or written concurrently.
     */
    static boolean appendResponseBytes(Buffer out, ByteBuffer buf, int maxBytes) throws IOException {
        buf.flip();
        int remaining = buf.remaining();
        if ((long) out.size() + remaining > maxBytes) {
            return false;
        }
        out.write(buf);
        buf.clear();
        return true;
    }

    static boolean isHopByHopHeader(String name) {
        return "Connection".equalsIgnoreCase(name)
                || "Keep-Alive".equalsIgnoreCase(name)
                || "Proxy-Connection".equalsIgnoreCase(name)
                || "Transfer-Encoding".equalsIgnoreCase(name)
                || "Upgrade".equalsIgnoreCase(name);
    }

    static void copyRequestHeaders(Headers headers, java.util.function.BiConsumer<String, String> target) {
        for (int i = 0; i < headers.size(); i++) {
            String name = headers.name(i);
            if (!isHopByHopHeader(name)) {
                target.accept(name, headers.value(i));
            }
        }
    }

    static ResponseBody bodyOf(Buffer buffer, MediaType mediaType) {
        return ResponseBody.create(buffer, mediaType, buffer.size());
    }

    static int maxResponseBytes() {
        return MAX_RESPONSE_BYTES;
    }

    static boolean shouldSpoolUploadToFile(long contentLength) {
        return contentLength < 0L || contentLength > FILE_SPOOL_UPLOAD_THRESHOLD_BYTES;
    }

    static void pruneStaleUploadSpools(File spoolDir, long nowMs) {
        if (spoolDir == null || !spoolDir.isDirectory()) {
            return;
        }
        long cutoff = nowMs - STALE_UPLOAD_SPOOL_MAX_AGE_MS;
        File[] files = spoolDir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            String name = file.getName();
            if (name.startsWith("cronet_upload_") && name.endsWith(".tmp")) {
                long modified = file.lastModified();
                if (modified > 0L && modified <= cutoff) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
        }
    }

    static File spoolRequestBodyToTempFile(RequestBody body, File spoolDir) throws IOException {
        File dir = spoolDir;
        if (dir != null) {
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            pruneStaleUploadSpools(dir, System.currentTimeMillis());
        }
        File tempFile = File.createTempFile("cronet_upload_", ".tmp", dir);
        boolean completed = false;
        try {
            try (BufferedSink sink = Okio.buffer(Okio.sink(tempFile))) {
                body.writeTo(sink);
                sink.flush();
            }
            completed = true;
            return tempFile;
        } finally {
            if (!completed) {
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
            }
        }
    }

    private static MediaType contentTypeOf(UrlResponseInfo info) {
        List<String> values = info.getAllHeaders().get("content-type");
        String raw = (values != null && !values.isEmpty()) ? values.get(0) : "application/json";
        return MediaType.parse(raw);
    }
}
