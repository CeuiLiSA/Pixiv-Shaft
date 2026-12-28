package ceui.pixiv.ui.navigation.drawer

/** 入口右上 / 行尾的小标。未读数优先于「NEW」。 */
internal sealed interface DrawerBadge {
    data object New : DrawerBadge
    data class Unread(val count: Int) : DrawerBadge
}

/**
 * 侧边栏列表的一个条目。[id] 相同即视为同一个条目：行在分组与「已隐藏」之间搬家时 id 不变，
 * 列表动画因此是「滑过去」，用户看得见它去了哪里。
 */
internal sealed interface DrawerItem {
    val id: String

    data class QuickHeader(val editing: Boolean, val pinned: Int) : DrawerItem {
        override val id get() = "quick"
    }

    data class Tile(val entry: DrawerEntry, val editing: Boolean, val badge: DrawerBadge?) : DrawerItem {
        override val id get() = "tile:${entry.key}"
    }

    data object QuickEmpty : DrawerItem {
        override val id get() = "quick_empty"
    }

    data class SectionHeader(val section: DrawerSection) : DrawerItem {
        override val id get() = "section:${section.key}"
    }

    data class HiddenHeader(val count: Int) : DrawerItem {
        override val id get() = "hidden"
    }

    data object HiddenEmpty : DrawerItem {
        override val id get() = "hidden_empty"
    }

    data class Row(
        val entry: DrawerEntry,
        val index: Int,
        val total: Int,
        val editing: Boolean,
        val hidden: Boolean,
        val badge: DrawerBadge?,
    ) : DrawerItem {
        override val id get() = "row:${entry.key}"
    }

    data object Reset : DrawerItem {
        override val id get() = "reset"
    }

    /** 常用区清空后头部的「自定义」随之消失，由列表末尾这一条兜住入口。 */
    data object Customize : DrawerItem {
        override val id get() = "customize"
    }
}

internal fun DrawerMenuUiState.toItems(): List<DrawerItem> = buildList {
    if (editing || layout.quick.isNotEmpty()) {
        add(DrawerItem.QuickHeader(editing, layout.quick.size))
        layout.quick.forEach { add(DrawerItem.Tile(it, editing, badgeOf(it))) }
        if (layout.quick.isEmpty()) add(DrawerItem.QuickEmpty)
    }
    layout.sections.forEach { section ->
        add(DrawerItem.SectionHeader(section.section))
        section.entries.forEachIndexed { index, entry ->
            add(DrawerItem.Row(entry, index, section.entries.size, editing, hidden = false, badgeOf(entry)))
        }
    }
    if (editing) {
        add(DrawerItem.HiddenHeader(layout.hidden.size))
        layout.hidden.forEachIndexed { index, entry ->
            add(DrawerItem.Row(entry, index, layout.hidden.size, editing = true, hidden = true, badge = null))
        }
        if (layout.hidden.isEmpty()) add(DrawerItem.HiddenEmpty)
        if (customized) add(DrawerItem.Reset)
    } else if (layout.quick.isEmpty()) {
        add(DrawerItem.Customize)
    }
}

/** 编辑态不带小标：行尾要让给固定与拖动手柄，未读数在整理入口时也没有意义。 */
private fun DrawerMenuUiState.badgeOf(entry: DrawerEntry): DrawerBadge? = when {
    editing -> null
    entry == DrawerEntry.NOTIFICATIONS && unreadCount > 0 -> DrawerBadge.Unread(unreadCount)
    entry.isNew -> DrawerBadge.New
    else -> null
}
