package ceui.lisa.fragments;

import static ceui.lisa.helper.ThemeHelper.ThemeType.DARK_MODE;
import static ceui.lisa.helper.ThemeHelper.ThemeType.DEFAULT_MODE;
import static ceui.lisa.helper.ThemeHelper.ThemeType.LIGHT_MODE;

import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

import ceui.lisa.utils.Settings;
import ceui.pixiv.witstudio.databinding.WitDialogSwitchRowBinding;
import ceui.pixiv.witstudio.dialog.WitDialog;
import ceui.pixiv.witstudio.dialog.WitDialogAction;
import ceui.pixiv.witstudio.dialog.WitDialogSwitchRow;
import ceui.pixiv.witstudio.dialog.WitDialogView;
import ceui.pixiv.witstudio.theme.V3Palette;
import ceui.pixiv.witstudio.widget.WitTagStyle;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import ceui.lisa.R;
import ceui.lisa.activities.ImageDetailActivity;
import ceui.lisa.activities.MainActivity;
import ceui.lisa.activities.RankActivity;
import ceui.lisa.activities.SearchActivity;
import ceui.lisa.activities.Shaft;
import ceui.lisa.activities.TemplateActivity;
import ceui.lisa.databinding.FragmentSettingsAppearanceBinding;
import ceui.lisa.helper.NavigationLocationHelper;
import ceui.lisa.helper.PredictiveBackSuppressor;
import ceui.lisa.helper.ThemeHelper;
import ceui.lisa.utils.Common;
import ceui.lisa.utils.Local;
import ceui.pixiv.ui.settings.CustomThemeColor;
import ceui.pixiv.ui.settings.TagLegibilityPrefs;
import ceui.pixiv.ui.settings.ThemeColorCatalog;
import ceui.pixiv.ui.settings.ThemeColorFeedFragment;
import ceui.pixiv.widget.RecommendCardWidgetProvider;
import ceui.pixiv.widget.RecommendStripWidgetProvider;
import ceui.pixiv.widget.SpotlightWidgetProvider;
import ceui.pixiv.ui.navigation.TemplateRoute;
import ceui.pixiv.ui.common.IllustListLayout;
import ceui.pixiv.ui.settings.IllustListLayoutPicker;

/** 设置 · 界面 */
public class FragmentSettingsAppearance extends SettingsPageFragment<FragmentSettingsAppearanceBinding> {

    @Override
    public void initLayout() {
        mLayoutID = R.layout.fragment_settings_appearance;
    }

    @NonNull
    @Override
    protected FragmentSettingsAppearanceBinding bindView(@NonNull View root) {
        return FragmentSettingsAppearanceBinding.bind(root);
    }

    private void refreshPredictiveBackSummary() {
        Set<String> disabled = Shaft.sSettings.getPredictiveBackDisabledActivities();
        List<Class<?>> targets = PredictiveBackSuppressor.TARGET_ORDER;
        int enabled = 0;
        for (Class<?> activityClass : targets) {
            if (!disabled.contains(activityClass.getName())) {
                enabled++;
            }
        }
        baseBind.predictiveBackSummary.setText(enabled + "/" + targets.size());
    }

    private void refreshLiquidGlassQualitySummary() {
        int quality = Shaft.sSettings.getLiquidGlassQuality();
        if (quality == ceui.lisa.utils.Settings.LIQUID_GLASS_QUALITY_STANDARD) {
            baseBind.liquidGlassQuality.setText(R.string.liquid_glass_quality_standard);
        } else if (quality == ceui.lisa.utils.Settings.LIQUID_GLASS_QUALITY_ULTRA) {
            baseBind.liquidGlassQuality.setText(R.string.liquid_glass_quality_ultra);
        } else {
            baseBind.liquidGlassQuality.setText(R.string.liquid_glass_quality_none);
        }
    }

    private void showPredictiveBackDialog() {
        PredictiveBackDialogBuilder builder = new PredictiveBackDialogBuilder(mActivity);
        builder.setTitle(R.string.setting_predictive_back);
        builder.addAction(R.string.string_cancel, (dialog, which) -> dialog.dismiss());
        builder.addAction(0, R.string.sure, WitDialogAction.ACTION_PROP_POSITIVE, (dialog, which) -> {
            builder.apply();
            refreshPredictiveBackSummary();
            dialog.dismiss();
        });
        builder.show();
    }

    private void refreshHapticFeedbackSummary() {
        int enabled = 0;
        if (Shaft.sSettings.isHapticControlsEnable()) enabled++;
        if (Shaft.sSettings.isHapticGesturesEnable()) enabled++;
        if (Shaft.sSettings.isHapticContentSettledEnable()) enabled++;
        if (Shaft.sSettings.isHapticOutcomesEnable()) enabled++;
        if (Shaft.sSettings.isScrollEdgeHapticEnable()) enabled++;
        if (Shaft.sSettings.isLikeHapticEnable()) enabled++;
        if (enabled == 0) {
            baseBind.hapticFeedbackSummary.setText(R.string.setting_haptic_feedback_summary_off);
        } else {
            baseBind.hapticFeedbackSummary.setText(enabled + "/6");
        }
    }

    private void showHapticFeedbackDialog() {
        HapticFeedbackDialogBuilder builder = new HapticFeedbackDialogBuilder(mActivity);
        builder.setTitle(R.string.setting_haptic_feedback);
        builder.addAction(R.string.string_cancel, (dialog, which) -> dialog.dismiss());
        builder.addAction(0, R.string.sure, WitDialogAction.ACTION_PROP_POSITIVE, (dialog, which) -> {
            builder.apply();
            refreshHapticFeedbackSummary();
            dialog.dismiss();
        });
        builder.show();
    }

    private static int predictiveBackLabelRes(Class<?> activityClass) {
        if (activityClass == TemplateActivity.class) {
            return R.string.setting_predictive_back_item_template;
        }
        if (activityClass == RankActivity.class) {
            return R.string.setting_predictive_back_item_rank;
        }
        if (activityClass == ImageDetailActivity.class) {
            return R.string.setting_predictive_back_item_detail;
        }
        if (activityClass == SearchActivity.class) {
            return R.string.setting_predictive_back_item_search;
        }
        if (activityClass == MainActivity.class) {
            return R.string.setting_predictive_back_item_main;
        }
        return R.string.setting_predictive_back_item_viewer;
    }

