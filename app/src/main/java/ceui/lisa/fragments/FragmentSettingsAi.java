package ceui.lisa.fragments;

import android.content.Intent;
import android.view.View;

import androidx.annotation.NonNull;
import ceui.pixiv.witstudio.dialog.WitDialog;
import ceui.pixiv.witstudio.dialog.WitDialogAction;

import ceui.lisa.R;
import ceui.lisa.activities.Shaft;
import ceui.lisa.databinding.FragmentSettingsAiBinding;
import ceui.lisa.utils.Common;
import ceui.lisa.utils.Local;
import ceui.pixiv.config.RemoteAppConfig;
import ceui.pixiv.ui.navigation.TemplateRoute;
import dagger.hilt.android.AndroidEntryPoint;
import javax.inject.Inject;

/** 设置 · AI 功能（超分/抠图/漫画翻译模型） */
@AndroidEntryPoint
public class FragmentSettingsAi extends SettingsPageFragment<FragmentSettingsAiBinding> {

    @Inject RemoteAppConfig remoteAppConfig;

    @Override
    public void initLayout() {
        mLayoutID = R.layout.fragment_settings_ai;
    }

    @NonNull
    @Override
    protected FragmentSettingsAiBinding bindView(@NonNull View root) {
        return FragmentSettingsAiBinding.bind(root);
    }

