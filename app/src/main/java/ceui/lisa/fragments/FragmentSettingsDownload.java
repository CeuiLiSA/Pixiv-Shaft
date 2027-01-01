package ceui.lisa.fragments;

import android.Manifest;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.widget.CompoundButton;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.documentfile.provider.DocumentFile;
import ceui.pixiv.witstudio.dialog.WitDialog;

import ceui.lisa.BuildConfig;
import ceui.lisa.R;
import ceui.lisa.activities.BaseActivity;
import ceui.lisa.activities.Shaft;
import ceui.lisa.activities.TemplateActivity;
import ceui.lisa.databinding.FragmentSettingsDownloadBinding;
import ceui.lisa.utils.Common;
import ceui.lisa.utils.DownloadLimitTypeUtil;
import ceui.lisa.utils.Local;
import ceui.lisa.utils.Params;
import ceui.lisa.utils.Settings;
import ceui.pixiv.download.DownloadNotificationSettings;
import ceui.pixiv.download.DownloadsRegistry;
import ceui.pixiv.download.config.OverwritePolicy;
import ceui.pixiv.download.toast.DownloadToasts;
import ceui.pixiv.ui.navigation.TemplateRoute;
import ceui.pixiv.services.SettingsProvider;
import ceui.pixiv.ui.settings.DownloadConcurrencyDialog;
import ceui.pixiv.ui.settings.DownloadNotificationRows;
import ceui.pixiv.ui.settings.DownloadToastDialog;
import ceui.pixiv.ui.settings.RenameDownloadedFilesFlow;
import ceui.pixiv.ui.usage.PlanEntitlements;
import dagger.Lazy;
import dagger.hilt.android.AndroidEntryPoint;
import javax.inject.Inject;

/** 设置 · 下载 */
@AndroidEntryPoint
public class FragmentSettingsDownload extends SettingsPageFragment<FragmentSettingsDownloadBinding> {

    @Inject PlanEntitlements entitlements;
    @Inject SettingsProvider settingsProvider;
    @Inject Lazy<DownloadNotificationSettings> notificationSettings;

