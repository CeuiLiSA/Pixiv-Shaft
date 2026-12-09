package ceui.pixiv.testing

import ceui.lisa.activities.Shaft

/**
 * Robolectric 单测用的无副作用 `@HiltAndroidApp` 宿主 Application：
 * 继承 [Shaft] 以复用 Hilt 生成的 `ApplicationComponent`，重写 [onCreate] 避免触发真实冷启 IO/网络。
 */
open class HiltRobolectricTestApplication : Shaft() {
    override fun onCreate() = Unit
}
