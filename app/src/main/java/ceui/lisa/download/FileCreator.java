package ceui.lisa.download;

import ceui.pixiv.api.model.Illust;
import ceui.pixiv.download.DownloadsRegistry;
import ceui.pixiv.download.config.DownloadItems;

/**
 * Legacy entry point for illust / ugoira filename generation.
 *
 * All production paths delegate to {@link DownloadsRegistry#getDownloads()} —
 * the new download subsystem owns template rendering, sanitization and
 * path resolution.
 */
public class FileCreator {

    public static final int ILLUST_TITLE = 1;
    public static final int ILLUST_ID = 2;
    public static final int P_SIZE = 3;
    public static final int USER_ID = 4;
    public static final int USER_NAME = 5;
    public static final int ILLUST_SIZE = 6;
    public static final int CREATE_TIME = 7;

    public static boolean isExist(Illust illust, int index) {
        try {
            var item = illust.isGif()
                    ? DownloadItems.ugoira(illust)
                    : DownloadItems.illustPage(illust, index);
            return DownloadsRegistry.getDownloads().existsAt(item);
        } catch (Throwable t) {
            return false;
        }
    }

    // 名字计算走 resolvePath 而不是 plan()：plan 的 Skip 分支在 SAF 下用
    // createFile 碰撞探测（有真实 IO 和文件副作用），而这两个方法会被
    // DownloadItem 构造函数在主线程、以及浏览时的 scanLocalDownloads 逐页调用。
    public static String customFileName(Illust illustsBean, int index) {
        return customFileName(illustsBean, index, null);
    }

    public static String customFileName(Illust illustsBean, int index, String sourceUrl) {
        return DownloadsRegistry.getDownloads()
                .resolvePath(DownloadItems.illustPage(illustsBean, index, sourceUrl))
                .getFilename();
    }

    public static String customGifFileName(Illust illustsBean) {
        return DownloadsRegistry.getDownloads()
                .resolvePath(DownloadItems.ugoira(illustsBean))
                .getFilename();
    }
}
