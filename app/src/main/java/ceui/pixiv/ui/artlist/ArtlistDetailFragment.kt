package ceui.pixiv.ui.artlist

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.utils.Common
import ceui.pixiv.api.model.Illust
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.IllustFeedFragment
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.IllustMuteStore
import android.view.MenuItem
import ceui.lisa.BuildConfig
import ceui.lisa.activities.UActivity
import ceui.lisa.utils.Params
import ceui.pixiv.community.CommunityCenter
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.v3.setupV3Toolbar
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class ArtlistDetailFragment : IllustFeedFragment(R.layout.fragment_artlist_detail) {
    @Inject lateinit var communityCenter: CommunityCenter

    private val model: ArtlistModel by viewModels()
    override val feedViewModel by feedViewModels<String>(autoLoad = false) { model.works }
    private var boundContentState: Pair<Boolean, Boolean>? = null
    private var followBusy = false
    private var ownerSummaryFetchedKey: Pair<Long, Long>? = null
    private val currentList: Artlist? get() = feedViewModel.uiState.value.items.filterIsInstance<ArtlistHeaderItem>().firstOrNull()?.list
    // Public previews must not replace the current viewer's bookmark/follow state or full detail.
    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    override fun onCreateRenderers() = listOf(feedRenderer<ArtlistHeaderItem, ArtlistViewBinding>(
        inflate = { inflater, _, _ -> ArtlistViewBinding(ArtlistCardView(inflater.context, header = true)) },
        fullSpan = true,
        recycle = { it.binding.root.recycle() },
    ) { cell ->
        val list = cell.item.list
        val card = cell.binding.root
        val viewerUid = SessionManager.loggedInUid
        val canFollowOwner = !BuildConfig.IS_LITE && viewerUid > 0L && list.uid > 0L && list.uid != viewerUid
        val ownerSummaryKey = viewerUid to list.uid
        if (canFollowOwner && ownerSummaryFetchedKey != ownerSummaryKey) {
            ownerSummaryFetchedKey = ownerSummaryKey
            viewLifecycleOwner.lifecycleScope.launch {
                val summary = communityCenter.loadUserCommunity(list.uid)
                if (summary != null) {
                    if (isAdded) rebindHeader()
                } else if (ownerSummaryFetchedKey == ownerSummaryKey) {
                    ownerSummaryFetchedKey = null
                }
            }
        }
        val followingOwner = if (canFollowOwner) {
            communityCenter.isFollowingCached(list.uid) ?: false
        } else null
        card.bind(
            item = list,
            onOwnerClick = {
                startActivity(
                    Intent(requireContext(), UActivity::class.java)
                        .putExtra(Params.USER_ID, list.uid),
                )
            },
            followingOwner = followingOwner,
            followBusy = followBusy,
            onFollowOwnerClick = if (canFollowOwner) {
                { toggleFollowOwner(list.uid, followingOwner == true) }
            } else null,
        )
        val content = contentState(feedViewModel.uiState.value)
        boundContentState = content
        val (hasWorks, empty) = content
        if (hasWorks) card.action(getString(R.string.artlist_browse), true) {
            currentIllustItems().firstOrNull()?.let(::openDetail)
        }
        if (list.uid == SessionManager.loggedInUid) {
            card.action(getString(R.string.artlist_edit)) { ArtlistNavigation.edit(requireContext(), list.id) }
        } else {
            card.action(getString(if (list.saved) R.string.artlist_collected else R.string.artlist_collect), !hasWorks) {
                model.mutate { uid -> ArtlistRepository.save(uid, list.id, !list.saved); null }
            }
        }
        if (empty) card.empty(getString(if (list.workCount == 0) R.string.artlist_works_empty else R.string.artlist_filtered_empty))
    }, feedRenderer<ArtlistRelatedItem, ArtlistRelatedBinding>(
        inflate = ArtlistRelatedBinding::inflate,
        fullSpan = true,
    ) { cell ->
        cell.binding.root.bind(cell.item.lists)
    }) + super.onCreateRenderers()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val toolbar = setupV3Toolbar(view, getString(R.string.artlist_title), feedBinding.feedListView)
        val moreItem = toolbar.menu.add(0, R.id.action_more, 100, R.string.more_actions)
        moreItem.setIcon(ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert)
        moreItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        val onBar = ceui.pixiv.ui.common.ToolbarThemeColors.foreground(requireContext())
        moreItem.icon = moreItem.icon?.mutate()?.also { it.setTint(onBar) }

        toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_more) {
                val anchor = toolbar.findViewById<View>(R.id.action_more) ?: toolbar
                more(anchor)
                true
            } else {
                false
            }
        }
        feedBinding.feedListView.itemAnimator = null
        IllustMuteStore.revisionLive.observe(viewLifecycleOwner) { rebindHeader() }
        SessionManager.loggedInAccount.observe(viewLifecycleOwner) {
            if (model.accountChanged()) {
                ownerSummaryFetchedKey = null
                feedViewModel.mutateItems { emptyList() }
                feedViewModel.refresh()
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.notice.collect { notice ->
                    notice ?: return@collect
                    model.consumeNotice(); notice.message?.let(Common::showToast)
                    if (notice.finish) requireActivity().finish()
                } }
                launch { ArtlistRepository.revision.collect { revision ->
                    if (model.consumeRevisionChange(revision)) feedViewModel.refresh()
                } }
                launch { communityCenter.followStates.collect {
                    if (currentList != null) rebindHeader()
                } }
            }
        }
    }

    private fun toggleFollowOwner(ownerUid: Long, currentlyFollowing: Boolean) {
        if (followBusy || ownerUid <= 0L) return
        followBusy = true
        rebindHeader()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                communityCenter.setCommunityFollow(ownerUid, !currentlyFollowing)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isAdded) Common.showToast(getString(R.string.community_follow_failed))
            } finally {
                followBusy = false
                if (isAdded) rebindHeader()
            }
        }
    }

    private fun contentState(state: FeedUiState): Pair<Boolean, Boolean> {
        val hasWorks = state.visibleItems.any { it is IllustFeedItem }
        return hasWorks to (!hasWorks && state.reachedEnd)
    }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        // Appended pages may all be filtered out. Derive the header from the whole feed,
        // including its terminal state, instead of freezing the first page's empty flag.
        if (boundContentState != contentState(state)) rebindHeader()
    }

    private fun rebindHeader() {
        val adapter = feedAdapter ?: return
        val position = adapter.currentList.indexOfFirst { it is ArtlistHeaderItem }
        if (position >= 0) adapter.notifyItemChanged(position)
    }

    override fun onDestroyView() {
        boundContentState = null
        ownerSummaryFetchedKey = null
        super.onDestroyView()
    }

    private fun share() {
        val list = currentList ?: return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, getString(R.string.artlist_share_text, list.name, "https://pixshaft.com/artlists/${list.id}"))
        }, getString(R.string.artlist_share)))
    }

    private fun more(anchor: View) {
        val list = currentList ?: return
        val barBg = ceui.pixiv.ui.common.ToolbarThemeColors.background(requireContext())
        WitLiquidGlassMenu.show(anchor) {
            borderless = true
            startPlatterColor = barBg
            anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert
            item(getString(R.string.artlist_share), R.drawable.ic_share_black_24dp) { share() }
            item(getString(R.string.artlist_more_add), R.drawable.ic_add_black_24dp) {
                startActivity(Intent(requireContext(), TemplateActivity::class.java)
                    .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.SEARCH.key))
            }
            if (list.uid == SessionManager.loggedInUid) {
                item(getString(R.string.artlist_edit), R.drawable.ic_collections_black_24dp) { ArtlistNavigation.edit(requireContext(), list.id) }
                item(getString(R.string.artlist_delete), R.drawable.ic_delete_black_24dp) {
                    confirm(getString(R.string.artlist_delete), getString(R.string.artlist_delete_confirm, list.name)) {
                        model.mutate(finish = true) { uid -> ArtlistRepository.delete(uid, list.id); null }
                    }
                }
            }
        }
    }

    internal fun canEdit(): Boolean = currentList?.uid == SessionManager.loggedInUid
    internal fun setCover(illust: Illust) { model.mutate { uid ->
        ArtlistRepository.edit(uid, model.listId, ArtlistEdit(coverId = illust.id)); null
    } }
    internal fun remove(illust: Illust) {
        confirm(getString(R.string.artlist_remove), getString(R.string.artlist_remove_confirm, illust.title.orEmpty())) {
            model.mutate { uid -> ArtlistRepository.remove(uid, model.listId, illust.id); null }
        }
    }
    private fun confirm(title: String, message: String, action: () -> Unit) {
        WitDialog.MessageDialogBuilder(requireContext()).setTitle(title).setMessage(message)
            .addAction(R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .addAction(0, title, WitDialogAction.ACTION_PROP_NEGATIVE) { dialog, _ -> dialog.dismiss(); action() }.show()
    }
}
