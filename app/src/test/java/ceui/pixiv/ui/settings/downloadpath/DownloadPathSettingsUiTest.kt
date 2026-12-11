package ceui.pixiv.ui.settings.downloadpath

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import ceui.lisa.R
import ceui.pixiv.download.DownloadsRegistry
import ceui.pixiv.download.config.ConfigPresets
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.template.DefaultTemplates
import ceui.pixiv.download.template.TemplateSamples
import ceui.pixiv.testing.HiltRobolectricTestApplication
import ceui.pixiv.testing.HiltTestHostActivity
import ceui.pixiv.ui.settings.DownloadPathSettingsFragment
import com.tencent.mmkv.MMKV
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    application = HiltRobolectricTestApplication::class,
    shadows = [DownloadPathSettingsUiTest.MemoryMMKV::class],
)
@LooperMode(LooperMode.Mode.PAUSED)
class DownloadPathSettingsUiTest {

    @Before
    fun setUp() {
        MemoryMMKV.values.clear()
        DownloadsRegistry.invalidateBackends()
    }

    @After
    fun tearDown() {
        MemoryMMKV.values.clear()
        DownloadsRegistry.invalidateBackends()
    }

    @Test
    fun `fragment renders hero tree, presets, buckets, numbering and opens both sheets cleanly`() {
        val controller = Robolectric.buildActivity(HiltTestHostActivity::class.java)
        controller.get().setTheme(R.style.AppTheme)
        controller.create().start().resume()
        try {
            val activity = controller.get()
            val fragment = DownloadPathSettingsFragment()
            activity.supportFragmentManager.beginTransaction()
                .add(android.R.id.content, fragment, "download_path")
                .commitNow()
            shadowOf(Looper.getMainLooper()).idle()

            val texts = collectTexts(fragment.requireView())
            assertTrue(texts.any { it.contains(activity.getString(R.string.dp_hero_title)) })
            assertTrue(texts.any { it.contains(activity.getString(R.string.dp_section_presets_title)) })
            assertTrue(texts.any { it.contains(activity.getString(R.string.dp_section_buckets_title)) })
            assertTrue(texts.any { it.contains(activity.getString(R.string.dp_section_numbering_title)) })

            val vm = ViewModelProvider(fragment)[DownloadPathSettingsViewModel::class.java]
            vm.applyPreset(ConfigPresets.Id.ByAuthorMultiPageGroup)
            vm.setPadPageNumber(true)
            vm.selectHeroScenario(TemplateSamples.PreviewScenario.DEFAULT)
            shadowOf(Looper.getMainLooper()).idle()

            val afterPresetTexts = collectTexts(fragment.requireView())
            assertTrue(
                "Expected hero badge to update to multipage preset",
                afterPresetTexts.any { it.contains(activity.getString(R.string.dp_preset_multipage_title)) },
            )
            assertTrue(
                "Expected rename banner to appear after illust template changed",
                afterPresetTexts.any { it.contains(activity.getString(R.string.dp_rename_banner_title)) },
            )

            // 单桶直接保存走弹窗确认，同时收起过时的预设横幅，避免双重打架提醒。
            val changed = vm.saveBucketTemplate(Bucket.Illust, "Shaft/{title}_{id}.{ext}")
            assertTrue(changed)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(!vm.state.value.showRenameBanner)

            // 验证「全部预设画廊 Sheet」正常展示与渲染
            PresetGallerySheet.show(fragment.childFragmentManager, vm.state.value.activePresetId)
            shadowOf(Looper.getMainLooper()).idle()
            val gallery = fragment.childFragmentManager.findFragmentByTag(PresetGallerySheet.TAG)
            assertNotNull(gallery)
            assertNotNull(gallery?.view)
            (gallery as PresetGallerySheet).dismissAllowingStateLoss()
            shadowOf(Looper.getMainLooper()).idle()

            // 验证「单类型双模编辑 Sheet」在可视化积木模式下正常展示与渲染
            BucketTemplateEditorSheet.show(
                fm = fragment.childFragmentManager,
                bucket = Bucket.Illust,
                currentTemplate = DefaultTemplates.ILLUST,
                storageLabel = activity.getString(R.string.dp_storage_short_pictures),
                policyLabel = activity.getString(R.string.download_path_policy_replace),
            )
            shadowOf(Looper.getMainLooper()).idle()
            val editor = fragment.childFragmentManager.findFragmentByTag(BucketTemplateEditorSheet.TAG)
            assertNotNull(editor)
            val editorTexts = collectTexts(editor!!.requireView())
            assertTrue(editorTexts.any { it.contains(activity.getString(R.string.dp_mode_visual)) })
            assertTrue(editorTexts.any { it.contains(activity.getString(R.string.dp_mode_advanced)) })
            (editor as BucketTemplateEditorSheet).dismissAllowingStateLoss()
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun collectTexts(view: View): List<String> {
        val result = mutableListOf<String>()
        if (view.visibility == View.VISIBLE && view is TextView && !view.text.isNullOrEmpty()) {
            result += view.text.toString()
        }
        if (view.visibility == View.VISIBLE && view is ViewGroup) {
            for (index in 0 until view.childCount) {
                result += collectTexts(view.getChildAt(index))
            }
        }
        return result
    }

    @Implements(MMKV::class, isInAndroidSdk = false)
    class MemoryMMKV {
        @Implementation
        fun count(): Long = values.size.toLong()

        @Implementation
        fun containsKey(key: String): Boolean = values.containsKey(key)

        @Implementation
        fun removeValueForKey(key: String) {
            values.remove(key)
        }

        @Implementation
        fun decodeBool(key: String, defaultValue: Boolean): Boolean =
            values[key] as? Boolean ?: defaultValue

        @Implementation
        fun decodeString(key: String, defaultValue: String?): String? =
            values[key] as? String ?: defaultValue

        @Implementation
        fun encode(key: String, value: Boolean): Boolean {
            values[key] = value
            return true
        }

        @Implementation
        fun encode(key: String, value: String): Boolean {
            values[key] = value
            return true
        }

        companion object {
            val values = mutableMapOf<String, Any>()

            @JvmStatic
            @Implementation
            fun defaultMMKV(): MMKV = newInstance()

            @JvmStatic
            @Implementation
            fun mmkvWithID(mmapID: String): MMKV = newInstance()

            private fun newInstance(): MMKV = ReflectionHelpers.callConstructor(
                MMKV::class.java,
                ClassParameter.from(Long::class.javaPrimitiveType, 0L),
            )
        }
    }
}
