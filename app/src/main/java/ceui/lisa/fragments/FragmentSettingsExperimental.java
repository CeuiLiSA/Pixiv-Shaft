package ceui.lisa.fragments;

import android.content.Context;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.text.DecimalFormat;

import com.google.firebase.analytics.FirebaseAnalytics;

import ceui.lisa.R;
import ceui.lisa.activities.Shaft;
import ceui.lisa.databinding.FragmentSettingsExperimentalBinding;
import ceui.lisa.http.CronetAlpnMode;
import ceui.lisa.http.CfEdgeDiscovery;
import ceui.lisa.http.CronetEchConfigStore;
import ceui.lisa.http.CronetEchManager;
import ceui.lisa.utils.Common;
import ceui.lisa.utils.Local;
import ceui.pixiv.debug.TimberFileLog;
import ceui.pixiv.snapshot.AutoSnapshotEngine;
import ceui.pixiv.snapshot.AutoSnapshotQuota;
import ceui.pixiv.ui.settings.DebugAppAuthorizationSettings;
import ceui.pixiv.ui.settings.EchConfigManageSheet;
import ceui.pixiv.ui.settings.CfEdgeDiscoveryDialog;
import ceui.pixiv.witstudio.dialog.WitDialog;
import ceui.pixiv.witstudio.dialog.WitDialogAction;
import ceui.pixiv.witstudio.dialog.WitDialogView;
import ceui.pixiv.witstudio.theme.V3Palette;

/**
 * 设置 · 试验性
 */
@dagger.hilt.android.AndroidEntryPoint
public class FragmentSettingsExperimental extends SettingsPageFragment<FragmentSettingsExperimentalBinding> {

    @javax.inject.Inject CfEdgeDiscovery cfEdgeDiscovery;

    @Override
    public void initLayout() {
        mLayoutID = R.layout.fragment_settings_experimental;
    }

    @NonNull
    @Override
    protected FragmentSettingsExperimentalBinding bindView(@NonNull View root) {
        return FragmentSettingsExperimentalBinding.bind(root);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        DebugAppAuthorizationSettings.bind(this, baseBind.appAuthorizationRela, baseBind.appAuthorizationStatus);
        baseBind.cfEdgeDiscovery.setOnClickListener(v ->
                CfEdgeDiscoveryDialog.show(requireContext(), getViewLifecycleOwner(), cfEdgeDiscovery));
    }

