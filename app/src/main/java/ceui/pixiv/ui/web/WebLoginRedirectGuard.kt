package ceui.pixiv.ui.web

import android.content.Context
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewFeature
import ceui.lisa.R
import ceui.pixiv.api.ClientManager
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import java.net.URI
import java.util.Locale

/**
 * 网页登录页无限重定向检测器。
 *
 * 在滑动时间窗口内满足以下任一条件即判定为疑似无限重定向：
 * - 同一规范化 URL（scheme://host/path）重复加载达到 [sameUrlThreshold] 次；
 * - 总跳转次数达到 [totalRedirectThreshold] 次（用于捕获带随机 query 参数的 A ↔ B 往返循环）。
 *
 * 触发后返回 `true` 一次，直到调用 [reset] 后才会再次触发。
 */
internal class WebLoginRedirectGuard(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val sameUrlThreshold: Int = DEFAULT_SAME_URL_THRESHOLD,
    private val totalRedirectThreshold: Int = DEFAULT_TOTAL_REDIRECT_THRESHOLD,
) {
    private data class NavEvent(val timestampMs: Long, val normalizedUrl: String)

    private val history = ArrayDeque<NavEvent>()
    private var triggered = false

    fun recordNavigation(url: String?, nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (triggered) return false
        val normalized = normalizeUrl(url) ?: return false

        val cutoff = nowMs - windowMs
        while (history.isNotEmpty() && history.first().timestampMs < cutoff) {
            history.removeFirst()
        }

        history.addLast(NavEvent(nowMs, normalized))

        val sameUrlCount = history.count { it.normalizedUrl == normalized }
        if (sameUrlCount >= sameUrlThreshold || history.size >= totalRedirectThreshold) {
            triggered = true
            return true
        }
        return false
    }

    fun reset() {
        history.clear()
        triggered = false
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 10_000L
        const val DEFAULT_SAME_URL_THRESHOLD = 4
        const val DEFAULT_TOTAL_REDIRECT_THRESHOLD = 10

        internal fun normalizeUrl(url: String?): String? {
            if (url.isNullOrBlank()) return null
            val trimmed = url.trim()
            if (trimmed.startsWith("about:", ignoreCase = true) ||
                trimmed.startsWith("data:", ignoreCase = true) ||
                trimmed.startsWith("javascript:", ignoreCase = true)
            ) {
                return null
            }
            return try {
                val uri = URI(trimmed)
                val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
                if (scheme != "http" && scheme != "https") return null
                val host = uri.host?.lowercase(Locale.ROOT) ?: return null
                val path = uri.rawPath.orEmpty().trimEnd('/')
                "$scheme://$host$path"
            } catch (_: Exception) {
                val stripped = trimmed.substringBefore('#').substringBefore('?').trimEnd('/')
                stripped.lowercase(Locale.ROOT).takeIf { it.startsWith("http://") || it.startsWith("https://") }
            }
        }
    }
}

/**
 * 强制清空内置浏览器 Cookie、站点数据（WebStorage）、缓存、历史记录与表单数据，
 * 完成后在主线程回调 [onCleared]。
 */
internal const val PIXIV_WEB_ORIGIN = ClientManager.WEB_API_HOST
internal const val PIXIV_WEB_HOME_URL = "$PIXIV_WEB_ORIGIN/"
internal const val PIXIV_ACCOUNTS_ORIGIN = "https://accounts.pixiv.net"
internal const val PIXIV_LOGIN_URL = "$PIXIV_ACCOUNTS_ORIGIN/login"

/** 按主机名认 www 站点：登录域的 URL 可能带 `return_to=https%3A%2F%2Fwww.pixiv.net…`，用 contains 会误判。 */
internal fun isPixivWebUrl(url: String?): Boolean {
    val normalized = WebLoginRedirectGuard.normalizeUrl(url) ?: return false
    return normalized == PIXIV_WEB_ORIGIN || normalized.startsWith(PIXIV_WEB_HOME_URL)
}

private val PIXIV_LOGIN_ORIGINS = listOf(
    PIXIV_WEB_ORIGIN,
    PIXIV_ACCOUNTS_ORIGIN,
)

private const val EXPIRED_COOKIE_HOST_SUFFIX =
    "Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/; Secure"
private const val EXPIRED_COOKIE_DOMAIN_SUFFIX =
    "Domain=.pixiv.net; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/; Secure"

internal fun parseCookieNames(cookieHeader: String?): List<String> =
    cookieHeader.orEmpty()
        .split(';')
        .mapNotNull { part -> part.substringBefore('=').trim().takeIf { it.isNotEmpty() } }
        .distinct()

/**
 * 仅清理 Pixiv 登录相关域（`www.pixiv.net` / `accounts.pixiv.net` / `.pixiv.net`）的 Cookie 与站点数据，
 * 避免误伤共享同一个 WebView `CookieManager` 的 FANBOX 等其他站点会话。
 * 不依赖具体 `WebView` 实例，可供账号管理页等非浏览器页面直接调用。
 */
