package ceui.pixiv.ui.settings.downloadpath

import androidx.lifecycle.ViewModel
import ceui.pixiv.download.DownloadsRegistry
import ceui.pixiv.download.config.BucketConfig
import ceui.pixiv.download.config.ConfigPresets
import ceui.pixiv.download.config.DownloadConfig
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.template.TemplateSamples
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class DownloadPathUiState(
    val config: DownloadConfig,
    val activePresetId: ConfigPresets.Id?,
    val heroBucket: Bucket = Bucket.Illust,
    val heroScenario: TemplateSamples.PreviewScenario = TemplateSamples.PreviewScenario.DEFAULT,
    val showRenameBanner: Boolean = false,
)

/**
 * 「下载路径 / 文件名」页的状态容器：统一以 [StateFlow] 承载配置快照、Hero 预览桶/场景与重命名横幅态，
 * 保证屏幕旋转和从「管理存储位置」返回时状态连贯无丢失。
 */
internal class DownloadPathSettingsViewModel : ViewModel() {

    private val _state: MutableStateFlow<DownloadPathUiState>

    val state: StateFlow<DownloadPathUiState>
        get() = _state.asStateFlow()

    init {
        val cfg = DownloadsRegistry.store.loadOrFallback()
        _state = MutableStateFlow(
            DownloadPathUiState(
                config = cfg,
                activePresetId = DownloadPathRules.matchActivePreset(cfg),
            ),
        )
    }

    fun reloadFromStore() {
        val cfg = DownloadsRegistry.store.loadOrFallback()
        _state.update { cur ->
            cur.copy(
                config = cfg,
                activePresetId = DownloadPathRules.matchActivePreset(cfg),
            )
        }
    }

    fun selectHeroBucket(bucket: Bucket) {
        val scenarios = TemplateSamples.scenariosFor(bucket)
        _state.update { cur ->
            val nextScenario = if (cur.heroScenario in scenarios) {
                cur.heroScenario
            } else {
                scenarios.first()
            }
            cur.copy(heroBucket = bucket, heroScenario = nextScenario)
        }
    }

    fun selectHeroScenario(scenario: TemplateSamples.PreviewScenario) {
        _state.update { it.copy(heroScenario = scenario) }
    }

    fun applyPreset(id: ConfigPresets.Id): Boolean {
        val current = DownloadsRegistry.store.loadOrFallback()
        val next = DownloadPathRules.applyPresetPreservingUserPrefs(current, id)
        DownloadsRegistry.store.save(next)
        DownloadsRegistry.invalidateBackends()
        val renameChanged = DownloadPathRules.renameableTemplatesChanged(current, next)
        _state.update { cur ->
            cur.copy(
                config = next,
                activePresetId = DownloadPathRules.matchActivePreset(next),
                showRenameBanner = cur.showRenameBanner || renameChanged,
            )
        }
        return renameChanged
    }

    /** 保存单桶模板；返回插画/动图模板是否发生变化（由宿主弹窗追问，不重复点亮横幅）。 */
    fun saveBucketTemplate(bucket: Bucket, template: String): Boolean {
        val before = DownloadsRegistry.store.loadOrFallback()
        val after = DownloadsRegistry.store.update { cfg ->
            val existing = cfg.perBucket[bucket] ?: BucketConfig()
            cfg.withBucket(bucket, existing.copy(template = template))
        }
        val renameChanged = DownloadPathRules.renameableTemplatesChanged(before, after)
        _state.update { cur ->
            cur.copy(
                config = after,
                activePresetId = DownloadPathRules.matchActivePreset(after),
                showRenameBanner = if (renameChanged) false else cur.showRenameBanner,
            )
        }
        return renameChanged
    }

    fun setPageIndexFrom1(from1: Boolean) {
        val after = DownloadsRegistry.store.update { it.copy(pageIndexFrom1 = from1) }
        _state.update { it.copy(config = after) }
    }

    fun setPadPageNumber(padded: Boolean) {
        val after = DownloadsRegistry.store.update { it.copy(padPageNumber = padded) }
        _state.update { it.copy(config = after) }
    }

    fun resetAllTemplates(): Boolean {
        val current = DownloadsRegistry.store.loadOrFallback()
        val reset = DownloadPathRules.resetAllTemplatesPreservingPrefs(current)
        DownloadsRegistry.store.save(reset)
        DownloadsRegistry.invalidateBackends()
        val renameChanged = DownloadPathRules.renameableTemplatesChanged(current, reset)
        _state.update { cur ->
            cur.copy(
                config = reset,
                activePresetId = DownloadPathRules.matchActivePreset(reset),
                showRenameBanner = if (renameChanged) false else cur.showRenameBanner,
            )
        }
        return renameChanged
    }

    fun dismissRenameBanner() {
        _state.update { it.copy(showRenameBanner = false) }
    }
}
