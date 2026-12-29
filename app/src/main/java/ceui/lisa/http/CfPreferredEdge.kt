package ceui.lisa.http

import android.content.Context
import ceui.lisa.BuildConfig
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Local
import ceui.pixiv.utils.NetworkStateManager
import com.tencent.mmkv.MMKV
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dns
import timber.log.Timber

/**
 * 统一的 Cloudflare CDN 域名优选 [Dns]：命中已知 CF 域名且存在有效优选 IP 时，
 * 直接返回显式构造的 [InetAddress]。Cloudflare 图片模式固定走边缘地址，其余请求交给 [Dns.SYSTEM]。
 */
object CfPreferredDns : Dns {

    private val CF_HOSTS: Set<String> = buildSet {
        addAll(CronetEdgeRouter.DIRECT_CONNECT_HOSTS)
        add("pixshaft.com")
        add("api.pixshaft.com")
        add("media.pixshaft.com")
        add("dl.pixshaft.com")
    }

    @JvmStatic
    fun isCfHost(hostname: String?): Boolean {
        if (hostname == null) return false
        val lower = hostname.lowercase(Locale.US)
        return lower in CF_HOSTS || bypassImageDns(lower)
    }

    @JvmStatic
    fun bypassImageDns(hostname: String): Boolean =
        Shaft.sSettings?.isDirectConnect != false &&
            ImageHostManager.isCloudflareEdgeMode() &&
            isImageHost(hostname)

    override fun lookup(hostname: String): List<InetAddress> =
        if (bypassImageDns(hostname)) {
            cloudflareImageAddresses(hostname)
        } else {
            CfPreferredEdgeStore.resolvePinnedIfActive(hostname) ?: Dns.SYSTEM.lookup(hostname)
        }

    /**
     * OkHttp routing for Cloudflare images. The image host always uses the edge addresses,
     * and its URL and TLS SNI stay unchanged.
     */
    @JvmStatic
    @JvmOverloads
    fun cloudflareImageEdgeDns(fallback: Dns = IPv4OnlyDns): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            if (isImageHost(hostname)) cloudflareImageAddresses(hostname) else fallback.lookup(hostname)
    }

    @JvmStatic
    @Throws(UnknownHostException::class)
    fun cloudflareImageAddresses(hostname: String): List<InetAddress> {
        if (isImageHost(hostname)) {
            CfPreferredEdgeStore.activeIpv4OrNull()?.let { ip ->
                CloudflareIpv4Ranges.toInetAddress(hostname, ip)?.let { return listOf(it) }
            }
        }
        val candidates = LinkedHashSet<String>().apply {
            add(CronetEdgeRouter.peekPreferredEdgeIp())
            addAll(CronetEdgeRouter.DEFAULT_EDGE_IPS)
        }
        val addresses = candidates.mapNotNull { CloudflareIpv4Ranges.toInetAddress(hostname, it) }
        if (addresses.isEmpty()) throw UnknownHostException("No configured Cloudflare edge IPv4 for $hostname")
        return addresses
    }

    private fun isImageHost(hostname: String): Boolean =
        hostname.equals(CronetEdgeRouter.PXIMG_I_HOST, ignoreCase = true)
}

enum class CfPreferredEdgeStatus {
    NONE,
    VALID,
    INVALID,
}

data class CfPreferredEdgeState(
    val configured: String = "",
    val resolvedIp: String? = null,
    val status: CfPreferredEdgeStatus = CfPreferredEdgeStatus.NONE,
    val pendingRecheck: Boolean = false,
)

/**
 * 持久化读取与写入辅助（无可变进程状态）：
 * 供非 DI 的底层网络组件（[CronetEdgeRouter]、[IPv4OnlyDns]、[HttpDns]）同步读取当前生效的优选 IPv4。
 */
object CfPreferredEdgeStore {

    private const val MMKV_KEY_RESOLVED_IP = "cf_preferred_edge_resolved_ip_v1"
    private const val MMKV_KEY_RESOLVED_HOST = "cf_preferred_edge_resolved_host_v1"
    private const val MMKV_KEY_INVALID = "cf_preferred_edge_invalid_v1"

    interface Backend {
        fun isLiteBuild(): Boolean
        fun loadConfigured(): String
        fun saveConfigured(value: String)
        fun loadResolvedHost(): String?
        fun loadResolvedIp(): String?
        fun isMarkedInvalid(): Boolean
        fun saveResolution(host: String, resolvedIp: String?, invalid: Boolean)
        fun clearResolution()
    }

    object DefaultBackend : Backend {
        override fun isLiteBuild(): Boolean = BuildConfig.IS_LITE

