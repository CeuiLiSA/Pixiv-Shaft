package ceui.pixiv.testing

import androidx.appcompat.app.AppCompatActivity
import dagger.hilt.android.AndroidEntryPoint

/**
 * Debug / Robolectric 专用的空 Hilt 宿主 Activity（仅编入 debug 源集，不进入 release APK）。
 * 供需要直接挂载 `@AndroidEntryPoint` Fragment 的单测替代裸 `FragmentActivity`。
 */
@AndroidEntryPoint
class HiltTestHostActivity : AppCompatActivity()
