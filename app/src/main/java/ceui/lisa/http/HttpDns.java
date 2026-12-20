package ceui.lisa.http;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import ceui.lisa.activities.Shaft;
import ceui.lisa.utils.Common;
import okhttp3.Dns;

public class HttpDns implements Dns {

    private static List<DohEndpointItem> activeDohEndpoints() {
        return DohEndpointConfig.getActiveEndpoints();
    }

    private static final String[] DOMAINS = {
            "app-api.pixiv.net",
            "oauth.secure.pixiv.net",
    };

    private static final String[] PREWARM_DOMAINS = {
            "app-api.pixiv.net",
            "oauth.secure.pixiv.net",
            "i.pximg.net",
    };

    static final long FAILURE_CACHE_TTL_NS = TimeUnit.MINUTES.toNanos(5);

    interface DohHostResolver {
        List<InetAddress> resolve(String hostname) throws UnknownHostException;
    }

    interface NanoClock {
        long nanoTime();
    }

    static final class AllEndpointsTimedOutException extends UnknownHostException {
        AllEndpointsTimedOutException(String hostname) {
            super("All DoH endpoints timed out for " + hostname);
        }
    }

    // Pixiv API/OAuth 已迁移至 Cloudflare CDN (2026-04)，与 CronetInterceptor 共享
    private static final String[] FALLBACK_API_IPS = {
            CronetInterceptor.CF_IP_PRIMARY,
            CronetInterceptor.CF_IP_SECONDARY,
    };

    // 图片服务器还在旧 Pixiv 基础设施
    private static final String[] FALLBACK_IMAGE_IPS = {
            "210.140.139.134",
            "210.140.139.133",
            "210.140.139.131",
    };

    private static final class DohLookupResult {
        final List<InetAddress> addresses;
        final String source;

        DohLookupResult(List<InetAddress> addresses, String source) {
            this.addresses = addresses;
            this.source = source;
        }
    }

    private static final class InFlightLookup {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile List<InetAddress> result;
    }

    private static final class VersionedCache {
        final long version;
        final Map<String, List<InetAddress>> hosts = new ConcurrentHashMap<>();
        final Map<String, Long> failedAtNs = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, InFlightLookup> inFlight = new ConcurrentHashMap<>();

        VersionedCache(long version) {
            this.version = version;
        }
    }

    private final AtomicReference<VersionedCache> cacheRef = new AtomicReference<>(new VersionedCache(0L));
    private final ExecutorService prewarmExecutor = Executors.newFixedThreadPool(3);
    private final DohHostResolver dohResolver;
    private final NanoClock nanoClock;
    private final DohDowngradeScheduler downgradeScheduler;
    private static final Object LIFECYCLE_LOCK = new Object();
    private static volatile boolean sForeground = true;
    private static volatile HttpDns sHttpDns = null;
    private List<InetAddress> fallbackApiAddresses;
    private List<InetAddress> fallbackImageAddresses;

    private HttpDns() {
        this(null, System::nanoTime, true, sForeground);
    }

    HttpDns(DohHostResolver dohResolver, NanoClock nanoClock, boolean prewarmOnInit) {
        this(dohResolver, nanoClock, prewarmOnInit, sForeground);
    }

    HttpDns(DohHostResolver dohResolver, NanoClock nanoClock, boolean prewarmOnInit, boolean initialForeground) {
        this.dohResolver = dohResolver != null ? dohResolver : this::queryDoHBlocking;
        this.nanoClock = nanoClock != null ? nanoClock : System::nanoTime;
        this.downgradeScheduler = new DohDowngradeScheduler(
                () -> isSecureDnsEnabled() && CfPreferredEdgeStore.activeIpv4OrNull() == null,
                this::runRecoveryProbe,
                () -> {
                    onRecoverySucceeded();
                    return kotlin.Unit.INSTANCE;
                },
                initialForeground
        );
        fallbackApiAddresses = new ArrayList<>();
        for (String ip : FALLBACK_API_IPS) {
            try {
                fallbackApiAddresses.add(InetAddress.getByName(ip));
            } catch (UnknownHostException ignored) {
            }
        }
        fallbackImageAddresses = new ArrayList<>();
        for (String ip : FALLBACK_IMAGE_IPS) {
            try {
                fallbackImageAddresses.add(InetAddress.getByName(ip));
            } catch (UnknownHostException ignored) {
            }
        }
        if (prewarmOnInit && isSecureDnsEnabled() && CfPreferredEdgeStore.activeIpv4OrNull() == null) {
            VersionedCache cache = cacheRef.get();
            List<DohEndpointItem> endpoints = activeDohEndpoints();
            for (String domain : PREWARM_DOMAINS) {
                prewarmViaDoH(domain, endpoints, cache);
            }
        }
    }

