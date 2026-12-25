package ceui.pixiv.ui.navigation.drawer

import androidx.annotation.IdRes
import androidx.annotation.StringRes
import ceui.lisa.R

/** 侧边栏分组。[key] 会随用户的自定义排序落盘，只增不改。 */
enum class DrawerSection(val key: String, @StringRes val titleRes: Int) {
    MINE("mine", R.string.drawer_section_mine),
    USAGE("usage", R.string.drawer_section_usage),
    RECORDS("records", R.string.drawer_section_records),
    OTHERS("others", R.string.the_others),
    EXPERIMENTAL("experimental", R.string.experimental_section),
    CONTACT("contact", R.string.drawer_section_contact_developer),
}

/**
 * 侧边栏全部入口，声明顺序就是默认顺序。
 *
 * [key] 是持久化契约（用户隐藏 / 固定 / 排序的记录都靠它），改名等于丢掉老用户的自定义；
 * [actionId] 交给 `MainActivity.handleDrawerAction` 分发，图标由 `DrawerIconCatalog` 按它取。
 * 渠道与账号门控不写在这里，见 [DrawerGates]。
 */
enum class DrawerEntry(
    val key: String,
    val section: DrawerSection,
    @IdRes val actionId: Int,
    @StringRes val titleRes: Int,
    val isNew: Boolean = false,
) {
    PUBLISH_ILLUST("publish_illust", DrawerSection.MINE, R.id.nav_publish_illust, R.string.publish_illust_entry, isNew = true),
    ILLUST_BOOKMARKS("illust_bookmarks", DrawerSection.MINE, R.id.illust_star, R.string.string_319),
    NOVEL_BOOKMARKS("novel_bookmarks", DrawerSection.MINE, R.id.novel_star, R.string.string_320),
    WATCH_LATER("watch_later", DrawerSection.MINE, R.id.watch_later, R.string.watch_later),
    ARTLISTS("artlists", DrawerSection.MINE, R.id.nav_artlists, R.string.artlist_mine_title),
    FOLDERS("folders", DrawerSection.MINE, R.id.nav_folders, R.string.folders_title),
    PINNED_CONTENT("pinned_content", DrawerSection.MINE, R.id.nav_pinned_tags, R.string.pinned_content),
    FEATURE_LIST("feature_list", DrawerSection.MINE, R.id.nav_feature, R.string.string_248),
    WATCHLIST("watchlist", DrawerSection.MINE, R.id.watchlist, R.string.watchlist),
    NOVEL_MARKERS("novel_markers", DrawerSection.MINE, R.id.novel_markers, R.string.core_string_novel_marker),
    FOLLOWING("following", DrawerSection.MINE, R.id.follow_user, R.string.string_321),
    FANS("fans", DrawerSection.MINE, R.id.nav_fans, R.string.string_322),
    COMMUNITY_FOLLOWS("community_follows", DrawerSection.MINE, R.id.nav_community_follows, R.string.community_follows_entry),

    USAGE("usage", DrawerSection.USAGE, R.id.nav_nana7mi_usage, R.string.nana7mi_usage_title, isNew = true),
    LOGIN_INVITE("login_invite", DrawerSection.USAGE, R.id.nav_login_invite, R.string.my_invite_title, isNew = true),
    REFERRAL("referral", DrawerSection.USAGE, R.id.nav_referral_plan, R.string.referral_entry, isNew = true),

    HISTORY("history", DrawerSection.RECORDS, R.id.nav_slideshow, R.string.view_history),
    DOWNLOADS("downloads", DrawerSection.RECORDS, R.id.nav_gallery, R.string.download_manager),
    SNAPSHOTS("snapshots", DrawerSection.RECORDS, R.id.nav_snapshot, R.string.snapshot_manager_title),
    NOTIFICATIONS("notifications", DrawerSection.RECORDS, R.id.nav_notifications, R.string.notifications_and_info),
    MUTED("muted", DrawerSection.RECORDS, R.id.muted_list, R.string.muted_history),
    EVENT_HISTORY("event_history", DrawerSection.RECORDS, R.id.nav_event_history, R.string.event_history),

    SETTINGS("settings", DrawerSection.OTHERS, R.id.nav_manage, R.string.app_settings),
    QR_LOGIN("qr_login", DrawerSection.OTHERS, R.id.nav_qr_login, R.string.qr_login_entry),
    AI_UPSCALE("ai_upscale", DrawerSection.OTHERS, R.id.nav_ai_upscale, R.string.string_ai_upscale_standalone),
    LOCAL_MANGA_TRANSLATE("local_manga_translate", DrawerSection.OTHERS, R.id.nav_local_manga_translate, R.string.local_manga_translate_entry),
    REVERSE_SEARCH("reverse_search", DrawerSection.OTHERS, R.id.nav_reverse, R.string.search_image_origin),
    ABOUT("about", DrawerSection.OTHERS, R.id.nav_share, R.string.about_app),

    DISCOVERY("discovery", DrawerSection.EXPERIMENTAL, R.id.nav_discovery, R.string.string_discovery),
    LOCAL_NOVEL("local_novel", DrawerSection.EXPERIMENTAL, R.id.nav_local_novel, R.string.local_novel_entry),
    NETWORK_TEST("network_test", DrawerSection.EXPERIMENTAL, R.id.nav_network_test, R.string.nav_network_test_entry),
    LIQUID_GLASS_DEBUG("liquid_glass_debug", DrawerSection.EXPERIMENTAL, R.id.nav_liquid_glass_debug, R.string.nav_liquid_glass_debug),

    DEVELOPER_FEEDBACK("developer_feedback", DrawerSection.CONTACT, R.id.nav_developer_feedback, R.string.drawer_developer_feedback),
    ;

    companion object {
        private val byKey: Map<String, DrawerEntry> = entries.associateBy { it.key }

        fun fromKey(key: String): DrawerEntry? = byKey[key]

        fun defaultsOf(section: DrawerSection): List<DrawerEntry> = entries.filter { it.section == section }
    }
}