    /**
     * 逐页开关弹窗，分两组：
     * 组一「系统预测返回」逐 Activity 控制系统预测动画，清单来自
     * {@link PredictiveBackSuppressor#TARGET_ORDER}，不另抄一份避免漂移；
     * 组二「应用自绘」是侧边栏那套自绘跟手动画（{@code DrawerPredictiveBack}），
     * 与系统动画是两个维度，所以单独一组、单独开关。
     * 标题用人类可读名，副标题挂 Activity 类名，部分系统排查时能直接对上。
     * 改动在「确定」时才落盘（与本页配额弹窗一致），「取消」原样丢弃。
     */
    private static final class PredictiveBackDialogBuilder extends WitDialog.CustomDialogBuilder {

        private final List<SwitchCompat> switches = new ArrayList<>();
        private final List<Class<?>> activityClasses = new ArrayList<>();
        private SwitchCompat drawerToggle;
        private SwitchCompat anyPageToggle;

        private PredictiveBackDialogBuilder(Context context) {
            super(context);
        }

        @Override
        protected View onCreateContent(WitDialog dialog, WitDialogView parent, Context context) {
            View content = LayoutInflater.from(context)
                    .inflate(R.layout.dialog_predictive_back, parent, false);
            LinearLayout rows = content.findViewById(R.id.pb_rows);
            ImageView help = content.findViewById(R.id.pb_help);
            TextView helpText = content.findViewById(R.id.pb_help_text);
            help.setOnClickListener(v -> helpText.setVisibility(
                    helpText.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
            Set<String> disabled = Shaft.sSettings.getPredictiveBackDisabledActivities();
            for (Class<?> activityClass : PredictiveBackSuppressor.TARGET_ORDER) {
                WitDialogSwitchRowBinding row = WitDialogSwitchRow.inflate(rows);
                WitDialogSwitchRow.bind(
                        row,
                        context.getString(predictiveBackLabelRes(activityClass)),
                        activityClass.getSimpleName(),
                        !disabled.contains(activityClass.getName()));
                switches.add(row.witRowSwitch);
                activityClasses.add(activityClass);
                rows.addView(row.getRoot());
            }

            // 第二组：应用自绘的侧边栏跟手动画，与系统预测动画是两个维度。
            LinearLayout drawerRows = content.findViewById(R.id.pb_drawer_rows);
            WitDialogSwitchRowBinding drawerRow = WitDialogSwitchRow.inflate(drawerRows);
            WitDialogSwitchRow.bind(
                    drawerRow,
                    context.getString(R.string.setting_predictive_back_item_drawer),
                    MainActivity.class.getSimpleName(),
                    Shaft.sSettings.isDrawerPredictiveBackEnabled());
            drawerToggle = drawerRow.witRowSwitch;
            drawerRows.addView(drawerRow.getRoot());

            // 第三组：实验。副标题留空 —— 它不是一个 Activity。
            LinearLayout experimentalRows = content.findViewById(R.id.pb_experimental_rows);
            WitDialogSwitchRowBinding anyPageRow = WitDialogSwitchRow.inflate(experimentalRows);
            WitDialogSwitchRow.bind(
                    anyPageRow,
                    context.getString(R.string.setting_predictive_back_item_any_page),
                    null,
                    Shaft.sSettings.isSuppressBackFlickerAnyPage());
            anyPageToggle = anyPageRow.witRowSwitch;
            experimentalRows.addView(anyPageRow.getRoot());
            // 8 行开关 + 说明,横屏/大字号下会超出弹窗最大高度,必须可滚动,否则「确定」被挤出屏幕。
            return wrapWithScroll(content);
        }

        private void apply() {
            LinkedHashSet<String> disabled = new LinkedHashSet<>();
            for (int i = 0; i < switches.size(); i++) {
                if (!switches.get(i).isChecked()) {
                    disabled.add(activityClasses.get(i).getName());
                }
            }
            Shaft.sSettings.setPredictiveBackDisabledActivities(disabled);
            if (drawerToggle != null) {
                Shaft.sSettings.setDrawerPredictiveBackEnabled(drawerToggle.isChecked());
            }
            if (anyPageToggle != null) {
                Shaft.sSettings.setSuppressBackFlickerAnyPage(anyPageToggle.isChecked());
            }
            Local.setSettings(Shaft.sSettings);
            PredictiveBackSuppressor.syncAll();
        }
    }

    private static final class HapticFeedbackDialogBuilder extends WitDialog.CustomDialogBuilder {

        private SwitchCompat controlsToggle;
        private SwitchCompat gesturesToggle;
        private SwitchCompat contentSettledToggle;
        private SwitchCompat outcomesToggle;
        private SwitchCompat scrollEdgeToggle;
        private SwitchCompat likeToggle;

        private HapticFeedbackDialogBuilder(Context context) {
            super(context);
        }

        @Override
        protected View onCreateContent(WitDialog dialog, WitDialogView parent, Context context) {
            View content = LayoutInflater.from(context)
                    .inflate(R.layout.dialog_haptic_feedback, parent, false);
            ImageView help = content.findViewById(R.id.hf_help);
            TextView helpText = content.findViewById(R.id.hf_help_text);
            help.setOnClickListener(v -> helpText.setVisibility(
                    helpText.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
            V3Palette palette = V3Palette.from(context);
            TextView allOffBtn = content.findViewById(R.id.hf_all_off);
            TextView allOnBtn = content.findViewById(R.id.hf_all_on);
            stylePillButton(allOffBtn, palette);
            stylePillButton(allOnBtn, palette);
            allOffBtn.setOnClickListener(v -> setAllChecked(false));
            allOnBtn.setOnClickListener(v -> setAllChecked(true));

            LinearLayout basicRows = content.findViewById(R.id.hf_basic_rows);
            controlsToggle = addSwitchRow(
                    basicRows,
                    context.getString(R.string.setting_haptic_item_controls),
                    context.getString(R.string.setting_haptic_item_controls_desc),
                    Shaft.sSettings.isHapticControlsEnable());
            gesturesToggle = addSwitchRow(
                    basicRows,
                    context.getString(R.string.setting_haptic_item_gestures),
                    context.getString(R.string.setting_haptic_item_gestures_desc),
                    Shaft.sSettings.isHapticGesturesEnable());

            LinearLayout contentRows = content.findViewById(R.id.hf_content_rows);
            contentSettledToggle = addSwitchRow(
                    contentRows,
                    context.getString(R.string.setting_haptic_item_content_settled),
                    context.getString(R.string.setting_haptic_item_content_settled_desc),
                    Shaft.sSettings.isHapticContentSettledEnable());
            outcomesToggle = addSwitchRow(
                    contentRows,
                    context.getString(R.string.setting_haptic_item_outcomes),
                    context.getString(R.string.setting_haptic_item_outcomes_desc),
                    Shaft.sSettings.isHapticOutcomesEnable());

            LinearLayout linkedRows = content.findViewById(R.id.hf_linked_rows);
            scrollEdgeToggle = addSwitchRow(
                    linkedRows,
                    context.getString(R.string.setting_haptic_item_scroll_edge),
                    context.getString(R.string.setting_haptic_item_scroll_edge_desc),
                    Shaft.sSettings.isScrollEdgeHapticEnable());
            likeToggle = addSwitchRow(
                    linkedRows,
                    context.getString(R.string.setting_haptic_item_like),
                    context.getString(R.string.setting_haptic_item_like_desc),
                    Shaft.sSettings.isLikeHapticEnable());

            return wrapWithScroll(content);
        }

        private static void stylePillButton(TextView button, V3Palette palette) {
            float radius = button.getResources().getDisplayMetrics().density * 999f;
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(radius);
            bg.setColor(palette.getAlpha10());
            android.graphics.drawable.GradientDrawable mask = new android.graphics.drawable.GradientDrawable();
            mask.setCornerRadius(radius);
            mask.setColor(android.graphics.Color.WHITE);
            button.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(palette.getAlpha20()),
                    bg,
                    mask));
            button.setTextColor(palette.getTextAccent());
        }

        private static SwitchCompat addSwitchRow(
                LinearLayout container,
                String title,
                String subtitle,
                boolean checked) {
            WitDialogSwitchRowBinding row = WitDialogSwitchRow.inflate(container);
            WitDialogSwitchRow.bind(row, title, subtitle, checked);
            container.addView(row.getRoot());
            return row.witRowSwitch;
        }

        private void setAllChecked(boolean checked) {
            SwitchCompat[] children = new SwitchCompat[]{
                    controlsToggle, gesturesToggle, contentSettledToggle,
                    outcomesToggle, scrollEdgeToggle, likeToggle
            };
            for (SwitchCompat child : children) {
                if (child != null) {
                    child.setChecked(checked);
                }
            }
        }

        private void apply() {
            if (controlsToggle != null) {
                Shaft.sSettings.setHapticControlsEnable(controlsToggle.isChecked());
            }
            if (gesturesToggle != null) {
                Shaft.sSettings.setHapticGesturesEnable(gesturesToggle.isChecked());
            }
            if (contentSettledToggle != null) {
                Shaft.sSettings.setHapticContentSettledEnable(contentSettledToggle.isChecked());
            }
            if (outcomesToggle != null) {
                Shaft.sSettings.setHapticOutcomesEnable(outcomesToggle.isChecked());
            }
            if (scrollEdgeToggle != null) {
                Shaft.sSettings.setScrollEdgeHapticEnable(scrollEdgeToggle.isChecked());
            }
            if (likeToggle != null) {
                Shaft.sSettings.setLikeHapticEnable(likeToggle.isChecked());
            }
            Local.setSettings(Shaft.sSettings);
            Shaft.applyHapticSettings(Shaft.sSettings);
        }
    }

    @Override
    protected void initData() {
        // 预测性返回（逐页）：行右侧显示「启用数/总数」，点击弹窗逐项切换。
        baseBind.predictiveBackRela.setOnClickListener(v -> showPredictiveBackDialog());
        refreshPredictiveBackSummary();

        // 触感反馈（分场景精细控制）：行右侧显示摘要，点击弹窗逐项切换。
        baseBind.hapticFeedbackRela.setOnClickListener(v -> showHapticFeedbackDialog());
        refreshHapticFeedbackSummary();

        // 主题模式
        baseBind.themeMode.setText(Shaft.sSettings.getThemeType().toDisplayString(mContext));
        baseBind.themeModeRela.setOnClickListener(v -> {
            final int index = Shaft.sSettings.getThemeType().themeTypeIndex;
            ThemeHelper.ThemeType[] THEME_MODES = new ThemeHelper.ThemeType[]{
                    DEFAULT_MODE,
                    LIGHT_MODE,
                    DARK_MODE
            };
            String[] THEME_NAME = new String[]{
                    THEME_MODES[0].toDisplayString(mContext),
                    THEME_MODES[1].toDisplayString(mContext),
                    THEME_MODES[2].toDisplayString(mContext)
            };
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setCheckedIndex(index)
                    .addItems(THEME_NAME, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            if (which != index) {
                                Shaft.sSettings.setThemeType(((AppCompatActivity) mActivity), THEME_MODES[which]);
                                baseBind.themeMode.setText(THEME_NAME[which]);
                                Local.setSettings(Shaft.sSettings);
                            }
                            dialog.dismiss();
                        }
                    })
                    .show();
        });

