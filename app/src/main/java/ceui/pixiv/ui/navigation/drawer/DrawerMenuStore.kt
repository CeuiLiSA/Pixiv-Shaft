package ceui.pixiv.ui.navigation.drawer

import ceui.lisa.utils.Local
import ceui.lisa.utils.Settings
import ceui.pixiv.services.SettingsProvider
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 侧边栏自定义的唯一真源，首页抽屉与设置页共用。
 *
 * 落在 [Settings] 里而不是单独的 MMKV key：备份、WebDAV 与换机都按 [Settings] 整份搬，
 * 自定义自动跟着走。
 */
@Singleton
class DrawerMenuStore internal constructor(
    private val settingsProvider: SettingsProvider,
    private val persist: (Settings) -> Unit,
) {
    @Inject
    constructor(settingsProvider: SettingsProvider) : this(settingsProvider, { Local.setSettings(it) })

    private val _customization by lazy { MutableStateFlow(read()) }
    val customization: StateFlow<DrawerCustomization> get() = _customization.asStateFlow()

    /** 还原备份会整份替换 [Settings]，宿主回前台时重读一次即可跟上。 */
    fun reload() {
        _customization.value = read()
    }

    fun update(transform: (DrawerCustomization) -> DrawerCustomization) {
        val next = transform(_customization.value)
        if (next == _customization.value) return
        _customization.value = next
        settingsProvider.current()?.let { settings ->
            settings.drawerCustomization = next.encode()
            persist(settings)
        }
    }

    private fun read(): DrawerCustomization =
        DrawerCustomization.decode(settingsProvider.current()?.drawerCustomization)
}
