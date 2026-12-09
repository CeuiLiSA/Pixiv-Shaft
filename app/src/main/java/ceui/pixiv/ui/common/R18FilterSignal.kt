package ceui.pixiv.ui.common

import android.content.Context
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import ceui.pixiv.events.appEventBusOrNull
import kotlinx.coroutines.launch

/**
 * 订阅「全局 R-18 过滤开关变了」（基于 `:communication` 的 [ceui.pixiv.events.AppEventBus]），
 * 随 [LifecycleOwner] 销毁自动取消。
 *
 * 这个开关是长按侧边栏头像切的：那一刻抽屉是开着的，底下的页面不会经过 onResume，所以只能由
 * 发送方主动通知。列表收到后按当前设置重算条目显隐即可，不必重新拉一次数据。
 */
internal fun LifecycleOwner.observeR18FilterChanges(context: Context, block: () -> Unit) {
    val source = context.appEventBusOrNull()?.r18FilterChanges ?: return
    lifecycleScope.launch {
        source.events.collect { block() }
    }
}