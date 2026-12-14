package ceui.lisa.download;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.core.content.FileProvider;
import androidx.documentfile.provider.DocumentFile;

import ceui.pixiv.witstudio.dialog.WitDialog;
import ceui.pixiv.witstudio.dialog.WitDialogAction;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

import ceui.lisa.R;
import ceui.lisa.activities.BaseActivity;
import ceui.lisa.activities.Shaft;
import ceui.lisa.cache.UgoiraMetadataCache;
import ceui.lisa.core.DownloadItem;
import ceui.lisa.core.Manager;

import ceui.lisa.file.LegacyFile;
import ceui.lisa.file.OutPut;
import ceui.lisa.interfaces.Callback;
import ceui.lisa.interfaces.FeedBack;
import ceui.lisa.core.JavaAsync;
import ceui.lisa.models.GifResponse;
import ceui.pixiv.analytics.Analytics;
import ceui.pixiv.api.model.Illust;
import ceui.loxia.ImageUrls;
import ceui.pixiv.api.model.MetaPage;
import ceui.pixiv.cache.ObjectPool;
import ceui.pixiv.download.DownloadRecordStateSource;
import ceui.pixiv.download.DownloadsRegistry;
import ceui.pixiv.download.IllustCaptionExporter;
import ceui.pixiv.download.config.StorageChoice;
import ceui.pixiv.download.toast.DownloadToastKind;
import ceui.pixiv.download.toast.DownloadToasts;
import ceui.pixiv.ui.bulk.UgoiraEngine;
import ceui.lisa.utils.Common;
import ceui.lisa.utils.Params;
import ceui.lisa.utils.PixivOperate;
import ceui.lisa.utils.PixivOps;
import timber.log.Timber;

import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiPredicate;

public class IllustDownload {

    /**
     * GA4 下载请求埋点。每条入队路径在**自己真正 addTask 的地方**记一次（单页 1、整部按页数、动图 1），
     * 互相转调的入口（整部里的单图、单页里的单图作品）因此不会重复计。「收藏后自动下载」也走这些
     * 入口，在埋点上和手点下载不分开。
     */
    private static void trackDownload(Illust illust, int pages) {
        ceui.pixiv.services.ServiceProviderKt.appServices(Shaft.getContext()).getAnalytics()
                .illustDownload(illust.getType(), pages, Analytics.DownloadMethod.DIRECT);
    }

    private static DownloadItem buildDownloadItem(Illust illust, int index) {
        return buildDownloadItem(illust, index, Params.IMAGE_RESOLUTION_ORIGINAL);
    }

    private static DownloadItem buildDownloadItem(Illust illust, int index, String imageResolution) {
        if (illust.isGif()) {
            return null;
        }
        DownloadItem item;
        if (illust.getPage_count() == 1) {
            item = new DownloadItem(illust, 0);
            item.setUrl(getUrl(illust, 0, imageResolution));
            item.setShowUrl(getShowUrl(illust, 0));
        } else {
            item = new DownloadItem(illust, index);
            item.setUrl(getUrl(illust, index, imageResolution));
            item.setShowUrl(getShowUrl(illust, index));
        }
        if (Shaft.sSettings != null && Shaft.sSettings.getDownloadLimitType() == 2) {
            item.setPaused(true);
        }
        return item;
    }

    public static void downloadIllustFirstPageWithResolution(Illust illust, String imageResolution, BaseActivity<?> activity) {
        check(activity, () -> {
            // ugoira 没有静态「第一页」可下:buildDownloadItem 对 gif 返回 null,直接
            // Manager.addTask(null) 会在 safeAdd 里 null.getUuid() NPE。动图统一走
            // downloadGif(zip→帧→gif 编码 + 落库)。分辨率对 gif 无意义,忽略。
            if (illust.isGif()) {
                downloadGif(illust);
                return;
            }
            if (illust.getPage_count() == 1) {
                IllustCaptionExporter.export(illust);
                DownloadItem item = buildDownloadItem(illust, 0, imageResolution);
                DownloadToasts.show(DownloadToastKind.ENQUEUED,
                        '1' + Shaft.getContext().getString(R.string.has_been_added));
                Manager.get().addTask(item);
                trackDownload(illust, 1);
            }
        });
    }

    public static void downloadIllustFirstPage(Illust illust) {
        downloadIllustFirstPageWithResolution(illust, Params.IMAGE_RESOLUTION_ORIGINAL);
    }