        override fun loadConfigured(): String =
            Shaft.sSettings?.cfPreferredEdge?.trim().orEmpty()

        override fun saveConfigured(value: String) {
            val settings = Shaft.sSettings ?: return
            settings.cfPreferredEdge = value
            Local.setSettings(settings)
        }

        override fun loadResolvedHost(): String? =
            runCatching { MMKV.defaultMMKV()?.decodeString(MMKV_KEY_RESOLVED_HOST, null) }.getOrNull()

        override fun loadResolvedIp(): String? =
            runCatching { MMKV.defaultMMKV()?.decodeString(MMKV_KEY_RESOLVED_IP, null) }.getOrNull()

        override fun isMarkedInvalid(): Boolean =
            runCatching { MMKV.defaultMMKV()?.decodeBool(MMKV_KEY_INVALID, false) ?: false }.getOrDefault(false)

        override fun saveResolution(host: String, resolvedIp: String?, invalid: Boolean) {
            runCatching {
                val mmkv = MMKV.defaultMMKV() ?: return
                mmkv.encode(MMKV_KEY_RESOLVED_HOST, host)
                if (resolvedIp != null) {
                    mmkv.encode(MMKV_KEY_RESOLVED_IP, resolvedIp)
                } else {
                    mmkv.removeValueForKey(MMKV_KEY_RESOLVED_IP)
                }
                mmkv.encode(MMKV_KEY_INVALID, invalid)
            }
        }

        override fun clearResolution() {
            runCatching {
                val mmkv = MMKV.defaultMMKV() ?: return
                mmkv.removeValueForKey(MMKV_KEY_RESOLVED_HOST)
                mmkv.removeValueForKey(MMKV_KEY_RESOLVED_IP)
                mmkv.removeValueForKey(MMKV_KEY_INVALID)
            }
        }
    }

    /**
     * 返回当前**有效且未禁用**的 Cloudflare 优选 IPv4；未配置、配置无效或非 GitHub 渠道均返回 `null`。
     */
    @JvmStatic
    fun activeIpv4OrNull(): String? = activeIpv4OrNull(DefaultBackend)

    /**
     * 若 [hostname] 属于 Cloudflare CDN 域名且当前存在有效优选 IP，
     * 直接用 IPv4 字节构造 [InetAddress] 返回（零 DNS 查询）；否则返回 `null`。
     */
    @JvmStatic
    fun resolvePinnedIfActive(hostname: String?): List<InetAddress>? {
        if (!CfPreferredDns.isCfHost(hostname)) return null
        val preferredIp = activeIpv4OrNull() ?: return null
        val pinned = CloudflareIpv4Ranges.toInetAddress(hostname!!, preferredIp) ?: return null
        return listOf(pinned)
    }

    internal fun activeIpv4OrNull(backend: Backend): String? {
        if (backend.isLiteBuild()) return null
        val configured = CloudflareIpv4Ranges.normalizeInput(backend.loadConfigured())
        if (configured.isNullOrEmpty()) return null
        if (CloudflareIpv4Ranges.isIpv4Literal(configured)) {
            return configured.takeIf { CloudflareIpv4Ranges.isCloudflareIpv4(it) }
        }
        if (backend.isMarkedInvalid()) return null
        if (backend.loadResolvedHost() != configured) return null
        val resolved = backend.loadResolvedIp() ?: return null
        return resolved.takeIf { CloudflareIpv4Ranges.isCloudflareIpv4(it) }
    }

    internal fun snapshotState(backend: Backend = DefaultBackend, pendingRecheck: Boolean = false): CfPreferredEdgeState {
        if (backend.isLiteBuild()) return CfPreferredEdgeState()
        val raw = backend.loadConfigured()
        if (raw.isEmpty()) return CfPreferredEdgeState()
        val configured = CloudflareIpv4Ranges.normalizeInput(raw)
        if (configured.isNullOrEmpty()) {
            return CfPreferredEdgeState(configured = raw, resolvedIp = null, status = CfPreferredEdgeStatus.INVALID)
        }
        if (CloudflareIpv4Ranges.isIpv4Literal(configured)) {
            val valid = CloudflareIpv4Ranges.isCloudflareIpv4(configured)
            return CfPreferredEdgeState(
                configured = configured,
                resolvedIp = if (valid) configured else null,
                status = if (valid) CfPreferredEdgeStatus.VALID else CfPreferredEdgeStatus.INVALID,
            )
        }
        val invalid = backend.isMarkedInvalid()
        val resolved = if (!invalid && backend.loadResolvedHost() == configured) {
            backend.loadResolvedIp()?.takeIf { CloudflareIpv4Ranges.isCloudflareIpv4(it) }
        } else {
            null
        }
        val status = if (invalid) CfPreferredEdgeStatus.INVALID else CfPreferredEdgeStatus.VALID
        return CfPreferredEdgeState(
            configured = configured,
            resolvedIp = resolved,
            status = status,
            pendingRecheck = pendingRecheck,
        )
    }
}

