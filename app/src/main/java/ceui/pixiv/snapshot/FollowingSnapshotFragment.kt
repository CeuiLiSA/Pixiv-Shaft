package ceui.pixiv.snapshot

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.os.ConfigurationCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.databinding.FragmentFollowingSnapshotBinding
import ceui.lisa.utils.Common
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.services.appServices
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.BottomDividerDecoration
import ceui.pixiv.ui.library.LibraryFilterViews
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pillButton
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import timber.log.Timber
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

internal fun saveFollowingSnapshotFromMenu(
    fragment: Fragment,
    ownerUid: Long,
    bookmarkMirror: BookmarkMirrorService? = null,
) {
    val context = fragment.context ?: return
    val owner = fragment.viewLifecycleOwnerLiveData.value ?: return
    val mirror = bookmarkMirror ?: context.appServices().bookmarkMirror
    owner.lifecycleScope.launch {
        val message = try {
            if (mirror.saveFollowingSnapshot(ownerUid)) {
                R.string.snapshot_following_saved
            } else {
                R.string.snapshot_following_mirror_required
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.w(error, "保存关注快照失败")
            R.string.snapshot_following_save_failed
        }
        Common.showToast(context.getString(message))
    }
}

@AndroidEntryPoint
class FollowingSnapshotFragment : Fragment(R.layout.fragment_following_snapshot) {

    @Inject lateinit var bookmarkMirror: BookmarkMirrorService

    private val requestedId = MutableStateFlow<String?>(null)
    private val selecting = MutableStateFlow(false)
    private var summaries = emptyList<FollowingSnapshotSummary>()
    private var summaryOwnerUid = 0L
    private val selectedIds = LinkedHashSet<String>()
    private var selectionAdapter: FollowingSnapshotSelectionAdapter? = null
    internal var onSelectionCountChanged: ((Int) -> Unit)? = null
    private var privateSelected = false
    private var history = emptyHistory()
    private var activeDialog: WitDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null && savedInstanceState.getLong(STATE_OWNER) == SessionManager.loggedInUid) {
            requestedId.value = savedInstanceState.getString(STATE_ID)
                ?: savedInstanceState.getLong(STATE_TIME).takeIf { it > 0 }?.toString()
            privateSelected = savedInstanceState.getBoolean(STATE_PRIVATE)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentFollowingSnapshotBinding.bind(view)
        val context = view.context
        val ownerUid = MutableStateFlow(SessionManager.loggedInUid)
        val adapter = AuthorAdapter(::showAuthorCopyMenu)
        val followingList = binding.followingSnapshotList
        val selectionList = binding.followingSnapshotSelection
        val timeFormat = dateFormat()
        val selectionAdapter = FollowingSnapshotSelectionAdapter({ timeFormat.format(Date(it)) }, ::toggleSelection)
        this.selectionAdapter = selectionAdapter
        followingList.adapter = adapter
        selectionList.itemAnimator = null
        selectionList.adapter = selectionAdapter
        for (list in listOf(followingList, selectionList)) {
            list.layoutManager = LinearLayoutManager(context)
            list.addItemDecoration(BottomDividerDecoration(context, R.drawable.hairline_divider))
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            followingList.updatePadding(bottom = bottom)
            selectionList.updatePadding(bottom = bottom)
            insets
        }

        val dateButton = context.pillButton(
            "", primary = false, icon = R.drawable.ic_arrow_drop_down_20dp,
        ) { showTimeSelector() }
        val controls = binding.followingSnapshotControls
        controls.addView(dateButton, LinearLayout.LayoutParams(-2, -2))
        val source = context.label("", 13f, 500, context.color(R.color.v3_text_2)).apply {
            lineHeightRatio(1.3f)
        }
        controls.addView(source, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) })
        val shelfLabels = listOf(getString(R.string.public_like_user), getString(R.string.private_like_user))
        lateinit var shelves: LibraryFilterViews.ChoiceGroup

        fun render(resetScroll: Boolean) {
            binding.followingSnapshotLoading.isVisible = false
            val record = history.selected
            val snapshot = history.snapshot
            val shelfName = shelfLabels[if (privateSelected) 1 else 0]
            val authors = if (privateSelected) snapshot?.privateAuthors else snapshot?.publicAuthors
            followingList.isVisible = true
            selectionList.isVisible = false
            controls.isVisible = record != null
            if (record != null) {
                val mode = if (snapshot?.automatic == true) R.string.snapshot_auto_badge else R.string.snapshot_following_manual
                val date = timeFormat.format(Date(record.capturedAt))
                dateButton.text = if (snapshot != null) getString(R.string.snapshot_following_time_source, date, getString(mode)) else date
                dateButton.contentDescription = getString(R.string.snapshot_following_select_time) + " · " + dateButton.text
                source.text = record.sourceLabel(context)
            }
            shelves.select(if (privateSelected) 1 else 0)
            val message = when {
                ownerUid.value <= 0 -> getString(R.string.snapshot_following_sign_in)
                record == null -> getString(R.string.snapshot_following_no_history)
                snapshot == null -> getString(R.string.snapshot_following_read_failed)
                authors == null -> getString(R.string.snapshot_following_unavailable, shelfName)
                authors.isEmpty() -> getString(R.string.snapshot_following_empty_list, shelfName)
                else -> null
            }
            binding.followingSnapshotEmpty.text = message
            binding.followingSnapshotEmpty.isVisible = message != null
            adapter.submitList(authors.orEmpty()) {
                if (resetScroll) followingList.scrollToPosition(0)
            }
        }

        shelves = LibraryFilterViews(context).connectedGroup(shelfLabels, keepSegmentShape = true) { selected ->
            if (privateSelected != (selected == 1)) {
                privateSelected = selected == 1
                render(resetScroll = true)
            }
        }
        controls.addView(shelves.view, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = context.dp(4)
        })

        SessionManager.loggedInAccount.observe(viewLifecycleOwner) {
            val uid = SessionManager.loggedInUid
            if (ownerUid.value != uid) {
                activeDialog?.dismiss()
                activeDialog = null
                requestedId.value = null
                privateSelected = false
                history = emptyHistory()
                summaries = emptyList()
                summaryOwnerUid = 0L
                selectedIds.clear()
                updateSelection()
                ownerUid.value = uid
                if (!selecting.value) render(resetScroll = true)
                binding.followingSnapshotLoading.isVisible = uid > 0
                binding.followingSnapshotEmpty.isVisible = uid <= 0
            }
        }

        val mirror = bookmarkMirror
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(ownerUid, requestedId, selecting, mirror.followingSnapshotChanges) { owner, id, selectionMode, _ ->
                    Triple(owner, id, selectionMode)
                }.collectLatest { (owner, id, selectionMode) ->
                    if (selectionMode) {
                        controls.isVisible = false
                        followingList.isVisible = false
                        selectionList.isVisible = summaries.isNotEmpty()
                        if (summaries.isEmpty()) {
                            binding.followingSnapshotLoading.isVisible = true
                            binding.followingSnapshotEmpty.isVisible = false
                        }
                        val loaded = mirror.followingSnapshotSummaries(owner)
                        if (owner != SessionManager.loggedInUid) return@collectLatest
                        summaries = loaded
                        summaryOwnerUid = owner
                        selectedIds.retainAll(loaded.mapTo(HashSet()) { it.record.id })
                        updateSelection()
                        selectionList.isVisible = loaded.isNotEmpty()
                        binding.followingSnapshotLoading.isVisible = false
                        binding.followingSnapshotEmpty.setText(
                            if (owner > 0) R.string.snapshot_following_no_history else R.string.snapshot_following_sign_in,
                        )
                        binding.followingSnapshotEmpty.isVisible = loaded.isEmpty()
                    } else {
                        val next = mirror.followingSnapshotHistory(owner, id)
                        if (owner != SessionManager.loggedInUid) return@collectLatest
                        val resetScroll = history.selected != null && history.selected?.id != next.selected?.id
                        history = next
                        render(resetScroll)
                        if (id != null && next.selected?.id != id) requestedId.value = null
                    }
                }
            }
        }
    }

    internal fun enterSelectionMode(): Boolean {
        if (history.records.isEmpty()) return false
        selecting.value = true
        return true
    }

    internal fun exitSelectionMode() {
        selecting.value = false
        summaries = emptyList()
        summaryOwnerUid = 0L
        selectedIds.clear()
        updateSelection()
    }

    internal fun selectedRecords(): List<FollowingSnapshotRecord> =
        if (summaryOwnerUid == SessionManager.loggedInUid) {
            summaries.map { it.record }.filter { it.id in selectedIds }
        } else {
            emptyList()
        }

    internal fun selectedCount(): Int = selectedIds.size

    internal fun isAllSelected(): Boolean = summaries.isNotEmpty() && selectedIds.size == summaries.size

    internal fun toggleSelectAll() {
        if (isAllSelected()) selectedIds.clear()
        else summaries.mapTo(selectedIds) { it.record.id }
        updateSelection()
    }

    private fun toggleSelection(id: String) {
        if (summaries.none { it.record.id == id }) return
        if (!selectedIds.add(id)) selectedIds.remove(id)
        updateSelection()
    }

    private fun updateSelection() {
        // 清空时同步卸掉旧列表，重新进入选择态时直接提交第一份数据。
        selectionAdapter?.submitList(summaries.takeIf { it.isNotEmpty() }?.map {
            FollowingSnapshotSelectionAdapter.Item(it, it.record.id in selectedIds)
        })
        onSelectionCountChanged?.invoke(selectedIds.size)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_OWNER, SessionManager.loggedInUid)
        outState.putString(STATE_ID, requestedId.value)
        outState.putBoolean(STATE_PRIVATE, privateSelected)
    }

    override fun onDestroyView() {
        activeDialog?.dismiss()
        activeDialog = null
        history = emptyHistory()
        selectionAdapter = null
        onSelectionCountChanged = null
        exitSelectionMode()
        super.onDestroyView()
    }

    private fun showTimeSelector() {
        val records = history.records
        if (records.isEmpty()) return
        val context = requireContext()
        val format = dateFormat()
        val dates = records.map {
            getString(R.string.snapshot_following_time_source, format.format(Date(it.capturedAt)), it.sourceLabel(context))
        }.toTypedArray()
        activeDialog = WitDialog.CheckableDialogBuilder(context)
            .setTitle(R.string.snapshot_following_select_time)
            .setCheckedIndex(history.selected?.let(records::indexOf) ?: -1)
            .addItems(dates) { dialog, index ->
                requestedId.value = records[index].id
                dialog.dismiss()
            }
            .show()
    }

    private fun showAuthorCopyMenu(author: FollowingSnapshotAuthor) {
        val context = context ?: return
        val menu = WitDialog.MenuDialogBuilder(context).setTitle(
            author.name.ifBlank { context.getString(R.string.snapshot_following_author_id, author.id) }
        )

        fun addCopyItem(label: Int, value: String) {
            menu.addItem(context.getString(label)) { dialog, _ ->
                dialog.dismiss()
                Common.copy(context, value)
            }
        }

        if (author.name.isNotBlank()) addCopyItem(R.string.snapshot_following_copy_name, author.name)
        val account = normalizeAccount(author.account)
        if (account.isNotBlank()) addCopyItem(R.string.snapshot_following_copy_account, "@$account")
        addCopyItem(R.string.snapshot_following_copy_id, author.id.toString())
        activeDialog = menu.show()
    }

    private fun dateFormat(): DateFormat =
        DateFormat.getDateTimeInstance(
            DateFormat.SHORT,
            DateFormat.MEDIUM,
            ConfigurationCompat.getLocales(resources.configuration)[0] ?: Locale.getDefault(),
        )

    private class AuthorHolder(
        root: LinearLayout,
        val name: TextView,
        val accountAndId: TextView,
    ) : RecyclerView.ViewHolder(root)

    private class AuthorAdapter(
        private val onAuthorLongClick: (FollowingSnapshotAuthor) -> Unit,
    ) : ListAdapter<FollowingSnapshotAuthor, AuthorHolder>(
        object : DiffUtil.ItemCallback<FollowingSnapshotAuthor>() {
            override fun areItemsTheSame(old: FollowingSnapshotAuthor, new: FollowingSnapshotAuthor): Boolean =
                old.id == new.id

            override fun areContentsTheSame(old: FollowingSnapshotAuthor, new: FollowingSnapshotAuthor): Boolean =
                old == new
        },
    ) {
        init {
            stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AuthorHolder {
            val context = parent.context
            val name = context.label("", 16f, 600).apply { lineHeightRatio(1.25f) }
            val accountAndId = context.label("", 13f, 400, context.color(R.color.v3_text_2))
                .apply { lineHeightRatio(1.3f) }
            val root = LinearLayout(context).apply {
                layoutParams = RecyclerView.LayoutParams(-1, -2)
                orientation = LinearLayout.VERTICAL
                minimumHeight = context.dp(48)
                setPaddingRelative(0, context.dp(12), 0, context.dp(12))
                ViewCompat.setScreenReaderFocusable(this, true)
                addView(name)
                addView(accountAndId, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) })
            }
            return AuthorHolder(root, name, accountAndId)
        }

        override fun onBindViewHolder(holder: AuthorHolder, position: Int) {
            val author = getItem(position)
            val context = holder.itemView.context
            val id = context.getString(R.string.snapshot_following_author_id, author.id)
            val account = normalizeAccount(author.account)
            holder.name.text = author.name
            holder.name.isVisible = author.name.isNotBlank()
            holder.accountAndId.text = if (account.isBlank()) id else {
                context.getString(R.string.snapshot_following_author_account, account, id)
            }
            holder.itemView.setOnLongClickListener {
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                onAuthorLongClick(author)
                true
            }
        }
    }

    companion object {
        private const val STATE_OWNER = "followingSnapshotOwner"
        private const val STATE_TIME = "followingSnapshotTime"
        private const val STATE_ID = "followingSnapshotId"
        private const val STATE_PRIVATE = "followingSnapshotPrivate"

        private fun emptyHistory() = FollowingSnapshotHistory(emptyList(), null, null)

        private fun normalizeAccount(raw: String?): String = raw.orEmpty().trim().trimStart('@')
    }
}
