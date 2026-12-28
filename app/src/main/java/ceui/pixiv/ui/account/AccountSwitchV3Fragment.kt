package ceui.pixiv.ui.account

import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.database.AppDatabase
import ceui.lisa.databinding.FragmentAccountSwitchV3Binding
import ceui.lisa.databinding.ItemAccountSwitchRowV3Binding
import ceui.lisa.fragments.SettingsCatalog
import ceui.pixiv.api.model.AccountResponse
import ceui.loxia.User
import ceui.lisa.utils.Common
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.Local
import ceui.lisa.utils.Params
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.login.PendingLoginInviteStore
import ceui.pixiv.ui.common.getHumanReadableMessage
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.utils.setOnClick
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import com.bumptech.glide.Glide
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import ceui.lisa.BuildConfig
import ceui.pixiv.session.WebSessionManager
import ceui.pixiv.ui.web.clearPixivCookiesAndSiteData
import ceui.pixiv.witstudio.theme.WitRowStyle
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.ui.navigation.TemplateRoute
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Job

/**
 * 账号管理（V3 / MD3-Expressive），替代 legacy `ceui.lisa.fragments.FragmentLocalUsers`。
 * 承载在 [TemplateActivity]（"账号管理"），从「设置 · 账号 → 账号管理」进入。
 *
 * 页面就三件事：**切号**、**添加账号**、**把多余的那个删掉**。所以版式按重要性铺开——
 * 当前账号做成 hero 卡（大头像 + 名字 + 当前使用中 / Premium 徽章 + 邮箱 + 登录时间），
 * 其他账号是一组 MD3-E 分段行（点行即切），最后一张独行是「添加账号」。legacy 版把所有账号
 * 平铺成同一种带分割线的行、当前账号只多一个绿勾，扫一眼分不出「我现在是谁」，
 * 这是这次重做要解决的第一个问题。
 *
 * 第二个问题是**藏起来的操作**：legacy 的「导出登录信息」是行尾一个没有任何文字说明的箭头
 * 图标，「复制账号名」则藏在长按里。现在统一收进行尾 ⋮ 弹出的 [AccountActionsSheet]，
 * 每条都带文案和图标。
 *
 * 第三个问题是**删不掉**：legacy 想清掉一个多余账号，得先切过去（整个 app 重启一次）再进
 * 设置里退出登录。现在「其他账号」的行尾直接给一个垃圾桶，弹一次确认就把本机这一份连凭证带
 * 收藏镜像、首屏快照、私有配置一起清掉（见 [AccountDataPurge]）。当前账号的 hero 卡**没有**
 * 这个入口 —— 删自己得先退出登录，那是另一条链路。
 *
 * 视觉与设置页同源：行背景走 [WitRowStyle.rowBackground] 并交给
 * [SettingsCatalog.applyThemedRowBg] 染主题色底 + hairline；hero 卡底 / 分节标签 / 徽章
 * 由 [V3Palette] 按当前主题色算，日夜自适配。
 *
 * 行为一律与 legacy 对齐（切号 = [Local.saveUser] + [Common.restart]，导出 JSON 前塞
 * [Params.USER_KEY] 以便登录页识别），本次只重做视觉与信息层级，不动账号数据。
 */
@AndroidEntryPoint
class AccountSwitchV3Fragment : Fragment(R.layout.fragment_account_switch_v3) {

    @Inject
    lateinit var transitionBridge: AccountSwitchTransitionBridge

    private val binding by viewBinding(FragmentAccountSwitchV3Binding::bind)

    private val avatarGlide by lazy { Glide.with(this) }

    private lateinit var palette: V3Palette

    /** 一个本地账号：DB 里存的登录态 JSON + 它的入库（= 登录 / 导入）时间。 */
    private class LocalAccount(val model: AccountResponse, val user: User, val loginTime: Long)

