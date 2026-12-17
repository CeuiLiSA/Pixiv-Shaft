package ceui.pixiv.ui.common

import android.annotation.SuppressLint
import androidx.recyclerview.widget.DiffUtil

/**
 * 同一个 key 视为同一条，内容比较用 `equals`。
 *
 * 与 [customDiffCallback] 一起收敛各 Adapter 里重复的 [DiffUtil.ItemCallback] 匿名对象；
 * 调用点不要再手写 `areContentsSame = { a, b -> a == b }` —— 默认就是它。
 */
fun <T : Any, K> keyedDiffCallback(keySelector: (T) -> K): DiffUtil.ItemCallback<T> =
    customDiffCallback(areItemsSame = { a, b -> keySelector(a) == keySelector(b) })

/** 判同一条与判内容都由调用方给。默认内容比较走 `equals`，T 是否实现 `equals` 由调用方保证。 */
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