    public static void downloadIllustFirstPageWithResolution(Illust illust, String imageResolution) {
        // 同上:gif 走 downloadGif,避免 buildDownloadItem 返 null → addTask(null) NPE。
        if (illust.isGif()) {
            downloadGif(illust);
            return;
        }
        if (illust.getPage_count() == 1) {
            IllustCaptionExporter.export(illust);
            DownloadItem item = buildDownloadItem(illust, 0, imageResolution);
            DownloadToasts.show(DownloadToastKind.ENQUEUED,
                    '1' + Shaft.getContext().getString(R.string.has_been_added));
            Manager.get().addTask(item);
            trackDownload(illust, 1);
        }
    }

    public static void downloadIllustCertainPage(Illust illust, int index, BaseActivity<?> activity) {
        check(activity, () -> {
            if (illust.getPage_count() == 1) {
                // index!=0 时不合理
                downloadIllustFirstPage(illust);
            } else {
                IllustCaptionExporter.export(illust);
                DownloadItem item = buildDownloadItem(illust, index);
                DownloadToasts.show(DownloadToastKind.ENQUEUED,
                        '1' + Shaft.getContext().getString(R.string.has_been_added));
                Manager.get().addTask(item);
                trackDownload(illust, 1);
            }
        });
    }

    /**
     * 设置里的「默认下载分辨率」,没设过则原图。所有**不让用户当场选分辨率**的下载入口
     * (主下载按钮 / 收藏后自动下载)都该用它,而不是直接写死 IMAGE_RESOLUTION_ORIGINAL。
     */
    public static String defaultImageResolution() {
        String resolution = Shaft.sSettings.getDefaultImageResolution();
        return TextUtils.isEmpty(resolution) ? Params.IMAGE_RESOLUTION_ORIGINAL : resolution;
    }

    public static void downloadIllustAllPages(Illust illust, BaseActivity<?> activity) {
        downloadIllustAllPagesWithResolution(illust, Params.IMAGE_RESOLUTION_ORIGINAL, activity);
    }

    public static void downloadIllustAllPagesWithResolution(Illust illust, String imageResolution, BaseActivity<?> activity) {
        check(activity, () -> downloadIllustAllPagesWithResolution(illust, imageResolution));
    }

    public static void downloadIllustAllPages(Illust illust) {
        downloadIllustAllPagesWithResolution(illust, Params.IMAGE_RESOLUTION_ORIGINAL);
    }

    /**
     * 「整个作品」的下载入口,分辨率版。带 activity 的重载只是在它外面套一道 {@link #check} 的
     * SAF 闸门,真正的分发全在这里 —— 动图 / 单图 / #569 补全三条分支从此对**所有**分辨率生效。
     *
     * <p>曾经这条链是分叉的:分辨率版自己内联了一份「只管多图」的实现,于是绕过了动图分支
     * (buildDownloadItem 对 gif 返 null → addTasks 全部跳过 → 点了没反应)和下面那道 #569 补全;
     * 单图还会掉进不带分辨率的 downloadIllustFirstPage,把用户选的分辨率悄悄换回原图。
     */
    public static void downloadIllustAllPagesWithResolution(Illust illust, String imageResolution) {
        // issue #569: 精简/网页来源的 bean(如「按 Tag 筛选」列表项)没有 meta_pages/meta_single_page,
        // 直接下载多图只会拿到封面、原图也取不到。先回 v1/illust/detail 拉完整版再下;
        // 拉取失败则降级用现有数据(已加空值兜底,不会崩)。
        if (needsFullData(illust)) {
            ensureFullThenRun(illust, full -> doDownloadAllPages(full, imageResolution));
            return;
        }
        doDownloadAllPages(illust, imageResolution);
    }

    private static void doDownloadAllPages(Illust illust, String imageResolution) {
        if (illust.isGif()){
            // 分辨率对 gif 无意义(zip→帧→编码),忽略。
            downloadGif(illust);
        } else if (illust.getPage_count() == 1) {
            downloadIllustFirstPageWithResolution(illust, imageResolution);
        } else {
            IllustCaptionExporter.export(illust);
            List<DownloadItem> tempList = new ArrayList<>();
            for (int i = 0; i < illust.getPage_count(); i++) {
                DownloadItem item = buildDownloadItem(illust, i, imageResolution);
                tempList.add(item);
            }
            DownloadToasts.show(DownloadToastKind.ENQUEUED,
                    tempList.size() + Shaft.getContext().getString(R.string.has_been_added));
            Manager.get().addTasks(tempList);
            trackDownload(illust, tempList.size());
        }
    }