    public static HttpDns getInstance() {
        HttpDns instance = sHttpDns;
        if (instance == null) {
            synchronized (HttpDns.class) {
                instance = sHttpDns;
                if (instance == null) {
                    HttpDns created = new HttpDns();
                    synchronized (LIFECYCLE_LOCK) {
                        sHttpDns = created;
                        if (sForeground) {
                            created.downgradeScheduler.onForeground();
                        } else {
                            created.downgradeScheduler.onBackground();
                        }
                    }
                    instance = created;
                }
            }
        }
        return instance;
    }

    /**
     * 返回当前 DoH 已缓存的 API 域名 IPv4 列表（只读快照，不触发新网络请求），
     * 供 Cronet 边缘节点探活补充候选地址。
     */
    public List<String> getCachedApiIpv4s() {
        Map<String, List<InetAddress>> hosts = cacheRef.get().hosts;
        List<String> out = new ArrayList<>();
        for (String domain : DOMAINS) {
            List<InetAddress> addrs = hosts.get(domain);
            if (addrs == null) continue;
            for (InetAddress addr : addrs) {
                String hostAddress = addr != null ? addr.getHostAddress() : null;
                if (hostAddress != null && !out.contains(hostAddress)) {
                    out.add(hostAddress);
                }
            }
        }
        return out;
    }

    // 设置项切换时调用：Glide 等持有的 OkHttpClient 仍引用同一个 HttpDns 实例，
    // 所以这里清空已缓存的 DoH 结果，并按当前设置重新预热，让切换立即生效。
    public static void installLifecycleObserver(android.app.Application application) {
        synchronized (LIFECYCLE_LOCK) {
            boolean installed = DohDowngradeScheduler.installLifecycleObserver(
                    application,
                    () -> {
                        synchronized (LIFECYCLE_LOCK) {
                            sForeground = true;
                            HttpDns instance = sHttpDns;
                            if (instance != null) {
                                instance.downgradeScheduler.onForeground();
                            }
                        }
                    },
                    () -> {
                        synchronized (LIFECYCLE_LOCK) {
                            sForeground = false;
                            HttpDns instance = sHttpDns;
                            if (instance != null) {
                                instance.downgradeScheduler.onBackground();
                            }
                        }
                    }
            );
            if (installed) {
                // 首个 Activity 尚未启动，先置为后台，待 onActivityStarted 再切回前台；
                // 避免后台组件拉起进程（如 Muzei / WorkManager）时误按前台开启周期探测。
                sForeground = false;
                HttpDns instance = sHttpDns;
                if (instance != null) {
                    instance.downgradeScheduler.onBackground();
                }
            }
        }
    }

    public static void onNetworkChanged() {
        DohService.resetPathSelection();
        HttpDns instance = sHttpDns;
        if (instance != null) {
            instance.downgradeScheduler.onNetworkChanged();
        }
    }

    private boolean runRecoveryProbe() {
        List<DohEndpointItem> endpoints = activeDohEndpoints();
        if (endpoints.isEmpty()) {
            return false;
        }
        try {
            List<InetAddress> resolved = queryDoHBlocking(DOMAINS[0], endpoints);
            return !resolved.isEmpty();
        } catch (Exception ignored) {
            return false;
        }
    }

    private void onRecoverySucceeded() {
        VersionedCache nextCache = cacheRef.updateAndGet(
                prev -> new VersionedCache(prev.version + 1L)
        );
        if (isSecureDnsEnabled() && CfPreferredEdgeStore.activeIpv4OrNull() == null) {
            List<DohEndpointItem> endpoints = activeDohEndpoints();
            for (String domain : PREWARM_DOMAINS) {
                prewarmViaDoH(domain, endpoints, nextCache);
            }
        }
    }

