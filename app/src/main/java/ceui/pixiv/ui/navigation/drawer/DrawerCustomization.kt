package ceui.pixiv.ui.navigation.drawer

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber

/** 侧边栏当前该画什么：常用磁贴、各分组可见行、已隐藏的入口。 */
data class DrawerMenuLayout(
    val quick: List<DrawerEntry>,
    val sections: List<Section>,
    val hidden: List<DrawerEntry>,
) {
    data class Section(val section: DrawerSection, val entries: List<DrawerEntry>)
}

/**
 * 用户对侧边栏的改动（#1482）。只记**与默认不同**的部分：
 *
 * - [quick]：常用磁贴，null = 沿用 [DEFAULT_QUICK]；空列表 = 用户主动清空，两者不能混；
 * - [order]：只收用户真正拖过的分组，没动过的分组继续跟随版本默认顺序；
 * - [hidden]：被隐藏的入口。
 *
 * 因此新版本加的入口会直接出现在默认位置，不会因为用户存过一份旧快照而消失。
 * 被门控挡住的入口（换渠道、换号）在这里原样保留，资格恢复后自动回到原处。
 */
data class DrawerCustomization(
    val quick: List<DrawerEntry>? = null,
    val order: Map<DrawerSection, List<DrawerEntry>> = emptyMap(),
    val hidden: Set<DrawerEntry> = emptySet(),
) {
    private val effectiveQuick: List<DrawerEntry> get() = quick ?: DEFAULT_QUICK

    fun layout(gates: DrawerGates): DrawerMenuLayout {
        val pinned = effectiveQuick.filter { it !in hidden }
        val sections = DrawerSection.entries.mapNotNull { section ->
            val rows = orderOf(section).filter { gates.allows(it) && it !in hidden && it !in pinned }
            if (rows.isEmpty()) null else DrawerMenuLayout.Section(section, rows)
        }
        return DrawerMenuLayout(
            quick = pinned.filter(gates::allows),
            sections = sections,
            hidden = DrawerSection.entries.flatMap(::orderOf).filter { it in hidden && gates.allows(it) },
        )
    }

    fun pin(entry: DrawerEntry): DrawerCustomization =
        if (entry in effectiveQuick && entry !in hidden) {
            this
        } else {
            copy(quick = effectiveQuick - entry + entry, hidden = hidden - entry).normalized()
        }

    fun unpin(entry: DrawerEntry): DrawerCustomization = copy(quick = effectiveQuick - entry).normalized()

    fun hide(entry: DrawerEntry): DrawerCustomization =
        copy(quick = effectiveQuick - entry, hidden = hidden + entry).normalized()

    fun show(entry: DrawerEntry): DrawerCustomization = copy(hidden = hidden - entry).normalized()

    /** [visible] 是屏幕上拖完之后的顺序；看不见的入口（隐藏、被门控）留在各自原来的槽位。 */
    fun reorderQuick(visible: List<DrawerEntry>): DrawerCustomization =
        copy(quick = effectiveQuick.withVisibleOrder(visible)).normalized()

    fun reorderSection(section: DrawerSection, visible: List<DrawerEntry>): DrawerCustomization =
        copy(order = order + (section to orderOf(section).withVisibleOrder(visible))).normalized()

    private fun orderOf(section: DrawerSection): List<DrawerEntry> {
        val defaults = DrawerEntry.defaultsOf(section)
        val saved = order[section] ?: return defaults
        val merged = saved.toMutableList()
        // 存档之后才加的入口：跟在默认顺序里排它前面、且已经就位的那一条后面
        defaults.forEachIndexed { index, entry ->
            if (entry in merged) return@forEachIndexed
            val anchor = defaults.subList(0, index).lastOrNull { it in merged }
            merged.add(if (anchor == null) 0 else merged.indexOf(anchor) + 1, entry)
        }
        return merged
    }

    /** 改回默认的部分不再占存档，「恢复默认」按钮也据此判断要不要出现。 */
    private fun normalized(): DrawerCustomization = DrawerCustomization(
        quick = quick?.takeIf { it != DEFAULT_QUICK },
        order = order.filter { (section, saved) -> saved != DrawerEntry.defaultsOf(section) },
        hidden = hidden,
    )

    fun encode(): String {
        if (this == DEFAULT) return ""
        val json = JSONObject()
        quick?.let { json.put(KEY_QUICK, it.toJson()) }
        if (order.isNotEmpty()) {
            json.put(
                KEY_ORDER,
                JSONObject().apply {
                    order.forEach { (section, saved) -> put(section.key, saved.toJson()) }
                }
            )
        }
        if (hidden.isNotEmpty()) json.put(KEY_HIDDEN, hidden.toJson())
        return json.toString()
    }

    companion object {
        val DEFAULT = DrawerCustomization()

        /** 原先埋在长列表里的四个高频入口，默认直接放到顶部。 */
        val DEFAULT_QUICK: List<DrawerEntry> = listOf(
            DrawerEntry.ILLUST_BOOKMARKS,
            DrawerEntry.HISTORY,
            DrawerEntry.DOWNLOADS,
            DrawerEntry.SETTINGS,
        )

        /** 最多 8 个（默认 2 列共 4 行）。再多就挤掉下面的列表，「常用」也失去意义。 */
        const val MAX_QUICK = 8

        private const val KEY_QUICK = "quick"
        private const val KEY_ORDER = "order"
        private const val KEY_HIDDEN = "hidden"

        /** 认不出的 key（降级安装、已下线的入口）直接略过；整段坏掉时退回默认。 */
        fun decode(raw: String?): DrawerCustomization {
            if (raw.isNullOrBlank()) return DEFAULT
            return try {
                val json = JSONObject(raw)
                val savedOrder = json.optJSONObject(KEY_ORDER)
                DrawerCustomization(
                    quick = json.optJSONArray(KEY_QUICK)?.toEntries(),
                    order = DrawerSection.entries.mapNotNull { section ->
                        savedOrder?.optJSONArray(section.key)?.toEntries()
                            ?.filter { it.section == section }
                            ?.let { section to it }
                    }.toMap(),
                    hidden = json.optJSONArray(KEY_HIDDEN)?.toEntries().orEmpty().toSet(),
                ).normalized()
            } catch (e: JSONException) {
                Timber.w(e, "Drawer customization is corrupted, falling back to default")
                DEFAULT
            }
        }

        private fun Collection<DrawerEntry>.toJson(): JSONArray = JSONArray(map { it.key })

        private fun JSONArray.toEntries(): List<DrawerEntry> =
            (0 until length()).mapNotNull { DrawerEntry.fromKey(optString(it)) }.distinct()
    }
}

/** 只重排 [visible] 占着的那些槽位，其余元素原地不动。 */
private fun <T> List<T>.withVisibleOrder(visible: List<T>): List<T> {
    val present = toSet()
    val next = visible.filter { it in present }
    val slots = next.toSet()
    val iterator = next.iterator()
    return map { if (it in slots) iterator.next() else it }
}
