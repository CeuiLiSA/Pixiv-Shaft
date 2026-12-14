package ceui.lisa.utils;

import android.content.Intent;
import android.os.Bundle;

import ceui.pixiv.network.HeaderInterceptor;

public class Params {

    /**
     * 读取跨版本保存的 long 参数。
     *
     * <p>4.8.9 及更早版本把 {@link #USER_ID} 写成 {@code int}。桌面快捷方式、系统恢复的
     * Activity intent 和 Fragment arguments 都可能在升级后继续携带旧的 {@link Integer}；
     * {@link Bundle#getLong(String)} 不会替调用方做数值扩宽，直接读会静默回落到 0。
     * 新代码仍统一写 long，读取端在这里兼容旧的任意 {@link Number}。</p>
     */
    public static long getLongCompat(Bundle bundle, String key) {
        return coerceLong(bundle == null ? null : bundle.get(key));
    }

    public static long getLongCompat(Intent intent, String key) {
        return intent == null ? 0L : getLongCompat(intent.getExtras(), key);
    }

    public static long getUserId(Bundle bundle) {
        return getLongCompat(bundle, USER_ID);
    }

    public static long getUserId(Intent intent) {
        return getLongCompat(intent, USER_ID);
    }

    public static long coerceLong(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    public static final String ID            = "simple id";
    public static final String USER_ID       = "user id";
    public static final String ILLUST_ID     = "illust id";
    public static final String NOVEL_ID      = "novel id";
    public static final String ILLUST_TITLE  = "illust title";
    public static final String DATA_TYPE     = "data type";
    public static final String INDEX         = "index";
    public static final String CONTENT       = "content";
    public static final String DAY           = "day";
    public static final String URL           = "url";
    public static final String TITLE         = "title";
    public static final String KEY_WORD      = "key word";
    public static final String CONTENT_TYPE  = "content type";
    public static final String SIZE          = "size";
    public static final String SEARCH_TYPE   = "search type";
    public static final String MANGA         = "is manga";
    public static final String USER_MODEL    = "user model";
    public static final String STAR_TYPE     = "star type";
    public static final String FLAG          = "flag";
    public static final String TYPE_ILLUST   = "illust";
    public static final String TYPE_NOVEL    = "novel";
    public static final String TYPE_MANGA    = "manga";
    public static final String NOVEL_KEY     = "pixiv_shaft_novel_";
    // 本地 txt 阅读（本地小说书库）：document content:// URI、展示标题、书库内相对路径
    public static final String LOCAL_TXT_URI   = "local_txt_uri";
    public static final String LOCAL_TXT_TITLE = "local_txt_title";
    public static final String LOCAL_TXT_KEY   = "local_txt_key";
    public static final String USER_KEY      = "pixiv_shaft_local_user";
    public static final String PAGE_UUID     = "page_uuid";
    /**
     * 发起进入详情页的原始列表 PageUUID（与 VActivity 绑定的会话 sessionUuid 隔离，供翻页/滚动广播回传认领）
     */
    public static final String ORIGIN_PAGE_UUID = "origin_page_uuid";
    public static final String POSITION      = "position";
    // widget 点击自带的单张 Illust（Gson JSON）：进程被杀后 Container 已空时用它重建 PageData。
    // 不能放 Serializable：PendingIntent 由桌面持有、会跨升级回来，而 Illust 的类名每次构建都被 R8 重新混淆。
    // key 也不能沿用旧的 "widget_illust"，那份旧 Serializable 只要被读到就会反序列化失败。
    public static final String WIDGET_ILLUST_JSON = "widget_illust_json";
    public static final String IS_LIKED      = "is liked";
    public static final String NOVEL_DETAIL  = "novel detail";
    public static final String PREFER_PRESERVE  = "prefer preserve";
    public static final String INITIAL_OFFSET   = "initial_offset";
    public static final String TARGET_DATE      = "target_date";
    public static final String TAG_NAMES  = "tag names";
    public static final String MAIN_ACTIVITY_NAVIGATION_POSITION  = "main activity navigation position";
    public static final String FRAGMENT_SEARCH_CLIPBOARD_VALUE  = "fragment search clipboard value";
    public static final String MANGA_SERIES_ID  = "manga series id";
    public static final String REVERSE_SEARCH_IMAGE_URI = "reverse image uri";
    public static final String AUTO_WEB_LOGIN = "auto web login";


    public static final String VIEW_PAGER_MUTED  = "muted history viewpager";
    public static final String VIEW_PAGER_R18  = "r18 viewpager";

    public static final String FILTER_ILLUST        = "ceui.lisa.fragments.NetListFragment FILTER_ILLUST";
    public static final String FILTER_NOVEL        = "ceui.lisa.fragments.NetListFragment FILTER_NOVEL";
    /** 全局「R-18 过滤」开关被切换（长按侧边栏头像）：列表按当前设置重算条目显隐，不重新拉数据。 */
    public static final String R18_FILTER_CHANGED  = "ceui.lisa.R18_FILTER_CHANGED";
    public static final String LIKED_ILLUST        = "ceui.lisa.fragments.NetListFragment LIKED_ILLUST";
    public static final String LIKED_USER          = "ceui.lisa.fragments.NetListFragment LIKED_USER";
    public static final String LIKED_NOVEL         = "ceui.lisa.fragments.NetListFragment LIKED_NOVEL";
    public static final String DOWNLOAD_FINISH         = "ceui.lisa.fragments.NetListFragment DOWNLOAD_FINISH";
    public static final String DOWNLOAD_ING         = "ceui.lisa.fragments.NetListFragment DOWNLOAD_ING";
    public static final String REFRESH_MAIN_ACTIVITY         = "ceui.lisa.REFRESH_MAIN_ACTIVITY";
    public static final String FRAGMENT_ADD_DATA         = "ceui.lisa.FRAGMENT_ADD_DATA";
    public static final String FRAGMENT_SCROLL_TO_POSITION         = "ceui.lisa.FRAGMENT_SCROLL_TO_POSITION";
    public static final String FRAGMENT_ADD_RELATED_DATA         = "ceui.lisa.FRAGMENT_ADD_RELATED_DATA";

    public static final String MAP_KEY = "Referer";
    public static final String MAP_KEY_SMALL = "referer";
    public static final String IMAGE_REFERER = "https://app-api.pixiv.net/";
    public static final String USER_AGENT = "User-Agent";
    // 图片 CDN (i.pximg.net) 请求 UA，跟 API 请求保持同一套 iOS 客户端身份
    public static final String PHONE_MODEL = HeaderInterceptor.USER_AGENT;
    public static final int    DOWNLOAD_FAILED = -86;
    public static final int    DOWNLOAD_SUCCESS = -87;

    public static final int    MUTE_TAG = 0;
    public static final int    MUTE_ILLUST = 1;
    public static final int    MUTE_NOVEL = 2;
    public static final int    MUTE_USER = 3;

    public static final int    BLOCK_USER = 4;

    /**
     * 标签白名单，第四个屏蔽维度。
     *
     * <p>复用 {@code tag_mute_table} 与同一套 {@code TagsBean} JSON，只换 type：表主键是
     * {@code (id, type)} 且 {@code id = tagName.hashCode()}，同一个标签名在同一 type 下只能有一行，
     * 所以白名单不能靠给 {@link #MUTE_TAG} 加“方向”列实现。
     *
     * <p>{@link #MUTE_TAG} 的 0 一个字节都不改：存量库、云同步 key、备份 JSON 全都按
     * {@code type = 0 == 黑名单} 解释。
     */
    public static final int    MUTE_TAG_ALLOW = 5;

    //hint
    public static final String HINT_MULTI_DOWNLOAD = "HINT_MULTI_DOWNLOAD";
    public static final String HINT_MULTI_DOWNLOAD_LONG_PRESS = "HINT_MULTI_DOWNLOAD_LONG_PRESS";


    public static final String IMAGE_UNKNOWN = "https://s.pximg.net/common/images/limit_unknown_360.png";
    public static final String URL_R18_SETTING  = "https://www.pixiv.net/settings/viewing";
    public static final String URL_PREMIUM_SETTING  = "https://www.pixiv.net/premium#premium-payment";

    public static final String TYPE_PUBLIC = "public";
    public static final String TYPE_PRIVATE = "private";
    public static final String TYPE_ALL = "all";

    public static final String IMAGE_RESOLUTION_ORIGINAL = "original";
    public static final String IMAGE_RESOLUTION_LARGE = "large";
    public static final String IMAGE_RESOLUTION_MEDIUM = "medium";
    public static final String IMAGE_RESOLUTION_SQUARE_MEDIUM = "square_medium";

    public static final String IS_MIGRATE = "IS_MIGRATE";


    public static final int REQUEST_CODE_CHOOSE = 10086;
}
