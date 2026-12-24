package ceui.pixiv.ui.web

import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.MarginLayoutParams
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.databinding.FragmentWebBinding
import ceui.pixiv.api.ClientManager
import ceui.pixiv.api.CsrfTokenProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.session.WebSessionManager
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.discovery.WebDiscoverySession
import ceui.pixiv.widgets.applyV3RefreshTheme
import ceui.pixiv.witstudio.dialog.WitDialog
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WebFragment : Fragment(R.layout.fragment_web) {

    private val args by lazy { WebArgs(requireArguments()) }

    private class WebArgs(b: Bundle) {
        val url: String = b.getString("url").orEmpty()
        val saveCookies: Boolean = b.getBoolean("save_cookies")
    }

    companion object {
        fun newInstance(url: String, saveCookies: Boolean = false): WebFragment = WebFragment().apply {
            arguments = Bundle().apply {
                putString("url", url)
                putBoolean("save_cookies", saveCookies)
            }
        }
    }
    private val binding by viewBinding(FragmentWebBinding::bind)
    private val prefStore: MMKV by lazy {
        MMKV.defaultMMKV()
    }
    private val redirectGuard = WebLoginRedirectGuard()
    private var redirectLoopDialog: WitDialog? = null
    private var cookieSaved = false
    private var verifyingCookie: String? = null
    private var lastRejectedCookie: String? = null
    private var verifyJob: Job? = null
    private var verifyGeneration: Long = 0L

    private inner class CsrfBridge {
        @JavascriptInterface
        fun onCsrfToken(token: String) {
            CsrfTokenProvider.set(token)
        }
    }

    /**
     * 返回键/手势先退网页历史。enabled 跟着 canGoBack 走(doUpdateVisitedHistory 里刷新):
     * 没有网页历史时不拦,系统自己 finish 宿主 TemplateActivity 并播预测式返回动画;
     * 常开 callback 会把这页的预测式返回整个掐掉。
     */
    private val onBackPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (view != null && binding.webView.canGoBack()) {
                binding.webView.goBack()
                return
            }
            isEnabled = false
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.refreshLayout.updateLayoutParams<MarginLayoutParams> {
                topMargin = insets.top
            }
            WindowInsetsCompat.CONSUMED
        }

        // 设置 SwipeRefreshLayout 的刷新监听器
        binding.refreshLayout.applyV3RefreshTheme()
        binding.refreshLayout.setOnRefreshListener {
            // 重新加载 WebView 页面
            binding.webView.reload()
        }

        val webSettings: WebSettings = binding.webView.settings
        webSettings.userAgentString = ClientManager.WEB_USER_AGENT
        webSettings.disableMediaIntegrityApi()
        val refreshLayout = binding.refreshLayout

        binding.webView.webViewClient = object : WebViewClient() {
            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                onBackPressedCallback.isEnabled = view?.canGoBack() == true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                onBackPressedCallback.isEnabled = view?.canGoBack() == true
                if (args.saveCookies && view != null) {
                    if (!cookieSaved) {
                        verifyAndSaveCookie(view, url)
                    } else {
                        extractCsrfTokenIfNeeded(view, url)
                    }
                }

                if (view != null) {
                    refreshLayout.isRefreshing = false
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)

                if (view != null) {
                    refreshLayout.isRefreshing = false
                    if (args.saveCookies && !cookieSaved && redirectGuard.recordNavigation(url)) {
                        handleRedirectLoopDetected(view)
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                super.onReceivedError(view, request, error)
                if (args.saveCookies && !cookieSaved && view != null &&
                    request?.isForMainFrame == true &&
                    error?.errorCode == ERROR_REDIRECT_LOOP
                ) {
                    handleRedirectLoopDetected(view)
                }
            }
        }
        binding.webView.webChromeClient = object : WebChromeClient() {
        }
        // UI
        webSettings.useWideViewPort = true // -> 缩放至屏幕大小
        webSettings.loadWithOverviewMode = true // -> 缩放至屏幕大小
        webSettings.setSupportZoom(true) // -> 是否支持缩放
        webSettings.builtInZoomControls = true // -> 是否支持缩放变焦，前提是支持缩放
        webSettings.displayZoomControls = false // -> 是否隐藏缩放控件

        webSettings.javaScriptEnabled = true
        webSettings.domStorageEnabled = true // -> 是否节点缓存

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(binding.webView, true)
        }

        // 注册 JS Bridge 用于接收 CSRF token
        binding.webView.addJavascriptInterface(CsrfBridge(), "CsrfBridge")
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, onBackPressedCallback)

        if (args.saveCookies) {
            // 登录流程：先按域清除 Pixiv 旧 Cookie 与站点数据（避免误伤 FANBOX），完成后再加载登录页。
            clearPixivWebViewCookiesAndSiteData(binding.webView) {
                if (!isAdded || this@WebFragment.view !== view) return@clearPixivWebViewCookiesAndSiteData
                redirectGuard.reset()
                binding.webView.loadUrl(args.url)
            }
        } else {
            // 非登录流程：注入已同步的 Cookie，确保需要登录的页面能正常加载
            val savedCookies = prefStore.getString(SessionManager.COOKIE_KEY, "")
            if (!savedCookies.isNullOrEmpty()) {
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                for (cookie in savedCookies.split(";")) {
                    cookieManager.setCookie(args.url, cookie.trim())
                }
                cookieManager.flush()
            }
            binding.webView.loadUrl(args.url)
        }
    }

    private fun verifyAndSaveCookie(webView: WebView, url: String?) {
        // 始终从 www.pixiv.net 域取 cookie，确保拿到 PHPSESSID。只认已登录的那种
        // （<uid>_<hash>）——匿名 PHPSESSID 存下去会把 hasWebCookie 骗成真。
        val rawCookie = CookieManager.getInstance().getCookie("https://www.pixiv.net") ?: return
        if (!SessionManager.isLoggedInWebCookie(rawCookie)) return

        val normalized = SessionManager.normalizeWebCookie(rawCookie)
        if (normalized == verifyingCookie || normalized == lastRejectedCookie) return

        val appUid = SessionManager.loggedInUid
        if (appUid > 0L && !WebDiscoverySession.matchesAccount(normalized, appUid)) {
            lastRejectedCookie = normalized
            handleAccountMismatch(webView)
            return
        }

        if (appUid <= 0L) {
            commitLoggedInCookie(webView, url, normalized, verifiedSuccess = false, appUid = appUid)
            return
        }

        verifyJob?.cancel()
        val generation = ++verifyGeneration
        verifyingCookie = normalized
        verifyJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                WebSessionManager.verify(appUid, normalized)
            }
            if (generation != verifyGeneration) return@launch
            if (verifyingCookie == normalized) verifyingCookie = null
            if (!isAdded || view == null || cookieSaved || SessionManager.loggedInUid != appUid) return@launch
            val currentCookie = SessionManager.normalizeWebCookie(
                CookieManager.getInstance().getCookie("https://www.pixiv.net"),
            )
            if (currentCookie != normalized) {
                verifyAndSaveCookie(webView, url)
                return@launch
            }
            when (result) {
                WebSessionManager.CheckResult.SUCCESS ->
                    commitLoggedInCookie(webView, url, normalized, verifiedSuccess = true, appUid = appUid)
                WebSessionManager.CheckResult.EXPIRED -> {
                    lastRejectedCookie = normalized
                    clearCookieAndReload(webView, rejectedCookie = normalized)
                }
                WebSessionManager.CheckResult.UNAVAILABLE,
                WebSessionManager.CheckResult.STALE ->
                    handleVerifyUnavailable(webView, url, normalized, appUid, generation)
            }
        }
    }

    private fun cancelActiveVerify() {
        verifyGeneration++
        verifyJob?.cancel()
        verifyJob = null
        verifyingCookie = null
    }

    private fun clearStoredCookieIfMatches(rejectedCookie: String?) {
        val current = SessionManager.normalizeWebCookie(prefStore.getString(SessionManager.COOKIE_KEY, ""))
        if (rejectedCookie == null || current == rejectedCookie) {
            prefStore.removeValueForKey(SessionManager.COOKIE_KEY)
            CsrfTokenProvider.clear()
        }
    }

    private fun commitLoggedInCookie(
        webView: WebView,
        url: String?,
        normalized: String,
        verifiedSuccess: Boolean,
        appUid: Long,
    ) {
        cookieSaved = true
        prefStore.putString(SessionManager.COOKIE_KEY, normalized)
        if (verifiedSuccess && appUid > 0L) {
            WebSessionManager.recordSuccess(appUid, normalized)
        }
        extractCsrfTokenIfNeeded(webView, url)
    }

    private fun clearCookieAndReload(
        webView: WebView,
        rejectedCookie: String? = null,
        clearAllSiteData: Boolean = false,
    ) {
        cancelActiveVerify()
        webView.stopLoading()
        clearStoredCookieIfMatches(rejectedCookie)
        val onCleared = {
            if (isAdded && view != null) {
                cookieSaved = false
                verifyingCookie = null
                lastRejectedCookie = null
                redirectGuard.reset()
                webView.loadUrl(args.url)
            }
        }
        if (clearAllSiteData) {
            clearWebViewCookiesAndSiteData(webView, onCleared)
        } else {
            clearPixivWebViewCookiesAndSiteData(webView, onCleared)
        }
    }

    private fun handleAccountMismatch(webView: WebView) {
        cancelActiveVerify()
        webView.stopLoading()
        // 串号 Cookie 从未写入 MMKV，只按域清 Pixiv Cookie 与站点数据，避免误删原本正确的会话与 FANBOX。
        var cleared = false
        var pendingAction: (() -> Unit)? = null
        clearPixivWebViewCookiesAndSiteData(webView) {
            cleared = true
            val action = pendingAction
            pendingAction = null
            action?.invoke()
        }

        if (!isAdded || view == null || redirectLoopDialog?.isShowing == true) return
        redirectLoopDialog = showWebLoginAccountMismatchDialog(
            context = requireContext(),
            onCancelLogin = {
                val finishAction: () -> Unit = {
                    if (isAdded) activity?.finish()
                }
                if (cleared) finishAction() else pendingAction = finishAction
            },
            onRelogin = {
                val reloginAction: () -> Unit = {
                    if (isAdded && view != null) {
                        cookieSaved = false
                        verifyingCookie = null
                        lastRejectedCookie = null
                        redirectGuard.reset()
                        webView.loadUrl(args.url)
                    }
                }
                if (cleared) reloginAction() else pendingAction = reloginAction
            },
        )
    }

    private fun handleVerifyUnavailable(
        webView: WebView,
        url: String?,
        normalized: String,
        appUid: Long,
        generation: Long,
    ) {
        webView.stopLoading()
        if (!isAdded || view == null || redirectLoopDialog?.isShowing == true) return
        redirectLoopDialog = showWebLoginVerifyUnavailableDialog(
            context = requireContext(),
            onRejectClear = {
                if (!isAdded || view == null || cookieSaved || generation != verifyGeneration ||
                    SessionManager.loggedInUid != appUid
                ) {
                    return@showWebLoginVerifyUnavailableDialog
                }
                val currentCookie = SessionManager.normalizeWebCookie(
                    CookieManager.getInstance().getCookie("https://www.pixiv.net"),
                )
                if (currentCookie != normalized) {
                    verifyAndSaveCookie(webView, url)
                    return@showWebLoginVerifyUnavailableDialog
                }
                lastRejectedCookie = normalized
                clearCookieAndReload(webView, rejectedCookie = normalized)
            },
            onForceSave = {
                if (!isAdded || view == null || cookieSaved || generation != verifyGeneration ||
                    SessionManager.loggedInUid != appUid
                ) {
                    return@showWebLoginVerifyUnavailableDialog
                }
                val currentCookie = SessionManager.normalizeWebCookie(
                    CookieManager.getInstance().getCookie("https://www.pixiv.net"),
                )
                if (currentCookie != normalized) {
                    verifyAndSaveCookie(webView, url)
                    return@showWebLoginVerifyUnavailableDialog
                }
                commitLoggedInCookie(webView, url, normalized, verifiedSuccess = false, appUid = appUid)
            },
        )
    }

    private fun extractCsrfTokenIfNeeded(view: WebView, url: String?) {
        // 在 pixiv 页面提取 CSRF token
        if (url?.contains("www.pixiv.net") == true) {
            view.evaluateJavascript(
                """
                (function(){
                    // 策略1: 直接读取 pixiv 全局 JS 变量
                    try {
                        if (window.pixiv && window.pixiv.context && window.pixiv.context.token) {
                            CsrfBridge.onCsrfToken(window.pixiv.context.token);
                            return;
                        }
                    } catch(e) {}

                    // 策略2: 从 globalInitData 读取
                    try {
                        if (window.globalInitData && window.globalInitData.token) {
                            CsrfBridge.onCsrfToken(window.globalInitData.token);
                            return;
                        }
                    } catch(e) {}

                    // 策略3: 从 __NEXT_DATA__ JS 对象提取
                    try {
                        if (window.__NEXT_DATA__) {
                            var json = JSON.stringify(window.__NEXT_DATA__).replace(/\\"/g, '"');
                            var m = json.match(/"token":"([a-f0-9]{32})"/);
                            if (m) {
                                CsrfBridge.onCsrfToken(m[1]);
                                return;
                            }
                        }
                    } catch(e) {}

                    // 策略4: 从 meta-global-data 标签提取
                    try {
                        var meta = document.getElementById('meta-global-data');
                        if (meta) {
                            var c = meta.getAttribute('content');
                            var m2 = c.match(/"token":"([a-f0-9]{32})"/);
                            if (m2) {
                                CsrfBridge.onCsrfToken(m2[1]);
                                return;
                            }
                        }
                    } catch(e) {}

                    // 策略5: 从页面 HTML 搜索 token
                    try {
                        var html = document.documentElement.innerHTML;
                        var m3 = html.match(/"token":"([a-f0-9]{32})"/);
                        if (m3) {
                            CsrfBridge.onCsrfToken(m3[1]);
                            return;
                        }
                    } catch(e) {}

                    // 策略6: fetch 首页 HTML
                    fetch(location.origin, {credentials: 'include'})
                        .then(function(r){ return r.text(); })
                        .then(function(data){
                            var m = data.match(/"token":"([a-f0-9]+)"/);
                            if(m) {
                                CsrfBridge.onCsrfToken(m[1]);
                            }
                        })
                        .catch(function(e){});
                })()
                """.trimIndent(),
                null
            )
        }
    }

    private fun handleRedirectLoopDetected(webView: WebView) {
        webView.stopLoading()
        if (!isAdded || view == null || redirectLoopDialog?.isShowing == true) return
        redirectLoopDialog = showWebLoginRedirectLoopDialog(requireContext()) {
            if (!isAdded || view == null) return@showWebLoginRedirectLoopDialog
            clearCookieAndReload(webView, clearAllSiteData = true)
        }
    }

    override fun onDestroyView() {
        cancelActiveVerify()
        redirectLoopDialog?.dismiss()
        redirectLoopDialog = null
        lastRejectedCookie = null
        super.onDestroyView()
    }
}
