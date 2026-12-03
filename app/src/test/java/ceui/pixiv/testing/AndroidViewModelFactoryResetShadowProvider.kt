package ceui.pixiv.testing

import androidx.lifecycle.ViewModelProvider
import org.robolectric.internal.ShadowProvider

/**
 * Robolectric 会在同一 SDK 的 `SdkSandboxClassLoader` 内连续复跑多个测试类。
 *
 * AndroidX 的 [ViewModelProvider.AndroidViewModelFactory] 在静态字段 `_instance` 中永久缓存
 * 首次传入的 `Application` 实例：一旦沙箱内先执行了使用 `application = Application::class` 的
 * 测试并触发 `SavedStateViewModelFactory`，后续使用 `Shaft` 子类 `TestApplication` 的测试在
 * 构造 `AndroidViewModel` 时就会拿到陈旧的 `android.app.Application`，调用 `appServices()`
 * 随即抛出 `ClassCastException`。
 *
 * 注册为无 Shadow 的 [ShadowProvider]，让 Robolectric 在每个测试结束后通过
 * `AndroidTestEnvironment.resetState()` 自动执行 [reset]，清空 `_instance`，彻底阻断跨测试
 * `Application` 泄漏。
 */
class AndroidViewModelFactoryResetShadowProvider : ShadowProvider {
    override fun reset() {
        val field =
            ViewModelProvider.AndroidViewModelFactory::class.java
                .getDeclaredField("_instance")
        field.isAccessible = true
        field.set(null, null)
    }

    override fun getProvidedPackageNames(): Array<String> = emptyArray()

    override fun getShadows(): Collection<Map.Entry<String, String>> = emptyList()
}