    @Override
    protected void initData() {
        bindWitGalleryRows();
        bindLogFileRow();
        bindTriggerCrashRow();
        bindDebugMirrorBannerRow();
        bindDebugClearFollowingMirrorRow();
        bindDebugUpdateSheetRow();
        bindDbCallTraceRow();
        bindDbStallRecordsRow();
        bindEchManageRow();
        bindCronetAlpnRow();
        bindCronetImageReadLogRow();
        bindDebugDbStallRow();
        bindDebugWebLoginExpiredRow();
        bindDebugFakeInvalidRow();

        // 自动快照是本地离线能力，不涉及站外 UGC，所有渠道都显示。
        baseBind.autoSnapshotOnBookmark.setChecked(Shaft.sSettings.isAutoSnapshotOnBookmark());
        baseBind.autoSnapshotOnBookmark.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setAutoSnapshotOnBookmark(isChecked);
                Local.setSettings(Shaft.sSettings);
                Common.showToast(getString(R.string.string_428));
            }
        });

        baseBind.autoSnapshotOnFollowingChange.setChecked(Shaft.sSettings.isAutoSnapshotOnFollowingChange());
        baseBind.autoSnapshotOnFollowingChange.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setAutoSnapshotOnFollowingChange(isChecked);
            Local.setSettings(Shaft.sSettings);
            Common.showToast(getString(R.string.string_428));
        });

        bindAutoSnapshotQuotaRow();

        baseBind.autoSnapshotPreferCachedOriginal.setChecked(
            Shaft.sSettings.isAutoSnapshotPreferCachedOriginal());
        baseBind.autoSnapshotPreferCachedOriginal.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setAutoSnapshotPreferCachedOriginal(isChecked);
            Local.setSettings(Shaft.sSettings);
        });

        // 插画/漫画自动生成快照：只记录并生成本地行为信号，不涉及站外 UGC。
        baseBind.autoSnapshotOnIllustManga.setChecked(Shaft.sSettings.isAutoSnapshotOnIllustManga());
        baseBind.autoSnapshotOnIllustManga.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setAutoSnapshotOnIllustManga(isChecked);
                Local.setSettings(Shaft.sSettings);
                Common.showToast(getString(R.string.string_428));
            }
        });

        // google(Play)渠道不展示公开聊天室横幅开关，与 SettingsCatalog 索引一致。
        if (ceui.lisa.BuildConfig.IS_LITE) {
            baseBind.showChatRoomPushBanner.setVisibility(View.GONE);
            // 上面整组消失后 Firebase 成了页内唯一一行,它原本用来跟前一组拉开的
            // 上外边距就成了页首一块空白,去掉。改完必须 setLayoutParams 回写:直接改 lp 字段
            // 只是碰巧因为 initData() 跑在首次 layout 之前才生效,靠的是时序不是契约;
            // setLayoutParams 内部会 requestLayout,任何时机调用都对。
            ViewGroup.MarginLayoutParams lp =
                (ViewGroup.MarginLayoutParams) baseBind.isFirebaseEnable.getLayoutParams();
            lp.topMargin = 0;
            baseBind.isFirebaseEnable.setLayoutParams(lp);
            bindFirebaseRow();
            return;
        }

        baseBind.showChatRoomPushBanner.setChecked(Shaft.sSettings.isShowChatRoomPushBanner());

        baseBind.showChatRoomPushBanner.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setShowChatRoomPushBanner(isChecked);
                Common.showToast(getString(R.string.string_428));
                Local.setSettings(Shaft.sSettings);
            }
        });

        bindFirebaseRow();
    }

    /**
     * 弹窗画廊入口。一屏之内覆盖 7 种 builder 形态,是日夜 × 主题档截图验收的载体,
     * 只在 debug 包出现;phase 7 收尾时连同这一行、布局里的 RelativeLayout
     * 和 WitDialogGallery.kt 一并删除。不进 SettingsCatalog 索引——它不是用户设置。
     */
    private void bindWitGalleryRows() {
        if (!ceui.lisa.BuildConfig.DEBUG) {
            baseBind.witGalleryRela.setVisibility(View.GONE);
            return;
        }
        baseBind.witGalleryRela.setOnClickListener(v ->
            ceui.pixiv.ui.settings.WitDialogGallery.showWit(mContext));
    }

    /**
     * 「打印所有数据库耗时」开关。状态存 MMKV（[ceui.pixiv.db.DbTracePrefs]），不进 Settings、
     * 也不进备份 —— 这是排查开关，不该跟着备份跑到别的设备上。
     * <p>
     * 打开后 [ceui.pixiv.db.DbCallTracker] 会把每一条 SQL 的耗时都写进日志（tag DbCallTracker），
     * 而不只是超阈值的那几条。
     */
    private void bindDbCallTraceRow() {
        baseBind.dbCallTrace.setChecked(ceui.pixiv.db.DbTracePrefs.isEnabled());
        baseBind.dbCallTrace.setOnCheckedChangeListener((buttonView, isChecked) -> {
            ceui.pixiv.db.DbTracePrefs.setEnabled(isChecked);
            Common.showToast(getString(R.string.string_428));
        });
    }

    /**
     * 「数据库耗时异常记录」入口，发行包可见。
     */
    private void bindDbStallRecordsRow() {
        baseBind.dbStallRecordsRela.setOnClickListener(v ->
            ceui.pixiv.db.DbStallRecordsFragmentKt.openDbStallRecordsPage(mContext));
    }

    /**
     * 「ECH 配置管理」入口，发行包可见：查看/复制、手动导入、TCP retry_configs 与系统 DNS HTTPS(65) 测试。
     */
    private void bindEchManageRow() {
        refreshEchManageSummary();
        baseBind.echManageRela.setOnClickListener(v ->
            EchConfigManageSheet.show(mContext, this::refreshEchManageSummary));
    }

    private void bindCronetAlpnRow() {
        CronetAlpnMode selected = CronetAlpnMode.fromId(Shaft.sSettings.getCronetAlpnMode());
        baseBind.cronetAlpnValue.setText(cronetAlpnLabel(selected));
        baseBind.cronetAlpnRela.setOnClickListener(view -> {
            CronetAlpnMode current = CronetAlpnMode.fromId(Shaft.sSettings.getCronetAlpnMode());
            CronetAlpnMode[] modes = CronetAlpnMode.values();
            String[] labels = new String[modes.length];
            for (int i = 0; i < modes.length; i++) {
                labels[i] = cronetAlpnLabel(modes[i]);
            }
            new WitDialog.CheckableDialogBuilder(mContext)
                    .setCollapsibleHint(getString(R.string.cronet_alpn_choice_hint))
                    .setHintExpanded(true)
                    .setCheckedIndex(current.ordinal())
                    .addItems(labels, (dialog, which) -> {
                        dialog.dismiss();
                        CronetAlpnMode next = modes[which];
                        if (current == next) return;
                        Shaft.sSettings.setCronetAlpnMode(next.getId());
                        Local.setSettings(Shaft.sSettings);
                        baseBind.cronetAlpnValue.setText(cronetAlpnLabel(next));
                        Common.showToast(getString(R.string.please_restart_app), 2);
                    })
                    .create()
                    .show();
        });
    }

    private String cronetAlpnLabel(CronetAlpnMode mode) {
        if (mode == CronetAlpnMode.AUTO) return getString(R.string.cronet_alpn_auto);
        return mode.getId().toUpperCase(java.util.Locale.ROOT);
    }

    private void bindCronetImageReadLogRow() {
        if (!ceui.lisa.BuildConfig.IS_DEBUG_MODE) {
            baseBind.cronetImageReadLog.setVisibility(View.GONE);
            return;
        }
        baseBind.cronetImageReadLog.setChecked(Shaft.sSettings.isCronetImageReadLogEnabled());
        baseBind.cronetImageReadLog.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setCronetImageReadLogEnabled(isChecked);
            Local.setSettings(Shaft.sSettings);
        });
    }

    private void refreshEchManageSummary() {
        if (baseBind == null || !isAdded()) {
            return;
        }
        CronetEchConfigStore.StoredEchConfig stored = CronetEchManager.INSTANCE.peekStoredConfig();
        String sourceLabel = EchConfigManageSheet.formatSourceLabel(mContext, stored.getSource());
        int resId = (Shaft.sSettings != null && Shaft.sSettings.isTryEch())
            ? R.string.ech_row_summary_on
            : R.string.ech_row_summary_off;
        baseBind.echManageValue.setText(getString(resId, stored.getBytes().length, sourceLabel));
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshEchManageSummary();
    }

    /**
     * 仅 debug：弹窗选择前台或后台，制造一次数据库高耗时。
     */
    private void bindDebugDbStallRow() {
        if (!ceui.lisa.BuildConfig.DEBUG) {
            baseBind.debugDbStallRela.setVisibility(View.GONE);
            return;
        }
        baseBind.debugDbStallRela.setOnClickListener(v ->
            ceui.pixiv.ui.debug.DebugDbStallTrigger.show(mContext));
    }

    /**
     * 仅 debug：让 Web 登录态伪失效，保留内置浏览器 CookieManager 中的真实 Cookie。
     */
    private void bindDebugWebLoginExpiredRow() {
        if (!ceui.lisa.BuildConfig.DEBUG) {
            baseBind.debugWebLoginExpiredRela.setVisibility(View.GONE);
            return;
        }
        baseBind.debugWebLoginExpiredRela.setOnClickListener(v -> {
            long uid = ceui.pixiv.session.SessionManager.INSTANCE.getLoggedInUid();
            ceui.pixiv.session.WebSessionManager.markFailedForTesting(uid);
            Common.showToast(getString(R.string.debug_web_login_expired_toast));
        });
    }

    private void bindLogFileRow() {
        baseBind.logFileEnable.setChecked(Shaft.sSettings.isLogFileEnabled());
        String folder = TimberFileLog.INSTANCE.currentFolderPath();
        baseBind.logFilePath.setText(getString(
            R.string.setting_log_file_desc,
            folder != null ? folder : getString(R.string.setting_log_file_no_file)));

        baseBind.logFileShare.setOnClickListener(v ->
            TimberFileLog.INSTANCE.shareLogFile(mContext));

        baseBind.logFileEnable.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setLogFileEnabled(isChecked);
                Local.setSettings(Shaft.sSettings);
                Common.showToast(getString(R.string.please_restart_app), 2);
            }
        });
        baseBind.logFileEnableRela.setOnClickListener(v ->
            baseBind.logFileEnable.performClick());
    }

    private void bindTriggerCrashRow() {
        if (!ceui.lisa.BuildConfig.DEBUG) {
            baseBind.triggerCrashRela.setVisibility(View.GONE);
            return;
        }
        baseBind.triggerCrashRela.setOnClickListener(v -> crashDeep());
    }

    /**
     * 无限递归触发 StackOverflowError：Error 而非 Exception，catch(Exception) 抓不到，且必走未捕获异常处理器。
     */
    private void crashDeep() {
        crashDeep();
    }

    /**
     * 【临时·调试】手动弹一次「收藏库已就绪」引导 banner，用来验它的「去看看」按钮
     * （正常路径要等整份回填跑完、且一辈子只弹一次）。
     * 只在 debug 包出现；验完连同布局里那一行和 DebugMirrorBannerTrigger.kt 一起删。
     */
    private void bindDebugMirrorBannerRow() {
        if (!ceui.lisa.BuildConfig.DEBUG) {
            baseBind.debugMirrorBannerRela.setVisibility(View.GONE);
            return;
        }
        baseBind.debugMirrorBannerRela.setOnClickListener(v ->
            ceui.pixiv.ui.debug.DebugMirrorBannerTrigger.show(mContext));
    }

    /**
     * 仅 debug：清空选中的关注书架和它的同步状态。
     */
    private void bindDebugClearFollowingMirrorRow() {
        if (!ceui.lisa.BuildConfig.DEBUG) {
            baseBind.debugClearFollowMirrorRela.setVisibility(View.GONE);
            return;
        }
        baseBind.debugClearFollowMirrorRela.setOnClickListener(v ->
            ceui.pixiv.ui.debug.DebugClearFollowingMirror.show(this));
    }

    /**
     * 【临时·调试】手动弹出更新弹窗，支持验证无 APK 资产形态（Chrome/浏览器打开）与有 APK 资产形态。
     * 只在 debug 包出现。
     */
    private void bindDebugUpdateSheetRow() {
        if (!ceui.lisa.BuildConfig.DEBUG) {
            baseBind.debugUpdateSheetRela.setVisibility(View.GONE);
            return;
        }
        baseBind.debugUpdateSheetRela.setOnClickListener(v ->
            ceui.pixiv.ui.debug.DebugUpdateSheetTrigger.show(this));
    }

    /**
     * 【调试】失效作品模拟：打开后两个收藏页会把「有离线快照的作品」画成失效作品卡
     * （灰底、无角标），用来验「失效卡仍显示快照标记」这条路径。只改画法，不动任何数据。
     * 只在 debug 包出现。
     */
    private void bindDebugFakeInvalidRow() {
        if (!ceui.lisa.BuildConfig.DEBUG) {
            baseBind.debugFakeInvalidSwitch.setVisibility(View.GONE);
            return;
        }
        baseBind.debugFakeInvalidSwitch.setChecked(
            ceui.pixiv.ui.debug.DebugInvalidWorks.INSTANCE.getEnabled());
        baseBind.debugFakeInvalidSwitch.setOnCheckedChangeListener((buttonView, isChecked) ->
            ceui.pixiv.ui.debug.DebugInvalidWorks.INSTANCE.setEnabled(isChecked));
    }

    private void bindFirebaseRow() {
        baseBind.isFirebaseEnable.setChecked(Shaft.sSettings.isFirebaseEnable());
        baseBind.isFirebaseEnable.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setFirebaseEnable(isChecked);
                Local.setSettings(Shaft.sSettings);
                Common.showToast(getString(R.string.string_428), 2);
                FirebaseAnalytics.getInstance(mContext).setAnalyticsCollectionEnabled(isChecked);
            }
        });
    }

    private void bindAutoSnapshotQuotaRow() {
        refreshAutoSnapshotQuotaLabel();
        baseBind.autoSnapshotQuota.setOnClickListener(v -> showAutoSnapshotQuotaDialog());
    }

    private void refreshAutoSnapshotQuotaLabel() {
        baseBind.autoSnapshotQuota.setText(
            autoSnapshotQuotaLabel(mContext, Shaft.sSettings.getAutoSnapshotMaxMb()));
    }

    private static String autoSnapshotQuotaLabel(Context context, int limitMb) {
        if (limitMb == AutoSnapshotQuota.UNLIMITED_LIMIT_MB) {
            return context.getString(R.string.setting_auto_snapshot_quota_unlimited);
        }
        if (limitMb < 1024) {
            return context.getString(R.string.setting_auto_snapshot_quota_value, limitMb);
        }
        String gb = new DecimalFormat("0.##").format(limitMb / 1024d);
        return context.getString(R.string.setting_auto_snapshot_quota_value_gb, gb);
    }

    /**
     * 大小上限入口：WitDialog 承载一条可拖动滑条，拖到最右是「不限制」。
     * 中间值走对数刻度，否则默认 200 MB 会挤在 2 PB 量程的最左端。
     */
    private void showAutoSnapshotQuotaDialog() {
        QuotaDialogBuilder builder = new QuotaDialogBuilder(mActivity);
        builder.setTitle(R.string.setting_auto_snapshot_quota);
        builder.addAction(R.string.string_cancel, (dialog, which) -> dialog.dismiss());
        builder.addAction(0, R.string.sure, WitDialogAction.ACTION_PROP_POSITIVE, (dialog, which) -> {
            SeekBar slider = builder.slider;
            if (slider == null) {
                dialog.dismiss();
                return;
            }
            int chosen = builder.sliderTouched
                ? AutoSnapshotQuota.limitMbForProgress(
                slider.getProgress(), AutoSnapshotQuota.SLIDER_STEPS)
                : builder.initialLimitMb;
            if (chosen != Shaft.sSettings.getAutoSnapshotMaxMb()) {
                Shaft.sSettings.setAutoSnapshotMaxMb(chosen);
                Local.setSettings(Shaft.sSettings);
                Common.showToast(getString(R.string.string_428));
                refreshAutoSnapshotQuotaLabel();
                // 上限改小后立刻按新值淘汰一次，否则要等下一次自动生成才收，
                // 管理页会一直显示「180 MB / 10 MB」，看起来像这个设置没生效。
                AutoSnapshotEngine.INSTANCE.onAutoQuotaLimitChanged();
            }
            dialog.dismiss();
        });
        builder.show();
    }

    /**
     * WitDialog 的自定义内容：标题下的大数值 + V3 滑条 + 两端说明。
     */
    private static final class QuotaDialogBuilder extends WitDialog.CustomDialogBuilder {

        private SeekBar slider;
        private TextView valueText;
        private int initialLimitMb;
        private boolean sliderTouched;

        private QuotaDialogBuilder(Context context) {
            super(context);
        }

        @Override
        protected View onCreateContent(WitDialog dialog, WitDialogView parent, Context context) {
            View content = LayoutInflater.from(context)
                .inflate(R.layout.dialog_auto_snapshot_quota, parent, false);
            slider = content.findViewById(R.id.dialog_auto_snapshot_quota_slider);
            valueText = content.findViewById(R.id.dialog_auto_snapshot_quota_value);
            valueText.setTextColor(V3Palette.from(context).getTextAccent());

            int current = Shaft.sSettings.getAutoSnapshotMaxMb();
            initialLimitMb = current;
            int initialProgress = AutoSnapshotQuota.progressForLimitMb(
                current, AutoSnapshotQuota.SLIDER_STEPS);
            slider.setMax(AutoSnapshotQuota.SLIDER_STEPS);
            slider.setProgress(initialProgress);
            valueText.setText(autoSnapshotQuotaLabel(context, current));

            slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (fromUser) {
                        sliderTouched = true;
                    }
                    int limitMb = AutoSnapshotQuota.limitMbForProgress(
                        progress, AutoSnapshotQuota.SLIDER_STEPS);
                    valueText.setText(autoSnapshotQuotaLabel(context, limitMb));
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                }
            });
            return content;
        }
    }
}