    /** 详情/下载所需的分页信息是否缺失(精简来源的 bean 会缺,需回 API 补全)。 */
    private static boolean needsFullData(Illust illust) {
        if (illust == null) {
            return false;
        }
        if (illust.getPage_count() <= 1) {
            return illust.getMeta_single_page() == null
                    || TextUtils.isEmpty(illust.getMeta_single_page().getOriginal_image_url());
        }
        List<MetaPage> mp = illust.getMeta_pages();
        return mp == null || mp.size() < illust.getPage_count();
    }

    /**
     * 回 v1/illust/detail 拉完整版后用完整 bean 执行 action;失败/已删则用原 bean 降级执行
     * (action 应是不再触发本守卫的「裸」下载实现,避免无限重拉)。
     */
    private static void ensureFullThenRun(Illust illust, java.util.function.Consumer<Illust> action) {
        // 失败静默降级（不弹 toast，对齐旧实现覆盖 error 不调 super 的行为）。
        PixivOps.getIllustByID(illust.getId(), resp -> {
            Illust fresh = resp.getIllust();
            if (fresh != null && fresh.getId() != 0 && Boolean.TRUE.equals(fresh.getVisible())) {
                ObjectPool.INSTANCE.updateIllust(fresh);
                action.accept(fresh);
            } else {
                action.accept(illust);
            }
        }, e -> action.accept(illust));
    }


    // downloadCheckedIllustAllPages 已移除：旧的 FragmentMultiDownload 勾选下载入口已废弃，
    // 现在统一通过 download_queue v33 持久化队列（见 ceui.pixiv.ui.bulk.LegacyBatchEnqueue 与 ceui.pixiv.ui.bulk.bulkEnqueueIllusts）。

    public static DownloadItem downloadGif(GifResponse response, Illust illust) {
        return downloadGif(response, illust, false);
    }

    public static DownloadItem downloadGif(GifResponse response, Illust illust, boolean autoSave) {
        DownloadItem item = new DownloadItem(illust, 0);
        item.setAutoSave(autoSave);
        item.setUrl(response.getUgoira_metadata().getZip_urls().getMedium());
        item.setShowUrl(getShowUrl(illust, 0));
        if (Shaft.sSettings != null && Shaft.sSettings.getDownloadLimitType() == 2) {
            item.setPaused(true);
        }
        Manager.get().addTask(item);
        return item;
    }

    public static void downloadGif(Illust illustsBean){
        if(!illustsBean.isGif()){
            return;
        }
        trackDownload(illustsBean, 1);
        // 播放引擎可能已把这张 ugoira 的帧序列落盘(用户在详情页看过)。命中就直接由帧出片
        // 拷进用户存储,跳过重下 zip / 重解压 / 重补帧 —— 也避开与引擎抢写同一批缓存文件的
        // 无锁竞争。格式随「动图保存格式」设置:mp4 时播放缓存里那份直接就能用(纯拷贝),
        // GIF 时现编。出片 + 拷贝都是阻塞的,一起放后台线程。未命中 / 失败都回退到原始
        // 「下 zip→编码→保存」链路,行为不变。
        JavaAsync.fireAndForget(() -> {
            UgoiraEngine.UgoiraExport export = null;
            try {
                // 设置成 mp4 时:帧不在盘上就把整条播放 pipeline 跑完再出片 —— 下面那条老链路
                // (getGifInfo → encodeGifV2)只会产 GIF,不这么做,没看过的动图会拿到 GIF。
                export = Shaft.sSettings.isUgoiraSaveAsMp4()
                        ? UgoiraEngine.INSTANCE.prepareAndExportForSave(illustsBean)
                        : UgoiraEngine.INSTANCE.exportForSave(illustsBean);
            } catch (Throwable t) {
                t.printStackTrace();
            }
            if (export != null) {
                try {
                    OutPut.outPutUgoira(Shaft.getContext(), export.getFile(), illustsBean, export.isVideo());
                    Common.showLog("[UGOIRA] downloadGif 复用播放引擎帧序列 id=" + illustsBean.getId()
                            + " video=" + export.isVideo());
                    return;
                } catch (Throwable t) {
                    t.printStackTrace(); // 复用失败 → 落到下面完整链路
                } finally {
                    // 只删「为这次保存而生」的临时文件;mp4 那份是播放缓存,删了下次还得重压
                    if (export.getTemporary()) {
                        //noinspection ResultOfMethodCallIgnored
                        export.getFile().delete();
                    }
                }
            }
            PixivOperate.getGifInfo(illustsBean, gifResponse -> {
                JavaAsync.fireAndForget(() -> UgoiraMetadataCache.put(illustsBean.getId(), gifResponse));
                downloadGif(gifResponse, illustsBean, true);
            });
        });
    }

