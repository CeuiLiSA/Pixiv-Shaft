package ceui.lisa.utils;

import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.load.model.Headers;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import ceui.lisa.http.ImageHostManager;
import ceui.lisa.http.PixivHeaders;

public class GlideUrlChild extends GlideUrl {

    /**
     * 最近一次算出的图片请求头。x-client-time 只精确到秒，同一秒内重算得到的值完全相同，
     * 所以按秒复用，省掉每张图一次 SimpleDateFormat + MD5（详情页一屏几十张图都在主线程上算）。
     */
    private static volatile CachedHeaders sCachedHeaders;

    /**
     * 单例 {@link Headers}：所有默认 Pixiv 图片请求共用同一实例，保证同 URL 构造出的
     * {@link GlideUrlChild} 在 {@link GlideUrl#equals}/{@link GlideUrl#hashCode} 下严格相等，
     * 从而恢复 Glide 的内存缓存（LruResourceCache）、活跃资源（ActiveResources）与在途请求合并。
     * 实际发网取 header 时按秒懒算最新 {@code x-client-time}/{@code x-client-hash}，避免头部过期。
     */
    private static final Headers STABLE_PIXIV_HEADERS = GlideUrlChild::currentHeaders;

    // 调试关联 ID 随模型传给请求，不参与 Glide 的缓存键。
    private String imageTraceId;

    public String getImageTraceId() {
        return imageTraceId;
    }

    public void setImageTraceId(String imageTraceId) {
        this.imageTraceId = imageTraceId;
    }

    public GlideUrlChild(String url) {
        this(url, STABLE_PIXIV_HEADERS);
    }

    public GlideUrlChild(String url, Headers headers) {
        // issue #865: single choke point for image loading — rewrite the pixiv
        // image host to the user's chosen host (Pixiv / pixiv.cat / custom).
        // rewrite() is a no-op in the default PIXIV mode and for non-pximg urls,
        // and is idempotent, so wrapping here (the sink both ctors reach) is safe.
        // The rewritten url also becomes the GlideUrl cache key, so switching
        // hosts naturally uses a distinct cache entry.
        super(ImageHostManager.INSTANCE.rewrite(url), headers);
    }

    private static Map<String, String> currentHeaders() {
        long epochSecond = System.currentTimeMillis() / 1000L;
        CachedHeaders cached = sCachedHeaders;
        if (cached == null || cached.epochSecond != epochSecond) {
            PixivHeaders pixivHeaders = new PixivHeaders();
            HashMap<String, String> hashMap = new HashMap<>();
            hashMap.put(Params.MAP_KEY_SMALL, Params.IMAGE_REFERER);
            hashMap.put("x-client-time", pixivHeaders.getXClientTime());
            hashMap.put("x-client-hash", pixivHeaders.getXClientHash());
            hashMap.put(Params.USER_AGENT, Params.PHONE_MODEL);
            cached = new CachedHeaders(epochSecond, Collections.unmodifiableMap(hashMap));
            sCachedHeaders = cached;
        }
        return cached.headers;
    }

    private static final class CachedHeaders {
        final long epochSecond;
        final Map<String, String> headers;

        CachedHeaders(long epochSecond, Map<String, String> headers) {
            this.epochSecond = epochSecond;
            this.headers = headers;
        }
    }
}