    /** 已渲染出来的账号，按 uid 索引 —— [AccountActionsSheet] 的回调只带 uid 回来。 */
    private val accountsByUid = mutableMapOf<Long, LocalAccount>()

    /** 已渲染出的「其他账号」头像视图索引，供点击行或 bottom sheet 切号时精准定位 Shader 震源。 */
    private val rowAvatarViewsByUid = mutableMapOf<Long, View>()

    /** 最近一次渲染出来的当前账号；会话刷新时拿它重画 hero 卡（见 [observeSession]）。 */
    private var renderedCurrent: LocalAccount? = null

    private var webCheckJob: Job? = null

    private var isSwitchingAccount: Boolean = false
    private var departureController: AccountSwitchDepartureController? = null

    /** 仅在切号 Shader 播放的 ~560ms 内开启，阻止半途按返回打断切换；平时保持关闭以免影响预测性返回。 */
    private val switchingBackGuard = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = Unit
    }

    /** 重试时取当前账号，避免监听器携带上一轮检测的 uid / Cookie。 */
    private val retryWebCheck = View.OnClickListener {
        renderedCurrent?.let { bindWebLoginBadge(it.user.id) }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        palette = V3Palette.from(requireContext())
        binding.toolbar.setNavigationOnClickListener { requireActivity().finish() }
        binding.actionQrLogin.setOnClick {
            startActivity(Intent(requireContext(), TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.QR_LOGIN.key)
            })
        }
        applyInsets()
        applyTheme()
        binding.addAccountRow.setOnClick { openLoginPage() }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, switchingBackGuard)
        listenSheetResult()
        observeSession()
        loadAccounts()
    }

    /**
     * 会话里的「自己」一变就重画 hero 卡。
     *
     * 本页原本是一次性渲染，而切号是「先写本地快照、再重启」：重启那一刻会话里就是那份快照，
     * 而 pixiv 的登录响应只有默认占位头像 —— 真头像要等前台静默同步把 user/detail 写进会话。
     * 那次写回发生在首帧之后，页面早已画完；不观察的话会一直停在占位图上，而侧边栏因为观察了
     * 同一份 LiveData 会自己变过来 —— 同一屏里两个头像不一致就是这么来的。
     */
    private fun observeSession() {
        SessionManager.loggedInAccount.observe(viewLifecycleOwner) {
            if (!isSwitchingAccount) {
                renderedCurrent?.let(::bindCurrent)
            }
        }
    }

    /**
     * 接 [AccountActionsSheet] 选中的操作。sheet 挂在 childFragmentManager 上，所以监听也注册在
     * 这里；用 viewLifecycleOwner 绑定，视图没了就不再回调。
     */
    private fun listenSheetResult() {
        childFragmentManager.setFragmentResultListener(
            AccountActionsSheet.REQUEST_KEY, viewLifecycleOwner
        ) { _, bundle ->
            val account = accountsByUid[bundle.getLong(AccountActionsSheet.RESULT_USER_ID)]
                ?: return@setFragmentResultListener
            when (bundle.getString(AccountActionsSheet.RESULT_ACTION)) {
                AccountActionsSheet.ACTION_SWITCH -> switchTo(account)
                AccountActionsSheet.ACTION_EXPORT -> exportAccount(account)
                AccountActionsSheet.ACTION_COPY ->
                    Common.copy(requireContext(), account.user.account.orEmpty())
                AccountActionsSheet.ACTION_DELETE -> confirmDelete(account)
            }
        }
    }

    /**
     * 宿主 [TemplateActivity] 走 EdgeToEdge，且 activity_fragment.xml 不碰 inset，
     * 所以顶（状态栏）给 toolbar、底（导航栏 / 手势条）给滚动区，由本页一处派发。
     * 回传原 insets 而不是 CONSUMED：本页没有别的 fitsSystemWindows 视图，留着不影响谁，
     * 但万一以后加了子视图也能照常拿到。
     */
    private fun applyInsets() {
        val dp = resources.displayMetrics.density
        ViewCompat.setOnApplyWindowInsetsListener(binding.accountRoot) { _, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.toolbar.updatePadding(top = bars.top)
            binding.scroll.updatePadding(bottom = bars.bottom + (12 * dp).toInt())
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.accountRoot)
    }

    /** 主题色注入：hero 卡底 / 徽章 / 分节标签 / 添加行的图标圆底，全部跟随 app 主题色。 */
    private fun applyTheme() {
        val dp = resources.displayMetrics.density
        binding.currentCard.background = palette.settingsCardBg(28f * dp, (1 * dp).toInt())

        binding.badgeCurrent.background = pill(palette.alpha20)
        binding.badgeCurrent.setTextColor(palette.textAccent)
        // Premium 徽章不跟主题色走：金色是 pixiv 自己的品牌语义，换主题也不该变。
        binding.badgePremium.background = pill(V3Palette.withAlpha(goldColor(), 0.16f))

        binding.othersLabel.setTextColor(palette.textAccent)

        // 图标圆底：在行底 cardFill 上再混一截主题色，比行底稍显色（同设置主页）。
        val iconCircle = ColorUtils.blendARGB(
            palette.cardFill, palette.primary, if (palette.isDark) 0.16f else 0.14f
        )
        (binding.addIconWrap.background.mutate() as? GradientDrawable)?.setColor(iconCircle)
        SettingsCatalog.applyThemedRowBg(binding.addAccountRow)
        SettingsCatalog.applyThemedRowBg(binding.othersEmpty)
    }

    private fun pill(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 999f * resources.displayMetrics.density
        setColor(color)
    }

    private fun goldColor(): Int = ContextCompat.getColor(requireContext(), R.color.v3_gold)

    // ── 数据 ────────────────────────────────────────────────────────

    /**
     * 读本地账号表（loginTime 倒序）。坏掉的行（JSON 解析失败 / 没有 user 字段）直接跳过，
     * 不让一条脏数据把整页读空——legacy 是整批 fromJson，一条崩全页崩。
     */
    private fun loadAccounts() {
        viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    AppDatabase.getAppDatabase(Shaft.getContext()).downloadDao().allUser
                        .mapNotNull { entity ->
                            val model = runCatching {
                                Shaft.sGson.fromJson(entity.userGson, AccountResponse::class.java)
                            }.getOrNull()
                            val user = model?.user ?: return@mapNotNull null
                            LocalAccount(model, user, entity.loginTime)
                        }
                }
            }
            result.onSuccess { render(it) }.onFailure { e ->
                // 本地账号读取 / 解析失败要让用户知道，不能静默显示一页空账号（沿用 legacy）。
                Common.showToast(e.getHumanReadableMessage(requireContext()))
                render(emptyList())
            }
        }
    }

    private fun render(accounts: List<LocalAccount>) {
        val current = currentAccount(accounts)
        accountsByUid.clear()
        (accounts + listOfNotNull(current)).forEach { accountsByUid[it.user.id] = it }
        renderedCurrent = current
        bindCurrent(current)

        val others = accounts.filter { it.user.id != current?.user?.id }
        rowAvatarViewsByUid.clear()
        binding.othersContainer.removeAllViews()
        others.forEachIndexed { index, account ->
            binding.othersContainer.addView(buildRow(account, index, others.size))
        }
        binding.othersEmpty.isVisible = others.isEmpty()
        binding.othersHint.isVisible = others.isNotEmpty()
        binding.othersEmpty.setText(
            if (current == null) R.string.account_switch_empty
            else R.string.account_switch_only_one
        )
    }

    /**
     * 当前账号 = 账号表里 uid 与登录态一致的那条。DB 里没有它（老版本遗留 / 备份恢复过 /
     * 表被清过）时退回 SharedPreferences 里的登录态，否则 hero 卡会空着，页面看上去像没登录。
     */
    private fun currentAccount(accounts: List<LocalAccount>): LocalAccount? {
        val currentUid = SessionManager.loggedInUid
        accounts.firstOrNull { it.user.id == currentUid }?.let { return it }
        val fallback = Local.getUser() ?: return null
        val user = fallback.user ?: return null
        return LocalAccount(fallback, user, 0L)
    }

    private fun bindCurrent(account: LocalAccount?) {
        binding.currentCard.isVisible = account != null
        val stored = account?.user ?: return
        // 当前账号的头像 / 昵称 / 邮箱一律以**会话**为准，不用本地这份快照。
        // 快照是登录那一刻冻下来的，而 pixiv 的 OAuth 登录响应里 profile_image_urls
        // 只有三张默认占位图（真实头像得走 user/detail 才拿得到）；侧边栏读的是会话，
        // 由前台静默同步持续刷新 —— 两份数据源一旧一新，就成了「侧边栏有头像、这一页是占位」。
        val user = SessionManager.loggedInUser?.takeIf { it.id == stored.id } ?: stored

        binding.currentName.text = user.name
        binding.currentHandle.text = "@${user.account.orEmpty()}"
        binding.currentMail.text = user.mail_address?.takeIf { it.isNotBlank() }
            ?: getString(R.string.no_mail_address)
        binding.currentPremiumBadge.isVisible = user.is_premium == true
        binding.badgePremium.isVisible = user.is_premium == true
        bindLoginTime(binding.currentLoginTime, account.loginTime)
        avatarGlide.load(GlideUtil.getHead(user))
            .error(R.drawable.no_profile)
            .into(binding.currentAvatar)

        binding.currentMore.setOnClick { showActions(user, isCurrent = true) }
        bindWebLoginBadge(user.id)
    }

    override fun onResume() {
        super.onResume()
        renderedCurrent?.let { bindWebLoginBadge(it.user.id) }
    }

    override fun onStop() {
        super.onStop()
        departureController?.pauseHoldLoop()
    }

    override fun onDestroyView() {
        departureController?.cancel()
        departureController = null
        isSwitchingAccount = false
        switchingBackGuard.isEnabled = false
        rowAvatarViewsByUid.clear()
        super.onDestroyView()
        webCheckJob?.cancel()
        webCheckJob = null
    }

    private enum class WebLoginState {
        NOT_LOGGED_IN,
        CHECKING,
        CHECK_FAILED,
        SUCCESS,
        EXPIRED
    }

    /**
     * Web（网页）登录状态胶囊。
     * - Google 渠道（BuildConfig.IS_LITE）：不可见；
     * - 近一小时内有成功持久化记录：直接展示【Web（网页）已登录】，不额外检测；
     * - 有匹配 Web Cookie 但未记录过或超过一小时：展示【正在检测Web（网页）登录状态】，并异步调用查看自己端点检测；
     *   成功则写进持久化记录并展示【Web（网页）已登录】；
     *   明确过期才清空 Cookie，临时网络错误保留凭证并提供重试；
     * - 无 Web Cookie 且最后记录为失败态：展示【Web（网页）登录状态失效】，点击重走登录流程；
     * - 无 Web Cookie 且非失败态：展示【未同时登录Web（网页）】，点击走登录流程。
     */
    private fun bindWebLoginBadge(uid: Long) {
        webCheckJob?.cancel()
        webCheckJob = null
        if (BuildConfig.IS_LITE || uid <= 0L) {
            binding.badgeWebLogin.isVisible = false
            return
        }

        binding.badgeWebLogin.isVisible = true

        val hasCookie = WebSessionManager.hasMatchingWebCookie(uid)
        val status = WebSessionManager.getStatus(uid)
        val isRecentSuccess = WebSessionManager.hasRecentSuccess(uid)

        if (hasCookie) {
            if (isRecentSuccess) {
                renderWebLoginState(WebLoginState.SUCCESS, uid)
            } else {
                renderWebLoginState(WebLoginState.CHECKING, uid)
                val cookie = WebSessionManager.getCookie()
                webCheckJob = viewLifecycleOwner.lifecycleScope.launch {
                    val result = WebSessionManager.check(uid, cookie)
                    if (uid != SessionManager.loggedInUid) return@launch
                    when (result) {
                        WebSessionManager.CheckResult.SUCCESS -> renderWebLoginState(WebLoginState.SUCCESS, uid)
                        WebSessionManager.CheckResult.EXPIRED -> renderWebLoginState(WebLoginState.EXPIRED, uid)
                        WebSessionManager.CheckResult.UNAVAILABLE -> renderWebLoginState(WebLoginState.CHECK_FAILED, uid)
                        WebSessionManager.CheckResult.STALE -> {
                            // 旧结果只丢弃，不再自动发起下一轮请求。
                            val state = when {
                                WebSessionManager.hasRecentSuccess(uid) -> WebLoginState.SUCCESS
                                WebSessionManager.hasMatchingWebCookie(uid) -> WebLoginState.CHECK_FAILED
                                WebSessionManager.getStatus(uid) == WebSessionManager.STATUS_FAILED -> WebLoginState.EXPIRED
                                else -> WebLoginState.NOT_LOGGED_IN
                            }
                            renderWebLoginState(state, uid)
                        }
                    }
                }
            }
        } else {
            if (status == WebSessionManager.STATUS_FAILED) {
                renderWebLoginState(WebLoginState.EXPIRED, uid)
            } else {
                renderWebLoginState(WebLoginState.NOT_LOGGED_IN, uid)
            }
        }
    }

    private fun renderWebLoginState(state: WebLoginState, uid: Long) {
        val b = binding.badgeWebLogin
        when (state) {
            WebLoginState.NOT_LOGGED_IN -> {
                b.setText(R.string.account_switch_web_not_logged_in)
                val bgColor = if (palette.isDark) 0x26FFFFFF.toInt() else 0x14000000
                b.background = pillWithRipple(bgColor, palette.alpha20)
                b.setTextColor(ContextCompat.getColor(requireContext(), R.color.v3_text_2))
                b.setOnClick {
                    startActivity(SessionManager.createWebLoginIntent(requireContext()))
                }
                b.setOnLongClickListener(null)
                b.isLongClickable = false
            }
            WebLoginState.CHECKING -> {
                b.setText(R.string.account_switch_web_checking)
                b.background = pill(palette.alpha10)
                b.setTextColor(palette.textAccent)
                b.setOnClickListener(null)
                b.isClickable = false
                b.setOnLongClickListener(null)
                b.isLongClickable = false
            }
            WebLoginState.SUCCESS -> {
                b.setText(R.string.account_switch_web_logged_in)
                b.background = pillWithRipple(palette.alpha20, palette.alpha30)
                b.setTextColor(palette.textAccent)
                b.setOnClickListener(null)
                b.isClickable = false
                b.setOnLongClickListener {
                    ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                    showClearWebLoginConfirm(uid)
                    true
                }
            }
            WebLoginState.CHECK_FAILED -> {
                b.setText(R.string.account_switch_web_check_failed)
                b.background = pillWithRipple(palette.alpha10, palette.alpha20)
                b.setTextColor(palette.textSecondary)
                b.setOnClickListener(retryWebCheck)
                b.setOnLongClickListener(null)
                b.isLongClickable = false
            }
            WebLoginState.EXPIRED -> {
                b.setText(R.string.account_switch_web_expired)
                val red = ContextCompat.getColor(requireContext(), R.color.warning_red)
                val bgColor = V3Palette.withAlpha(red, 0.16f)
                b.background = pillWithRipple(bgColor, V3Palette.withAlpha(red, 0.30f))
                b.setTextColor(red)
                b.setOnClick {
                    startActivity(SessionManager.createWebLoginIntent(requireContext()))
                }
                b.setOnLongClickListener {
                    ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                    showClearWebLoginConfirm(uid)
                    true
                }
            }
        }
        b.requestLayout()
    }

    private fun showClearWebLoginConfirm(uid: Long) {
        val act = activity ?: return
        if (act.isFinishing || act.isDestroyed) return
        WitDialog.MessageDialogBuilder(act)
            .setTitle(R.string.account_switch_web_clear_title)
            .setMessage(R.string.account_switch_web_clear_confirm)
            .addAction(R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .addAction(0, R.string.account_switch_web_clear_action, WitDialogAction.ACTION_PROP_NEGATIVE) { dialog, _ ->
                dialog.dismiss()
                WebSessionManager.clear(uid)
                // 仅清理 WebView 侧 Pixiv 域名下的 Cookie 与站点数据，不误伤 FANBOX 等其他站点。
                clearPixivCookiesAndSiteData {
                    if (!isAdded || view == null) return@clearPixivCookiesAndSiteData
                    Common.showToast(getString(R.string.account_switch_web_cleared))
                    bindWebLoginBadge(uid)
                }
            }
            .show()
    }

    private fun pillWithRipple(color: Int, rippleColor: Int): RippleDrawable {
        val content = pill(color)
        val mask = pill(Color.WHITE)
        return RippleDrawable(
            ColorStateList.valueOf(rippleColor),
            content,
            mask
        )
    }

    private fun buildRow(account: LocalAccount, index: Int, total: Int): View {
        val row = ItemAccountSwitchRowV3Binding.inflate(
            layoutInflater, binding.othersContainer, false
        )
        val user = account.user
        row.rowName.text = user.name
        // 账号名与邮箱各占一行：legacy 把两者用「 · 」拼成一行，稍长的邮箱后半截必被省略号
        // 吃掉，扫一眼分不出这台设备上存的到底是哪个账号。账号名本身为空时整行隐掉，
        // 而不是留一个孤零零的「@」。
        row.rowHandle.text = user.account?.takeIf { it.isNotBlank() }?.let { "@$it" }.orEmpty()
        row.rowHandle.isVisible = row.rowHandle.text.isNotEmpty()
        row.rowMail.text = user.mail_address?.takeIf { it.isNotBlank() }
            ?: getString(R.string.no_mail_address)
        row.rowPremiumBadge.isVisible = user.is_premium == true
        bindLoginTime(row.rowTime, account.loginTime)
        avatarGlide.load(GlideUtil.getHead(user))
            .error(R.drawable.no_profile)
            .into(row.rowAvatar)

        row.accountRow.setBackgroundResource(rowBackground(index, total))
        SettingsCatalog.applyThemedRowBg(row.accountRow)
        rowAvatarViewsByUid[user.id] = row.rowAvatar
        row.accountRow.setOnClick { switchTo(account, row.rowAvatar) }
        row.rowMore.setOnClick { showActions(account.user, isCurrent = false) }
        row.rowDelete.setOnClick { confirmDelete(account) }
        return row.root
    }

    /** MD3-E 分段行背景的四种形态（独行 / 段首 / 段中 / 段尾），同设置页。 */
    private fun rowBackground(index: Int, total: Int): Int =
        WitRowStyle.rowBackground(index, total)

    /**
     * 登录时间。loginTime 是这条账号**入库**（登录 / 剪贴板导入 / 邮箱恢复）的时刻，切号不会
     * 刷新它，所以文案只说「登录于」，不敢说「上次使用」。备份恢复来的行可能没有这个字段，
     * 此时整行隐掉而不是显示 1970。
     */
    private fun bindLoginTime(view: TextView, loginTime: Long) {
        view.isVisible = loginTime > 0L
        if (loginTime > 0L) {
            view.text = getString(R.string.account_switch_login_time, dateFormat.format(Date(loginTime)))
        }
    }

    /**
     * 每次渲染现取一个 formatter：设为常量会把 app 启动那一刻的 locale 焊死（lint ConstantLocale），
     * 而本 app 支持在设置里就地切语言；[SimpleDateFormat] 本身也不是线程安全的。
     * 一页最多几条账号，重建的开销可以忽略。
     */
    private val dateFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    // ── 行为 ────────────────────────────────────────────────────────

    /**
     * 切号：播放「琉璃光瞳跃迁」AGSL Shader 离场段 → 同步写登录态 → 同栈无动画拉起新 `MainActivity`
     * 展开入场段并由新主页首帧上屏后静默清理旧栈（彻底绕开 `CLEAR_TASK` 触发的 `SplashTheme` 蓝屏闪断）；
     * 若系统开启「减少动态效果」，则跳过 Shader 直接按原路径即时切号。
     */
    private fun switchTo(
        account: LocalAccount,
        originAvatarView: View? = rowAvatarViewsByUid[account.user.id],
    ) {
        if (isSwitchingAccount) return
        val act = activity ?: return
        if (act.isFinishing || act.isDestroyed) return

        val displayName = account.user.name.orEmpty()
        val switchingCaption = getString(R.string.account_switch_switching, displayName)
        val contentHost = act.findViewById<ViewGroup>(android.R.id.content)
        val targetRoot = binding.accountRoot

        if (!motionEnabled() || contentHost == null || targetRoot.width < 2 || targetRoot.height < 2) {
            PendingLoginInviteStore.clearPersisted()
            Local.saveUser(account.model)
            Common.showToast(switchingCaption)
            Common.restart()
            act.finish()
            return
        }

        isSwitchingAccount = true
        switchingBackGuard.isEnabled = true

        val pageBg = ContextCompat.getColor(requireContext(), R.color.v3_bg)
        val portalColors = AccountSwitchMotionMath.derivePortalColors(pageBg, palette)
        val fallbackAvatar = ContextCompat.getDrawable(requireContext(), R.drawable.no_profile)
        val avatarBitmap = AccountSwitchDepartureController.captureAvatarBitmap(originAvatarView, fallbackAvatar)
        val handle = account.user.account?.takeIf { it.isNotBlank() }.orEmpty()
        val isPremium = account.user.is_premium == true

        val controller = AccountSwitchDepartureController(
            activity = act,
            targetRoot = targetRoot,
            contentHost = contentHost,
        )
        departureController = controller
        controller.start(
            displayName = displayName,
            handle = handle,
            switchingCaption = switchingCaption,
            isPremium = isPremium,
            avatarBitmap = avatarBitmap,
            portalColors = portalColors,
            originView = originAvatarView,
        ) { finalShaderTimeSec ->
            if (!isAdded || act.isFinishing || act.isDestroyed) return@start
            // 切换已有本地账号不属于「通过邀请码登录/注册」，清掉未消费的邀请码避免误绑到目标账号。
            PendingLoginInviteStore.clearPersisted()
            Local.saveUser(account.model)
            transitionBridge.stage(
                AccountSwitchHandoff(
                    targetUid = account.user.id,
                    displayName = displayName,
                    handle = handle,
                    switchingCaption = switchingCaption,
                    isPremium = isPremium,
                    avatarBitmap = avatarBitmap,
                    accentColor = portalColors.accentColor,
                    textAccentColor = portalColors.textAccentColor,
                    veilColor = portalColors.veilColor,
                    isDark = portalColors.isDark,
                    shaderTimeSeconds = finalShaderTimeSec,
                    createdAtUptimeMs = SystemClock.uptimeMillis(),
                ),
            )
            AccountSwitchDepartureController.launchMainActivityForReveal(act)
        }
    }

    /**
     * 行尾 ⋮：把 legacy 藏在无标注的导出图标 / 长按里的两个操作摆到明处（外加当前账号之外的
     * 「切换」）。选中项由 [AccountActionsSheet] 经 fragment result 回传，见 [listenSheetResult]。
     *
     * 收 [User] 而不是 [LocalAccount]：面板顶部也画头像，当前账号要跟 hero 卡一样用会话里那份，
     * 否则卡片上是真头像、点开 ⋮ 又变回占位。
     */
    private fun showActions(user: User, isCurrent: Boolean) {
        AccountActionsSheet.show(childFragmentManager, user, isCurrent)
    }

    /**
     * 行尾垃圾桶 / sheet 里的「从本地删除」：把这一份账号从本机移除。
     *
     * 删的**只是本机这一份**，线上 pixiv 账号分毫不动 —— 文案里必须把这句话讲清楚，
     * 否则「删除账号」四个字看着像要销号。
     *
     * 二次确认走项目规范的 Wit 弹窗：正向操作是「取消」，负向（标红）才是「删除」，
     * 与设置页退出登录同一套心智。复选框决定要不要连本地残留一起清，**默认勾上** ——
     * 这个功能存在的理由就是别留孤儿；勾选状态读回来交给 [AccountDataPurge]。
     */
    private fun confirmDelete(account: LocalAccount) {
        val act = activity ?: return
        if (act.isFinishing || act.isDestroyed) return
        val builder = WitDialog.CheckBoxMessageDialogBuilder(act)
            .setTitle(R.string.account_delete)
            .setDescription(
                getString(R.string.account_delete_message, account.user.name.orEmpty())
            )
            .setMessage(R.string.account_delete_purge_local)
            .setChecked(true)
        builder
            .addAction(R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .addAction(0, R.string.account_delete_action, WitDialogAction.ACTION_PROP_NEGATIVE) { dialog, _ ->
                dialog.dismiss()
                deleteAccount(account, purgeLocalData = builder.isChecked)
            }
            .show()
    }

    /**
     * 后台把这一份账号处理掉，再就地刷新列表。[purgeLocalData] 直接来自弹窗上那个复选框。
     *
     * 整页重读而不是只从 [accountsByUid] 里摘一条：删掉最后一条时「其他账号」要优雅退化成
     * 空态、剩下的分段行要重算段首/段尾圆角 —— 这些正好都是 [loadAccounts] 已经在做的事，
     * 在内存里改一处反而等于把同一套规则再写一遍。
     *
     * 当前登录的账号完全不受影响：这里删的只可能是「其他账号」那一组的行，
     * 会话、token、cookie 一概不碰，所以不需要重启。
     *
     * 用 applicationContext 而不是 requireContext()：清理是挂起调用，回来时视图可能已经不在了。
     */
    private fun deleteAccount(account: LocalAccount, purgeLocalData: Boolean) {
        val uid = account.user.id
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // 清理本身不随页面取消：中途退出页面会让镜像已清、凭证行却没删，
                // 账号还挂在列表里而数据没了。页面不在了就只是不刷新列表、不弹 Toast。
                withContext(NonCancellable) {
                    AccountDataPurge.purgeAccountData(appContext, uid, purgeLocalData)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Common.showToast(t.getHumanReadableMessage(appContext))
                return@launch
            }
            loadAccounts()
            Common.showToast(
                getString(R.string.account_delete_done, account.user.name.orEmpty())
            )
        }
    }

    /**
     * 导出登录信息到剪贴板。写入 [Params.USER_KEY] 是登录页「从剪切板导入」的识别标记
     * （FragmentLogin 用 `json.contains(USER_KEY)` 判断剪贴板里是不是账号），不能省。
     */
    private fun exportAccount(account: LocalAccount) {
        account.model.local_user = Params.USER_KEY
        Common.copy(requireContext(), Shaft.sGson.toJson(account.model), false)
        Common.showToast(getString(R.string.account_switch_exported))
    }

    private fun openLoginPage() {
        startActivity(
            Intent(requireContext(), TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.LOGIN.key)
        )
    }
}