    /**
     * 备份导出专用的单线程 executor（替代 Rx {@code Schedulers.single()}）：同名临时文件是共享的，
     * 必须全局串行，见 {@link #downloadBackupFile(BaseActivity, String, Callback, Callback)}。
     */
    private static final ExecutorService BACKUP_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shaft-backup-export");
        t.setDaemon(true);
        return t;
    });

    public static void downloadBackupFile(BaseActivity<?> activity, String displayName, String content, Callback<Uri> targetCallback){
        downloadBackupFile(activity, displayName, textFile -> {
            try (OutputStream outStream = new FileOutputStream(textFile)) {
                outStream.write(content.getBytes());
            } catch (IOException e) {
                // 抛回统一的落盘链路兜外层 catch,跳过 MediaStore 复制
                throw new RuntimeException(e);
            }
        }, targetCallback);
    }

    /**
     * 文件写出 + MediaStore 复制都在工作线程执行(点击回调里同步写大文件会
     * ANR,见 #981),targetCallback 回主线程,fileWriter 里可以放心读库/序列化。
     * 用单线程 executor 而不是共享 IO 池:同名临时文件是共享的,导出进行中用户再点一次
     * 备份,并发会两个任务同时 truncate + 交错写同一个文件,产出损坏的备份;
     * {@link #BACKUP_EXECUTOR} 全局单线程,天然串行。
     */
    public static void downloadBackupFile(BaseActivity<?> activity, String displayName, Callback<File> fileWriter, Callback<Uri> targetCallback){
        downloadBackupFile(activity, displayName, fileWriter, targetCallback, null, null);
    }

    public static void downloadBackupFile(BaseActivity<?> activity, String displayName, Callback<File> fileWriter, Callback<Uri> targetCallback, Runnable onStart, Runnable onFinished){
        // 外层 try/catch 与回调处的 try/catch 都是在保持旧行为:旧实现里整个
        // feedback(含 getUriForFile 和 targetCallback)都跑在 check() 自带的
        // try/catch 里,异步化后不能让这些异常变成工作线程未捕获异常 / 主线程崩溃
        check(activity, () -> {
            if (onStart != null) {
                onStart.run();
            }
            BACKUP_EXECUTOR.execute(() -> {
            try {
                File textFile = LegacyFile.textFile(activity, displayName);
                boolean written = false;
                try {
                    fileWriter.doSomething(textFile);
                    Common.showLog("downloadBackupFile displayName " + textFile.getName());
                    written = OutPut.outPutBackupFile(activity, textFile, displayName);
                } catch (Exception e) {
                    // 序列化 / 写临时文件本身失败:OutPut 没机会报错,这里补一条
                    e.printStackTrace();
                    Common.showToast(Shaft.getContext().getString(R.string.save_backup_failed,
                            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
                }
                if (!written) {
                    // 没写进用户存储就不回调 targetCallback —— 否则调用方会 toast「备份成功」
                    // (真机复现:全部恢复默认后备份落到相册卷被 MediaStore 拒掉,却仍提示成功)
                    return;
                }
                Uri fileURI = FileProvider.getUriForFile(activity,
                        activity.getApplicationContext().getPackageName() + ".provider", textFile);
                if (targetCallback != null) {
                    new Handler(Looper.getMainLooper()).post(() -> {
                        try {
                            targetCallback.doSomething(fileURI);
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                    });
                }
            } catch (Exception e) {
                e.printStackTrace();
            } finally {
                if (onFinished != null) {
                    new Handler(Looper.getMainLooper()).post(onFinished);
                }
            }
        });
        });
    }

    public static String getUrl(Illust illust, int index) {
        return getUrl(illust, index, Params.IMAGE_RESOLUTION_ORIGINAL);
    }

    public static String getUrl(Illust illust, int index, String imageResolution) {
        return getImageUrlByResolution(illust, index, imageResolution);
    }

    @Nullable
    private static String getImageUrlByResolution(Illust illust, int index, String imageResolution) {
        ImageUrls imageUrls = getImageUrls(illust, index);
        // A single-page API response normally carries the original URL in meta_single_page, but
        // restricted/deleted/web-derived records may contain the object with a null field. Do not
        // return that null early: fall through to image_urls and finally the best lower resolution.
        String metaOriginal = illust.getPage_count() == 1 && illust.getMeta_single_page() != null
                ? illust.getMeta_single_page().getOriginal_image_url()
                : null;
        String original = firstUsableUrl(
                metaOriginal,
                imageUrls != null ? imageUrls.getOriginal() : null
        );

        if (imageUrls == null) {
            return original;
        }
        switch (imageResolution) {
            case Params.IMAGE_RESOLUTION_ORIGINAL:
                return firstUsableUrl(original, imageUrls.getLarge(), imageUrls.getMedium(),
                        imageUrls.getSquare_medium(), imageUrls.getUrl(), imageUrls.getSmall());
            case Params.IMAGE_RESOLUTION_LARGE:
                return firstUsableUrl(imageUrls.getLarge(), imageUrls.getMedium(), original,
                        imageUrls.getSquare_medium(), imageUrls.getUrl(), imageUrls.getSmall());
            case Params.IMAGE_RESOLUTION_MEDIUM:
                return firstUsableUrl(imageUrls.getMedium(), imageUrls.getLarge(), original,
                        imageUrls.getSquare_medium(), imageUrls.getUrl(), imageUrls.getSmall());
            case Params.IMAGE_RESOLUTION_SQUARE_MEDIUM:
                return firstUsableUrl(imageUrls.getSquare_medium(), imageUrls.getMedium(),
                        imageUrls.getLarge(), original, imageUrls.getUrl(), imageUrls.getSmall());
            default:
                return firstUsableUrl(imageUrls.getUrl(), original, imageUrls.getLarge(),
                        imageUrls.getMedium(), imageUrls.getSquare_medium(), imageUrls.getSmall());
        }
    }

    @Nullable
    private static ImageUrls getImageUrls(Illust illust, int index) {
        if (illust.getPage_count() == 1) {
            return illust.getImage_urls();
        } else {
            List<MetaPage> mp = illust.getMeta_pages();
            if (mp == null || index < 0 || index >= mp.size()) {
                // 多图但无 meta_pages(精简/网页来源)→ 降级到封面 image_urls,避免 NPE(issue #569)
                return illust.getImage_urls();
            }
            MetaPage page = mp.get(index);
            return page != null && page.getImage_urls() != null
                    ? page.getImage_urls()
                    : illust.getImage_urls();
        }
    }

    @Nullable
    private static String firstUsableUrl(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.trim().isEmpty()) {
                return candidate;
            }
        }
        return null;
    }

    public static String getShowUrl(Illust illust, int index) {
        // 下载管理列表只显示 64dp 缩略图,square_medium (~360px) 比 medium (~540px)
        // 体积小一截,且本身就是方形裁切,跟下载卡片的方形 thumb 视觉吻合。
        // square_medium 缺时按 medium → large 兜底。
        ImageUrls urls;
        if (illust.getPage_count() == 1) {
            urls = illust.getImage_urls();
        } else {
            List<MetaPage> mp = illust.getMeta_pages();
            urls = (mp == null || index < 0 || index >= mp.size())
                    ? illust.getImage_urls()
                    : mp.get(index).getImage_urls();
        }
        if (urls == null) return null;
        if (!TextUtils.isEmpty(urls.getSquare_medium())) return urls.getSquare_medium();
        if (!TextUtils.isEmpty(urls.getMedium())) return urls.getMedium();
        return urls.getLarge();
    }

    /** SAF 根目录可用性探针（单测可替换，避免强依赖真实 DocumentsProvider）。 */
    @VisibleForTesting
    static volatile BiPredicate<Context, Uri> safTreeProbe = IllustDownload::defaultIsSafTreeUsable;

    private static boolean defaultIsSafTreeUsable(Context context, Uri treeUri) {
        try {
            DocumentFile root = DocumentFile.fromTreeUri(context, treeUri);
            return root != null && root.exists() && root.isDirectory();
        } catch (java.util.concurrent.CancellationException ce) {
            throw ce;
        } catch (Exception e) {
            Timber.tag(DownloadRecordStateSource.LOG_TAG).w(e, "SAF tree probe failed: %s", treeUri);
            return false;
        }
    }

    /**
     * 下载前的 SAF 可用性闸门。只认 V3 下载配置（DownloadsRegistry）：实际写盘的
     * 两个 factory 早已只走下载 facade，遗留 Settings.downloadWay/rootPathUri 是
     * 另一套状态——还原异机备份会把它写成一棵本机无授权的死树，而 V3 侧校验后
     * 已回落本地存储，旧闸门就会在明明要写本地目录时错误弹「已授权的下载目录
     * 不存在」并拦下备份/下载（#984）。
     *
     * <p>SAF 场景的 {@code DocumentFile.exists() / isDirectory()} 会触发跨进程
     * {@code ContentResolver.query} Binder IPC；在慢存储或 MediaProvider 繁忙时
     * 放在主线程直接调用会引发 ANR，因此切到 IO 线程探测，结果回到主线程再入队或弹窗。
     * 用 {@link JavaAsync#runDetached} + {@link WeakReference}：点完下载立刻返回关页时，
     * 只要目录有效仍照常入队（不静默丢任务），目录无效时再检查宿主是否仍存活后决定弹窗。
     */
    public static void check(BaseActivity<?> activity, FeedBack feedBack) {
        StorageChoice storage = DownloadsRegistry.currentImagesStorage();
        if (storage instanceof StorageChoice.Saf) {
            if (activity == null) {
                runFeedBack(feedBack);
                return;
            }
            final Uri treeUri = ((StorageChoice.Saf) storage).getTreeUri();
            final Context appContext = activity.getApplicationContext();
            final WeakReference<BaseActivity<?>> activityRef = new WeakReference<>(activity);
            JavaAsync.runDetached(
                    () -> safTreeProbe.test(appContext, treeUri),
                    valid -> {
                        if (Boolean.TRUE.equals(valid)) {
                            runFeedBack(feedBack);
                        } else {
                            showSafInvalidDialog(activityRef.get(), feedBack);
                        }
                    },
                    err -> {
                        Timber.tag(DownloadRecordStateSource.LOG_TAG)
                                .w(err, "SAF tree availability check failed");
                        showSafInvalidDialog(activityRef.get(), feedBack);
                    }
            );
            return;
        }
        runFeedBack(feedBack);
    }

    private static void showSafInvalidDialog(@Nullable BaseActivity<?> activity, FeedBack feedBack) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        activity.setFeedBack(feedBack);
        new WitDialog.MessageDialogBuilder(activity)
                .setTitle(activity.getResources().getString(R.string.string_143))
                .setMessage(activity.getResources().getString(R.string.string_365))
                .addAction(0, activity.getResources().getString(R.string.string_142),
                        WitDialogAction.ACTION_PROP_NEGATIVE,
                        (dialog, index) -> dialog.dismiss())
                .addAction(0, activity.getResources().getString(R.string.string_366),
                        (dialog, index) -> {
                            dialog.dismiss();
                            BaseActivity.launchSafTreePicker(activity);
                        })
                .show();
    }

    private static void runFeedBack(FeedBack feedBack) {
        if (feedBack != null) {
            try {
                feedBack.doSomething();
            } catch (java.util.concurrent.CancellationException ce) {
                // 取消不是失败,照本仓约定一律放行,不吞不弹。
                throw ce;
            } catch (Exception e) {
                // 这道 catch 兜的是「用户点了下载,但入队过程里抛了」。原先只 printStackTrace,
                // 于是失败的表现跟什么都没发生一模一样:没 toast、没队列、没崩溃 —— issue #1105
                // 那句「nothing even happens when click download」就是这个形态,且 release 包
                // 没 plant Timber,连日志都要不到。现在留痕(试验性日志开关能落盘导出) + 明确
                // 告知用户,下一份报告才可能带着原因回来。
                Timber.tag(DownloadRecordStateSource.LOG_TAG).e(e, "enqueue threw, nothing was queued");
                DownloadToasts.show(DownloadToastKind.ENQUEUE_FAILED,
                        Shaft.getContext().getString(R.string.download_enqueue_failed,
                                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
        }
    }
}
