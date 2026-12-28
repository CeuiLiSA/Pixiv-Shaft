package ceui.pixiv.utils

import android.view.View
import ceui.pixiv.witstudio.haptic.WitHaptics

/**
 * 收藏 / 关注这类「开关态」按钮的统一触感（#1193）：[on] 为 true 是收藏 / 关注，false 是取消。
 * 手感与参数见 [WitHaptics.pressRelease]，由设置里的「收藏与关注」开关控制。
 */
fun playToggleHaptic(view: View, on: Boolean) = WitHaptics.pressRelease(view, on)
