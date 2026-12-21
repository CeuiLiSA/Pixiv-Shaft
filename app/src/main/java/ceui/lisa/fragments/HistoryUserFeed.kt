package ceui.lisa.fragments

import android.content.Intent
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.CellHistoryUserBinding
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.Params
import ceui.loxia.User
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.feedRenderer

data class HistoryUserFeedItem(
    override val entity: HistoryRecord,
    val user: User?,
    val isSelectionMode: Boolean = false,
    val isSelected: Boolean = false,
    override val visitTime: Long = entity.viewedAt,
) : HistoryFeedItem

internal fun HistoryRecord.toUserFeedItem(): HistoryUserFeedItem {
    val user = runCatching { Shaft.sGson.fromJson(payload, User::class.java) }.getOrNull()
    return HistoryUserFeedItem(this, user)
}

// ── Renderer（原 HistoryUserViewHolder 的绑定逻辑）。FragmentHistoryUserList 扩展。──

fun FragmentHistoryUserList.historyUserRenderer(): FeedRenderer<HistoryUserFeedItem, CellHistoryUserBinding> =
    feedRenderer(
        inflate = CellHistoryUserBinding::inflate,
        create = { cell ->
            // 监听只挂一次,点击那一刻经 cell.item 取当下条目(框架约定:绑定零 lambda 分配)
            val binding = cell.binding
            binding.root.setOnClickListener { v ->
                val item = cell.itemOrNull ?: return@setOnClickListener
                if (item.isSelectionMode) {
                    toggleUserHistorySelect(item.entity)
                } else {
                    v.context.startActivity(Intent(v.context, UActivity::class.java).apply {
                        putExtra(Params.USER_ID, item.entity.targetId)
                    })
                }
            }
            binding.root.setOnLongClickListener {
                val item = cell.itemOrNull ?: return@setOnLongClickListener false
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                if (!item.isSelectionMode) confirmDeleteUserHistory(item.entity)
                true
            }
            binding.deleteItem.setOnClickListener {
                cell.itemOrNull?.let { item -> confirmDeleteUserHistory(item.entity) }
            }
        },
        recycle = { it.binding.userAvatar.recycleHistoryImage() },
        // 选择态变化只刷勾标与删除钮，不重跑头像 Glide。理由见 PAYLOAD_HISTORY_SELECTION。
        //
        // 本 tab 的 equals 是 data class 自动生成的（entity + user + 两个选择态），而 GeneralEntity
        // 与 User 参与的是各自的 equals；选择态回灌走 copy()，两个引用都原样带过来，因此这里按
        // 引用判「内容没变」比 equals 更严格 —— 严格的那一侧只会多回落全量绑定，不会漏刷。
        changePayload = { old, new ->
            if (old.entity === new.entity &&
                old.user === new.user &&
                (
                    old.visitTime != new.visitTime ||
                        old.isSelectionMode != new.isSelectionMode || old.isSelected != new.isSelected
                    )
            ) {
                PAYLOAD_HISTORY_SELECTION
            } else {
                null
            }
        },
        bindPayloads = { cell, payloads ->
            val item = cell.item
            HistorySelectBadge.bindSelectionPayload(
                payloads, cell.binding.selectCheck, cell.binding.deleteItem,
                item.isSelectionMode, item.isSelected,
            ).also { bound ->
                if (bound) cell.binding.visitTime.text = userTimeFormat.format(item.visitTime)
            }
        },
    ) { cell ->
        val binding = cell.binding
        val item = cell.item
        val entity = item.entity
        val context = binding.root.context

        val user = item.user
        binding.userName.text = user?.name ?: entity.name ?: context.getString(
            ceui.lisa.R.string.history_record_id,
            entity.targetId.toString(),
        )
        binding.visitTime.text = userTimeFormat.format(item.visitTime)
        val avatarUrl = user?.profile_image_urls?.medium ?: entity.thumbnailUrl
        binding.userAvatar.bindHistoryImage(avatarUrl?.let(GlideUtil::getUrl))

        HistorySelectBadge.bindSelection(
            binding.selectCheck, binding.deleteItem, item.isSelectionMode, item.isSelected,
        )
    }
