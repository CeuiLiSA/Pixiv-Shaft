package ceui.lisa.http;

import android.content.Context;
import android.util.Log;
import timber.log.Timber;

import org.chromium.net.CronetEngine;
import org.chromium.net.CronetException;
import org.chromium.net.UrlRequest;
import org.chromium.net.UrlResponseInfo;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
     * 直连开启时给 client 挂上 Cronet。libcronet 加载失败（安装包里的 .so 损坏、ABI 缺失等）时
     * 不挂，client 退回普通 OkHttp：直连不可用，但不能因此每次发请求都崩。
     */
    public static void installOn(OkHttpClient.Builder builder, Context context) {
        CronetEdgeRouter router = getRouter(context);
        CronetEdgeRouter.ManagedEngine handle = router.acquireActiveEngine();
        if (handle != null) {
            handle.release();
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

    public CronetInterceptor(CronetEngine engine) {
        this.fixedEngine = engine;
        this.router = null;
        this.uploadSpoolDir = null;
    }

    CronetInterceptor(CronetEdgeRouter router) {
        this(router, null);
    }

    CronetInterceptor(CronetEdgeRouter router, File uploadSpoolDir) {
        this.fixedEngine = null;
        this.router = router;
        this.uploadSpoolDir = uploadSpoolDir;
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
        return current != null ? current.getActiveEdgeIp() : CronetEdgeRouter.peekPreferredEdgeIp();
    }

    /** 网络切换后清空容灾冷却，让新网络可以立即触发探活切换。 */
    public static void onNetworkChanged() {
        CronetEdgeRouter current = sRouter;
        if (current != null) {
            current.onNetworkChanged();
        }
    }

    /** 用户优选 CF 域名/IP 变更或冷启动失效时同步更新活跃边缘 IP。 */
    public static void onPreferredEdgeChanged(Context context) {
        CronetEdgeRouter current = sRouter;
        if (current != null) {
            current.syncUserPreferredEdge();
        }
    }

    /** 设置页切换「尝试 ECH」开关后同步原生 ECH 状态并按需重建引擎。 */
    public static void onTryEchChanged(Context context) {
        CronetEdgeRouter current = sRouter;
        if (current != null) {
            current.onTryEchChanged();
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
        CronetEdgeRouter router = getRouter(context);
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

        int recoveryRetries = 0;
        boolean usedEchHop = false;
        while (true) {
            CronetEdgeRouter.ManagedEngine handle = activeRouter.acquireActiveEngine();
            if (handle == null) {
                if (recoveryRetries == 0) {
                    return chain.proceed(request);
                }
                throw new IOException("Cronet engine unavailable on retry");
            }

            String edgeIp = handle.getEdgeIp();
            long quicEchRejectedBefore = activeRouter.snapshotQuicEchRejectedCount();
            IOException attemptError = null;
            Response response = null;
            try {
                response = executeWithEngine(chain, request, handle.getEngine(), edgeIp, handle);
            } catch (IOException e) {
                attemptError = e;
            }

            if (attemptError == null) {
                activeRouter.onRequestSucceeded(edgeIp, response.protocol() != Protocol.QUIC);
                return response;
            }

            boolean echRejected = activeRouter.snapshotQuicEchRejectedCount() > quicEchRejectedBefore;
            int maxRetries = (echRejected || usedEchHop) ? 2 : 1;
            if (recoveryRetries >= maxRetries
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

    private Response executeWithEngine(
            Chain chain,
            Request request,
            CronetEngine engine,
            String edgeIp,
            CronetEdgeRouter.ManagedEngine managedHandle
    ) throws IOException {
        if (isStreamingImageRequest(request)) {
            return executeStreamingImage(chain, request, engine, edgeIp, managedHandle);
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
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    Log.d(TAG, "  ↳ redirect [" + elapsed + "ms] → " + newUrl);
                    req.followRedirect();
                }

                @Override
                public void onResponseStarted(UrlRequest req, UrlResponseInfo info) {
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
                    error[0] = e;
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

            // 转发 OkHttp headers
            Headers headers = request.headers();
            for (int i = 0; i < headers.size(); i++) {
                builder.addHeader(headers.name(i), headers.value(i));
            }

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
            CronetEdgeRouter.ManagedEngine managedHandle
    ) throws IOException {
        AtomicBoolean handleReleased = new AtomicBoolean(false);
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
                    shortUrl, edgeSuffix, startTime, ttfb, chain.call(), chain.readTimeoutMillis());

            UrlRequest.Builder builder = engine.newUrlRequestBuilder(url, new UrlRequest.Callback() {
                @Override
                public void onRedirectReceived(UrlRequest req, UrlResponseInfo info, String newUrl) {
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    Log.d(TAG, "  ↳ redirect [" + elapsed + "ms] → " + newUrl);
                    req.followRedirect();
                }

                @Override
                public void onResponseStarted(UrlRequest req, UrlResponseInfo info) {
                    responseInfo[0] = info;
                    ttfb[0] = (System.nanoTime() - startTime) / 1_000_000;
                    Log.d(TAG, "  ↳ response started [TTFB " + ttfb[0] + "ms] "
                            + info.getHttpStatusCode() + " " + info.getNegotiatedProtocol() + edgeSuffix);
                    headersLatch.countDown();
                    if (stream.closed.get()) {
                        req.cancel();
                        return;
                    }
                    req.read(ByteBuffer.allocateDirect(32768));
                }

                @Override
                public void onReadCompleted(UrlRequest req, UrlResponseInfo info, ByteBuffer buf) {
                    buf.flip();
                    if (stream.closed.get()) {
                        req.cancel();
                        return;
                    }
                    // The consumer returns this buffer for the next read after draining it.
                    stream.bytesRead.addAndGet(buf.remaining());
                    stream.queue.offer(new StreamChunk(buf, null));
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
                    Log.e(TAG, "  ✗ failed [" + elapsed + "ms]" + edgeSuffix + " " + e.getMessage());
                    if (responseInfo[0] == null) {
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
                        Log.w(TAG, "  ✗ cancelled [" + elapsed + "ms]" + edgeSuffix);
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

            Headers headers = request.headers();
            for (int i = 0; i < headers.size(); i++) {
                builder.addHeader(headers.name(i), headers.value(i));
            }

            UrlRequest urlRequest = builder.build();
            stream.request = urlRequest;
            urlRequest.start();
            requestStarted = true;

            long chainBudgetMillis = (long) chain.writeTimeoutMillis() + (long) chain.readTimeoutMillis();
            long timeoutMillis = Math.max(requestTimeoutMillis(), chainBudgetMillis);
            long deadlineNanos = startTime + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (headersLatch.getCount() != 0L) {
                if (chain.call().isCanceled()) {
                    stream.close();
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    Log.w(TAG, "←── GET " + shortUrl + " CANCELLED [" + elapsed + "ms]" + edgeSuffix);
                    throw new IOException("Canceled");
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    stream.close();
                    long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                    Log.e(TAG, "←── GET " + shortUrl + " TIMEOUT [" + elapsed + "ms]" + edgeSuffix);
                    throw new SocketTimeoutException("Cronet request timed out after " + timeoutMillis + "ms");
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
                Log.e(TAG, "←── GET " + shortUrl + " FAILED [" + elapsed + "ms]"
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
            long finalContentLength = contentLength;
            final okio.BufferedSource source = Okio.buffer(Okio.source(stream.asInputStream()));
            ResponseBody streamingBody = new ResponseBody() {
                @Override
                public MediaType contentType() {
                    return mediaType;
                }

                @Override
                public long contentLength() {
                    return finalContentLength;
                }

                @Override
                public okio.BufferedSource source() {
                    return source;
                }
            };

            return new Response.Builder()
                    .request(request)
                    .protocol(okProtocol)
                    .code(info.getHttpStatusCode())
                    .message(info.getHttpStatusText() != null ? info.getHttpStatusText() : "")
                    .headers(responseHeaders.build())
                    .body(streamingBody)
                    .build();
        } finally {
            if (!requestStarted) {
                releaseHandleOnce.run();
            }
        }
    }

    private static final class StreamChunk {
        final ByteBuffer data;
        final Throwable error;

        StreamChunk(ByteBuffer data, Throwable error) {
            this.data = data;
            this.error = error;
        }
    }

    private static final class StreamState {
        // A body chunk plus a terminal signal. Cronet waits for consumption before the next read.
        final BlockingQueue<StreamChunk> queue = new ArrayBlockingQueue<>(2);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicBoolean logged = new AtomicBoolean(false);
        final AtomicLong bytesRead = new AtomicLong(0);
        final String shortUrl;
        final String edgeSuffix;
        final long startTime;
        final long[] ttfb;
        final Call call;
        final int readTimeoutMillis;
        volatile UrlRequest request;

        StreamState(String shortUrl, String edgeSuffix, long startTime, long[] ttfb, Call call, int readTimeoutMillis) {
            this.shortUrl = shortUrl;
            this.edgeSuffix = edgeSuffix;
            this.startTime = startTime;
            this.ttfb = ttfb;
            this.call = call;
            this.readTimeoutMillis = readTimeoutMillis;
        }

        void finish(UrlResponseInfo info, Throwable error) {
            queue.offer(new StreamChunk(null, error));
            if (logged.compareAndSet(false, true) && info != null && error == null) {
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
                long remainingNanos = timeoutNanos - (System.nanoTime() - waitStartedAt);
                if (readTimeoutMillis != 0 && remainingNanos <= 0) {
                    close();
                    throw new SocketTimeoutException("Cronet image body read timed out");
                }
                long pollNanos = TimeUnit.MILLISECONDS.toNanos(CANCEL_POLL_MILLIS);
                try {
                    StreamChunk chunk = queue.poll(
                            readTimeoutMillis == 0 ? pollNanos : Math.min(pollNanos, remainingNanos),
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
                private ByteBuffer current;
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
                    while (current == null || !current.hasRemaining()) {
                        if (current != null && !request.isDone()) {
                            current.clear();
                            try {
                                request.read(current);
                            } catch (IllegalStateException e) {
                                checkCanceled();
                                if (!request.isDone()) throw new IOException("Cronet image read failed", e);
                            }
                        }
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
                    }
                    int count = Math.min(len, current.remaining());
                    current.get(b, off, count);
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