/**
 * 纯逻辑校验与冷启动复核器：可注入 DNS 与在线状态判定以便单测完整覆盖。
 */
class CfPreferredEdgeValidator(
    private val backend: CfPreferredEdgeStore.Backend = CfPreferredEdgeStore.DefaultBackend,
    private val dnsLookup: (String) -> List<InetAddress> = { host ->
        InetAddress.getAllByName(host).toList()
    },
    private val isOnline: () -> Boolean = { true },
) {

    enum class RejectReason {
        INVALID_SYNTAX,
        NON_CF_IP,
        DNS_FAILED,
        DNS_NON_CF_IP,
    }

    sealed class ApplyResult {
        data object Cleared : ApplyResult()
        data class Applied(val state: CfPreferredEdgeState) : ApplyResult()
        data class Rejected(val reason: RejectReason) : ApplyResult()
    }

    sealed class VerifyOutcome {
        data object NoOp : VerifyOutcome()
        data class Valid(val state: CfPreferredEdgeState, val ipChanged: Boolean) : VerifyOutcome()
        data class Invalidated(val state: CfPreferredEdgeState) : VerifyOutcome()
        data class DeferredOffline(val state: CfPreferredEdgeState) : VerifyOutcome()
    }

    fun applyInputBlocking(rawInput: String): ApplyResult {
        val normalized = CloudflareIpv4Ranges.normalizeInput(rawInput)
            ?: return ApplyResult.Rejected(RejectReason.INVALID_SYNTAX)

        if (normalized.isEmpty()) {
            backend.saveConfigured("")
            backend.clearResolution()
            return ApplyResult.Cleared
        }

        if (CloudflareIpv4Ranges.isIpv4Literal(normalized)) {
            if (!CloudflareIpv4Ranges.isCloudflareIpv4(normalized)) {
                return ApplyResult.Rejected(RejectReason.NON_CF_IP)
            }
            backend.saveConfigured(normalized)
            backend.saveResolution(normalized, normalized, invalid = false)
            return ApplyResult.Applied(
                CfPreferredEdgeState(
                    configured = normalized,
                    resolvedIp = normalized,
                    status = CfPreferredEdgeStatus.VALID,
                )
            )
        }

        val resolvedIpv4s = resolveIpv4s(normalized)
            ?: return ApplyResult.Rejected(RejectReason.DNS_FAILED)

        if (resolvedIpv4s.isEmpty()) {
            return ApplyResult.Rejected(RejectReason.DNS_FAILED)
        }

        if (!resolvedIpv4s.all { CloudflareIpv4Ranges.isCloudflareIpv4(it) }) {
            return ApplyResult.Rejected(RejectReason.DNS_NON_CF_IP)
        }

        val chosenIp = resolvedIpv4s.first()
        backend.saveConfigured(normalized)
        backend.saveResolution(normalized, chosenIp, invalid = false)
        return ApplyResult.Applied(
            CfPreferredEdgeState(
                configured = normalized,
                resolvedIp = chosenIp,
                status = CfPreferredEdgeStatus.VALID,
            )
        )
    }

    fun verifyOnStartupOrRecoveryBlocking(): VerifyOutcome {
        if (backend.isLiteBuild()) return VerifyOutcome.NoOp
        val raw = backend.loadConfigured()
        if (raw.isEmpty()) return VerifyOutcome.NoOp

        val normalized = CloudflareIpv4Ranges.normalizeInput(raw)
        if (normalized.isNullOrEmpty()) {
            backend.saveResolution(raw, null, invalid = true)
            return VerifyOutcome.Invalidated(
                CfPreferredEdgeState(configured = raw, resolvedIp = null, status = CfPreferredEdgeStatus.INVALID)
            )
        }

        if (CloudflareIpv4Ranges.isIpv4Literal(normalized)) {
            return if (CloudflareIpv4Ranges.isCloudflareIpv4(normalized)) {
                backend.saveResolution(normalized, normalized, invalid = false)
                VerifyOutcome.Valid(
                    CfPreferredEdgeState(normalized, normalized, CfPreferredEdgeStatus.VALID),
                    ipChanged = false,
                )
            } else {
                backend.saveResolution(normalized, null, invalid = true)
                VerifyOutcome.Invalidated(
                    CfPreferredEdgeState(normalized, null, CfPreferredEdgeStatus.INVALID)
                )
            }
        }

        val previousIp = CfPreferredEdgeStore.activeIpv4OrNull(backend)
        val resolvedIpv4s = resolveIpv4s(normalized)
        if (resolvedIpv4s == null) {
            if (!isOnline()) {
                return VerifyOutcome.DeferredOffline(
                    CfPreferredEdgeStore.snapshotState(backend, pendingRecheck = true)
                )
            }
            backend.saveResolution(normalized, null, invalid = true)
            return VerifyOutcome.Invalidated(
                CfPreferredEdgeState(normalized, null, CfPreferredEdgeStatus.INVALID)
            )
        }

        if (resolvedIpv4s.isEmpty() || !resolvedIpv4s.all { CloudflareIpv4Ranges.isCloudflareIpv4(it) }) {
            backend.saveResolution(normalized, null, invalid = true)
            return VerifyOutcome.Invalidated(
                CfPreferredEdgeState(normalized, null, CfPreferredEdgeStatus.INVALID)
            )
        }

        val newIp = resolvedIpv4s.first()
        backend.saveResolution(normalized, newIp, invalid = false)
        return VerifyOutcome.Valid(
            CfPreferredEdgeState(normalized, newIp, CfPreferredEdgeStatus.VALID),
            ipChanged = previousIp != newIp,
        )
    }

    private fun resolveIpv4s(host: String): List<String>? = try {
        dnsLookup(host)
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
    } catch (t: Throwable) {
        Timber.tag("CfPreferredEdge").w(t, "DNS lookup failed for %s", host)
        null
    }
}