internal fun clearPixivCookiesAndSiteData(
    onCleared: () -> Unit,
) {
    val webStorage = WebStorage.getInstance()
    val cookieManager = CookieManager.getInstance()
    for (origin in PIXIV_LOGIN_ORIGINS) {
        for (name in parseCookieNames(cookieManager.getCookie(origin))) {
            cookieManager.setCookie(origin, "$name=; $EXPIRED_COOKIE_HOST_SUFFIX")
            cookieManager.setCookie(origin, "$name=; $EXPIRED_COOKIE_DOMAIN_SUFFIX")
        }
    }
    cookieManager.flush()
    if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) {
        WebStorageCompat.deleteBrowsingDataForSite(webStorage, "pixiv.net", onCleared)
    } else {
        for (origin in PIXIV_LOGIN_ORIGINS) {
            webStorage.deleteOrigin(origin)
        }
        onCleared()
    }
}

internal fun clearPixivWebViewCookiesAndSiteData(
    webView: WebView,
    onCleared: () -> Unit,
) {
    webView.stopLoading()
    // 不调用 clearCache(true)：它会清空全应用所有 WebView 共享的磁盘缓存（含 FANBOX 等其他站点）。
    webView.clearHistory()
    webView.clearFormData()
    clearPixivCookiesAndSiteData {
        webView.post(onCleared)
    }
}

/**
 * 强制清空内置浏览器全部 Cookie、站点数据（WebStorage）、缓存、历史记录与表单数据，
 * 仅在检测到无限重定向且用户确认清空时作为兜底使用；完成后在主线程回调 [onCleared]。
 */
internal fun clearWebViewCookiesAndSiteData(
    webView: WebView,
    onCleared: () -> Unit,
) {
    webView.stopLoading()
    webView.clearCache(true)
    webView.clearHistory()
    webView.clearFormData()
    WebStorage.getInstance().deleteAllData()
    val cookieManager = CookieManager.getInstance()
    cookieManager.removeAllCookies {
        cookieManager.flush()
        webView.post(onCleared)
    }
}

/**
 * 弹出「检测到无限重定向」引导弹窗。
 */
internal fun showWebLoginRedirectLoopDialog(
    context: Context,
    onConfirmClear: () -> Unit,
): WitDialog {
    val dialog = WitDialog.MessageDialogBuilder(context)
        .setTitle(R.string.web_login_redirect_loop_title)
        .setMessage(R.string.web_login_redirect_loop_message)
        .addAction(R.string.cancel) { d, _ -> d.dismiss() }
        .addAction(
            0,
            R.string.web_login_redirect_loop_clear,
            WitDialogAction.ACTION_PROP_POSITIVE,
        ) { d, _ ->
            d.dismiss()
            onConfirmClear()
        }
        .create()
    dialog.show()
    return dialog
}

/**
 * 弹出「网页登录账号与当前 Shaft 账号不一致」弹窗（不可返回/点外取消）。
 */
internal fun showWebLoginAccountMismatchDialog(
    context: Context,
    onCancelLogin: () -> Unit,
    onRelogin: () -> Unit,
): WitDialog {
    val dialog = WitDialog.MessageDialogBuilder(context)
        .setTitle(R.string.web_login_account_mismatch_title)
        .setMessage(R.string.web_login_account_mismatch_message)
        .addAction(R.string.web_login_account_mismatch_cancel) { d, _ ->
            d.dismiss()
            onCancelLogin()
        }
        .addAction(
            0,
            R.string.web_login_account_mismatch_relogin,
            WitDialogAction.ACTION_PROP_POSITIVE,
        ) { d, _ ->
            d.dismiss()
            onRelogin()
        }
        .create()
    dialog.setCancelable(false)
    dialog.setCanceledOnTouchOutside(false)
    dialog.show()
    return dialog
}

/**
 * 弹出「当前无法确认登录是否有效」弹窗（不可返回/点外取消）。
 */
internal fun showWebLoginVerifyUnavailableDialog(
    context: Context,
    onRejectClear: () -> Unit,
    onForceSave: () -> Unit,
): WitDialog {
    val dialog = WitDialog.MessageDialogBuilder(context)
        .setTitle(R.string.web_login_verify_unavailable_title)
        .setMessage(R.string.web_login_verify_unavailable_message)
        .addAction(R.string.web_login_verify_unavailable_reject) { d, _ ->
            d.dismiss()
            onRejectClear()
        }
        .addAction(
            0,
            R.string.web_login_verify_unavailable_force,
            WitDialogAction.ACTION_PROP_POSITIVE,
        ) { d, _ ->
            d.dismiss()
            onForceSave()
        }
        .create()
    dialog.setCancelable(false)
    dialog.setCanceledOnTouchOutside(false)
    dialog.show()
    return dialog
}