    private RenameDownloadedFilesFlow renameFlow;
    private boolean requestingNotifications;
    private boolean notificationRationaleBefore;
    private final ActivityResultLauncher<String> notificationPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), granted -> {
                requestingNotifications = false;
                notificationSettings.get().onPermissionResult(granted, notificationRationaleBefore,
                        shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS));
            });

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            requestingNotifications = savedInstanceState.getBoolean("requestingNotifications");
            notificationRationaleBefore = savedInstanceState.getBoolean("notificationRationaleBefore");
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("requestingNotifications", requestingNotifications);
        outState.putBoolean("notificationRationaleBefore", notificationRationaleBefore);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        if (BuildConfig.IS_LITE || baseBind == null) return;
        baseBind.downloadNotificationSettings.setVisibility(View.VISIBLE);
        DownloadNotificationRows.bind(getViewLifecycleOwner(), requireActivity(), baseBind.downloadProgressNotification,
                baseBind.downloadForegroundKeepAlive, notificationSettings.get(), this::requestDownloadNotifications);
    }

    private void requestDownloadNotifications() {
        if (requestingNotifications) return;
        String permission = Manifest.permission.POST_NOTIFICATIONS;
        notificationRationaleBefore = shouldShowRequestPermissionRationale(permission);
        requestingNotifications = true;
        notificationSettings.get().finishIntroduction();
        notificationPermission.launch(permission);
    }

    @Override
    public void initLayout() {
        mLayoutID = R.layout.fragment_settings_download;
    }

    @NonNull
    @Override
    protected FragmentSettingsDownloadBinding bindView(@NonNull View root) {
        return FragmentSettingsDownloadBinding.bind(root);
    }

    @Override
    protected void initData() {
        renameFlow = new RenameDownloadedFilesFlow(this);
        // R18 / AI 分目录开关：layout 里仍然存在，但路径 / 命名已收到「下载路径 / 文件名」页，
        // 这两个 switch 在主设置页保持隐藏，避免和 v3 配置打架。
        baseBind.r18DivideSave.setVisibility(View.GONE);
        baseBind.aiDivideSave.setVisibility(View.GONE);

        baseBind.r18DivideSave.setChecked(Shaft.sSettings.isR18DivideSave());
        baseBind.r18DivideSave.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setR18DivideSave(isChecked);
                Common.showToast(getString(R.string.string_428));
                Local.setSettings(Shaft.sSettings);
            }
        });

        // AI作品下载至单独的目录
        baseBind.aiDivideSave.setChecked(Shaft.sSettings.isAIDivideSave());
        baseBind.aiDivideSave.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setAIDivideSave(isChecked);
                Common.showToast(getString(R.string.string_428));
                Local.setSettings(Shaft.sSettings);
            }
        });

        // 下载路径 / 文件名 —— 所有分目录 / 命名 / 存储位置的配置都收在这一个入口
        baseBind.fileNameS.setText(getString(R.string.download_path_title));
        baseBind.fileName.setText(getString(R.string.download_path_entry_desc));
        baseBind.fileNameRela.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, TemplateActivity.class);
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.DOWNLOAD_PATH_SETTINGS.key);
            startActivity(intent);
        });

        // 导出 PDF 的默认目录：设好后详情页不再每次弹系统文件选择器。
        refreshPdfExportFolderRow();
        baseBind.pdfExportFolderRela.setOnClickListener(v -> {
            if (mActivity instanceof BaseActivity) {
                ((BaseActivity<?>) mActivity).launchPdfFolderPicker();
            }
        });

        // aria2 远程下载（#692）—— 把下载任务发给 NAS / 远程服务器上的 aria2
        refreshAria2Label();
        baseBind.aria2Rela.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, TemplateActivity.class);
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.ARIA2_SETTINGS.key);
            startActivity(intent);
        });

        // 下载内容信息头 —— 可视化勾选 / 拖拽排序小说 TXT 的元信息块
        baseBind.novelHeaderRela.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, TemplateActivity.class);
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.NOVEL_HEADER_SETTINGS.key);
            startActivity(intent);
        });

        // 默认小说下载格式
        final String[] NOVEL_FORMAT_NAMES = new String[]{
                getString(R.string.option_always_ask),
                getString(R.string.format_txt),
                getString(R.string.format_markdown),
                getString(R.string.format_epub),
                getString(R.string.format_pdf)
        };
        final String[] NOVEL_FORMAT_VALUES = new String[]{"", "Txt", "Markdown", "Epub", "Pdf"};
        {
            int idx = 0;
            String cur = Shaft.sSettings.getDefaultNovelExportFormat();
            for (int i = 0; i < NOVEL_FORMAT_VALUES.length; i++) {
                if (NOVEL_FORMAT_VALUES[i].equals(cur)) { idx = i; break; }
            }
            baseBind.defaultNovelFormat.setText(NOVEL_FORMAT_NAMES[idx]);
        }
        baseBind.novelEpubOnImages.setChecked(Shaft.sSettings.isDefaultNovelExportEpubOnImages());
        baseBind.novelEpubOnImages.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setDefaultNovelExportEpubOnImages(isChecked);
            Local.setSettings(Shaft.sSettings);
        });
        refreshNovelEpubOnImagesRow();
        baseBind.defaultNovelFormat.setOnClickListener(v -> {
            int checkedIdx = 0;
            String cur = Shaft.sSettings.getDefaultNovelExportFormat();
            for (int i = 0; i < NOVEL_FORMAT_VALUES.length; i++) {
                if (NOVEL_FORMAT_VALUES[i].equals(cur)) { checkedIdx = i; break; }
            }
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setCheckedIndex(checkedIdx)
                    .addItems(NOVEL_FORMAT_NAMES, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            Shaft.sSettings.setDefaultNovelExportFormat(NOVEL_FORMAT_VALUES[which]);
                            baseBind.defaultNovelFormat.setText(NOVEL_FORMAT_NAMES[which]);
                            Local.setSettings(Shaft.sSettings);
                            refreshNovelEpubOnImagesRow();
                            dialog.dismiss();
                        }
                    })
                    .show();
        });

        // 默认图片保存清晰度
        final String[] IMG_RES_NAMES = new String[]{
                getString(R.string.resolution_original),
                getString(R.string.resolution_large),
                getString(R.string.resolution_medium),
                getString(R.string.resolution_square_medium)
        };
        final String[] IMG_RES_VALUES = new String[]{
                Params.IMAGE_RESOLUTION_ORIGINAL,
                Params.IMAGE_RESOLUTION_LARGE,
                Params.IMAGE_RESOLUTION_MEDIUM,
                Params.IMAGE_RESOLUTION_SQUARE_MEDIUM
        };
        {
            int idx = 0;
            String cur = Shaft.sSettings.getDefaultImageResolution();
            if (!cur.isEmpty()) {
                for (int i = 0; i < IMG_RES_VALUES.length; i++) {
                    if (IMG_RES_VALUES[i].equals(cur)) { idx = i; break; }
                }
            }
            baseBind.defaultImageResolution.setText(IMG_RES_NAMES[idx]);
        }
        baseBind.defaultImageResolution.setOnClickListener(v -> {
            int checkedIdx = 0;
            String cur = Shaft.sSettings.getDefaultImageResolution();
            if (!cur.isEmpty()) {
                for (int i = 0; i < IMG_RES_VALUES.length; i++) {
                    if (IMG_RES_VALUES[i].equals(cur)) { checkedIdx = i; break; }
                }
            }
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setCheckedIndex(checkedIdx)
                    .addItems(IMG_RES_NAMES, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            Shaft.sSettings.setDefaultImageResolution(IMG_RES_VALUES[which]);
                            baseBind.defaultImageResolution.setText(IMG_RES_NAMES[which]);
                            Local.setSettings(Shaft.sSettings);
                            dialog.dismiss();
                        }
                    })
                    .show();
        });

        // 文件重复时（OverwritePolicy）—— SAF 模式也可选:SafBackend 用 createFile
        // 碰撞探测实现 Skip/Replace,不再依赖 O(N) findFile,历史上的锁定已解除(#967)。
        final String[] POLICY_NAMES = new String[]{
                getString(R.string.download_path_policy_skip),
                getString(R.string.download_path_policy_replace),
                getString(R.string.download_path_policy_rename)
        };
        final OverwritePolicy[] POLICY_VALUES = OverwritePolicy.values();
        refreshOverwritePolicyRow();
        // 动图保存格式:GIF / MP4。默认 MP4——同一条动图 GIF 要 20MB+ 且只有 256 色,
        // H.264 一两 MB 还全彩,而且播放缓存里本来就压好了一份,保存基本是纯拷贝。
        refreshUgoiraSaveFormatRow();
        baseBind.ugoiraSaveFormat.setOnClickListener(v ->
                new WitDialog.CheckableDialogBuilder(mActivity)
                        .setCheckedIndex(currentUgoiraSaveFormat())
                        .addItems(ugoiraSaveFormatNames(), (dialog, which) -> {
                            Shaft.sSettings.setUgoiraSaveFormat(which);
                            Local.setSettings(Shaft.sSettings);
                            refreshUgoiraSaveFormatRow();
                            dialog.dismiss();
                        })
                        .show());

        baseBind.overwritePolicy.setOnClickListener(v -> {
            OverwritePolicy cur = DownloadsRegistry.getStore().loadOrFallback().getDefaults().getOverwrite();
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setCheckedIndex(cur.ordinal())
                    .addItems(POLICY_NAMES, (dialog, which) -> {
                        OverwritePolicy selected = POLICY_VALUES[which];
                        DownloadsRegistry.getStore().update(cfg ->
                                cfg.copy(
                                        cfg.getVersion(),
                                        cfg.getDefaults().copy(
                                                cfg.getDefaults().getTemplate(),
                                                cfg.getDefaults().getStorage(),
                                                selected
                                        ),
                                        cfg.getPerBucket(),
                                        cfg.getWifiOnly(),
                                        cfg.getPageIndexFrom1(),
                                        cfg.getPadPageNumber()
                                )
                        );
                        refreshOverwritePolicyRow();
                        dialog.dismiss();
                    })
                    .show();
        });

        // 管理存储位置（跳转新页面）
        baseBind.storageChoice.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, TemplateActivity.class);
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.MANAGE_STORAGE_SETTINGS.key);
            startActivity(intent);
        });

        // 多图页码起始（pageIndexFrom1）
        final String[] PAGE_INDEX_NAMES = new String[]{
                getString(R.string.setting_page_index_from_0),
                getString(R.string.setting_page_index_from_1)
        };
        {
            boolean from1 = DownloadsRegistry.getStore().loadOrFallback().getPageIndexFrom1();
            baseBind.pageIndex.setText(PAGE_INDEX_NAMES[from1 ? 1 : 0]);
        }
        baseBind.pageIndex.setOnClickListener(v -> {
            boolean from1 = DownloadsRegistry.getStore().loadOrFallback().getPageIndexFrom1();
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setCheckedIndex(from1 ? 1 : 0)
                    .addItems(PAGE_INDEX_NAMES, (dialog, which) -> {
                        boolean selected = which == 1;
                        DownloadsRegistry.getStore().update(cfg ->
                                cfg.copy(
                                        cfg.getVersion(),
                                        cfg.getDefaults(),
                                        cfg.getPerBucket(),
                                        cfg.getWifiOnly(),
                                        selected,
                                        cfg.getPadPageNumber()
                                )
                        );
                        baseBind.pageIndex.setText(PAGE_INDEX_NAMES[which]);
                        dialog.dismiss();
                        if (selected != from1 && renameFlow != null) {
                            renameFlow.promptAfterRuleChange();
                        }
                    })
                    .show();
        });

        //插画详情长按下载
        baseBind.illustLongPressDownload.setChecked(Shaft.sSettings.isIllustLongPressDownload());
        baseBind.illustLongPressDownload.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setIllustLongPressDownload(isChecked);
                Common.showToast(getString(R.string.please_restart_app));
                Local.setSettings(Shaft.sSettings);
            }
        });

        // 「下载相关提示消息」统一入口：原先只有「下载完成App内提示」一个总开关，现在把下载
        // （含批量、含小说）过程会弹的提示收进同一个 witstudio 弹窗逐项控制，默认全开。
        renderDownloadToastSummary();
        baseBind.downloadToastsSummary.setOnClickListener(v ->
                DownloadToastDialog.show(mContext, this::onDownloadToastsChanged));

        // 下载 JPEG 时把标签写进图片(XMP 关键词，issue #938）
        baseBind.writeExifTags.setChecked(Shaft.sSettings.isWriteTagsToImageExif());
        baseBind.writeExifTags.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setWriteTagsToImageExif(isChecked);
                Common.showToast(getString(R.string.string_428));
                Local.setSettings(Shaft.sSettings);
            }
        });

        // 低调下载:时间戳回拨,不出现在相册 / 微信 / QQ 最近图片前排(issue #731)
        baseBind.silentDownload.setChecked(Shaft.sSettings.isSilentDownload());
        baseBind.silentDownload.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setSilentDownload(isChecked);
                Common.showToast(getString(R.string.string_428));
                Local.setSettings(Shaft.sSettings);
            }
        });

        // 插画/漫画下载时自动导出简介（默认关）
        baseBind.autoExportCaption.setChecked(Shaft.sSettings.isAutoExportIllustCaption());
        refreshAutoExportCaptionLengthRow();
        baseBind.autoExportCaptionLength.setVisibility(
                Shaft.sSettings.isAutoExportIllustCaption() ? View.VISIBLE : View.GONE);
        baseBind.autoExportCaption.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setAutoExportIllustCaption(isChecked);
                baseBind.autoExportCaptionLength.setVisibility(isChecked ? View.VISIBLE : View.GONE);
                if (isChecked) refreshAutoExportCaptionLengthRow();
                Common.showToast(getString(R.string.string_428));
                Local.setSettings(Shaft.sSettings);
            }
        });

        // 简介自动导出需达到的最少字数（最小 1）
        baseBind.autoExportCaptionLength.setOnClickListener(v -> {
            WitDialog.EditTextDialogBuilder builder =
                    new WitDialog.EditTextDialogBuilder(mContext);
            int current = Math.max(Shaft.sSettings.getAutoExportCaptionMinLength(), 1);
            builder.setTitle(getString(R.string.setting_auto_export_caption_length_title))
                    .setDefaultText(String.valueOf(current))
                    .setInputType(InputType.TYPE_CLASS_NUMBER)
                    .addAction(android.R.string.cancel, (dialog, index) -> dialog.dismiss())
                    .addAction(android.R.string.ok, (dialog, index) -> {
                        CharSequence entered = builder.getEditText().getText();
                        int parsed = 1;
                        try {
                            parsed = Integer.parseInt(entered == null ? "" : entered.toString().trim());
                        } catch (NumberFormatException ignored) {
                        }
                        parsed = Math.max(parsed, 1);
                        Shaft.sSettings.setAutoExportCaptionMinLength(parsed);
                        Local.setSettings(Shaft.sSettings);
                        refreshAutoExportCaptionLengthRow();
                        Common.showToast(getString(R.string.string_428), 2);
                        dialog.dismiss();
                    })
                    .create()
                    .show();
        });

        //下载限制类型
        final String[] DOWNLOAD_START_TYPE_NAMES = new String[]{
                getString(DownloadLimitTypeUtil.DOWNLOAD_START_TYPE_IDS[0]),
                getString(DownloadLimitTypeUtil.DOWNLOAD_START_TYPE_IDS[1]),
                getString(DownloadLimitTypeUtil.DOWNLOAD_START_TYPE_IDS[2])
        };
        baseBind.downloadLimitType.setText(DOWNLOAD_START_TYPE_NAMES[DownloadLimitTypeUtil.getCurrentStatusIndex()]);
        baseBind.downloadLimitType.setOnClickListener(v ->
                new WitDialog.CheckableDialogBuilder(mActivity)
                        .setCheckedIndex(Shaft.sSettings.getDownloadLimitType())
                        .addItems(DOWNLOAD_START_TYPE_NAMES, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                if (which == Shaft.sSettings.getDownloadLimitType()) {
                                    Common.showLog("什么也不做");
                                } else {
                                    Shaft.sSettings.setDownloadLimitType(which);
                                    baseBind.downloadLimitType.setText(DOWNLOAD_START_TYPE_NAMES[DownloadLimitTypeUtil.getCurrentStatusIndex()]);
                                    Common.showToast(getString(R.string.string_428));
                                    Local.setSettings(Shaft.sSettings);
                                }
                                dialog.dismiss();
                            }
                        })
                        .show());

        // 同时下载数：免费 1 / 2 / 3，PRO 8，MAX 16
        refreshConcurrencyLabel();
        entitlements.observeSnapshot(getViewLifecycleOwner(), snapshot -> {
            refreshConcurrencyLabel();
            return kotlin.Unit.INSTANCE;
        });
        baseBind.maxConcurrentDownloads.setOnClickListener(v ->
                DownloadConcurrencyDialog.show(
                        mActivity, settingsProvider, entitlements, this::refreshConcurrencyLabel));
    }

    private void refreshConcurrencyLabel() {
        if (baseBind == null || mContext == null || entitlements == null) return;
        baseBind.maxConcurrentDownloads.setText(
                DownloadConcurrencyDialog.formatSummary(
                        mContext,
                        Shaft.sSettings.getMaxConcurrentDownloads(),
                        entitlements.currentTier()));
    }

    private void refreshNovelEpubOnImagesRow() {
        if (baseBind == null) return;
        boolean visible = "Txt".equals(Shaft.sSettings.getDefaultNovelExportFormat());
        baseBind.novelEpubOnImages.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private void refreshOverwritePolicyRow() {
        if (baseBind == null) return;
        OverwritePolicy cur = DownloadsRegistry.getStore().loadOrFallback().getDefaults().getOverwrite();
        String[] names = new String[]{
                getString(R.string.download_path_policy_skip),
                getString(R.string.download_path_policy_replace),
                getString(R.string.download_path_policy_rename)
        };
        baseBind.overwritePolicy.setText(names[cur.ordinal()]);
        baseBind.overwritePolicy.setAlpha(1.0f);
    }

    /** 单选项文案：下标必须和 Settings.UGOIRA_SAVE_FORMAT_* 的取值一一对应。 */
    private String[] ugoiraSaveFormatNames() {
        return new String[]{
                getString(R.string.setting_ugoira_save_format_gif),
                getString(R.string.setting_ugoira_save_format_mp4),
        };
    }

    /** 存进去的值越界(配置被手改过 / 未来降级安装)时退回默认 MP4，别让下标越界崩掉。 */
    private int currentUgoiraSaveFormat() {
        int index = Shaft.sSettings.getUgoiraSaveFormat();
        boolean valid = index == Settings.UGOIRA_SAVE_FORMAT_GIF
                || index == Settings.UGOIRA_SAVE_FORMAT_MP4;
        return valid ? index : Settings.UGOIRA_SAVE_FORMAT_MP4;
    }

    private void refreshUgoiraSaveFormatRow() {
        if (baseBind == null) return;
        baseBind.ugoiraSaveFormat.setText(ugoiraSaveFormatNames()[currentUgoiraSaveFormat()]);
        baseBind.ugoiraSaveFormat.setAlpha(1.0f);
    }

    /** 简介自动导出最少字数行的值列。 */
    private void refreshAutoExportCaptionLengthRow() {
        if (baseBind == null) return;
        int value = Math.max(Shaft.sSettings.getAutoExportCaptionMinLength(), 1);
        baseBind.autoExportCaptionLength.setText(
                getString(R.string.setting_auto_export_caption_length_value, value));
    }

    /** aria2 远程下载入口行的状态文字：已启用时显示 RPC 地址，否则显示功能简介。 */
    private void refreshAria2Label() {
        if (baseBind == null) return;
        if (Shaft.sSettings.isAria2Enabled() && !TextUtils.isEmpty(Shaft.sSettings.getAria2RpcUrl())) {
            baseBind.aria2Desc.setText(getString(R.string.aria2_status_enabled, Shaft.sSettings.getAria2RpcUrl()));
        } else {
            baseBind.aria2Desc.setText(getString(R.string.aria2_settings_entry_desc));
        }
    }

    /** PDF 默认导出目录行：未设置时提示每次都会询问；设置后显示目录名。 */
    private void refreshPdfExportFolderRow() {
        if (baseBind == null) return;
        String uri = Shaft.sSettings.getPdfExportUri();
        if (TextUtils.isEmpty(uri)) {
            baseBind.pdfExportFolder.setText(R.string.setting_pdf_export_folder_not_set);
            return;
        }
        String label = uri;
        try {
            DocumentFile dir = DocumentFile.fromTreeUri(mContext, Uri.parse(uri));
            if (dir != null && !TextUtils.isEmpty(dir.getName())) {
                label = dir.getName();
            }
        } catch (Exception ignored) {
            // 目录被删除 / 授权失效时保留原始 URI 作为提示，点击可重新选择。
        }
        baseBind.pdfExportFolder.setText(label);
    }

    /** 弹窗「确定」后回调：先弹一次设置成功提示，再刷新入口行摘要（与同页其它开关一致）。 */
    private void onDownloadToastsChanged() {
        Common.showToast(getString(R.string.string_428), 2);
        renderDownloadToastSummary();
    }

    /**
     * 「下载相关提示消息」入口行右侧摘要：被安静掉的消息条数。默认全开，所以全新安装显示
     * 「已安静 0 条消息」—— 不另造一个「全部提示」档，省得用户以为这里还有个总开关。
     */
    private void renderDownloadToastSummary() {
        if (baseBind == null) return;
        baseBind.downloadToastsSummary.setText(
                getString(R.string.download_toast_entry_summary, DownloadToasts.quietCount()));
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!BuildConfig.IS_LITE) notificationSettings.get().refresh();
        refreshOverwritePolicyRow();
        // 从 aria2 设置子页返回时把开关状态同步到入口行。
        refreshAria2Label();
        // 从系统目录选择器返回时刷新 PDF 默认目录名。
        refreshPdfExportFolderRow();
        // 订阅状态变更或过期后返回时同步同时下载数展示。
        refreshConcurrencyLabel();
    }
}