@Singleton
class CfPreferredEdgeController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val networkStateManager: NetworkStateManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val validator = CfPreferredEdgeValidator(
        dnsLookup = { host ->
            if (Shaft.sSettings?.isUseSecureDns == true) {
                HttpDns.getInstance().queryDoHBlocking(host)
            } else {
                InetAddress.getAllByName(host).toList()
            }
        },
        isOnline = { networkStateManager.networkState.value?.isOnline == true },
    )
    private val _state = MutableStateFlow(CfPreferredEdgeStore.snapshotState())
    val state: StateFlow<CfPreferredEdgeState> = _state.asStateFlow()

    @Volatile
    private var started = false

    @Volatile
    private var pendingOfflineRecheck = false

    fun startColdStartCheck() {
        if (started || BuildConfig.IS_LITE) return
        started = true
        networkStateManager.networkState.observeForever { type ->
            if (type?.isOnline == true && pendingOfflineRecheck) {
                verifyAsync()
            }
        }
        verifyAsync()
    }

    fun currentState(): CfPreferredEdgeState = _state.value

    suspend fun applyInput(rawInput: String): CfPreferredEdgeValidator.ApplyResult {
        val result = withContext(Dispatchers.IO) {
            validator.applyInputBlocking(rawInput)
        }
        when (result) {
            is CfPreferredEdgeValidator.ApplyResult.Cleared -> {
                pendingOfflineRecheck = false
                _state.value = CfPreferredEdgeState()
                notifyNetworkLayerChanged()
            }
            is CfPreferredEdgeValidator.ApplyResult.Applied -> {
                pendingOfflineRecheck = false
                _state.value = result.state
                notifyNetworkLayerChanged()
            }
            is CfPreferredEdgeValidator.ApplyResult.Rejected -> Unit
        }
        return result
    }

    private fun verifyAsync() {
        scope.launch {
            when (val outcome = validator.verifyOnStartupOrRecoveryBlocking()) {
                is CfPreferredEdgeValidator.VerifyOutcome.NoOp -> {
                    pendingOfflineRecheck = false
                    _state.value = CfPreferredEdgeStore.snapshotState()
                }
                is CfPreferredEdgeValidator.VerifyOutcome.Valid -> {
                    pendingOfflineRecheck = false
                    _state.value = outcome.state
                    if (outcome.ipChanged) {
                        notifyNetworkLayerChanged()
                    }
                }
                is CfPreferredEdgeValidator.VerifyOutcome.Invalidated -> {
                    pendingOfflineRecheck = false
                    _state.value = outcome.state
                    notifyNetworkLayerChanged()
                }
                is CfPreferredEdgeValidator.VerifyOutcome.DeferredOffline -> {
                    pendingOfflineRecheck = true
                    _state.value = outcome.state
                }
            }
        }
    }

    private fun notifyNetworkLayerChanged() {
        CronetInterceptor.onPreferredEdgeChanged(context)
        FirstPartyCronetInterceptor.onPreferredEdgeChanged()
        HttpDns.invalidate()
    }
}
