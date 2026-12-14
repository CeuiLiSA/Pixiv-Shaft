package ceui.lisa.http;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import ceui.lisa.activities.Shaft;
import ceui.lisa.utils.Common;
import okhttp3.Dns;

public class HttpDns implements Dns {

    private static List<String> activeDohEndpoints() {
        return DohEndpointConfig.getActiveUrls();
    }

    private static final String[] DOMAINS = {
            "app-api.pixiv.net",
            "oauth.secure.pixiv.net",
    };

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

    private static final class VersionedCache {
        final long version;
        final Map<String, List<InetAddress>> hosts = new ConcurrentHashMap<>();

        VersionedCache(long version) {
            this.version = version;
        }
    }

    private final AtomicReference<VersionedCache> cacheRef = new AtomicReference<>(new VersionedCache(0L));
    private final ExecutorService prewarmExecutor = Executors.newFixedThreadPool(2);
    private static volatile HttpDns sHttpDns = null;
    private List<InetAddress> fallbackApiAddresses;
    private List<InetAddress> fallbackImageAddresses;

    private HttpDns() {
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
        if (isSecureDnsEnabled() && CfPreferredEdgeStore.activeIpv4OrNull() == null) {
            VersionedCache cache = cacheRef.get();
            List<String> endpoints = activeDohEndpoints();
            for (String domain : DOMAINS) {
                prewarmViaDoH(domain, endpoints, cache);
            }
        }
    }

    public static HttpDns getInstance() {
        if (sHttpDns == null) {
            synchronized (HttpDns.class) {
                if (sHttpDns == null) {
                    sHttpDns = new HttpDns();
                }
            }
        }
        return sHttpDns;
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
    public static void invalidate() {
        DohService.resetPathSelection();
        HttpDns instance = sHttpDns;
        if (instance == null) {
            return;
        }
        VersionedCache nextCache = instance.cacheRef.updateAndGet(
                prev -> new VersionedCache(prev.version + 1L)
        );
        if (isSecureDnsEnabled() && CfPreferredEdgeStore.activeIpv4OrNull() == null) {
            List<String> endpoints = activeDohEndpoints();
            for (String domain : DOMAINS) {
                instance.prewarmViaDoH(domain, endpoints, nextCache);
            }
        }
    }

    private static boolean isSecureDnsEnabled() {
        return Shaft.sSettings != null && Shaft.sSettings.isUseSecureDns();
    }

    private void prewarmViaDoH(String hostname, List<String> endpoints, VersionedCache targetCache) {
        prewarmExecutor.execute(() -> {
            for (String endpoint : endpoints) {
                if (cacheRef.get() != targetCache) {
                    return;
                }
                try {
                    List<String> ips = DohService.queryARecordsBlocking(endpoint, hostname);
                    if (cacheRef.get() != targetCache) {
                        return;
                    }
                    if (!ips.isEmpty()) {
                        List<InetAddress> addresses = new ArrayList<>();
                        for (String ip : ips) {
                            InetAddress addr = CloudflareIpv4Ranges.toInetAddress(hostname, ip);
                            if (addr != null) {
                                addresses.add(addr);
                            }
                        }
                        if (!addresses.isEmpty()) {
                            // 写入只绑定于启动时捕获的 targetCache；即使 invalidate() 并发切换了 cacheRef，
                            // 旧查询也只会写入已摘除的旧实例，不可能污染新缓存。
                            targetCache.hosts.put(hostname, addresses);
                            Common.showLog("HttpDns resolved " + hostname + " -> " + addresses);
                            return;
                        }
                    }
                } catch (Exception e) {
                    Common.showLog("HttpDns DoH failed for " + hostname + " via " + endpoint + ": " + e.getMessage());
                }
            }
            Common.showLog("HttpDns all DoH failed for " + hostname + ", will use fallback IPs");
        });
    }

    /**
     * 同步通过 DoH 端点解析指定域名的 A 记录（不经系统 DNS）；所有端点均失败或无 A 记录时抛出 UnknownHostException。
     * 供优选域名确认/冷启动校验以及未预热域名的实时 DoH 查询共用。
     */
    public List<InetAddress> queryDoHBlocking(String hostname) throws UnknownHostException {
        if (hostname == null || hostname.isEmpty()) {
            throw new UnknownHostException("Empty hostname");
        }
        for (String endpoint : activeDohEndpoints()) {
            try {
                List<String> ips = DohService.queryARecordsBlocking(endpoint, hostname);
                if (!ips.isEmpty()) {
                    List<InetAddress> addresses = new ArrayList<>();
                    for (String ip : ips) {
                        InetAddress addr = CloudflareIpv4Ranges.toInetAddress(hostname, ip);
                        if (addr != null) {
                            addresses.add(addr);
                        }
                    }
                    if (!addresses.isEmpty()) {
                        return addresses;
                    }
                }
            } catch (Exception e) {
                Common.showLog("HttpDns DoH blocking failed for " + hostname + " via " + endpoint + ": " + e.getMessage());
            }
        }
        throw new UnknownHostException("DoH resolution failed for " + hostname);
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        long start = System.nanoTime();
        List<InetAddress> pinned = CfPreferredEdgeStore.resolvePinnedIfActive(hostname);
        if (pinned != null) {
            return pinned;
        }
        if (isSecureDnsEnabled()) {
            // DoH 开：优先用 DoH 缓存的解析结果；未预热的域名（如用户 CF 优选域名）实时走 DoH 并缓存
            VersionedCache currentCache = cacheRef.get();
            List<InetAddress> cached = currentCache.hosts.get(hostname);
            if (cached != null && !cached.isEmpty()) {
                long elapsed = (System.nanoTime() - start) / 1_000_000;
                Common.showLog("HttpDns lookup " + hostname + " → DoH cached " + cached + " [" + elapsed + "ms]");
                return cached;
            }
            try {
                List<InetAddress> live = queryDoHBlocking(hostname);
                currentCache.hosts.put(hostname, live);
                long elapsed = (System.nanoTime() - start) / 1_000_000;
                Common.showLog("HttpDns lookup " + hostname + " → DoH live " + live + " [" + elapsed + "ms]");
                return live;
            } catch (UnknownHostException ignored) {
                // DoH 失败落到下面的兜底列表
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
