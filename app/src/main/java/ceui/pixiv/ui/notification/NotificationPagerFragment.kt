package ceui.pixiv.ui.notification

import android.os.Bundle
import android.view.MenuItem
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentPagerAdapter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewpager.widget.ViewPager
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.databinding.ViewpagerWithTablayoutBinding
import ceui.pixiv.community.CommunityCenter
import ceui.pixiv.ui.common.viewBinding
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 通知中心宿主页：
 * - 非 Lite 渠道展示 3 个 Tab：「互动」（社区互动通知，含未读数与一键全部已读）·「Pixiv」（官方通知）·「公告」；
 * - Lite 渠道保持「通知」·「公告」2 个 Tab。
 */
@AndroidEntryPoint
class NotificationPagerFragment : Fragment(R.layout.viewpager_with_tablayout) {

    @Inject lateinit var communityCenter: CommunityCenter

    private val binding by viewBinding(ViewpagerWithTablayoutBinding::bind)

    private var markAllReadItem: MenuItem? = null
    private var communityFragment: CommunityNotificationFragment? = null
    private var hasCommunityTab = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.toolbar.title = " "
        binding.toolbarTitle.text = getString(R.string.notifications_and_info)
        binding.toolbar.setNavigationOnClickListener { activity?.finish() }

        hasCommunityTab = !BuildConfig.IS_LITE

        val tabs: List<Pair<String, () -> Fragment>> = if (hasCommunityTab) {
            listOf(
                getString(R.string.community_notif_tab_title) to {
                    CommunityNotificationFragment().also { communityFragment = it }
                },
                getString(R.string.tab_notifications) to ::NotificationListFragment,
                getString(R.string.tab_info) to ::InfoLatestFragment,
            )
        } else {
            listOf(
                getString(R.string.tab_notifications) to ::NotificationListFragment,
                getString(R.string.tab_info) to ::InfoLatestFragment,
            )
        }

        binding.viewPager.adapter = object : FragmentPagerAdapter(
            childFragmentManager,
            BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT,
        ) {
            override fun getItem(position: Int): Fragment = tabs[position].second()
            override fun getCount(): Int = tabs.size
            override fun getPageTitle(position: Int): CharSequence = tabs[position].first
        }
        binding.tabLayout.setupWithViewPager(binding.viewPager)

        if (hasCommunityTab) {
            markAllReadItem = binding.toolbar.menu.add(0, MENU_MARK_ALL_READ, 100, R.string.community_notif_mark_all_read).apply {
                setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                isVisible = false
            }
            binding.toolbar.setOnMenuItemClickListener { item ->
                if (item.itemId == MENU_MARK_ALL_READ) {
                    val frag = childFragmentManager.fragments
                        .filterIsInstance<CommunityNotificationFragment>()
                        .firstOrNull() ?: communityFragment
                    frag?.markAllRead()
                    true
                } else {
                    false
                }
            }

            if (savedInstanceState == null) {
                val requested = arguments?.getInt(EXTRA_INITIAL_TAB, -1) ?: -1
                val initial = when {
                    requested in tabs.indices -> requested
                    communityCenter.unread.value.unreadCount > 0 -> TAB_COMMUNITY
                    else -> TAB_COMMUNITY
                }
                binding.viewPager.setCurrentItem(initial, false)
            }

            binding.viewPager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
                override fun onPageSelected(position: Int) {
                    syncMarkAllReadVisibility(communityCenter.unread.value.unreadCount)
                }
            })

            viewLifecycleOwner.lifecycleScope.launch {
                viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    launch {
                        communityCenter.unread.collect { summary ->
                            val base = getString(R.string.community_notif_tab_title)
                            val count = summary.unreadCount
                            val label = if (count > 0) {
                                "$base · ${if (count > 99) "99+" else count}"
                            } else {
                                base
                            }
                            binding.tabLayout.getTabAt(TAB_COMMUNITY)?.text = label
                            syncMarkAllReadVisibility(count)
                        }
                    }
                    launch {
                        communityCenter.refreshUnread(force = false)
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        markAllReadItem = null
        communityFragment = null
        super.onDestroyView()
    }

    private fun syncMarkAllReadVisibility(unreadCount: Int) {
        markAllReadItem?.isVisible =
            hasCommunityTab && binding.viewPager.currentItem == TAB_COMMUNITY && unreadCount > 0
    }

    companion object {
        const val EXTRA_INITIAL_TAB = "notification_initial_tab"
        const val TAB_COMMUNITY = 0
        const val TAB_PIXIV = 1
        const val TAB_INFO = 2
        private const val MENU_MARK_ALL_READ = 10042
    }
}
