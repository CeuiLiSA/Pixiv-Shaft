package ceui.pixiv.ui.common

import android.annotation.SuppressLint
import androidx.recyclerview.widget.DiffUtil

/**
 * [DiffUtil.ItemCallback] 的两种标准形态。各 Adapter 里手写匿名对象时，唯一的差别只有
 * 「用哪个字段判同一条」和「内容是否变化怎么比」，这两件事都是入参，没必要各写一遍
 * 同样的 override。调用点不要再手写 `areContentsSame = { a, b -> a == b }` —— 默认就是它。
 */

/** 同一个 key 视为同一条，内容比较用 `equals`。 */
fun <T : Any, K> keyedDiffCallback(keySelector: (T) -> K): DiffUtil.ItemCallback<T> =
    customDiffCallback(areItemsSame = { a, b -> keySelector(a) == keySelector(b) })

/** 判同一条与判内容都由调用方给。 */
// 默认内容比较就是 equals：T 是否实现了 equals 由调用方负责，集中在这里一处抑制即可。
@SuppressLint("DiffUtilEquals")
fun <T : Any> customDiffCallback(
    areItemsSame: (old: T, new: T) -> Boolean,
    areContentsSame: (old: T, new: T) -> Boolean = { a, b -> a == b },
): DiffUtil.ItemCallback<T> = object : DiffUtil.ItemCallback<T>() {
    override fun areItemsTheSame(oldItem: T, newItem: T): Boolean =
        areItemsSame(oldItem, newItem)

    override fun areContentsTheSame(oldItem: T, newItem: T): Boolean =
        areContentsSame(oldItem, newItem)
}