        // 主题色彩
        setThemeName();
        baseBind.colorSelectRela.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, TemplateActivity.class);
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.THEME_COLOR.key);
            startActivity(intent);
        });

        // 提升标签原文辨识度：白天 / 黑暗各一条滑条，各自独立、互不影响
        setTagLegibilityBoostName();
        baseBind.tagLegibilityBoostRela.setOnClickListener(v -> showTagLegibilityBoostDialog());

        // 标签译文颜色（#1047-5）：跟随主题 or 从主题色彩页中选择
        setTagTranslationColorName();
        baseBind.tagTranslationColorRela.setOnClickListener(v -> showTagTranslationColorDialog());

        // 语言
        baseBind.appLanguage.setText(currentLanguageDisplay());
        baseBind.appLanguageRela.setOnClickListener(v -> {
            // "跟随系统" 放在首位
            java.util.List<String> labels = new java.util.ArrayList<>();
            java.util.List<String> tags = new java.util.ArrayList<>();
            labels.add(getString(R.string.language_follow_system));
            tags.add(null);
            for (String tag : ceui.pixiv.i18n.AppLocales.INSTANCE.getSupportedTags()) {
                labels.add(ceui.pixiv.i18n.AppLocales.INSTANCE.displayName(tag));
                tags.add(tag);
            }
            int checkedIndex = 0; // default: follow system
            if (!ceui.pixiv.i18n.AppLocales.INSTANCE.isFollowingSystem()) {
                String currentTag = ceui.pixiv.i18n.AppLocales.INSTANCE.currentLocale().toLanguageTag();
                int idx = tags.indexOf(currentTag);
                if (idx >= 0) checkedIndex = idx;
            }
            new WitDialog.CheckableDialogBuilder(getActivity())
                    .setCheckedIndex(checkedIndex)
                    .addItems(labels.toArray(new String[0]), (dialog, which) -> {
                        String tag = tags.get(which);
                        ceui.pixiv.i18n.AppLocales.INSTANCE.apply(tag);
                        baseBind.appLanguage.setText(labels.get(which));
                        Common.showToast(getString(R.string.string_428), 2);
                        dialog.dismiss();
                    })
                    .show();
        });

        // 液态玻璃效果等级（无 / 标准 / 极致）
        refreshLiquidGlassQualitySummary();
        baseBind.liquidGlassQualityRela.setOnClickListener(v -> {
            final int currentIndex = Shaft.sSettings.getLiquidGlassQuality();
            String[] QUALITY_NAMES = new String[]{
                    getString(R.string.liquid_glass_quality_none),
                    getString(R.string.liquid_glass_quality_standard),
                    getString(R.string.liquid_glass_quality_ultra)
            };
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setTitle(R.string.setting_liquid_glass_quality)
                    .setCheckedIndex(currentIndex)
                    .addItems(QUALITY_NAMES, (dialog, which) -> {
                        if (which != currentIndex) {
                            Shaft.sSettings.setLiquidGlassQuality(which);
                            Local.setSettings(Shaft.sSettings);
                            Shaft.applyLiquidGlassQuality(which);
                            refreshLiquidGlassQualitySummary();
                        }
                        dialog.dismiss();
                    })
                    .show();
        });

        // 列数
        baseBind.lineCount.setText(getString(R.string.string_349, Shaft.sSettings.getLineCount()));
        baseBind.lineCountRela.setOnClickListener(v -> {
            int index = 0;
            if (Shaft.sSettings.getLineCount() == 3) {
                index = 1;
            } else if (Shaft.sSettings.getLineCount() == 4) {
                index = 2;
            }
            String[] LINE_COUNT = new String[]{
                    getString(R.string.string_349, 2),
                    getString(R.string.string_349, 3),
                    getString(R.string.string_349, 4)
            };
            final int selectIndex = index;
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setCheckedIndex(selectIndex)
                    .addItems(LINE_COUNT, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            if (which != selectIndex) {
                                int lineCount = which + 2;
                                Shaft.sSettings.setLineCount(lineCount);
                                baseBind.lineCount.setText(getString(R.string.string_349, lineCount));
                                Local.setSettings(Shaft.sSettings);
                                Common.showToast(getString(R.string.please_restart_app), 2);
                            }
                            dialog.dismiss();
                        }
                    })
                    .show();
        });

        // 插画列表布局（#1214）：带预览图的选择器，回到列表时各列表自行重装
        baseBind.illustListLayout.setText(IllustListLayout.Companion.current().getTitleRes());
        baseBind.illustListLayoutRela.setOnClickListener(v ->
                IllustListLayoutPicker.show(mActivity, layout -> {
                    IllustListLayout.save(layout);
                    baseBind.illustListLayout.setText(layout.getTitleRes());
                }));

        // 关注动态布局模式
        baseBind.layoutMode.setText(Shaft.sSettings.isUseStaggeredLayout()
                ? getString(R.string.layout_staggered) : getString(R.string.layout_linear));
        baseBind.layoutModeRela.setOnClickListener(v -> {
            String[] options = new String[]{
                    getString(R.string.layout_staggered),
                    getString(R.string.layout_linear)
            };
            int currentIndex = Shaft.sSettings.isUseStaggeredLayout() ? 0 : 1;
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setCheckedIndex(currentIndex)
                    .addItems(options, (dialog, which) -> {
                        if (which != currentIndex) {
                            Shaft.sSettings.setUseStaggeredLayout(which == 0);
                            baseBind.layoutMode.setText(options[which]);
                            Local.setSettings(Shaft.sSettings);
                        }
                        dialog.dismiss();
                    })
                    .show();
        });

        // 插画列表显示收藏按钮：所有插画瀑布流页统一生效（IllustFeedFragment.hideLikeButton）
        baseBind.showIllustCardBookmarkButton.setChecked(Shaft.sSettings.isShowIllustCardBookmarkButton());
        baseBind.showIllustCardBookmarkButton.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setShowIllustCardBookmarkButton(isChecked);
            Common.showToast(getString(R.string.string_428));
            Local.setSettings(Shaft.sSettings);
        });
        baseBind.showIllustCardBookmarkButtonRela.setOnClickListener(v ->
                baseBind.showIllustCardBookmarkButton.performClick());

        // 标记已关注画师的作品（#1417）：默认关闭，所有插画/小说混合列表统一生效，返回即刷
        baseBind.showFollowedAuthorBadge.setChecked(Shaft.sSettings.isShowFollowedAuthorBadge());
        baseBind.showFollowedAuthorBadge.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setShowFollowedAuthorBadge(isChecked);
            Common.showToast(getString(R.string.string_428));
            Local.setSettings(Shaft.sSettings);
        });
        baseBind.showFollowedAuthorBadgeRela.setOnClickListener(v ->
                baseBind.showFollowedAuthorBadge.performClick());

        // 小说列表显示标签
        baseBind.showNovelCardTags.setChecked(Shaft.sSettings.isShowNovelCardTags());
        baseBind.showNovelCardTags.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setShowNovelCardTags(isChecked);
                Common.showToast(getString(R.string.string_428));
                Local.setSettings(Shaft.sSettings);
            }
        });
        baseBind.showNovelCardTagsRela.setOnClickListener(v ->
                baseBind.showNovelCardTags.performClick());

        // 小说列表显示标签译文（默认关闭，保留 #1038 的紧凑列表默认值）
        baseBind.showNovelCardTagTranslations.setChecked(Shaft.sSettings.isShowNovelCardTagTranslations());
        baseBind.showNovelCardTagTranslations.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setShowNovelCardTagTranslations(isChecked);
                Common.showToast(getString(R.string.string_428));
                Local.setSettings(Shaft.sSettings);
            }
        });
        baseBind.showNovelCardTagTranslationsRela.setOnClickListener(v ->
                baseBind.showNovelCardTagTranslations.performClick());

        // 小说列表卡片标签折叠
        baseBind.collapseNovelCardTags.setChecked(Shaft.sSettings.isCollapseNovelCardTags());
        baseBind.collapseNovelCardTags.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setCollapseNovelCardTags(isChecked);
                Common.showToast(getString(R.string.string_428));
                Local.setSettings(Shaft.sSettings);
            }
        });
        baseBind.collapseNovelCardTagsRela.setOnClickListener(v ->
                baseBind.collapseNovelCardTags.performClick());

        // 首页导航栏初始化位置
        String navigationInitPositionSettingValue = Shaft.sSettings.getNavigationInitPosition();
        final String navigationInitPosition = !TextUtils.isEmpty(navigationInitPositionSettingValue)
                ? navigationInitPositionSettingValue : NavigationLocationHelper.TUIJIAN;
        baseBind.navigationInitPosition.setText(NavigationLocationHelper.SETTING_NAME_MAP.get(navigationInitPosition));
        baseBind.navigationInitPositionRela.setOnClickListener(v -> {
            String[] OPTION_VALUES = NavigationLocationHelper.SETTING_NAME_MAP.keySet().toArray(new String[0]);
            String[] OPTION_NAMES = NavigationLocationHelper.SETTING_NAME_MAP.values().toArray(new String[0]);
            String currentValue = Shaft.sSettings.getNavigationInitPosition();
            final String current = !TextUtils.isEmpty(currentValue) ? currentValue : NavigationLocationHelper.TUIJIAN;
            final int index = Arrays.asList(OPTION_VALUES).indexOf(current);
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setCheckedIndex(index)
                    .addItems(OPTION_NAMES, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            if (which != index) {
                                Shaft.sSettings.setNavigationInitPosition(OPTION_VALUES[which]);
                                baseBind.navigationInitPosition.setText(OPTION_NAMES[which]);
                                Local.setSettings(Shaft.sSettings);
                            }
                            dialog.dismiss();
                        }
                    })
                    .show();
        });

        // 推荐页面展示内容（插画、小说共用）。与首页导航顺序一样重启后生效。
        final String[] recommendPageOrders = new String[]{
                getString(R.string.recommend_page_works_first),
                getString(R.string.recommend_page_tags_first)
        };
        baseBind.recommendPageOrder.setText(
                recommendPageOrders[Shaft.sSettings.isRecommendHotTagsFirst() ? 1 : 0]);
        baseBind.recommendPageOrderRela.setOnClickListener(v -> {
            final int index = Shaft.sSettings.isRecommendHotTagsFirst() ? 1 : 0;
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setTitle(R.string.recommend_page_content)
                    .setCheckedIndex(index)
                    .addItems(recommendPageOrders, (dialog, which) -> {
                        if (which != index) {
                            Shaft.sSettings.setRecommendHotTagsFirst(which == 1);
                            Local.setSettings(Shaft.sSettings);
                            baseBind.recommendPageOrder.setText(recommendPageOrders[which]);
                            Common.showToast(getString(R.string.please_restart_app));
                        }
                        dialog.dismiss();
                    })
                    .show();
        });

        // 首页底部页签顺序
        setOrderName();
        baseBind.orderSelect.setOnClickListener(v -> {
            final int index = Shaft.sSettings.getBottomBarOrder();
            String[] ORDER_NAME = new String[]{
                    getString(R.string.string_343),
                    getString(R.string.string_344),
                    getString(R.string.string_345),
                    getString(R.string.string_346),
                    getString(R.string.string_347),
                    getString(R.string.string_348),
            };
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setCheckedIndex(index)
                    .addItems(ORDER_NAME, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            if (which == index) {
                                Common.showLog("什么也不做");
                            } else {
                                Shaft.sSettings.setBottomBarOrder(which);
                                baseBind.orderSelect.setText(ORDER_NAME[which]);
                                Local.setSettings(Shaft.sSettings);
                                Common.showToast(getString(R.string.please_restart_app));
                            }
                            dialog.dismiss();
                        }
                    })
                    .show();
        });
        baseBind.bottomBarOrderRela.setOnClickListener(v -> baseBind.orderSelect.performClick());

        // 首页底栏样式
        setBottomBarStyleName();
        baseBind.bottomBarStyle.setOnClickListener(v -> showBottomBarStyleDialog());
        baseBind.bottomBarStyleRela.setOnClickListener(v -> baseBind.bottomBarStyle.performClick());

        // 底栏跟随列表滚动收起：关掉后底栏固定常显。回首页 onResume 即生效，不用重启
        baseBind.bottomBarScrollHide.setChecked(Shaft.sSettings.isBottomBarHideOnScroll());
        baseBind.bottomBarScrollHide.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setBottomBarHideOnScroll(isChecked);
            Local.setSettings(Shaft.sSettings);
        });
        baseBind.bottomBarScrollHideRela.setOnClickListener(
                v -> baseBind.bottomBarScrollHide.performClick());

        // 顶栏跟随列表滚动收起：只作用于「推荐」tab 的紫色 Toolbar，同样回首页即生效
        baseBind.topBarScrollHide.setChecked(Shaft.sSettings.isTopBarHideOnScroll());
        baseBind.topBarScrollHide.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setTopBarHideOnScroll(isChecked);
            Local.setSettings(Shaft.sSettings);
        });
        baseBind.topBarScrollHideRela.setOnClickListener(
                v -> baseBind.topBarScrollHide.performClick());

        // 侧边栏图标显示为账号头像
        baseBind.useAccountAvatarAsDrawerIcon.setChecked(Shaft.sSettings.isUseAccountAvatarAsDrawerIcon());
        baseBind.useAccountAvatarAsDrawerIcon.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setUseAccountAvatarAsDrawerIcon(isChecked);
            Local.setSettings(Shaft.sSettings);
        });
        baseBind.useAccountAvatarAsDrawerIconRela.setOnClickListener(
                v -> baseBind.useAccountAvatarAsDrawerIcon.performClick());

        // 负一屏手势打开侧边栏
        baseBind.drawerNegativeScreen.setChecked(Shaft.sSettings.isDrawerNegativeScreenEnabled());
        baseBind.drawerNegativeScreen.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setDrawerNegativeScreenEnabled(isChecked);
            Local.setSettings(Shaft.sSettings);
        });
        baseBind.drawerNegativeScreenRela.setOnClickListener(
                v -> baseBind.drawerNegativeScreen.performClick());
        // Muzei 动态壁纸来源设置（issue #548）；同一个 Activity 也是 Muzei 侧「来源设置」的落点
        baseBind.muzeiSettingsRela.setOnClickListener(v ->
                startActivity(new Intent(mContext, ceui.pixiv.muzei.MuzeiSettingsActivity.class)));

        // 桌面小组件换图间隔（issue #641，只作用于推荐类小组件；日榜内容一天一变，固定 6 小时）
        final int[] INTERVAL_MINUTES = new int[]{15, 30, 60, 120, 360};
        final String[] INTERVAL_NAMES = new String[INTERVAL_MINUTES.length];
        for (int i = 0; i < INTERVAL_MINUTES.length; i++) {
            INTERVAL_NAMES[i] = intervalDisplay(INTERVAL_MINUTES[i]);
        }
        baseBind.widgetRefreshInterval.setText(
                intervalDisplay(Shaft.sSettings.getWidgetRefreshIntervalMinutes()));
        baseBind.widgetRefreshIntervalRela.setOnClickListener(v -> {
            int checked = Arrays.binarySearch(INTERVAL_MINUTES,
                    Shaft.sSettings.getWidgetRefreshIntervalMinutes());
            final int index = checked >= 0 ? checked : 1; // 非预设值按默认 30 分钟高亮
            new WitDialog.CheckableDialogBuilder(mActivity)
                    .setCheckedIndex(index)
                    .addItems(INTERVAL_NAMES, (dialog, which) -> {
                        // 按值比较而不是按 index：存量值不是预设值时 index 回退高亮在
                        // 30 分钟，此时选 30 分钟仍然要落盘
                        if (INTERVAL_MINUTES[which] != Shaft.sSettings.getWidgetRefreshIntervalMinutes()) {
                            Shaft.sSettings.setWidgetRefreshIntervalMinutes(INTERVAL_MINUTES[which]);
                            Local.setSettings(Shaft.sSettings);
                            baseBind.widgetRefreshInterval.setText(INTERVAL_NAMES[which]);
                            // UPDATE 策略：已加到桌面的小组件立即按新间隔重排。
                            // 只重排桌面上确实有实例的——周期任务的存在与否由
                            // onEnabled/onDisabled 管理，这里不能凭空创建
                            if (hasWidget(SpotlightWidgetProvider.class)) {
                                SpotlightWidgetProvider.schedulePeriodic(mContext);
                            }
                            if (hasWidget(RecommendStripWidgetProvider.class)) {
                                RecommendStripWidgetProvider.schedulePeriodic(mContext);
                            }
                            if (hasWidget(RecommendCardWidgetProvider.class)) {
                                RecommendCardWidgetProvider.schedulePeriodic(mContext);
                            }
                        }
                        dialog.dismiss();
                    })
                    .show();
        });

        // 小组件浮在封面上的两个按钮（#1013：挡画面）
        baseBind.widgetHideBookmarkButton.setChecked(Shaft.sSettings.isWidgetHideBookmarkButton());
        baseBind.widgetHideBookmarkButton.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setWidgetHideBookmarkButton(isChecked);
            Local.setSettings(Shaft.sSettings);
            refreshWidgets();
        });
        baseBind.widgetHideBookmarkButtonRela.setOnClickListener(
                v -> baseBind.widgetHideBookmarkButton.performClick());

        baseBind.widgetHideRefreshButton.setChecked(Shaft.sSettings.isWidgetHideRefreshButton());
        baseBind.widgetHideRefreshButton.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setWidgetHideRefreshButton(isChecked);
            Local.setSettings(Shaft.sSettings);
            refreshWidgets();
        });
        baseBind.widgetHideRefreshButtonRela.setOnClickListener(
                v -> baseBind.widgetHideRefreshButton.performClick());

        // APP主页显示R页面
        baseBind.mainViewR18.setChecked(Shaft.sSettings.isMainViewR18());
        baseBind.mainViewR18.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Shaft.sSettings.setMainViewR18(isChecked);
                Common.showToast(getString(R.string.please_restart_app), 2);
                Local.setSettings(Shaft.sSettings);
            }
        });
        baseBind.mainViewR18Rela.setOnClickListener(v -> baseBind.mainViewR18.performClick());

        // 平板适配排版（#1087，见 TabletLayout）：各处渲染时读，首页回到前台即重排，不用重启
        baseBind.tabletLayout.setChecked(Shaft.sSettings.isTabletLayout());
        baseBind.tabletLayout.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setTabletLayout(isChecked);
            Local.setSettings(Shaft.sSettings);
        });
        baseBind.tabletLayoutRela.setOnClickListener(
                v -> baseBind.tabletLayout.performClick());

        // 平板横屏详情左右互换（#1332）：ArtworkTabletStage 建舞台时读，下次进详情页生效
        baseBind.tabletDetailSwapSides.setChecked(Shaft.sSettings.isTabletDetailSwapSides());
        baseBind.tabletDetailSwapSides.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Shaft.sSettings.setTabletDetailSwapSides(isChecked);
            Local.setSettings(Shaft.sSettings);
        });
        baseBind.tabletDetailSwapSidesRela.setOnClickListener(
                v -> baseBind.tabletDetailSwapSides.performClick());
    }

    private boolean hasWidget(Class<?> providerClass) {
        return AppWidgetManager.getInstance(mContext)
                .getAppWidgetIds(new ComponentName(mContext, providerClass)).length > 0;
    }

    /** 按钮显隐是渲染时读的设置，桌面上已有的实例要重推一次才能立刻生效 */
    private void refreshWidgets() {
        notifyWidgetUpdate(RecommendCardWidgetProvider.class);
        notifyWidgetUpdate(SpotlightWidgetProvider.class);
    }

    private void notifyWidgetUpdate(Class<?> providerClass) {
        int[] ids = AppWidgetManager.getInstance(mContext)
                .getAppWidgetIds(new ComponentName(mContext, providerClass));
        if (ids.length == 0) {
            return;
        }
        Intent intent = new Intent(mContext, providerClass);
        intent.setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE);
        intent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids);
        mContext.sendBroadcast(intent);
    }

    private String intervalDisplay(int minutes) {
        return minutes < 60
                ? getString(R.string.v3_widget_interval_minutes, minutes)
                : getString(R.string.v3_widget_interval_hours, minutes / 60);
    }

    private void setOrderName() {
        final int index = Shaft.sSettings.getBottomBarOrder();
        String[] ORDER_NAME = new String[]{
                getString(R.string.string_343),
                getString(R.string.string_344),
                getString(R.string.string_345),
                getString(R.string.string_346),
                getString(R.string.string_347),
                getString(R.string.string_348),
        };
        baseBind.orderSelect.setText(ORDER_NAME[index]);
    }

    private void setThemeName() {
        // 自定义档（issue #1014）不在预设目录里：nameResOf 拿 -1 会走越界回落，把「自定义」
        // 显示成 0 号预设「矢尹紫」。带上色值，用户一眼能对上自己设的那个色。
        if (CustomThemeColor.isActive()) {
            baseBind.colorSelect.setText(
                    getString(R.string.custom_theme_color_entry) + " " + CustomThemeColor.currentHex());
            return;
        }
        final int index = Shaft.sSettings.getThemeIndex();
        baseBind.colorSelect.setText(getString(ThemeColorCatalog.nameResOf(index)));
    }

    private void setTagTranslationColorName() {
        if (Shaft.sSettings.isTagTranslationColorFollowTheme()) {
            baseBind.tagTranslationColor.setText(getString(R.string.tag_translation_color_follow_theme));
            return;
        }
        if (Shaft.sSettings.getTagTranslationColorIndex() == CustomThemeColor.INDEX) {
            String hex = CustomThemeColor.normalize(Shaft.sSettings.getTagTranslationColorCustomHex());
            baseBind.tagTranslationColor.setText(getString(R.string.custom_theme_color_entry) + " " +
                    (hex != null ? hex : CustomThemeColor.currentHex()));
            return;
        }
        baseBind.tagTranslationColor.setText(getString(ThemeColorCatalog.nameResOf(Shaft.sSettings.getTagTranslationColorIndex())));
    }

    /**
     * 右侧值**同时显示两条**（白天在前、黑暗在后）。只显示当前模式那条的话，翻深浅时文案会变，
     * 用户容易误以为设置丢了；而且弹窗里另一模式的样板会露出差异，与"当前那条是 0"自相矛盾。
     *
     * 两条用**不同动词**：白天是「压暗」、黑暗是「提亮」—— 同一个滑条在两种模式下把原文推向
     * 相反方向（浅色模式压深、深色模式提亮），共用一个动词会让人以为滑条方向反了。
     */
    private void setTagLegibilityBoostName() {
        baseBind.tagLegibilityBoost.setText(getString(
                R.string.tag_legibility_boost_summary,
                tagLegibilityBoostLabel(mActivity, false, TagLegibilityPrefs.light()),
                tagLegibilityBoostLabel(mActivity, true, TagLegibilityPrefs.dark())));
    }

    /**
     * 值文案按模式分流：白天「不压暗 / 压暗 XX%」，黑暗「不提亮 / 提亮 XX%」。
     * 声明成静态是为了让弹窗里那个私有 Builder 也能直接用。
     */
    private static String tagLegibilityBoostLabel(Context context, boolean dark, int value) {
        if (value <= 0) {
            return context.getString(dark
                    ? R.string.tag_legibility_boost_none_dark
                    : R.string.tag_legibility_boost_none_light);
        }
        return context.getString(dark
                ? R.string.tag_legibility_boost_percent_dark
                : R.string.tag_legibility_boost_percent_light, value);
    }

    private void showTagLegibilityBoostDialog() {
        TagLegibilityBoostDialogBuilder builder = new TagLegibilityBoostDialogBuilder(mActivity);
        builder.setTitle(R.string.tag_legibility_boost);
        builder.addAction(R.string.string_cancel, (dialog, which) -> dialog.dismiss());
        builder.addAction(0, R.string.sure, WitDialogAction.ACTION_PROP_POSITIVE, (dialog, which) -> {
            // save() 直接写设备本地的 MMKV，没有单独的「落盘」步骤；随后推给 witstudio。
            // 已经渲染出来的标签胶囊要等视图重建才换色，与「标签译文颜色」同款取舍 ——
            // 不为一次滑条调整重启进程。
            TagLegibilityPrefs.save(builder.lightBoost(), builder.darkBoost());
            TagLegibilityPrefs.applyToWitStudio();
            setTagLegibilityBoostName();
            dialog.dismiss();
        });
        builder.show();
    }

    /**
     * 「提升标签原文辨识度」弹窗：白天 / 黑暗两条滑条，各自带一组实时预览胶囊。
     *
     * 每行固定渲染**两颗**胶囊 —— 左边永远是 k=0 的原始效果，右边随滑条变化，"提升前 / 后"
     * 同时可见，不用来回拖对比。两行各自按自己的模式渲染（用 `V3Palette(primary, isDark,
     * boost)` 显式指定），所以在深色模式下打开弹窗也能看到白天的效果。
     *
     * 拖动只改右侧胶囊的文字色，不重建视图 —— 每 tick 重建会掉帧。
     */
    private static final class TagLegibilityBoostDialogBuilder extends WitDialog.CustomDialogBuilder {

        private SeekBar lightSlider;
        private SeekBar darkSlider;
        private TextView lightValue;
        private TextView darkValue;
        private TextView lightLive;
        private TextView darkLive;
        private int initialLight;
        private int initialDark;

        private TagLegibilityBoostDialogBuilder(Context context) {
            super(context);
        }

        /** 弹窗内容没建起来时（onCreateContent 未跑）回落到进入时的值，避免误写 0。 */
        int lightBoost() {
            return lightSlider != null ? lightSlider.getProgress() : initialLight;
        }

        int darkBoost() {
            return darkSlider != null ? darkSlider.getProgress() : initialDark;
        }

        @Override
        protected View onCreateContent(WitDialog dialog, WitDialogView parent, Context context) {
            View content = LayoutInflater.from(context)
                    .inflate(R.layout.dialog_tag_legibility_boost, parent, false);
            final int primary = V3Palette.from(context).getPrimary();

            // 预览胶囊的底是半透明染色，实际颜色由身后的面决定，所以样板必须铺**真实页面底**
            // （`fragment_center`）—— 铺 cardFill 的话，样板和 App 里坐在页面底上的实物渲染
            // 出来不是一回事，样板就失去参照意义。两行各按自己的模式取日夜资源，浅色模式下也
            // 能看到"黑暗"那行的真实底色。
            final int previewPad = dp(context, 10);
            LinearLayout lightPreview = content.findViewById(R.id.tag_legibility_light_preview);
            LinearLayout darkPreview = content.findViewById(R.id.tag_legibility_dark_preview);
            lightPreview.setBackground(previewSurface(context, pageSurface(context, false)));
            darkPreview.setBackground(previewSurface(context, pageSurface(context, true)));
            lightPreview.setPadding(previewPad, previewPad, previewPad, previewPad);
            darkPreview.setPadding(previewPad, previewPad, previewPad, previewPad);

            lightSlider = content.findViewById(R.id.tag_legibility_light_slider);
            darkSlider = content.findViewById(R.id.tag_legibility_dark_slider);
            lightValue = content.findViewById(R.id.tag_legibility_light_value);
            darkValue = content.findViewById(R.id.tag_legibility_dark_value);
            lightLive = bindPreviewRow(
                    content.findViewById(R.id.tag_legibility_light_preview), context, primary, false);
            darkLive = bindPreviewRow(
                    content.findViewById(R.id.tag_legibility_dark_preview), context, primary, true);

            initialLight = TagLegibilityPrefs.light();
            initialDark = TagLegibilityPrefs.dark();
            lightSlider.setProgress(initialLight);
            darkSlider.setProgress(initialDark);
            renderRow(false, initialLight, lightValue, lightLive, primary);
            renderRow(true, initialDark, darkValue, darkLive, primary);

            lightSlider.setOnSeekBarChangeListener(new SimpleSeekListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    renderRow(false, progress, lightValue, lightLive, primary);
                }
            });
            darkSlider.setOnSeekBarChangeListener(new SimpleSeekListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    renderRow(true, progress, darkValue, darkLive, primary);
                }
            });
            return content;
        }

        /** 放两颗胶囊：左边永远 k=0，右边是当前值；返回右边那颗供拖动时改色。 */
        private TextView bindPreviewRow(LinearLayout row, Context context, int primary, boolean isDark) {
            row.removeAllViews();
            row.addView(buildChip(context, new V3Palette(primary, isDark, 0f)));
            TextView live = buildChip(context, new V3Palette(primary, isDark, 0f));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginStart(dp(context, 12));
            row.addView(live, lp);
            return live;
        }

        private TextView buildChip(Context context, V3Palette palette) {
            TextView chip = new TextView(context);
            // 资源里已带 "# " 前缀，与真实胶囊（showHashPrefix）一致。
            chip.setText(R.string.tag_legibility_boost_preview_tag);
            chip.setTextSize(13f);
            chip.setPadding(dp(context, 14), dp(context, 7), dp(context, 14), dp(context, 7));
            WitTagStyle.applyText(chip, palette);
            // applyText 设的是 textAccent；真实胶囊（WitTagFlowView.newText）紧接着会用
            // textTag 覆盖它。样板必须走同一条路 —— 否则左样板是 textAccent、右样板是
            // textTag，两颗样板在 k=0 时就长得不一样（实测 #8183E3 vs #9395E7）。
            chip.setTextColor(palette.getTextTag());
            chip.setBackground(WitTagStyle.background(
                    palette, context.getResources().getDisplayMetrics().density));
            return chip;
        }

        /** 滑条、数值文案、右侧胶囊三者同步。 */
        private void renderRow(boolean isDark, int progress, TextView value, TextView live, int primary) {
            Context context = value.getContext();
            value.setText(tagLegibilityBoostLabel(context, isDark, progress));
            live.setTextColor(new V3Palette(primary, isDark, progress / 100f).getTextTag());
        }

        private static int dp(Context context, int value) {
            return Math.round(value * context.getResources().getDisplayMetrics().density);
        }

        /**
         * 预览胶囊脚下的那块底 —— 用**真实页面底**（`fragment_center`）而不是 cardFill。
         *
         * 胶囊的染色底是半透明的，实际颜色由身后的面决定：App 里标签坐在页面底（深色
         * `#2A2A2A`）上，比 cardFill（深色 `#1F1F26`）更亮，铺 cardFill 的样板会渲染成另一种
         * 样子。这里按行的模式取对应的日夜资源，样板即所见。
         */
        private static int pageSurface(Context context, boolean isDark) {
            Configuration config = new Configuration(context.getResources().getConfiguration());
            config.uiMode = (config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                    | (isDark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
            return ContextCompat.getColor(
                    context.createConfigurationContext(config), R.color.fragment_center);
        }

        /** 预览胶囊脚下的那块底，圆角与卡片一致。 */
        private static GradientDrawable previewSurface(Context context, int color) {
            GradientDrawable surface = new GradientDrawable();
            surface.setShape(GradientDrawable.RECTANGLE);
            surface.setCornerRadius(dp(context, 12));
            surface.setColor(color);
            return surface;
        }

        /** 只关心 onProgressChanged，起止回调留空。 */
        private abstract static class SimpleSeekListener implements SeekBar.OnSeekBarChangeListener {
            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        }
    }

    private void showTagTranslationColorDialog() {
        int checkedIndex = Shaft.sSettings.isTagTranslationColorFollowTheme() ? 0 : 1;
        new WitDialog.CheckableDialogBuilder(mActivity)
                .setCheckedIndex(checkedIndex)
                .addItems(new String[]{
                        getString(R.string.tag_translation_color_follow_theme),
                        getString(R.string.tag_translation_color_pick_from_theme_page)
                }, (dialog, which) -> {
                    if (which == 0) {
                        Shaft.sSettings.setTagTranslationColorFollowTheme();
                        baseBind.tagTranslationColor.setText(getString(R.string.tag_translation_color_follow_theme));
                        Local.setSettings(Shaft.sSettings);
                    } else {
                        Intent intent = new Intent(mContext, TemplateActivity.class);
                        intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.THEME_COLOR.key);
                        intent.putExtra(ThemeColorFeedFragment.ARG_SELECT_TAG_TRANSLATION_COLOR, true);
                        startActivity(intent);
                    }
                    dialog.dismiss();
                })
                .show();
    }

    @Override
    public void onResume() {
        super.onResume();
        // 从「主题色彩页」选完标签译文颜色返回时刷新这一行的展示值。
        setTagTranslationColorName();
        refreshHapticFeedbackSummary();
    }

    private void setBottomBarStyleName() {
        final int style = Shaft.sSettings.getBottomBarStyle();
        if (style == Settings.BOTTOM_BAR_STYLE_LIQUID_GLASS) {
            baseBind.bottomBarStyle.setText(R.string.bottom_bar_style_liquid_glass);
        } else {
            baseBind.bottomBarStyle.setText(R.string.bottom_bar_style_classic);
        }
    }

    private void showBottomBarStyleDialog() {
        final int currentStyle = Shaft.sSettings.getBottomBarStyle();
        final int checkedIndex = currentStyle == Settings.BOTTOM_BAR_STYLE_LIQUID_GLASS ? 0 : 1;
        final String[] styles = new String[]{
                getString(R.string.bottom_bar_style_liquid_glass),
                getString(R.string.bottom_bar_style_classic)
        };
        new WitDialog.CheckableDialogBuilder(mActivity)
                .setTitle(R.string.bottom_bar_style)
                .setCheckedIndex(checkedIndex)
                .addItems(styles, (dialog, which) -> {
                    int newStyle = which == 0
                            ? Settings.BOTTOM_BAR_STYLE_LIQUID_GLASS
                            : Settings.BOTTOM_BAR_STYLE_CLASSIC;
                    if (newStyle != Shaft.sSettings.getBottomBarStyle()) {
                        Shaft.sSettings.setBottomBarStyle(newStyle);
                        if (newStyle == Settings.BOTTOM_BAR_STYLE_LIQUID_GLASS) {
                            // 切到【液态玻璃悬浮】时顺便把【底栏跟随滚动收起】的开关掰成关，制造悬浮时默认是关的行为
                            Shaft.sSettings.setBottomBarHideOnScroll(false);
                            baseBind.bottomBarScrollHide.setChecked(false);
                        }
                        Local.setSettings(Shaft.sSettings);
                        setBottomBarStyleName();
                    }
                    dialog.dismiss();
                })
                .show();
    }

    private String currentLanguageDisplay() {
        if (ceui.pixiv.i18n.AppLocales.INSTANCE.isFollowingSystem()) {
            return getString(R.string.language_follow_system);
        }
        Locale loc = ceui.pixiv.i18n.AppLocales.INSTANCE.currentLocale();
        return ceui.pixiv.i18n.AppLocales.INSTANCE.displayName(loc.toLanguageTag());
    }
}