    @Override
    protected void initData() {
        // AI 超分辨率模型
        {
            ceui.pixiv.ui.upscale.UpscaleModel saved = ceui.pixiv.ui.upscale.ModelPickerDialog.Companion.getSavedModel();
            baseBind.defaultUpscaleModel.setText(saved != null ? saved.getDisplayName() : getString(R.string.string_not_set));
            baseBind.defaultUpscaleModel.setOnClickListener(v -> {
                ceui.pixiv.ui.upscale.ModelPickerDialog.Companion.show(getChildFragmentManager(), model -> {
                    Shaft.sSettings.setDefaultUpscaleModel(model.name());
                    Local.setSettings(Shaft.sSettings);
                    baseBind.defaultUpscaleModel.setText(model.getDisplayName());
                    return kotlin.Unit.INSTANCE;
                });
            });
        }

        // AI 抠图模型
        {
            ceui.pixiv.ui.upscale.RembgModel savedRembg = ceui.pixiv.ui.upscale.RembgModelPickerDialog.Companion.getSavedModel();
            baseBind.defaultRembgModel.setText(savedRembg != null ? savedRembg.getDisplayName() : getString(R.string.string_not_set));
            baseBind.defaultRembgModel.setOnClickListener(v -> {
                if (getChildFragmentManager().findFragmentByTag("RembgModelPickerDialog") != null) return;
                ceui.pixiv.ui.upscale.RembgModelPickerDialog dialog = new ceui.pixiv.ui.upscale.RembgModelPickerDialog();
                dialog.setOnModelSelected(model -> {
                    Shaft.sSettings.setDefaultRembgModel(model.name());
                    Local.setSettings(Shaft.sSettings);
                    baseBind.defaultRembgModel.setText(model.getDisplayName());
                    return kotlin.Unit.INSTANCE;
                });
                dialog.show(getChildFragmentManager(), "RembgModelPickerDialog");
            });
        }

        // RIFE 补帧模型 — 动图(ugoira)AI 补帧,把 8-15fps 的动图插到 2 倍帧率
        {
            baseBind.rifeModelStatus.setOnClickListener(v -> {
                Intent intent = new Intent(mContext, ceui.lisa.activities.TemplateActivity.class);
                intent.putExtra(ceui.lisa.activities.TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.RIFE_MODEL_DOWNLOAD.key);
                intent.putExtra("rife_model_name", ceui.pixiv.ui.interpolate.RifeModel.RIFE_V4_6.name());
                startActivity(intent);
            });
            bindLongPressDeleteModel(
                    baseBind.rifeModelStatus,
                    ceui.pixiv.ui.interpolate.RifeModelManager.INSTANCE,
                    ceui.pixiv.ui.interpolate.RifeModel.RIFE_V4_6);
        }

        // 气泡检测模型 (comic-text-detector) — 漫画翻译流水线的文本框/气泡检测阶段
        {
            baseBind.bubbleDetectorModelStatus.setOnClickListener(v -> {
                Intent intent = new Intent(mContext, ceui.lisa.activities.TemplateActivity.class);
                intent.putExtra(ceui.lisa.activities.TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.COMIC_TEXT_DETECTOR_MODEL_DOWNLOAD.key);
                intent.putExtra("ctd_model_name", ceui.pixiv.ui.translate.ComicTextDetectorModel.CTD_BASE.name());
                startActivity(intent);
            });
            bindLongPressDeleteModel(
                    baseBind.bubbleDetectorModelStatus,
                    ceui.pixiv.ui.translate.ComicTextDetectorModelManager.INSTANCE,
                    ceui.pixiv.ui.translate.ComicTextDetectorModel.CTD_BASE);
        }

        // 漫画 OCR 识别模型 (manga-ocr) — 把检测出的气泡里的日文识别成文本
        {
            baseBind.ocrModelStatus.setOnClickListener(v -> {
                Intent intent = new Intent(mContext, ceui.lisa.activities.TemplateActivity.class);
                intent.putExtra(ceui.lisa.activities.TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.MANGA_OCR_MODEL_DOWNLOAD.key);
                intent.putExtra("manga_ocr_model_name", ceui.pixiv.ui.translate.MangaOcrModel.MANGA_OCR_BASE.name());
                startActivity(intent);
            });
            bindLongPressDeleteModel(
                    baseBind.ocrModelStatus,
                    ceui.pixiv.ui.translate.MangaOcrModelManager.INSTANCE,
                    ceui.pixiv.ui.translate.MangaOcrModel.MANGA_OCR_BASE);
        }

        // 翻译目标语言（#1401）— 默认跟随应用语言；显式指定后全应用翻译入口（谷歌/云翻译/AI）共用
        baseBind.translateTargetLanguageRela.setOnClickListener(v -> {
            androidx.fragment.app.FragmentActivity activity = getActivity();
            if (activity == null) return;
            ceui.pixiv.ui.translate.TranslateTargetLangKt.showTranslateTargetLanguagePicker(
                    activity,
                    picked -> {
                        if (isAdded() && baseBind != null && mContext != null) {
                            baseBind.translateTargetLanguage.setText(
                                    ceui.pixiv.ui.translate.TranslateTargetLangKt
                                            .translateTargetLanguageDisplayName(mContext, picked));
                        }
                        return kotlin.Unit.INSTANCE;
                    });
        });

        // PixShaft 云翻译 — 服务端代理的 AI 翻译，按字符计额度；默认开，关掉退回内置 Google 翻译
        {
            baseBind.cloudTranslateSwitch.setChecked(Shaft.sSettings.isCloudTranslateEnabled());
            baseBind.cloudTranslateSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
                Shaft.sSettings.setCloudTranslateEnabled(isChecked);
                Local.setSettings(Shaft.sSettings);
            });
            baseBind.cloudTranslateRela.setOnClickListener(v -> baseBind.cloudTranslateSwitch.toggle());
            // 描述末尾带上当前引擎（「当前引擎：OpenAI · gpt-5.4-mini」），没拉到过就只显示基础描述
            ceui.pixiv.shaftapi.CloudTranslateEngine engine =
                    remoteAppConfig.getCloudTranslateEngineInfo();
            String engineText = engine != null ? engine.getDisplay() : null;
            if (engineText != null) {
                baseBind.cloudTranslateDesc.setText(getString(R.string.cloud_translate_desc) + "\n"
                        + getString(R.string.cloud_translate_engine_line, engineText));
            }
        }

        // 自定义 AI 翻译（#975）— OpenAI 兼容接口替代内置 Google web 翻译
        baseBind.aiTranslateStatus.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, ceui.lisa.activities.TemplateActivity.class);
            intent.putExtra(ceui.lisa.activities.TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.AI_TRANSLATE_SETTINGS.key);
            startActivity(intent);
        });
    }

    private void updateModelStatus() {
        if (baseBind == null) return;

        ceui.pixiv.ui.interpolate.RifeModel rife = ceui.pixiv.ui.interpolate.RifeModel.RIFE_V4_6;
        boolean rifeReady = ceui.pixiv.ui.interpolate.RifeModelManager.INSTANCE.isModelReady(mContext, rife);
        baseBind.rifeModelStatus.setText(rifeReady
                ? rife.getDisplayName()
                : getString(R.string.string_model_not_ready, rife.getSizeLabel()));

        ceui.pixiv.ui.translate.ComicTextDetectorModel ctd = ceui.pixiv.ui.translate.ComicTextDetectorModel.CTD_BASE;
        boolean ctdReady = ceui.pixiv.ui.translate.ComicTextDetectorModelManager.INSTANCE.isModelReady(mContext, ctd);
        baseBind.bubbleDetectorModelStatus.setText(ctdReady
                ? ctd.getDisplayName()
                : getString(R.string.string_model_not_ready, ctd.getSizeLabel()));

        ceui.pixiv.ui.translate.MangaOcrModel ocr = ceui.pixiv.ui.translate.MangaOcrModel.MANGA_OCR_BASE;
        boolean ocrReady = ceui.pixiv.ui.translate.MangaOcrModelManager.INSTANCE.isModelReady(mContext, ocr);
        baseBind.ocrModelStatus.setText(ocrReady
                ? ocr.getDisplayName()
                : getString(R.string.string_model_not_ready, ocr.getSizeLabel()));

        baseBind.translateTargetLanguage.setText(
                ceui.pixiv.ui.translate.TranslateTargetLangKt.translateTargetLanguageDisplayName(mContext));

        // 已配置并启用 → 显示模型名；否则显示「未设置」
        baseBind.aiTranslateStatus.setText(ceui.pixiv.ui.translate.AiTranslator.INSTANCE.isActive()
                ? Shaft.sSettings.getAiTranslateModel()
                : getString(R.string.string_not_set));
    }

    // 长按 Settings 模型行直接删除。未下载状态长按提示用户先下载；
    // 已下载状态弹 QMUI 确认对话框，确认后删除并刷新右侧状态文字。
    private void bindLongPressDeleteModel(View row,
                                          ceui.pixiv.ui.common.ModelDownloadManager mgr,
                                          ceui.pixiv.ui.common.DownloadableModel model) {
        row.setOnLongClickListener(v -> {
            ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(v);
            if (mContext == null) return false;
            if (!mgr.isModelReady(mContext, model)) {
                Common.showToast(getString(R.string.string_rembg_model_long_press_to_delete));
                return true;
            }
            new WitDialog.MessageDialogBuilder(getActivity())
                    .setTitle(R.string.string_rembg_model_delete_confirm_title)
                    .setMessage(getString(R.string.string_rembg_model_delete_confirm_message, model.getDisplayName()))
                    .addAction(0, getString(R.string.string_cancel), WitDialogAction.ACTION_PROP_NEUTRAL,
                            (d, i) -> d.dismiss())
                    .addAction(0, getString(R.string.string_rembg_model_delete), WitDialogAction.ACTION_PROP_NEGATIVE,
                            (d, i) -> {
                                d.dismiss();
                                mgr.requestDeleteModel(mContext, model, () -> {
                                    // RIFE 模型删除后清掉播放引擎内存里记的补帧 gif
                                    if (mgr == ceui.pixiv.ui.interpolate.RifeModelManager.INSTANCE) {
                                        ceui.pixiv.ui.bulk.UgoiraEngine.invalidateAll();
                                    }
                                    if (!isAdded()) return;
                                    updateModelStatus();
                                    Common.showToast(getString(R.string.string_rembg_model_delete_done, model.getDisplayName()));
                                });
                            })
                    .show();
            return true;
        });
    }

    @Override
    public void onResume() {
        super.onResume();
        updateModelStatus();
    }
}