    public static void invalidate() {
        DohService.resetPathSelection();
        HttpDns instance = sHttpDns;
        if (instance == null) {
            return;
        }
        instance.downgradeScheduler.reset();
        instance.onRecoverySucceeded();
    }

    private static boolean isSecureDnsEnabled() {
        return Shaft.sSettings != null && Shaft.sSettings.isUseSecureDns();
    }

    private void prewarmViaDoH(String hostname, List<DohEndpointItem> endpoints, VersionedCache targetCache) {
        if (CfPreferredDns.bypassImageDns(hostname)) return;
        prewarmExecutor.execute(() -> {
            if (cacheRef.get() != targetCache || CfPreferredDns.bypassImageDns(hostname)) {
                return;
            }
            DohLookupResult resolved = resolveViaDoHWithCache(hostname, targetCache, endpoints);
            if (resolved != null) {
                Common.showLog("HttpDns resolved " + hostname + " -> " + resolved.addresses);
            } else {
                Common.showLog("HttpDns all DoH failed for " + hostname + ", will use fallback IPs");
            }
        });
    }

    /**
     * 通过 DoH 解析域名并复用同代缓存：
     * - 命中正缓存直接返回；
     * - 命中 5 分钟负缓存（上次 DoH 全部失败）直接返回 null，避免图片等高频请求重复卡死等待超时；
     * - 同一域名并发请求共享单次 in-flight DoH 查询（single-flight）。
     */
    private DohLookupResult resolveViaDoHWithCache(
            String hostname,
            VersionedCache targetCache,
            List<DohEndpointItem> endpointsOverride
    ) {
        if (hostname == null || hostname.isEmpty()
                || CfPreferredDns.bypassImageDns(hostname) || downgradeScheduler.isDowngraded()) {
            return null;
        }
        List<InetAddress> cached = targetCache.hosts.get(hostname);
        if (cached != null && !cached.isEmpty()) {
            return new DohLookupResult(cached, "DoH cache-hit");
        }
        Long failedNs = targetCache.failedAtNs.get(hostname);
        if (failedNs != null) {
            if ((nanoClock.nanoTime() - failedNs) < FAILURE_CACHE_TTL_NS) {
                return null;
            }
            targetCache.failedAtNs.remove(hostname, failedNs);
        }

        InFlightLookup mine = new InFlightLookup();
        InFlightLookup existing = targetCache.inFlight.putIfAbsent(hostname, mine);
        if (existing != null) {
            try {
                existing.latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            List<InetAddress> shared = existing.result;
            return shared != null ? new DohLookupResult(shared, "DoH in-flight") : null;
        }

        try {
            List<InetAddress> recheck = targetCache.hosts.get(hostname);
            if (recheck != null && !recheck.isEmpty()) {
                mine.result = recheck;
                return new DohLookupResult(recheck, "DoH cache-hit");
            }
            Long recheckFailedNs = targetCache.failedAtNs.get(hostname);
            if (recheckFailedNs != null && (nanoClock.nanoTime() - recheckFailedNs) < FAILURE_CACHE_TTL_NS) {
                mine.result = null;
                return null;
            }
            if (downgradeScheduler.isDowngraded()) {
                mine.result = null;
                return null;
            }
            List<InetAddress> live = endpointsOverride != null
                    ? queryDoHBlocking(hostname, endpointsOverride)
                    : dohResolver.resolve(hostname);
            if (live != null && !live.isEmpty()) {
                targetCache.hosts.put(hostname, live);
                targetCache.failedAtNs.remove(hostname);
                mine.result = live;
                return new DohLookupResult(live, "DoH live-query");
            }
            targetCache.failedAtNs.put(hostname, nanoClock.nanoTime());
            mine.result = null;
            return null;
        } catch (UnknownHostException e) {
            if (Thread.currentThread().isInterrupted()) {
                mine.result = null;
                return null;
            }
            if (e instanceof AllEndpointsTimedOutException && cacheRef.get() == targetCache) {
                downgradeScheduler.onAllTimedOut();
            }
            targetCache.failedAtNs.put(hostname, nanoClock.nanoTime());
            mine.result = null;
            return null;
        } finally {
            targetCache.inFlight.remove(hostname, mine);
            mine.latch.countDown();
        }
    }

    List<InetAddress> resolveForCurrentCache(String hostname) {
        DohLookupResult result = resolveViaDoHWithCache(hostname, cacheRef.get(), null);
        return result != null ? result.addresses : null;
    }

    boolean isDowngradedForTest() {
        return downgradeScheduler.isDowngraded();
    }

    void resetCacheForTest() {
        downgradeScheduler.reset();
        cacheRef.updateAndGet(prev -> new VersionedCache(prev.version + 1L));
    }

    /**
     * 同步通过 DoH 端点解析指定域名的 A 记录（不经系统 DNS）；所有端点均失败或无 A 记录时抛出 UnknownHostException。
     * 供优选域名确认/冷启动校验以及未预热域名的实时 DoH 查询共用。
     */
    public List<InetAddress> queryDoHBlocking(String hostname) throws UnknownHostException {
        return queryDoHBlocking(hostname, activeDohEndpoints());
    }

    private List<InetAddress> queryDoHBlocking(String hostname, List<DohEndpointItem> endpoints) throws UnknownHostException {
        if (hostname == null || hostname.isEmpty()) {
            throw new UnknownHostException("Empty hostname");
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new UnknownHostException("DoH resolution interrupted for " + hostname);
        }
        DohEndpointQueryEngine.Outcome outcome = DohEndpointQueryEngine.query(
                hostname,
                endpoints,
                DohEndpointConfig.getEffectiveConcurrentEnabled()
        );
        if (outcome.interrupted || Thread.currentThread().isInterrupted()) {
            throw new UnknownHostException("DoH resolution interrupted for " + hostname);
        }
        DohQueryResult result = outcome.result;
        if (result != null && !result.getIps().isEmpty()) {
            List<InetAddress> addresses = new ArrayList<>();
            for (String ip : result.getIps()) {
                InetAddress addr = CloudflareIpv4Ranges.toInetAddress(hostname, ip);
                if (addr != null) {
                    addresses.add(addr);
                }
            }
            if (!addresses.isEmpty()) {
                return addresses;
            }
        }
        if (outcome.shouldDowngrade()) {
            throw new AllEndpointsTimedOutException(hostname);
        }
        throw new UnknownHostException("DoH resolution failed for " + hostname);
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        if (CfPreferredDns.bypassImageDns(hostname)) {
            return CfPreferredDns.cloudflareImageAddresses(hostname);
        }
        long start = System.nanoTime();
        List<InetAddress> pinned = CfPreferredEdgeStore.resolvePinnedIfActive(hostname);
        if (pinned != null) {
            return pinned;
        }
        if (isSecureDnsEnabled()) {
            // DoH 开：优先复用缓存，并发请求 single-flight 去重，失败后 5 分钟内直接走兜底避免每张图重复超时
            DohLookupResult dohResult = resolveViaDoHWithCache(hostname, cacheRef.get(), null);
            if (dohResult != null) {
                long elapsed = (System.nanoTime() - start) / 1_000_000;
                Common.showLog("HttpDns lookup " + hostname + " → " + dohResult.source
                        + " " + dohResult.addresses + " [" + elapsed + "ms]");
                return dohResult.addresses;
            }
        } else {
            // DoH 关：用户主动表示本地 DNS 可信，先走系统 DNS（issue #616 的核心诉求）
            try {
                List<InetAddress> systemResult = Dns.SYSTEM.lookup(hostname);
                if (!systemResult.isEmpty()) {
                    long elapsed = (System.nanoTime() - start) / 1_000_000;
                    Common.showLog("HttpDns lookup " + hostname + " → system " + systemResult + " [" + elapsed + "ms]");
                    return systemResult;
                }
            } catch (UnknownHostException ignored) {
                // 系统 DNS 失败再落到下面的硬编码 fallback
            }
        }
        // 图片域名用旧 Pixiv 服务器 IP，API 域名用 Cloudflare IP
        List<InetAddress> result;
        String source;
        if (hostname.endsWith("pximg.net")) {
            result = fallbackImageAddresses;
            source = "fallback-image";
        } else {
            result = fallbackApiAddresses;
            source = "fallback-api";
        }
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        Common.showLog("HttpDns lookup " + hostname + " → " + source + " " + result + " [" + elapsed + "ms]");
        return result;
    }
}
