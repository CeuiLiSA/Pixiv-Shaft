package ceui.pixiv.ui.debug

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.http.AppApiProxyInterceptor
import ceui.lisa.http.CfBlockDetector
import ceui.lisa.http.CfPreferredDns
import ceui.lisa.http.CfPreferredEdgeStore
import ceui.lisa.http.CloudflareIpv4Ranges
import ceui.lisa.http.CronetAlpnMode
import ceui.lisa.http.CronetInterceptor
import ceui.lisa.http.HttpDns
import ceui.lisa.http.IPv4OnlyDns
import ceui.lisa.http.ImageHostManager
import ceui.lisa.http.PixivHeaders
import ceui.lisa.http.RubySSLSocketFactory
import ceui.lisa.http.TrustAllCertManager
import ceui.lisa.http.fromJson
import ceui.lisa.utils.Params
import ceui.pixiv.api.Client
import ceui.pixiv.download.ImageHeaderHedgeCall
import ceui.pixiv.download.ImageRangeRequestTiming
import ceui.pixiv.download.ParallelRangeTransfer
import ceui.pixiv.network.HeaderInterceptor
import ceui.pixiv.network.WebHeaderInterceptor
import com.google.gson.Gson
import com.google.gson.JsonObject
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Protocol
import okhttp3.Request
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** 点分四段 IPv4 前缀（可后接 :port / 路径），用于把 IP 按「段」而不是按字符数脱敏。 */
private val IPV4_PREFIX = Regex("""^(\d{1,3})\.(\d{1,3})\.\d{1,3}\.\d{1,3}""")

/**
 * 代理地址脱敏：保留 scheme 和地址开头少量信息，后面统一替换为 ***。
 * 用于 PxveAPI 地址与自定义图片反代在 UI / 原始日志中的展示，避免泄露他人私有地址。
 * 例：https://your-proxy.domain → https://your***；https://192.168.10.109:3021 → https://192.168***
 *
 * IPv4 按**段**截断（保留前两段）而不是按字符数：按字符数截会随 IP 变短而越露越多，
 * 极端情况（https://1.2.3.4:8080）能把整个公网 IP 原样漏出来，正好背离脱敏的目的。
 */
internal fun maskProxyUrl(url: String): String {
    val trimmed = url.trim()
    val scheme = when {
        trimmed.startsWith("https://", ignoreCase = true) -> "https://"
        trimmed.startsWith("http://", ignoreCase = true) -> "http://"
        else -> ""
    }
    val rest = if (scheme.isEmpty()) trimmed else trimmed.substring(scheme.length)
    val ipv4 = IPV4_PREFIX.find(rest)
    val visible = if (ipv4 != null) {
        // IP：保留前两段（192.168 / 10.0），后两段与端口一律隐藏。
        "${ipv4.groupValues[1]}.${ipv4.groupValues[2]}"
    } else {
        // 域名（含 IPv6 字面量）：保留前 4 个字符。
        rest.take(4)
    }
    return "$scheme$visible***"
}

/**
 * RFC 6052 允许的六种前缀长度（/32 /40 /48 /56 /64 /96）下，被嵌入的 IPv4 各占哪几个字节。
 * 非 /96 时第 8 字节是保留位，IPv4 被它拆到两侧。
 */
private val NAT64_V4_OFFSETS = listOf(
    intArrayOf(4, 5, 6, 7),
    intArrayOf(5, 6, 7, 9),
    intArrayOf(6, 7, 9, 10),
    intArrayOf(7, 9, 10, 11),
    intArrayOf(9, 10, 11, 12),
    intArrayOf(12, 13, 14, 15),
)

/**
 * 按 [NAT64_V4_OFFSETS] 从 IPv6 里取出所有可能被嵌入的 IPv4（六种前缀长度各一个）。
 * 只负责取，不判断合不合法——由调用方拿官方 CIDR 白名单去比对。
 */
internal fun nat64EmbeddedIpv4Candidates(addr: Inet6Address): List<String> {
    val b = addr.address
    if (b.size != 16) return emptyList()
    return NAT64_V4_OFFSETS.map { idx -> idx.joinToString(".") { (b[it].toInt() and 0xFF).toString() } }
}

/** Cloudflare 回传的客户端地区、边缘节点、请求域名和连接的 SNI 状态。 */
internal data class CdnTraceInfo(
    val loc: String?,
    val colo: String?,
    val host: String?,
    val sni: String?,
)

/**
 * 从 Cloudflare trace 正文里取 [CdnTraceInfo]。
 *
 * 只认 `key=value` 行，值取**首个** `=` 之后的全部内容再去掉首尾空白 —— trace 正文里
 * `uag=` 的值本身就可能带 `=`（如 `uag=Mozilla/5.0 (a=b)`），按 `split("=")` 取值会截断。
 * 键名大小写不敏感；字段缺失或值为空一律 null（不编造）。
 */
internal fun parseCdnTrace(body: String): CdnTraceInfo {
    var loc: String? = null
    var colo: String? = null
    var host: String? = null
    var sni: String? = null
    body.lineSequence().forEach { line ->
        val eq = line.indexOf('=')
        if (eq <= 0) return@forEach
        val value = line.substring(eq + 1).trim().takeIf { it.isNotEmpty() } ?: return@forEach
        val key = line.substring(0, eq).trim()
        when {
            key.equals("loc", ignoreCase = true) -> loc = value
            key.equals("colo", ignoreCase = true) -> colo = value
            key.equals("h", ignoreCase = true) -> host = value
            key.equals("sni", ignoreCase = true) -> sni = value
        }
    }
    return CdnTraceInfo(loc = loc, colo = colo, host = host, sni = sni)
}

/**
 * 原始日志里打印 trace 正文前的脱敏。
 *
 * **只处理 `ip=` 这一行**，其余字段原样保留 —— 两个坑都堵在这：
 *   · [CfBlockDetector.maskIp] 是**盲脱敏**而不是 IP 探测器，对非地址输入它返回 `"*"`
 *     （`maskIp("NRT") == "*"`）。拿「maskIp(v) != v」当判据，会把 `colo=` / `loc=` 一并抹掉；
 *   · 按值猜同样不行：`uag=` 的 UA 串里可能带多个冒号，会落进 maskIp 的 IPv6 分支被误伤。
 * 而 trace 正文里唯一的地址字段就是 `ip=`。
 */
internal fun maskTraceIps(body: String): String =
    body.lineSequence().joinToString("\n") { line ->
        val eq = line.indexOf('=')
        val key = if (eq > 0) line.substring(0, eq).trim() else ""
        if (eq > 0 && key.equals("ip", ignoreCase = true)) {
            "$key=${CfBlockDetector.maskIp(line.substring(eq + 1))}"
        } else {
            line
        }
    }

/** 单条步骤的语义状态，决定圆点 / pill 的颜色（在 Fragment 里按状态染 v3 颜色）。 */
enum class StepStatus { INFO, OK, WARN, FAIL, RUNNING, HIGH_LATENCY, EXTREME_LATENCY }

/** 目标卡里的一行：label + 可选等宽 detail（可多行）。 */
data class TestStep(
    val label: String,
    val detail: String? = null,
    val status: StepStatus = StepStatus.INFO,
)

/** 系统 DNS 的一次解析结果，统一拆好 IPv4 / IPv6 / fake-ip / 公网 IPv6，避免各处重复过滤。 */
private data class SysDnsResult(
    val all: List<InetAddress>,
    val ipv4: List<Inet4Address>,
    val ipv6: List<Inet6Address>,
    val fakeIps: List<String>,
    val publicIpv6: List<Inet6Address>,
) {
    val hasFakeIp: Boolean get() = fakeIps.isNotEmpty()
    val hasPublicIpv6: Boolean get() = publicIpv6.isNotEmpty()
}

/**
 * 单个目标（域名）的整体判定，决定卡片右上角 pill。
 */
enum class TargetStatus { RUNNING, OK, HIGH_LATENCY, EXTREME_LATENCY, DEGRADED, POLLUTED, POLLUTED_BYPASSED, FAILED }

data class TargetReport(
    val title: String,
    val subtitle: String,
    val status: TargetStatus = TargetStatus.RUNNING,
    val steps: List<TestStep> = emptyList(),
    /** 卡片状态 pill 右侧可选的并列提示（如图片尺寸探测失败），黄底。 */
    val extraPill: String? = null,
    /** 覆盖状态 pill 的默认文案（颜色仍按 [status] 取，如图片服务器失败显示红底「图片无法加载」）。 */
    val statusPillOverride: String? = null,
)

/** 全局总览判定，决定顶部总览卡。 */
enum class OverallStatus { CLEAN, HIGH_LATENCY, EXTREME_LATENCY, DEGRADED, POLLUTED, NETWORK_DOWN }

/** 一次性弹窗事件的载荷：标题资源 + 已组好的正文（污染 / fake-ip 共用一条通道）。 */
data class NetworkAlert(val titleRes: Int, val message: String)

/**
 * 网络测试页的全部状态与测试逻辑（按项目约定，网络/异步状态归 ViewModel，
 * Fragment 只渲染）。承载 [NetworkTestFragment]。
 *
 * 该页用于「无代理环境下」诊断 Pixiv 连通性；代理（尤其 fake-ip 模式）下 DNS/ICMP 无参考价值，
 * 检测到 fake-ip 即跳过 DNS/ICMP、仅测握手，并提示用户可改 DNS 模式补全。
 *
 * 单次诊断对 app-api.pixiv.net / www.pixiv.net / i.pximg.net / pixshaft.com 依次做：
 *   1. 系统 DNS 解析 + CIDR 比对（检测本机 DNS 污染 / fake-ip；命中弹 [pollutionAlert]）
 *   2. DoH / 直连开启时，额外展示并校验应用内 [HttpDns] 实际解析路径（污染时改走此路）
 *   3. TCP 443 连通性（延迟过低标注无参考性）
 *   4. 直连开启时额外做 ICMP/echo 可达性（代理下无意义，故仅直连）
 *   5. HTTPS 握手：持续 5s 多次采样，给 min/avg/max/抖动 + TLS/协议信息
 *   · www.pixiv.net 握手后再发一次真实网页请求（/ajax/illust/{样例}），验证 web 端点可用
 *   · app-api.pixiv.net（官方域名）握手后再打一次 /cdn-cgi/trace，展示本次命中的 CDN 节点
 *     （loc= 的值 → colo= 的值）；它排在握手之后，失败不代表连通性，只记录、不参与任何判定
 *   · 开启 PxveAPI 代理时，app-api 目标替换为用户填写的代理根地址，并追加
 *     /pixiv-app-api 与 /pixiv-oauth 两条转发路径的响应探测（https 在握手成功后测；
 *     Debug 模式允许 http 代理，跳过 HTTPS 握手直接测转发）
 *
 * 所有目标握手测完后追加「图片下载探测」：对样例作品的插画图 + 画师头像各下一张真图，
 * URL 先经 [ImageHostManager.rewrite] 重写 —— 与 Glide / Manager / Ugoira 同源，
 * 所以 pixiv.cat / pixiv.re / pixiv.nl / 自定义反代在这里天然生效。
 *
 * 关键约定（来自 PR #895 的方向）：第 5 步**按目标各自复刻线上真实连接路径**，否则测出来的
 * 「通/不通」对用户没有参考价值——见 [buildHandshakeClient]：
 *   · app-api：H2+H1；直连开启时经 [CronetInterceptor]（QUIC，绕 SNI 阻断）
 *   · pixshaft：H2+H1，始终使用系统 DNS/TLS，不受 Pixiv 直连开关影响
 *   · www.pixiv.net：HTTP/1.1 + [WebHeaderInterceptor]（cookie/Host/UA）；直连开启时经 Cronet
 *   · i.pximg.net：直连开启时无 SNI + 信任所有证书 + 强制 HTTP/1.1（图片服务器按 IP 路由）
 *
 * 另含独立的「作品 API 探测」：填插画/漫画 ID，测 /v1/illust/detail 响应时间与内容。
 */
/**
 * 可选的网络测试模块范围（用于长按开始测试弹窗指定）。
 */
enum class NetworkTestModule {
    APP_API,
    WEB_API,
    IMAGE,
    PIXSHAFT,
}

@HiltViewModel
class NetworkTestViewModel @Inject constructor() : ViewModel() {

    private val probeGson = Gson()

    /** 用户选中的测试模块集合，默认全选。仅在内存中记忆（旋转屏幕保留，不落盘持久化）。 */
    private val _selectedModules = MutableStateFlow<Set<NetworkTestModule>>(NetworkTestModule.entries.toSet())
    val selectedModules: StateFlow<Set<NetworkTestModule>> = _selectedModules.asStateFlow()

    fun setSelectedModules(modules: Set<NetworkTestModule>) {
        if (modules.isEmpty()) return
        _selectedModules.value = modules.toSet()
    }

    fun isModuleSelected(module: NetworkTestModule): Boolean {
        return _selectedModules.value.contains(module)
    }

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()
    private val _illustRunning = MutableStateFlow(false)
    val illustRunning: StateFlow<Boolean> = _illustRunning.asStateFlow()
    private val _targets = MutableStateFlow<List<TargetReport>>(emptyList())
    val targets: StateFlow<List<TargetReport>> = _targets.asStateFlow()
    private val _overall = MutableStateFlow<OverallStatus?>(null)
    val overall: StateFlow<OverallStatus?> = _overall.asStateFlow()
    private val _overallSub = MutableStateFlow<String?>(null)
    val overallSub: StateFlow<String?> = _overallSub.asStateFlow()
    private val _rawLog = MutableStateFlow("")
    val rawLog: StateFlow<String> = _rawLog.asStateFlow()
    private val _illustReport = MutableStateFlow<TargetReport?>(null)
    val illustReport: StateFlow<TargetReport?> = _illustReport.asStateFlow()
    private val _imageDownloadRunning = MutableStateFlow(false)
    private val _imageDownloadReport = MutableStateFlow<TargetReport?>(null)
    val imageDownloadReport: StateFlow<TargetReport?> = _imageDownloadReport.asStateFlow()
    private val _imageDownloadSlow = MutableStateFlow(false)
    val imageDownloadSlow: StateFlow<Boolean> = _imageDownloadSlow.asStateFlow()
    private val _imageDimensionFailed = MutableStateFlow(false)
    val imageDimensionFailed: StateFlow<Boolean> = _imageDimensionFailed.asStateFlow()
    /** 检测到 DNS 污染、但污染域握手均成功（DoH/直连绕过生效）：总览黄底污染 + 绿底「网络勉强可用」。 */
    private val _pollutionBypassed = MutableStateFlow(false)
    val pollutionBypassed: StateFlow<Boolean> = _pollutionBypassed.asStateFlow()
    /** 图片服务器（官方 i.pximg.net 或当前反代域名）握手失败：顶部总览并列红底「图片无法加载」pill。 */
    private val _imageTargetFailed = MutableStateFlow(false)
    val imageTargetFailed: StateFlow<Boolean> = _imageTargetFailed.asStateFlow()

    val dohEnabled: Boolean get() = Shaft.sSettings?.isUseSecureDns == true
    val directConnect: Boolean get() = Shaft.sSettings?.isDirectConnect == true
    val tryEchEnabled: Boolean get() = Shaft.sSettings?.isTryEch == true
    val proxyEnabled: Boolean get() = Shaft.sSettings?.isUseAppApiProxy == true
    val proxyRoot: String? get() = Shaft.sSettings?.getAppApiProxy()?.let { AppApiProxyInterceptor.normalizeBase(it) }

    /** 一次性事件：检测到 DNS 污染 / fake-ip 时弹窗提醒（PR #894 的核心诉求）。 */
    private val _pollutionAlert = MutableSharedFlow<NetworkAlert>(extraBufferCapacity = 1)
    val pollutionAlert = _pollutionAlert.asSharedFlow()

    private val work = mutableListOf<TargetReport>()
    private val rawBuilder = StringBuilder()

    /** 图片下载阶段是否有步骤失败（供总体判定降级）。 */
    private var imageDownloadFailed = false

    /**
     * 图片下载卡的延迟档（HIGH_LATENCY / EXTREME_LATENCY，其余为 null）。
     * 下载卡不在 [work] 里，不参与 `work.any { ... }` 的统计——不单独喂给总览的话，
     * 会出现「顶上绿底『网络通畅』、下面红底『延迟极高』」的自相矛盾。
     */
    private var imageDownloadLatency: TargetStatus? = null

    /** http 反代等跳过连通性的图片目标：卡片判定以图片下载探测为准（探测结束回写该卡状态）。 */
    private var imageCardRelyOnDownload = false

    /** 本轮图片目标卡的标题（imageCfg.displayName ?: imageCfg.host），供下载阶段定位并回写该卡。 */
    private var imageTargetTitle: String? = null

    /** 本轮在途的 OkHttp 客户端；onCleared 时 cancelAll 中断阻塞中的 execute()，让测试尽快收尾。 */
    private val activeClients = Collections.newSetFromMap(ConcurrentHashMap<OkHttpClient, Boolean>())

    override fun onCleared() {
        // 退出页面：viewModelScope 取消只对挂起点生效，阻塞 IO（execute / isReachable）不会被打断——
        // 显式 cancel 在途 Call，配合 runTests 的阶段间 isActive 检查快速收尾，
        // 避免 VM 重建 / 重进页面时旧一轮还在跑、又并发开第二轮。
        activeClients.forEach { it.dispatcher.cancelAll() }
        super.onCleared()
    }

    /** PxveAPI 开启且地址合法时，用代理根地址替换 app-api.pixiv.net 目标；否则保持官方域名。 */
    private fun buildAppApiConfig(): TargetConfig {
        val ctx = Shaft.getContext()
        val root = proxyRoot
        if (root != null) {
            val url = try {
                root.toHttpUrl()
            } catch (e: Exception) {
                null
            }
            if (url != null) {
                val defaultPort = if (url.scheme == "http") 80 else 443
                val host = url.host + if (url.port != defaultPort) ":${url.port}" else ""
                return TargetConfig(
                    host = host,
                    subtitle = ctx.getString(R.string.network_test_target_sub_app_api_proxy, maskProxyUrl(root)),
                    cidrs = null,
                    kind = TargetKind.APP_API,
                    rootUrl = root,
                    displayName = maskProxyUrl(root),
                )
            }
        }
        return TargetConfig(
            host = APP_API_HOST,
            subtitle = ctx.getString(R.string.network_test_target_sub_app_api),
            cidrs = PIXIV_CIDRS,
            kind = TargetKind.APP_API,
        )
    }

    /** fake-ip 提示弹窗每轮测试只弹一次。 */
    private var fakeIpDialogShown = false

    /** 本轮是否检测到 fake-ip（网络通畅小字里据此去掉「DNS解析」）。 */
    private var fakeIpDetected = false

    /** www.pixiv.net 探测阶段拿到的样例作品图片地址 / 作者 ID，供下载阶段复用，避免重复请求。 */
    private var probeIllustUrl: String? = null
    private var probeUserId: String? = null

    /** 决定 [buildHandshakeClient] 用哪套客户端复刻线上连接。 */
    private enum class TargetKind { APP_API, IMAGE, PIXSHAFT, WEB_API }

    private data class TargetConfig(
        val host: String,
        val subtitle: String,
        val cidrs: List<String>?,
        val kind: TargetKind,
        /** 自定义反代为 http://（明文，非 https）：https 握手无法代表它，跳过连通性，以图片下载探测为准。 */
        val plainHttp: Boolean = false,
        /** PxveAPI 代理根地址（https://host[/path]；Debug 下可为 http://host[/path]，无尾斜杠）；仅 APP_API 走代理时非空。 */
        val rootUrl: String? = null,
        /** 卡片标题展示名；缺省用 [host]。PxveAPI 场景展示完整根地址。 */
        val displayName: String? = null,
    )

    private data class HandshakeResult(val ok: Boolean, val avgMs: Int, val maxMs: Int)

    fun runTests() {
        if (!_running.compareAndSet(false, true)) return
        work.clear()
        _targets.value = emptyList()
        _overall.value = null
        _overallSub.value = null
        _imageDownloadReport.value = null
        _imageDownloadSlow.value = false
        _imageDimensionFailed.value = false
        _pollutionBypassed.value = false
        _imageTargetFailed.value = false
        imageDownloadFailed = false
        imageDownloadLatency = null
        imageCardRelyOnDownload = false
        imageTargetTitle = null
        fakeIpDialogShown = false
        fakeIpDetected = false
        probeIllustUrl = null
        probeUserId = null
        rawBuilder.setLength(0)
        _rawLog.value = ""

        val doh = dohEnabled
        val direct = directConnect
        val appApiCfg = buildAppApiConfig()
        val appApiTitle = appApiCfg.displayName ?: appApiCfg.host
        val activeModules = _selectedModules.value
            .ifEmpty { NetworkTestModule.entries.toSet() }
        val imageSelected = NetworkTestModule.IMAGE in activeModules

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val directDesc = if (direct) {
                    "${onOff(true)} (边缘IP ${CronetInterceptor.getActiveEdgeIp()})"
                } else {
                    onOff(false)
                }
                log(
                    "环境: 安全 DNS(DoH) ${onOff(doh)} · 直连 $directDesc · " +
                        "App API 代理 ${appApiCfg.rootUrl?.let { maskProxyUrl(it) } ?: onOff(proxyEnabled)}",
                )
                log("")

                // 图片目标联动当前图片代理：反代模式下直接把目标域名换成反代域名来测（仅选中图片模块时生效）。
                val imageCfg = if (imageSelected) {
                    val imageProxy = imageProxyDomain()
                    // 自定义反代可能是 http://（明文）——https 握手无法代表它，跳过该目标的连通性，
                    // 卡片判定以图片下载探测为准（runImageDownloadPhase 结束会回写该卡状态）。
                    val imagePlainHttp = ImageHostManager.getMode() == ImageHostManager.Mode.CUSTOM &&
                        ImageHostManager.getCustomHost().trim().startsWith("http://", ignoreCase = true)
                    imageCardRelyOnDownload = imagePlainHttp
                    if (imageProxy != null) {
                        val imageDisplay = if (ImageHostManager.getMode() == ImageHostManager.Mode.CUSTOM) {
                            maskProxyUrl(imageProxy)
                        } else {
                            imageProxy
                        }
                        TargetConfig(
                            imageProxy,
                            Shaft.getContext().getString(R.string.network_test_target_sub_image_proxy, imageDisplay),
                            null,
                            TargetKind.IMAGE,
                            plainHttp = imagePlainHttp,
                            displayName = imageDisplay,
                        )
                    } else if (ImageHostManager.isCloudflareEdgeMode()) {
                        TargetConfig(
                            "i.pximg.net",
                            Shaft.getContext().getString(R.string.image_host_pixiv_cf),
                            PIXIV_CIDRS,
                            TargetKind.IMAGE,
                        )
                    } else {
                        TargetConfig(
                            "i.pximg.net",
                            Shaft.getContext().getString(R.string.network_test_target_sub_image_official),
                            PXIMG_CIDRS,
                            TargetKind.IMAGE,
                        )
                    }
                } else {
                    null
                }
                val imageTitle = imageCfg?.let { it.displayName ?: it.host }
                imageTargetTitle = imageTitle
                val configs = mutableListOf<TargetConfig>()
                if (NetworkTestModule.APP_API in activeModules) {
                    configs.add(appApiCfg)
                }
                if (NetworkTestModule.WEB_API in activeModules) {
                    configs.add(
                        TargetConfig(
                            "www.pixiv.net",
                            Shaft.getContext().getString(R.string.network_test_target_sub_web),
                            PIXIV_CIDRS,
                            TargetKind.WEB_API,
                        ),
                    )
                }
                if (imageCfg != null) {
                    configs.add(imageCfg)
                }
                if (NetworkTestModule.PIXSHAFT in activeModules) {
                    configs.add(
                        TargetConfig(
                            "pixshaft.com",
                            Shaft.getContext().getString(R.string.network_test_target_sub_pixshaft),
                            null,
                            TargetKind.PIXSHAFT,
                        ),
                    )
                }
                val polluted = mutableListOf<String>()
                val bypassOk = mutableListOf<Boolean>()
                for (cfg in configs) {
                    val idx = addTarget(TargetReport(cfg.displayName ?: cfg.host, cfg.subtitle))
                    // Debug 模式允许 http PxveAPI：不测 HTTPS 握手，直接验证两条转发路径。
                    val plainHttpProxy = cfg.kind == TargetKind.APP_API &&
                        BuildConfig.IS_DEBUG_MODE &&
                        cfg.rootUrl?.startsWith("http://", ignoreCase = true) == true
                    if (plainHttpProxy) {
                        log("PxveAPI 为 http（Debug），跳过 HTTPS 握手，只测转发路径")
                        addStep(
                            idx,
                            TestStep(
                                strRes(R.string.network_test_pxve_http_skip),
                                strRes(R.string.network_test_pxve_http_skip_detail),
                                StepStatus.INFO,
                            ),
                        )
                        probePxveEndpoints(idx, cfg, direct)
                        // http 代理没有握手步骤可判定状态；两条转发路径都通过时置为 OK。
                        if (work[idx].status == TargetStatus.RUNNING) {
                            setStatus(idx, TargetStatus.OK)
                        }
                    } else {
                        val (isPolluted, hsOk) = testTarget(idx, cfg, doh, direct)
                        // PxveAPI 代理开启时，额外验证 /pixiv-app-api 与 /pixiv-oauth 转发路径
                        // 有正确响应（握手成功后才做；握手失败时卡片已 FAILED，无需重复报错）。
                        if (cfg.kind == TargetKind.APP_API && cfg.rootUrl != null && hsOk) {
                            probePxveEndpoints(idx, cfg, direct)
                        }
                        if (isPolluted) {
                            polluted.add(cfg.host)
                            bypassOk.add(hsOk)
                        }
                    }
                    // 退出页面：每个目标测完检查一次取消，提前收尾、不再测下一个
                    // （阻塞段内取消不了，段间放行；onCleared 已 cancel 在途 Call 加速中断）。
                    if (!isActive) {
                        log("测试已取消（退出页面），提前结束")
                        return@launch
                    }
                }

                // 所有目标握手测完之后，再做真实图片下载（插画 + 头像），联动当前图片代理（仅包含图片模块时跑）。
                val (imageSlow, imageDimFailed) = if (NetworkTestModule.IMAGE in activeModules) {
                    if (!isActive) {
                        log("测试已取消（退出页面），跳过图片下载探测")
                        return@launch
                    }
                    runImageDownloadPhase()
                } else {
                    false to false
                }

                val anyFailed = work.any { it.status == TargetStatus.FAILED }
                // 图片下载卡不在 work 里，延迟档要单独并进来，否则总览会绿、下载卡红。
                val anyHighLatency = work.any { it.status == TargetStatus.HIGH_LATENCY } ||
                    imageDownloadLatency == TargetStatus.HIGH_LATENCY
                val anyExtremeLatency = work.any { it.status == TargetStatus.EXTREME_LATENCY } ||
                    imageDownloadLatency == TargetStatus.EXTREME_LATENCY
                val anyDegraded = work.any { it.status == TargetStatus.DEGRADED } || imageDownloadFailed
                // app-api 是 app 的主 API（PxveAPI 开启时即代理目标）：它失败（握手失败 /
                // 污染且未绕过 / 代理转发路径异常）＝网络不可用，
                // 总览必须是红底「网络不可用」，且绝不能报「网络勉强可用」。
                val appApiFailed = (NetworkTestModule.APP_API in activeModules) && work.any {
                    it.title == appApiTitle &&
                        (it.status == TargetStatus.FAILED || it.status == TargetStatus.POLLUTED)
                }
                // 图片服务器（官方 i.pximg.net 或当前反代域名）失败：卡片 pill 覆盖为红底
                // 「图片无法加载」，顶部总览并列红底 pill，小字追加换图片代理的提示。
                // 局部变量用 imageFailed，避免与成员属性 imageTargetFailed 重名遮蔽。
                val imageFailed = imageSelected && imageTitle != null && work.any {
                    it.title == imageTitle &&
                        (it.status == TargetStatus.FAILED || it.status == TargetStatus.POLLUTED)
                }
                _imageTargetFailed.value = imageFailed
                // 污染但污染域握手全部成功 = 应用内绕过路径（DoH/直连）生效：
                // 总览改成黄底「检测到 DNS 污染」+ 绿底「网络勉强可用」并列，而不是刺眼的失败判定。
                // 绕过判定**只看污染域自身的握手结果**（bypassOk 只对污染域记录）；图片下载失败、
                // 延迟、其它目标（如 pixshaft.com）失败或降级各有独立卡片与 pill，不掺进绕过判定——
                // 否则「安全 DNS 开 + 污染域握手全成功、只是某个无关目标不可达」会被连带否决成红色污染。
                // 两个强制否决项：「网络勉强可用」的前提是主链路可用——
                //   · app-api 失败：主 API 都连不上，谈不上「勉强可用」；
                //   · 图片服务器失败：图片都加载不了，「勉强可用」与「图片无法加载」自相矛盾，互斥。
                val bypassActive = polluted.isNotEmpty() && bypassOk.all { it } && !appApiFailed && !imageFailed
                _pollutionBypassed.value = bypassActive
                // 高延迟与超高延迟都算「延迟高」，用于小字提示的判断。
                val latencyHosts = work.filter {
                    it.status == TargetStatus.HIGH_LATENCY || it.status == TargetStatus.EXTREME_LATENCY
                }.map { it.title }
                // 图片下载卡的延迟同样归到「图片代理慢」，小字给换图片代理的建议（仅选中图片模块时归因）。
                val imageHighLatency = imageSelected && (
                    (imageTitle != null && latencyHosts.contains(imageTitle)) || imageDownloadLatency != null
                )
                val otherHighLatency = if (imageSelected && imageTitle != null) {
                    latencyHosts.any { it != imageTitle }
                } else {
                    latencyHosts.isNotEmpty()
                }
                val ov = when {
                    appApiFailed -> OverallStatus.NETWORK_DOWN
                    polluted.isNotEmpty() -> OverallStatus.POLLUTED
                    anyFailed || anyDegraded -> OverallStatus.DEGRADED
                    anyExtremeLatency -> OverallStatus.EXTREME_LATENCY
                    anyHighLatency -> OverallStatus.HIGH_LATENCY
                    else -> OverallStatus.CLEAN
                }
                _overall.value = ov
                val ctx = Shaft.getContext()
                val imageHint = ctx.getString(R.string.network_test_high_latency_sub_image)
                val subText: String? = when {
                    ov == OverallStatus.NETWORK_DOWN -> {
                        // 主 API 失败：小字说明主 API 不可达；PxveAPI 开启时指向代理地址；
                        // 图片服务器也失败时再追加换代理提示。
                        var base = if (appApiCfg.rootUrl != null) {
                            ctx.getString(R.string.network_test_overall_unavailable_sub_proxy, maskProxyUrl(appApiCfg.rootUrl))
                        } else {
                            ctx.getString(R.string.network_test_overall_unavailable_sub)
                        }
                        if (imageFailed) base += "\n$imageHint"
                        base
                    }
                    ov == OverallStatus.HIGH_LATENCY || ov == OverallStatus.EXTREME_LATENCY -> {
                        val generic = ctx.getString(R.string.network_test_overall_high_latency_sub)
                        // 图片代理与其他端点都高延迟：通用提示在上，图片代理提示在下面一行。
                        when {
                            imageHighLatency && otherHighLatency -> "$generic\n$imageHint"
                            imageHighLatency -> imageHint
                            else -> generic
                        }
                    }
                    ov == OverallStatus.CLEAN -> buildCleanOverallSub(
                        ctx = ctx,
                        fakeIpDetected = fakeIpDetected,
                        imageSelected = imageSelected,
                        imageDimFailed = imageDimFailed,
                        imageSlow = imageSlow,
                    )
                    ov == OverallStatus.DEGRADED -> {
                        // 部分异常：小字说明连通性/握手问题；图片服务器失败时追加换代理提示。
                        var base = ctx.getString(R.string.network_test_overall_degraded_sub)
                        if (imageFailed) base += "\n$imageHint"
                        base
                    }
                    ov == OverallStatus.POLLUTED -> {
                        // 绕过生效：小字保持绕过说明（「小字不动」）；图片服务器同时失败时追加换代理提示。
                        // 绕过未生效：小字同「部分异常」；图片服务器失败时同样追加换代理提示。
                        var base = if (bypassActive) {
                            ctx.getString(R.string.network_test_overall_polluted_bypass_sub)
                        } else {
                            ctx.getString(R.string.network_test_overall_degraded_sub)
                        }
                        if (imageFailed) base += "\n$imageHint"
                        base
                    }
                    else -> null
                }
                _overallSub.value = subText
                // 图片服务器失败：卡片 pill 覆盖为红底「图片无法加载」（颜色仍按 FAILED/POLLUTED 取红）。
                val imageIdx = if (imageTitle != null) work.indexOfFirst { it.title == imageTitle } else -1
                if (imageIdx >= 0 && imageFailed) {
                    work[imageIdx] = work[imageIdx].copy(
                        statusPillOverride = ctx.getString(R.string.network_test_image_unavailable),
                    )
                    publish()
                }
                log(
                    "总体判定: " + when (ov) {
                        OverallStatus.CLEAN -> "网络通畅"
                        OverallStatus.HIGH_LATENCY -> "有端点高延迟"
                        OverallStatus.EXTREME_LATENCY -> "有端点延迟极高"
                        OverallStatus.DEGRADED -> "部分异常"
                        OverallStatus.POLLUTED -> "DNS 污染"
                        OverallStatus.NETWORK_DOWN -> "网络不可用"
                    },
                )
                log("总览说明: $subText")
                if (polluted.isNotEmpty()) {
                    _pollutionAlert.emit(
                        NetworkAlert(R.string.network_test_pollution_dialog_title, buildPollutionMessage(polluted, doh, direct)),
                    )
                }
            } catch (e: Exception) {
                // 兜底：任何一步意外异常都不能把「测试中」按钮卡死或让协程静默死掉。
                // 但取消必须放行（onCleared / 退出页面时 scope 取消，吞掉会留下半场状态）。
                if (e is CancellationException) throw e
                log("测试异常终止: ${e.javaClass.simpleName}: ${e.message}")
                Timber.e(e, "network test aborted")
                _overall.value = OverallStatus.DEGRADED
                _overallSub.value = Shaft.getContext().getString(R.string.network_test_aborted_sub)
            } finally {
                _running.value = false
            }
        }
    }

    /**
     * @return (该目标本机 DNS 是否被判定为污染, 握手是否成功)。
     *   第二元素在污染时决定「绕过是否生效」，同时也是 PxveAPI 转发路径探测的前置条件，
     *   所以每条 return 都要给出**真实**的握手结果，不能因为该分支不关心污染就恒填 false。
     */
    private fun testTarget(idx: Int, cfg: TargetConfig, doh: Boolean, direct: Boolean): Pair<Boolean, Boolean> {
        log("========== ${cfg.displayName ?: cfg.host} ==========")

        // http 反代：握手客户端只走 HTTPS，无法代表明文反代（且 host 常带非 443 端口），
        // 直接跳过连通性 / 握手，卡片判定由 runImageDownloadPhase 以真实下载结果回写。
        if (cfg.kind == TargetKind.IMAGE && cfg.plainHttp) {
            addStep(
                idx,
                TestStep(
                    strRes(R.string.network_test_skip_connectivity),
                    strRes(R.string.network_test_skip_http_proxy),
                    StepStatus.INFO,
                ),
            )
            // 占位即显示「跳过」：该卡不做连通性判定；下载成功时回写也保持「跳过」（见 syncImageTargetCard）。
            work[idx] = work[idx].copy(
                status = TargetStatus.OK,
                statusPillOverride = strRes(R.string.network_test_pill_skipped),
            )
            publish()
            log("图片目标为 http 反代，跳过握手，以图片下载探测为准")
            log("")
            return false to true
        }

        // 自定义反代可能带端口（imageProxyDomain() 保留 host:port）：DNS 解析与 TCP 探测要拆开。
        val originalHost = cfg.host.substringBefore(':')
        val connPort = cfg.host.substringAfter(':', "443").toIntOrNull() ?: 443

        val cfState = if (CfPreferredDns.isCfHost(originalHost)) CfPreferredEdgeStore.snapshotState() else null
        val activeCfIp = if (cfState != null) CfPreferredEdgeStore.activeIpv4OrNull() else null
        if (activeCfIp != null && cfState != null && CloudflareIpv4Ranges.isIpv4Literal(cfState.configured)) {
            val pinnedAddr = CloudflareIpv4Ranges.toInetAddress(originalHost, activeCfIp) as? Inet4Address
            if (pinnedAddr != null) {
                addStep(
                    idx,
                    TestStep(
                        strRes(R.string.network_test_dns_step),
                        strRes(R.string.network_test_dns_cf_ip_skipped, activeCfIp),
                        StepStatus.INFO,
                    ),
                )
                log("已锁定 CF 优选 IP ($activeCfIp)，跳过本地 DNS 与 HttpDns")
                return finishTargetWithIp(
                    idx = idx,
                    cfg = cfg,
                    connPort = connPort,
                    direct = direct,
                    targetIp = pinnedAddr,
                    polluted = false,
                    hasExtraDirtyIpv4 = false,
                )
            }
        }

        val isCfDomainActive = activeCfIp != null && cfState != null && !CloudflareIpv4Ranges.isIpv4Literal(cfState.configured)
        if (!isCfDomainActive && cfg.kind == TargetKind.IMAGE && ImageHostManager.isCloudflareEdgeMode()) {
            val edgeIp = CronetInterceptor.getActiveEdgeIp()
            val pinnedAddr = CloudflareIpv4Ranges.toInetAddress(originalHost, edgeIp) as? Inet4Address
            if (pinnedAddr != null) {
                addStep(
                    idx,
                    TestStep(
                        strRes(R.string.network_test_dns_step),
                        strRes(R.string.network_test_dns_cf_ip_skipped, edgeIp),
                        StepStatus.INFO,
                    ),
                )
                log("PIXIV_CF 模式下 i.pximg.net 映射 CF 边缘 IP ($edgeIp)，跳过本地 DNS 与 HttpDns")
                return finishTargetWithIp(
                    idx = idx,
                    cfg = cfg,
                    connPort = connPort,
                    direct = direct,
                    targetIp = pinnedAddr,
                    polluted = false,
                    hasExtraDirtyIpv4 = false,
                )
            }
        }
        val dnsHost = if (isCfDomainActive) cfState!!.configured else originalHost
        val effectiveCidrs = if (isCfDomainActive) (cfg.cidrs ?: CloudflareIpv4Ranges.CIDRS) else cfg.cidrs
        if (isCfDomainActive) {
            addStep(
                idx,
                TestStep(
                    strRes(R.string.network_test_dns_step),
                    strRes(R.string.network_test_dns_cf_domain_target, dnsHost),
                    StepStatus.INFO,
                ),
            )
            log("已设置 CF 优选域名 ($dnsHost)，本地 DNS 与 HttpDns 转为检查该域名")
        }

        val sysAddrs = try {
            InetAddress.getAllByName(dnsHost).toList()
        } catch (e: UnknownHostException) {
            addStep(
                idx,
                TestStep(
                    strRes(R.string.network_test_dns_step),
                    strRes(R.string.network_test_dns_resolve_failed, e.message),
                    StepStatus.FAIL,
                ),
            )
            log("系统 DNS 解析失败: ${e.message}")
            setStatus(idx, TargetStatus.FAILED)
            return false to false
        }
        val dns = analyzeSysDns(sysAddrs, effectiveCidrs)
        val ipv4 = dns.ipv4
        // fake-ip 检测：代理接管 DNS 时返回保留地址。不取消目标——跳过 DNS/ping，仅测握手，
        // 且不再把解析出的 IP 喂给 OkHttp（让代理接管路由）。
        if (dns.hasFakeIp) {
            addStep(
                idx,
                TestStep(
                    strRes(R.string.network_test_dns_step),
                    strRes(R.string.network_test_dns_fakeip, dns.fakeIps.joinToString()),
                    StepStatus.WARN,
                ),
            )
            log("检测到 fake-ip: ${dns.fakeIps.joinToString()}，跳过 DNS/ping，仅测握手")
            fakeIpDetected = true
            val hs = httpsHandshakeSampled(idx, cfg, null, direct, fakeIp = true)
            var pixshaftAlive = true
            if (cfg.kind == TargetKind.PIXSHAFT && hs.ok) {
                pixshaftAlive = probePixshaftHealth(idx, cfg, null, direct)
            }
            // 握手走标准 TLS，成功即证书链有效；max/avg 超阈值判延迟异常。源站未存活直接判 FAILED。
            setStatus(
                idx,
                when {
                    !hs.ok || !pixshaftAlive -> TargetStatus.FAILED
                    hs.maxMs > EXTREME_LATENCY_MS -> TargetStatus.EXTREME_LATENCY
                    hs.avgMs > HIGH_LATENCY_MS -> TargetStatus.HIGH_LATENCY
                    else -> TargetStatus.OK
                },
            )
            if (hs.ok) appendLatencyToSubtitle(idx, hs.avgMs, hs.maxMs)
            if (!fakeIpDialogShown) {
                fakeIpDialogShown = true
                log("fake-ip 提示弹窗（本轮仅一次）")
                viewModelScope.launch {
                    _pollutionAlert.emit(
                        NetworkAlert(R.string.network_test_fakeip_dialog_title, strRes(R.string.network_test_fakeip_dialog_body)),
                    )
                }
            }
            log("")
            // fake-ip 下不判污染（isPolluted=false，bypassOk 不消费第二元素），但握手结果要如实返回：
            // Clash 等 fake-ip 环境正是自建 PxveAPI 的典型场景，恒填 false 会让转发路径探测整段不跑。
            return false to (hs.ok && pixshaftAlive)
        }
        log("DNS: " + dns.all.joinToString(", ") { it.hostAddress ?: "?" })

        // 没开 PxveAPI 时，官方 Pixiv 域名如果被系统 DNS 返回公网 IPv6，直接视为 DNS 污染。
        // 只认公网 IPv6：fake-ip 给的非公网 IPv6 不走这条判定（仍由上面的 fake-ip / 代理逻辑处理）。
        val pixivPublicIpv6 = !proxyEnabled && isPixivDomain(dnsHost) && dns.hasPublicIpv6
        if (pixivPublicIpv6) {
            log("官方 Pixiv 域名返回公网 IPv6，直接判 DNS 污染")
        }
        var polluted = pixivPublicIpv6

        // 一次算好 IPv4 的 CIDR 命中与可用的 cleanV4，后续展示、握手、判定共用，避免重复过滤。
        val cidrHits = effectiveCidrs?.let { cidrs ->
            ipv4.map { a -> a to cidrs.firstOrNull { isIpInCidr(a.hostAddress ?: "", it) } }
        }
        val cleanV4 = if (cidrHits != null) cidrHits.filter { it.second != null }.map { it.first } else ipv4
        val cleanCount = cleanV4.size

        if (cidrHits != null) {
            val sb = StringBuilder()
            for ((a, hit) in cidrHits) {
                val ip = a.hostAddress ?: continue
                if (hit != null) {
                    sb.append(strRes(R.string.network_test_dns_hit, ip, hit))
                } else {
                    sb.append(strRes(R.string.network_test_dns_miss, ip))
                }
            }
            // 文案跟着判定走：没判污染（开了 PxveAPI / 非官方 Pixiv 域名 / 非公网 IPv6）时仍是「跳过」，
            // 否则卡片会出现「实锤被污染」配一个绿色 pill 的自相矛盾。
            dns.ipv6.forEach { addr ->
                val res = if (pixivPublicIpv6 && addr in dns.publicIpv6) {
                    R.string.network_test_dns_ipv6_polluted
                } else {
                    R.string.network_test_dns_ipv6_skip
                }
                sb.append(strRes(res, addr.hostAddress))
            }
            polluted = (ipv4.isNotEmpty() && cleanCount == 0) || polluted
            val st = when {
                polluted -> StepStatus.FAIL
                ipv4.isEmpty() -> StepStatus.WARN
                cleanCount < ipv4.size -> StepStatus.WARN
                else -> StepStatus.OK
            }
            addStep(idx, TestStep(strRes(R.string.network_test_dns_step_count, dns.all.size), sb.toString().trimEnd(), st))
        } else {
            addStep(
                idx,
                TestStep(
                    strRes(R.string.network_test_dns_step_count, dns.all.size),
                    dns.all.joinToString("\n") { strRes(R.string.network_test_dns_item, it.hostAddress) },
                    StepStatus.OK,
                ),
            )
        }

        // DoH / 直连开启时，展示应用真正使用的解析路径（HttpDns）。仅对 pixiv 域名有意义
        // —— HttpDns 只为 pixiv API/图片域名兜底，pixshaft.com 不走它。
        var appIp: Inet4Address? = null
        if ((doh || direct) && effectiveCidrs != null) {
            try {
                val appAddrs = HttpDns.getInstance().lookup(dnsHost)
                val appV4 = appAddrs.filterIsInstance<Inet4Address>()

                // 判断应用内解析结果是否干净
                val sb = StringBuilder()
                var appClean = 0
                for (a in appV4) {
                    val ip = a.hostAddress ?: continue
                    val hit = effectiveCidrs.firstOrNull { isIpInCidr(ip, it) }
                    if (hit != null) {
                        appClean++
                        sb.append(strRes(R.string.network_test_dns_hit, ip, hit))
                    } else {
                        sb.append(strRes(R.string.network_test_dns_miss, ip))
                    }
                }
                appAddrs.filter { it !is Inet4Address }
                    .forEach { sb.append(strRes(R.string.network_test_dns_ipv6_skip, it.hostAddress)) }

                val appPolluted = appV4.isNotEmpty() && appClean == 0
                val st = when {
                    appV4.isEmpty() -> StepStatus.WARN
                    appPolluted -> StepStatus.FAIL
                    appClean < appV4.size -> StepStatus.WARN
                    else -> StepStatus.OK
                }

                addStep(
                    idx,
                    TestStep(
                        strRes(R.string.network_test_dns_app_step, appAddrs.size),
                        sb.toString().trimEnd(),
                        st,
                    ),
                )
                log("HttpDns: " + appAddrs.joinToString(", ") { it.hostAddress ?: "?" })

                // 只取干净的应用内解析结果
                appIp = if (effectiveCidrs != null) {
                    appV4.firstOrNull { a -> effectiveCidrs.any { isIpInCidr(a.hostAddress ?: "", it) } }
                } else {
                    appV4.firstOrNull()
                }
            } catch (e: Exception) {
                addStep(
                    idx,
                    TestStep(
                        strRes(R.string.network_test_dns_app_step_plain),
                        strRes(R.string.network_test_dns_app_failed, e.message),
                        StepStatus.WARN,
                    ),
                )
            }
        }

        // 选用于后续连通性 / 握手的目标 IP：优先干净的系统解析，污染时退到应用内解析路径。
        val targetIp: Inet4Address? = cleanV4.firstOrNull() ?: appIp
        if (targetIp == null) {
            // 直连 + Cronet 覆盖的域名（APP_API / WEB_API）：真实 app 直连时走
            // CronetInterceptor 的 host_resolver_rules 钉 Cloudflare IP，根本不经本地 DNS——
            // 本机解析被污染也应仍跑一次 Cronet 握手（不钉 IP），否则「app 明明能用」会被
            // appApiFailed → NETWORK_DOWN 误诊成主 API 不可达。
            if (polluted && direct &&
                (cfg.kind == TargetKind.APP_API || cfg.kind == TargetKind.WEB_API)
            ) {
                log("本机 DNS 不可信，直连下 ${cfg.host} 由 Cronet 钉 IP——改走 Cronet 握手（不钉 IP）")
                addStep(
                    idx,
                    TestStep(
                        strRes(R.string.network_test_skip_cronet),
                        strRes(R.string.network_test_skip_cronet_detail, cfg.host),
                        StepStatus.WARN,
                    ),
                )
                val hs = httpsHandshakeWithCronetFailover(idx, cfg, null, direct, bypassDns = true)
                val status = when {
                    !hs.ok -> TargetStatus.POLLUTED
                    hs.maxMs > EXTREME_LATENCY_MS -> TargetStatus.EXTREME_LATENCY
                    hs.avgMs > HIGH_LATENCY_MS -> TargetStatus.HIGH_LATENCY
                    else -> TargetStatus.POLLUTED_BYPASSED
                }
                setStatus(idx, status)
                if (hs.ok) appendLatencyToSubtitle(idx, hs.avgMs, hs.maxMs)
                log("")
                return polluted to hs.ok
            }
            val detail = if (polluted) {
                strRes(R.string.network_test_skip_polluted)
            } else {
                strRes(R.string.network_test_skip_no_ipv4)
            }
            addStep(idx, TestStep(strRes(R.string.network_test_skip_connectivity), detail, StepStatus.WARN))
            log("跳过后续: $detail")
            setStatus(idx, if (polluted) TargetStatus.POLLUTED else TargetStatus.FAILED)
            return polluted to false
        }
        if (polluted && cleanV4.isEmpty() && targetIp === appIp) {
            addStep(
                idx,
                TestStep(
                    strRes(R.string.network_test_bypass_step),
                    strRes(R.string.network_test_bypass_detail, targetIp.hostAddress),
                    StepStatus.WARN,
                ),
            )
        }

        return finishTargetWithIp(
            idx = idx,
            cfg = cfg,
            connPort = connPort,
            direct = direct,
            targetIp = targetIp,
            polluted = polluted,
            hasExtraDirtyIpv4 = effectiveCidrs != null && cleanV4.size < ipv4.size,
        )
    }

    private fun finishTargetWithIp(
        idx: Int,
        cfg: TargetConfig,
        connPort: Int,
        direct: Boolean,
        targetIp: Inet4Address,
        polluted: Boolean,
        hasExtraDirtyIpv4: Boolean,
    ): Pair<Boolean, Boolean> {
        tcpPing(idx, targetIp.hostAddress ?: "", connPort)
        if (direct) icmpPing(idx, targetIp)
        val hs = httpsHandshakeWithCronetFailover(idx, cfg, targetIp, direct)
        // www.pixiv.net 握手后再发一次真实网页请求，验证 web 端点；失败只降级不算握手失败。
        var webDegraded = false
        if (cfg.kind == TargetKind.WEB_API && hs.ok) {
            webDegraded = !probeWebEndpoint(idx, cfg, targetIp, direct)
        }
        // pixshaft.com 明确判断源站存活 (/health)
        var pixshaftAlive = true
        if (cfg.kind == TargetKind.PIXSHAFT && hs.ok) {
            pixshaftAlive = probePixshaftHealth(idx, cfg, targetIp, direct)
        }

        val status = when {
            polluted && !hs.ok -> TargetStatus.POLLUTED
            polluted -> TargetStatus.POLLUTED_BYPASSED
            !hs.ok -> TargetStatus.FAILED
            !pixshaftAlive -> TargetStatus.FAILED
            hs.maxMs > EXTREME_LATENCY_MS -> TargetStatus.EXTREME_LATENCY
            hs.avgMs > HIGH_LATENCY_MS -> TargetStatus.HIGH_LATENCY
            webDegraded -> TargetStatus.DEGRADED
            hasExtraDirtyIpv4 -> TargetStatus.DEGRADED
            else -> TargetStatus.OK
        }
        setStatus(idx, status)
        if (hs.ok) appendLatencyToSubtitle(idx, hs.avgMs, hs.maxMs)
        log("")
        return polluted to (hs.ok && pixshaftAlive)
    }

    private fun tcpPing(idx: Int, ip: String, port: Int) {
        try {
            val t0 = System.currentTimeMillis()
            Socket().use { it.connect(InetSocketAddress(ip, port), 3000) }
            val ms = System.currentTimeMillis() - t0
            val stepLabel = strRes(R.string.network_test_tcp_step, port)
            if (ms <= 10) {
                addStep(idx, TestStep(stepLabel, strRes(R.string.network_test_tcp_too_fast, ms), StepStatus.WARN))
            } else {
                addStep(idx, TestStep(stepLabel, strRes(R.string.network_test_tcp_ok, ms), StepStatus.OK))
            }
            log("TCP $port: ${ms}ms")
        } catch (e: Exception) {
            addStep(
                idx,
                TestStep(strRes(R.string.network_test_tcp_step, port), strRes(R.string.network_test_tcp_fail, e.message), StepStatus.FAIL),
            )
            log("TCP $port 不可达: ${e.message}")
        }
    }

    /** 仅直连模式做 —— 代理下测 ICMP 无意义（ICMP 会透过代理）。 */
    private fun icmpPing(idx: Int, ip: Inet4Address) {
        val samples = mutableListOf<Long>()
        repeat(3) {
            try {
                val t0 = System.currentTimeMillis()
                if (ip.isReachable(2000)) samples.add(System.currentTimeMillis() - t0)
            } catch (_: Exception) {
            }
        }
        val stepLabel = strRes(R.string.network_test_icmp_step)
        if (samples.isNotEmpty()) {
            val avg = samples.average().toInt()
            addStep(idx, TestStep(stepLabel, strRes(R.string.network_test_icmp_ok, samples.size, avg), StepStatus.OK))
            log("ICMP: ${samples.size}/3 avg ${avg}ms")
        } else {
            addStep(idx, TestStep(stepLabel, strRes(R.string.network_test_icmp_warn), StepStatus.WARN))
            log("ICMP: 0/3")
        }
    }

    /**
     * 为目标构建与线上同源的 OkHttpClient —— 测什么路径就用 app 真实连这个域名时的那套
     * （见 [Client] 的 createAPPAPI / createPixshaftService 与 Shaft 图片 client）：
     *   · APP_API：H2+H1；直连开启时挂 [CronetInterceptor]（请求转 QUIC，绕 SNI 阻断）。
     *   · PIXSHAFT：H2+H1 + 系统 DNS/TLS，和线上 pixshaft client 一致。
     *   · IMAGE：直连开启时无 SNI（[RubySSLSocketFactory]）+ 信任所有证书 + 关主机名校验 + 强制 HTTP/1.1。
     * 连接池 0 空闲 → 每次调用都重新握手；默认用 [pinnedDns] 把域名钉到本次选定的 IP；
     * 未钉 IP（fake-ip / 代理 / Cronet 绕过）时用线上同一个 [IPv4OnlyDns] 过滤污染的 IPv6
     * ——诊断页必须和线上客户端用同一份白名单，否则测出来的结论不等于用户实际的表现。
     * Cronet 路径除外，其走自身 host-resolver 规则，固定到 Cloudflare IP。fake-ip 模式传 pin=false 不钉 IP，
     * 交给系统 DNS + 代理接管路由。
     */
    private fun buildHandshakeClient(cfg: TargetConfig, ip: Inet4Address?, direct: Boolean, pin: Boolean = true): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .dns(IPv4OnlyDns)
        if (pin && ip != null) {
            val pinnedDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(ip)
            }
            builder.dns(pinnedDns)
        }
        when (cfg.kind) {
            TargetKind.APP_API -> {
                builder.protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                builder.addInterceptor(HeaderInterceptor())
                if (direct) addCronet(builder)
            }
            TargetKind.IMAGE -> {
                if (ImageHostManager.isCloudflareEdgeMode()) {
                    if (direct) {
                        addCronet(builder)
                    } else if (!pin || ip == null) {
                        builder.dns(CfPreferredDns.cloudflareImageEdgeDns())
                    }
                } else if (direct && !ImageHostManager.requiresStandardClient()) {
                    // 直连覆写（无 SNI / HttpDns 硬编码 IP）只对官方 i.pximg.net 有效；
                    // 反代模式（pixiv.cat / 自定义反代）必须走系统 DNS + 标准 TLS。
                    try {
                        builder.sslSocketFactory(RubySSLSocketFactory(), TrustAllCertManager())
                        builder.hostnameVerifier { _, _ -> true }
                    } catch (e: Exception) {
                        Timber.e(e, "image no-SNI SSL init error")
                    }
                }
                // Shaft 的图片客户端全局强制 HTTP/1.1，握手也要复刻这条路径。
                builder.protocols(listOf(Protocol.HTTP_1_1))
            }
            TargetKind.PIXSHAFT -> {
                builder.protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            }
            TargetKind.WEB_API -> {
                // 镜像 createWebAPIService：H1 + Web 头 + 直连 Cronet。
                builder.protocols(listOf(Protocol.HTTP_1_1))
                builder.addInterceptor(WebHeaderInterceptor())
                if (direct) addCronet(builder)
            }
        }
        return builder.build().also { activeClients.add(it) }
    }

    private fun addCronet(builder: OkHttpClient.Builder) {
        CronetInterceptor.installOn(builder, Shaft.getContext())
    }

    /** 该目标本次握手实际走的路径，标在步骤 label 上让用户看清测的是哪条链路。 */
    private fun handshakePathDesc(cfg: TargetConfig, direct: Boolean): String = when (cfg.kind) {
        TargetKind.IMAGE -> {
            if (ImageHostManager.isCloudflareEdgeMode()) {
                if (direct) {
                    cronetPathDescription()
                } else {
                    strRes(R.string.network_test_path_standard_tls)
                }
            } else if (direct && !ImageHostManager.requiresStandardClient()) {
                strRes(R.string.network_test_path_no_sni)
            } else {
                strRes(R.string.network_test_path_standard_tls)
            }
        }
        TargetKind.PIXSHAFT -> strRes(R.string.network_test_path_standard_tls)
        else -> if (direct) cronetPathDescription() else strRes(R.string.network_test_path_standard_tls)
    }

    private fun cronetPathDescription(bypassDns: Boolean = false): String {
        val mode = CronetInterceptor.getActiveAlpnMode(Shaft.getContext())
        return if (mode == CronetAlpnMode.AUTO) {
            strRes(if (bypassDns) R.string.network_test_path_cronet_bypass else R.string.network_test_path_cronet)
        } else {
            val label = if (bypassDns) R.string.network_test_path_cronet_alpn_bypass else R.string.network_test_path_cronet_alpn
            strRes(label, mode.id.uppercase())
        }
    }

    /**
     * 直连模式下官方 Pixiv 域名的握手包装：
     * 首次采样失败时，自动触发一轮跨网段 Cloudflare 边缘 IP 强制探活；
     * 命中可用节点后立即切换全局活跃引擎并复测，避免单个边缘节点异常导致诊断误报。
     */
    private fun httpsHandshakeWithCronetFailover(
        idx: Int,
        cfg: TargetConfig,
        ip: Inet4Address?,
        direct: Boolean,
        bypassDns: Boolean = false,
    ): HandshakeResult {
        // 固定边缘 IP 的单协议诊断只报告指定 IP 的结果。
        val canProbeCronet = direct &&
            cfg.rootUrl == null &&
            (
                cfg.kind == TargetKind.APP_API ||
                    cfg.kind == TargetKind.WEB_API ||
                    (cfg.kind == TargetKind.IMAGE && ImageHostManager.isCloudflareEdgeMode())
                ) &&
            (
                CfPreferredEdgeStore.activeIpv4OrNull() == null ||
                    CronetInterceptor.getActiveAlpnMode(Shaft.getContext()) == CronetAlpnMode.AUTO
                )
        // 首轮失败且随后要探活切节点时，跳过对已失败节点的 5s CDN trace，避免白等及复测后卡片出现重复 trace 步骤。
        val first = httpsHandshakeSampled(
            idx,
            cfg,
            ip,
            direct,
            bypassDns = bypassDns,
            skipTraceWhenFailed = canProbeCronet,
        )
        if (first.ok || !canProbeCronet || !viewModelScope.isActive) {
            return first
        }

        val stepIdx = work[idx].steps.size
        addStep(
            idx,
            TestStep(
                strRes(R.string.network_test_edge_probe_step),
                strRes(R.string.network_test_edge_probing),
                StepStatus.RUNNING,
            ),
        )
        val summary = CronetInterceptor.probeAndSwitchEdgeIp(
            Shaft.getContext(),
            true,
            CronetInterceptor.CancelSignal { !viewModelScope.isActive },
        )
        // 页面已销毁/诊断已取消：直接退出，避免把中断中的探活写成「所有节点均不可达」。
        if (!viewModelScope.isActive) {
            return first
        }
        summary.attemptLogs.forEach { log("边缘探活: $it") }
        if (summary.selectedIp != null) {
            val proto = summary.protocol?.takeIf { it.isNotBlank() } ?: "-"
            val detail = if (summary.switched) {
                strRes(
                    R.string.network_test_edge_probe_switched,
                    summary.previousIp,
                    summary.selectedIp,
                    proto,
                    summary.elapsedMs,
                )
            } else {
                strRes(
                    R.string.network_test_edge_probe_recovered,
                    summary.selectedIp,
                    proto,
                    summary.elapsedMs,
                )
            }
            updateStep(idx, stepIdx, detail, StepStatus.OK)
            log(
                "直连边缘切换: ${summary.previousIp} -> ${summary.selectedIp} " +
                    "(switched=${summary.switched}, $proto, ${summary.elapsedMs}ms)",
            )
            if (!viewModelScope.isActive) return first
            return httpsHandshakeSampled(idx, cfg, ip, direct, bypassDns = bypassDns)
        }

        val failDetail = if (summary.engineUnavailable) {
            strRes(R.string.network_test_edge_probe_unavailable)
        } else {
            strRes(R.string.network_test_edge_probe_failed)
        }
        updateStep(idx, stepIdx, failDetail, StepStatus.FAIL)
        log("直连边缘探活失败: ${summary.attemptLogs.size} 个候选节点均不可达")
        return first
    }

    /**
     * HTTPS 握手：用 [buildHandshakeClient] 复刻该目标的真实连接，持续 5s 反复建连
     * （连接池 0 空闲，每次都重新握手），实时刷新 min/avg/max/抖动。
     */
    private fun httpsHandshakeSampled(
        idx: Int,
        cfg: TargetConfig,
        ip: Inet4Address?,
        direct: Boolean,
        fakeIp: Boolean = false,
        bypassDns: Boolean = false,
        skipTraceWhenFailed: Boolean = false,
    ): HandshakeResult {
        val pathDesc = when {
            fakeIp -> strRes(R.string.network_test_path_fakeip)
            bypassDns -> cronetPathDescription(bypassDns = true)
            else -> handshakePathDesc(cfg, direct)
        }
        val stepIdx = work[idx].steps.size
        addStep(
            idx,
            TestStep(strRes(R.string.network_test_hs_step, pathDesc), strRes(R.string.network_test_sampling), StepStatus.RUNNING),
        )
        // fake-ip：不走直连覆写（Cronet / 无 SNI / HttpDns 对代理无意义），标准 TLS + 系统 DNS。
        // bypassDns：本机 DNS 不可信，但直连下域名由 Cronet host_resolver_rules 钉 IP——
        // 不把（被污染的）解析结果钉进 OkHttp，交给 Cronet 自己的规则解析。
        val client = try {
            buildHandshakeClient(cfg, ip, if (fakeIp) false else direct, pin = !fakeIp && !bypassDns)
        } catch (e: Exception) {
            // 客户端构建失败（如 Cronet 引擎初始化异常）也要落成步骤失败，而不是中断整轮测试。
            log("握手客户端构建失败: ${e.javaClass.simpleName}: ${e.message}")
            updateStep(idx, stepIdx, strRes(R.string.network_test_hs_build_failed, "${e.javaClass.simpleName}: ${e.message}"), StepStatus.FAIL)
            return HandshakeResult(false, 0, 0)
        }
        // SNI 由 socket 工厂控制，与 URL 无关；统一用域名即可（无 SNI 路径仍会被 RubySSLSocketFactory 抹掉）。
        val reqPath = if (cfg.kind == TargetKind.PIXSHAFT) "/health" else "/"
        val request = Request.Builder().url("https://${cfg.host}$reqPath").head().build()

        val samples = mutableListOf<Long>()
        var fail = 0
        var tls: String? = null
        var cipher: String? = null
        var proto: String? = null
        var firstErr: String? = null

        try {
            val deadline = System.currentTimeMillis() + 5000
            var n = 0
            // viewModelScope.isActive：退出页面后立刻停采样，不再等到 5s 窗口耗尽。
            while (System.currentTimeMillis() < deadline && n < 15 && viewModelScope.isActive) {
                n++
                val t0 = System.currentTimeMillis()
                try {
                    client.newCall(request).execute().use { resp ->
                        samples.add(System.currentTimeMillis() - t0)
                        proto = resp.protocol.toString()
                        resp.handshake?.let {
                            tls = it.tlsVersion.javaName
                            cipher = it.cipherSuite.javaName
                        }
                    }
                } catch (e: Exception) {
                    fail++
                    if (firstErr == null) firstErr = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
                }
                updateStep(idx, stepIdx, handshakeDetail(samples, fail, tls, cipher, proto, firstErr, direct && CronetInterceptor.shouldInterceptHost(cfg.host)), StepStatus.RUNNING)
            }

            // CDN 命中节点：握手之后的附加信息，失败不代表连通性（见 probeCdnTrace）。
            // 只认官方 app-api.pixiv.net —— PxveAPI 代理目标的 host 是自建源，语义不同。
            if (cfg.kind == TargetKind.APP_API && cfg.rootUrl == null &&
                !(skipTraceWhenFailed && samples.isEmpty())
            ) {
                probeCdnTrace(idx, cfg, client)
            }
        } finally {
            activeClients.remove(client)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }

        val ok = samples.isNotEmpty()
        val avgMs = if (samples.isNotEmpty()) samples.average().toInt() else 0
        val maxMs = if (samples.isNotEmpty()) samples.max().toInt() else 0
        val st = when {
            !ok -> StepStatus.FAIL
            fail > 0 -> StepStatus.WARN
            else -> StepStatus.OK
        }
        val useCronetEch = direct && CronetInterceptor.shouldInterceptHost(cfg.host)
        val echSummary = if (useCronetEch) CronetInterceptor.getEchStatusSummary(Shaft.getContext()) else null
        updateStep(idx, stepIdx, handshakeDetail(samples, fail, tls, cipher, proto, firstErr, useCronetEch), st)
        val echLog = if (echSummary != null && echSummary.tryEchEnabled) {
            " · ECH(active=${echSummary.activeForQuic}, fallback=${echSummary.fallbackPlainQuic}, src=${echSummary.configSource}, qOk=${echSummary.quicAcceptedCount}, qRej=${echSummary.quicRejectedCount}, tcpOk=${echSummary.tcpAcceptedCount})"
        } else {
            ""
        }
        val summaryLine = if (ok) {
            " · min ${samples.min()} avg $avgMs max ${samples.max()} ms · ${tls ?: proto}"
        } else {
            " · ${firstErr ?: ""}"
        }
        log("HTTPS($pathDesc): 成功 ${samples.size} / 失败 $fail$summaryLine$echLog")
        return HandshakeResult(ok, avgMs, maxMs)
    }

    private fun handshakeDetail(
        samples: List<Long>,
        fail: Int,
        tls: String?,
        cipher: String?,
        proto: String?,
        firstErr: String?,
        isCronetDirect: Boolean = false,
    ): String {
        val sb = StringBuilder()
        if (samples.isNotEmpty()) {
            val min = samples.min()
            val max = samples.max()
            val avg = samples.average().toInt()
            sb.append(strRes(R.string.network_test_hs_success, samples.size))
            if (fail > 0) sb.append(strRes(R.string.network_test_hs_fail_count, fail))
            sb.append(strRes(R.string.network_test_hs_stats, min, avg, max, max - min))
            if (tls != null) {
                sb.append(strRes(R.string.network_test_hs_tls, tls))
                cipher?.let { sb.append(strRes(R.string.network_test_hs_cipher, it)) }
            } else {
                // Cronet/QUIC 路径短路了 OkHttp 的 TLS 层，没有握手对象，只能报协商出的协议。
                proto?.let { sb.append(strRes(R.string.network_test_hs_proto_direct, it)) }
                if (isCronetDirect) {
                    val ech = CronetInterceptor.getEchStatusSummary(Shaft.getContext())
                    if (ech != null && ech.tryEchEnabled) {
                        when {
                            !ech.nativeHooksAvailable -> sb.append(strRes(R.string.network_test_hs_ech_unavailable))
                            ech.fallbackPlainQuic -> sb.append(strRes(R.string.network_test_hs_ech_fallback))
                            ech.activeForQuic -> sb.append(
                                strRes(R.string.network_test_hs_ech_config_ready, ech.configSource, ech.configBytesLength),
                            )
                        }
                    }
                }
            }
        } else {
            sb.append(strRes(R.string.network_test_hs_all_failed, fail))
            firstErr?.let { sb.append(strRes(R.string.network_test_hs_first_err, it)) }
            sb.append(strRes(R.string.network_test_hs_reasons))
        }
        return sb.toString()
    }

    /**
     * 握手之后的附加信息：向 Cloudflare 的 `/cdn-cgi/trace` 要一次「本次命中了哪个边缘节点」。
     *
     * **位置即语义**：它排在握手采样之后、复用握手那一个客户端（同一套 DNS 钉 IP、同一套拦截器），
     * 所以它**不是连通性判据** —— 失败（超时 / 非 2xx / 正文没有 `colo=`）只落灰色 INFO，
     * 不改卡片状态、不进总览判定。用途是排查「握手通、但某个 CF 节点有问题」这类场景。
     * 展示 `loc=` → `colo=`。仅在 Trace 请求成功且 `h=` 匹配时，显示该连接的 `sni=` 状态。
     *
     * 只对**官方** app-api.pixiv.net 调用（PxveAPI 代理目标的 host 是自建源，
     * 它的 trace 反映的是那一跳的边缘，语义不同，不在这里展示）。
     */
    private fun probeCdnTrace(idx: Int, cfg: TargetConfig, client: OkHttpClient) {
        // 握手可能因退出页面而结束；cancelAll 只取消已有 Call，不能阻止这里再发新请求。
        viewModelScope.ensureActive()
        val stepIdx = work[idx].steps.size
        addStep(
            idx,
            TestStep(strRes(R.string.network_test_trace_step), strRes(R.string.network_test_requesting), StepStatus.RUNNING),
        )
        // 复用握手客户端的 DNS 钉 IP / 拦截器 / 连接池，只覆盖 callTimeout。
        // callTimeout 不能省：直连路径走 CronetInterceptor，它只认 callTimeout，
        // connect/read/write 三个对它完全无效（同 CfBlockGuide.traceClient 踩过的坑），
        // 少了它，一次卡住的 trace 能把采样窗口白拖 30 秒。
        val traceClient = client.newBuilder()
            .callTimeout(TRACE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        val noSniEvidence = strRes(R.string.network_test_trace_sni_unknown)
        try {
            val request = Request.Builder().url("https://${cfg.host}${TRACE_PATH}").get().build()
            val tryEchAtRequestStart = tryEchEnabled
            traceClient.newCall(request).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val info = parseCdnTrace(body)
                val loc = info.loc
                val colo = info.colo
                log("CDN trace(${cfg.host}): HTTP ${resp.code}")
                if (loc != null || colo != null) {
                    // 完整的 trace 正文进原始日志，ip= 已脱敏。
                    log(maskTraceIps(body.trimEnd()))
                } else {
                    // 不是 trace 正文（如被 CF 拦下的 HTML）：不整段灌进日志，只留个能辨认的头。
                    // 先按完整行脱敏，再截断/折叠；否则非首行的 ip= 会失去键名边界而泄露。
                    val snippet = maskTraceIps(body.trim()).take(TRACE_LOG_SNIPPET).replace('\n', ' ')
                    log("CDN trace 正文非 trace 格式: $snippet")
                }
                val detail = when {
                    // 失败原因（HTTP 码 / 正文形态）只进原始日志：这一步失败不代表连通性，
                    // 卡片上给一句统一说法就够，不必把内部原因摆进步骤。
                    !resp.isSuccessful || colo == null -> strRes(R.string.network_test_trace_fail)
                    loc != null -> strRes(R.string.network_test_trace_node, loc, colo)
                    else -> colo
                }
                val sni = info.sni.takeIf {
                    resp.isSuccessful && request.url.host.equals(info.host, ignoreCase = true)
                }
                val sniDetail = when (sni) {
                    "encrypted" -> strRes(R.string.network_test_trace_sni_encrypted)
                    "plaintext" -> {
                        val attempt = if (tryEchAtRequestStart) {
                            strRes(R.string.network_test_env_ech_on)
                        } else {
                            strRes(R.string.network_test_env_ech_off)
                        }
                        "${strRes(R.string.network_test_trace_sni_plaintext)}\n$attempt"
                    }
                    else -> noSniEvidence
                }
                val status = if (resp.isSuccessful && colo != null) StepStatus.OK else StepStatus.INFO
                updateStep(idx, stepIdx, "$detail\n$sniDetail", status)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val msg = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
            val detail = strRes(R.string.network_test_trace_fail)
            updateStep(idx, stepIdx, "$detail\n$noSniEvidence", StepStatus.INFO)
            log("CDN trace 失败: $msg")
        }
    }

    /**
     * www.pixiv.net 的真实网页请求：GET /ajax/illust/{样例作品}（匿名 SFW 可用），
     * 校验返回 error=false 且带图片地址；顺带把地址/作者 ID 存下来给图片下载阶段复用。
     * @return 是否成功拿到有效响应（失败只把目标降为 DEGRADED，不算握手失败）。
     */
    private fun probeWebEndpoint(idx: Int, cfg: TargetConfig, ip: Inet4Address, direct: Boolean): Boolean {
        val stepIdx = work[idx].steps.size
        addStep(
            idx,
            TestStep(strRes(R.string.network_test_web_step, SAMPLE_ILLUST_ID), strRes(R.string.network_test_requesting), StepStatus.RUNNING),
        )
        var client: OkHttpClient? = null
        var ok = false
        try {
            client = buildHandshakeClient(cfg, ip, direct)
            val t0 = System.currentTimeMillis()
            val request = Request.Builder()
                .url("https://www.pixiv.net/ajax/illust/$SAMPLE_ILLUST_ID?lang=zh")
                .get()
                .build()
            client.newCall(request).execute().use { resp ->
                val ms = System.currentTimeMillis() - t0
                val json = runCatching { resp.body?.fromJson(probeGson, JsonObject::class.java) }.getOrNull()
                val error = json?.get("error")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
                val bodyObj = json?.getAsJsonObject("body")
                val urls = bodyObj?.getAsJsonObject("urls")
                val small = urls?.get("small")?.takeIf { it.isJsonPrimitive }?.asString
                val thumb = urls?.get("thumb")?.takeIf { it.isJsonPrimitive }?.asString
                val regular = urls?.get("regular")?.takeIf { it.isJsonPrimitive }?.asString
                val url = small ?: thumb ?: regular
                probeIllustUrl = url
                probeUserId = bodyObj?.get("userId")?.takeIf { it.isJsonPrimitive }?.asString
                ok = resp.code in 200..299 && !error && url != null
                if (ok) {
                    updateStep(idx, stepIdx, strRes(R.string.network_test_web_ok, resp.code, ms, SAMPLE_ILLUST_ID), StepStatus.OK)
                    log("网页请求: HTTP ${resp.code} ${ms}ms url=$url")
                } else {
                    updateStep(idx, stepIdx, strRes(R.string.network_test_web_degraded, resp.code, error), StepStatus.WARN)
                    log("网页请求异常: HTTP ${resp.code} error=$error")
                }
            }
        } catch (e: Exception) {
            updateStep(idx, stepIdx, strRes(R.string.network_test_web_failed, "${e.javaClass.simpleName}: ${e.message}"), StepStatus.WARN)
            log("网页请求失败: ${e.message}")
        } finally {
            client?.let {
                activeClients.remove(it)
                it.connectionPool.evictAll()
                it.dispatcher.executorService.shutdown()
            }
        }
        return ok
    }

    /**
     * Pixshaft 的源站存活探测：向 /health 发起 GET 请求，明确判断后端源站是否存活。
     * 校验 HTTP 200..299 且响应体为 JSON 且 ok == true。
     * @return 源站是否存活（失败则卡片判为 FAILED）。
     */
    private fun probePixshaftHealth(idx: Int, cfg: TargetConfig, ip: Inet4Address?, direct: Boolean): Boolean {
        viewModelScope.ensureActive()
        val stepIdx = work[idx].steps.size
        addStep(
            idx,
            TestStep(strRes(R.string.network_test_pixshaft_health_step), strRes(R.string.network_test_requesting), StepStatus.RUNNING),
        )
        var client: OkHttpClient? = null
        var alive = false
        try {
            client = buildHandshakeClient(cfg, ip, direct)
            val t0 = System.currentTimeMillis()
            val scheme = if (cfg.plainHttp) "http" else "https"
            val request = Request.Builder()
                .url("$scheme://${cfg.host}/health")
                .get()
                .build()
            client.newCall(request).execute().use { resp ->
                val ms = System.currentTimeMillis() - t0
                if (!resp.isSuccessful) {
                    updateStep(idx, stepIdx, strRes(R.string.network_test_pixshaft_health_fail, resp.code, ms), StepStatus.FAIL)
                    log("Pixshaft /health 失败: HTTP ${resp.code} ${ms}ms")
                } else {
                    val bodyStr = resp.body?.byteStream()
                        ?.let { readCapped(it, MAX_HEALTH_RESPONSE_BYTES).first.toString(Charsets.UTF_8) }
                        .orEmpty()
                    val json = runCatching { probeGson.fromJson(bodyStr, JsonObject::class.java) }.getOrNull()
                    val ok = json?.get("ok")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true
                    alive = ok
                    if (alive) {
                        updateStep(idx, stepIdx, strRes(R.string.network_test_pixshaft_health_ok, resp.code, ms), StepStatus.OK)
                        log("Pixshaft /health: HTTP ${resp.code} ${ms}ms ok=true")
                    } else {
                        val snippet = bodyStr.trim().take(TRACE_LOG_SNIPPET).replace('\r', ' ').replace('\n', ' ')
                        updateStep(idx, stepIdx, strRes(R.string.network_test_pixshaft_health_err, resp.code, ms), StepStatus.FAIL)
                        log("Pixshaft /health 未就绪: HTTP ${resp.code} ${ms}ms ok=$ok body=$snippet")
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val msg = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
            updateStep(idx, stepIdx, strRes(R.string.network_test_pixshaft_health_error, msg), StepStatus.FAIL)
            log("Pixshaft /health 请求异常: $msg")
        } finally {
            client?.let {
                activeClients.remove(it)
                it.connectionPool.evictAll()
                it.dispatcher.executorService.shutdown()
            }
        }
        return alive
    }

    // ---- PxveAPI 代理转发路径探测（仅开启代理时） ----

    /**
     * PxveAPI 代理开启时，验证代理的 /pixiv-app-api 与 /pixiv-oauth 两条转发路径有正确响应。
     * 探测 URL 一律由 [AppApiProxyInterceptor.rewrite] 生成 —— 和生产请求同一套拼接逻辑，
     * 自己手拼 `root + "/pixiv-app-api"` 会绕开它的双前缀去重：用户把根地址按
     * 「误填完整 PxveAPI 地址」的形态填成 https://proxy/pixiv-app-api（拦截器专门兼容、有单测
     * 覆盖）时，手拼会多出一层前缀打成 404，把一个实际能用的配置诬告成代理异常。
     * 用真实子路径请求（而不是只打前缀）避免 Hono 通配路由对裸前缀返回 404 的误报。
     * 判定：200..499 且非 404 视为链路通（400/401/403 是无凭证时 Pixiv 的预期响应）；
     * 404 / 5xx / 连接失败视为代理异常，并把该目标置为失败。
     * Debug 模式允许 http 代理：此时不测 HTTPS 握手，客户端也退回标准 HTTP，不走 Cronet。
     */
    private fun probePxveEndpoints(idx: Int, cfg: TargetConfig, direct: Boolean) {
        val root = cfg.rootUrl ?: return
        val plainHttp = root.startsWith("http://", ignoreCase = true)
        val appStepIdx = work[idx].steps.size
        addStep(
            idx,
            TestStep(strRes(R.string.network_test_pxve_app_api_step), strRes(R.string.network_test_requesting), StepStatus.RUNNING),
        )
        val oauthStepIdx = work[idx].steps.size
        addStep(
            idx,
            TestStep(strRes(R.string.network_test_pxve_oauth_step), strRes(R.string.network_test_requesting), StepStatus.RUNNING),
        )

        var client: OkHttpClient? = null
        try {
            // http 代理只做明文请求验证，不套 Cronet/QUIC；https 代理继续复刻真实握手客户端。
            client = buildHandshakeClient(cfg, null, if (plainHttp) false else direct, pin = false)
            val appOk = runPxveRequest(
                idx,
                appStepIdx,
                client,
                AppApiProxyInterceptor.rewrite(APP_API_PROBE_URL.toHttpUrl(), root),
                R.string.network_test_pxve_app_api_path,
            )
            val oauthOk = runPxveRequest(
                idx,
                oauthStepIdx,
                client,
                AppApiProxyInterceptor.rewrite(OAUTH_PROBE_URL.toHttpUrl(), root),
                R.string.network_test_pxve_oauth_path,
                method = "POST",
            )
            if (!appOk || !oauthOk) {
                setStatus(idx, TargetStatus.FAILED)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val msg = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
            updateStep(idx, appStepIdx, strRes(R.string.network_test_pxve_failed, msg), StepStatus.FAIL)
            updateStep(idx, oauthStepIdx, strRes(R.string.network_test_pxve_failed, msg), StepStatus.FAIL)
            log("PxveAPI 转发探测异常终止: $msg")
            setStatus(idx, TargetStatus.FAILED)
        } finally {
            client?.let {
                activeClients.remove(it)
                it.connectionPool.evictAll()
                it.dispatcher.executorService.shutdown()
            }
        }
    }

    private fun runPxveRequest(
        idx: Int,
        stepIdx: Int,
        client: OkHttpClient,
        url: HttpUrl?,
        pathLabelRes: Int,
        method: String = "GET",
    ): Boolean {
        if (url == null) {
            // root 来自 normalizeBase，正常不可能拼不出来；真拼不出来就是地址非法，如实报错。
            updateStep(idx, stepIdx, strRes(R.string.network_test_pxve_failed, "invalid proxy url"), StepStatus.FAIL)
            log("PxveAPI ${strRes(pathLabelRes)}: 代理地址非法，无法拼出探测 URL")
            return false
        }
        val t0 = System.currentTimeMillis()
        try {
            val requestBuilder = Request.Builder().url(url)
            // /pixiv-oauth/auth/token 的真实语义是 POST；用 GET 会被部分后端直接 404，造成误报。
            if (method == "POST") {
                requestBuilder.post(ByteArray(0).toRequestBody())
            } else {
                requestBuilder.get()
            }
            client.newCall(requestBuilder.build()).execute().use { resp ->
                val ms = System.currentTimeMillis() - t0
                val code = resp.code
                // Cloudflare 拦截必须从「缺凭证的预期响应」里摘出来：403 本来落在通过区间内，
                // 代理节点被 CF 拦时这里会亮绿灯说「转发链路通」，而用户那边其实完全用不了 ——
                // 同一件事的另一张脸。判定见 CfBlockDetector。
                val cfBlocked = CfBlockDetector.isCfBlock(resp)
                val ok = !cfBlocked && code in 200..499 && code != 404
                val detail = when {
                    cfBlocked -> strRes(R.string.network_test_pxve_cf_blocked, ms, code)
                    code == 404 -> strRes(R.string.network_test_pxve_not_found, ms, code, strRes(pathLabelRes))
                    code in 200..299 -> strRes(R.string.network_test_pxve_ok_2xx, ms, code)
                    code == 400 || code == 401 || code == 403 -> strRes(R.string.network_test_pxve_ok_auth, ms, code)
                    ok -> strRes(R.string.network_test_pxve_ok_other, ms, code)
                    else -> strRes(R.string.network_test_pxve_fail_status, ms, code)
                }
                updateStep(idx, stepIdx, detail, if (ok) StepStatus.OK else StepStatus.FAIL)
                log(
                    "PxveAPI ${strRes(pathLabelRes)}: $method HTTP $code · ${ms}ms" +
                        if (cfBlocked) " · Cloudflare 拦截（非转发链路问题）" else ""
                )
                return ok
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val msg = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
            updateStep(idx, stepIdx, strRes(R.string.network_test_pxve_failed, msg), StepStatus.FAIL)
            log("PxveAPI ${strRes(pathLabelRes)} 连接失败: $msg")
            return false
        }
    }

    // ---- 图片下载探测（插画 + 头像，联动图片加载代理）----

    /**
     * 所有目标握手测完后调用：对样例作品的插画图与画师头像各下一张真图。
     * URL 优先复用 www.pixiv.net 探测的实时结果，否则现场抓，再不行用内置样例地址；
     * 下载前统一经 [ImageHostManager.rewrite] 重写，客户端按 [buildImageDownloadClient] 复刻
     * Shaft 的图片客户端（反代模式下走系统 DNS + 标准 TLS）。
     * @return (是否下载缓慢, 尺寸探测是否失败)，供总览小字在同一线程直接使用，
     *         避免跨线程读 LiveData.value 拿到 postValue 派发前的旧值。
     */
    private suspend fun runImageDownloadPhase(): Pair<Boolean, Boolean> {
        if (!_imageDownloadRunning.compareAndSet(false, true)) return false to false
        imageDownloadFailed = false

        val title = strRes(R.string.network_test_dl_title)
        val sub = strRes(R.string.network_test_dl_sub, SAMPLE_ILLUST_ID)
        val steps = mutableListOf<TestStep>()
        fun push(step: TestStep) {
            steps.add(step)
            _imageDownloadReport.value = TargetReport(title, sub, TargetStatus.RUNNING, steps.toList())
        }
        /** 原位替换最后一步：running 占位 → 最终结果，保持卡片渐进更新。 */
        fun replaceLast(step: TestStep) {
            if (steps.isNotEmpty()) steps[steps.size - 1] = step
            _imageDownloadReport.value = TargetReport(title, sub, TargetStatus.RUNNING, steps.toList())
        }
        // 预置空白卡片：地址准备 + 尺寸探测在慢网上可能耗时十几秒，先让卡片立刻出现
        // （RUNNING + 空步骤），步骤随后逐条填充，不再“干等半天后啪一下整张弹出”。
        _imageDownloadReport.value = TargetReport(title, sub, TargetStatus.RUNNING, emptyList())
        var dimOk = false
        var downloadSlow = false
        try {
            // 1. 地址准备：优先复用 www.pixiv.net 探测结果，否则现场抓，再不行用内置样例。
            push(TestStep(strRes(R.string.network_test_dl_prepare), strRes(R.string.network_test_fetching), StepStatus.RUNNING))
            var illustUrl = probeIllustUrl
            var avatarUrl: String? = null
            var dimSource = strRes(R.string.network_test_dl_source_probe)
            val fallbackSource = strRes(R.string.network_test_dl_source_fallback)
            if (illustUrl != null) {
                avatarUrl = probeUserId?.let { fetchAvatarUrl(it) }
            } else {
                val fetched = fetchSampleUrls()
                illustUrl = fetched.first
                avatarUrl = fetched.second
                dimSource = if (illustUrl != null) strRes(R.string.network_test_dl_source_live) else fallbackSource
            }
            if (illustUrl == null) illustUrl = FALLBACK_ILLUST_URL
            if (avatarUrl == null) avatarUrl = FALLBACK_AVATAR_URL
            replaceLast(
                TestStep(
                    strRes(R.string.network_test_dl_prepare),
                    strRes(R.string.network_test_dl_prepare_done, dimSource),
                    if (dimSource == fallbackSource) StepStatus.WARN else StepStatus.OK,
                ),
            )
            log("图片下载地址: $dimSource")
            log("  插画: $illustUrl")
            log("  头像: $avatarUrl")
            // 退出页面：地址准备（含现场抓取）可能耗时，段间检查取消及时收尾。
            coroutineContext.ensureActive()

            // 2. 探测图片尺寸：网页 ajax 拿第一页真实宽高；拿不到就并列黄底「探测失败」。
            push(TestStep(strRes(R.string.network_test_dl_dim), strRes(R.string.network_test_fetching), StepStatus.RUNNING))
            val (dimStep, dimProbeOk) = probeImageDimensions(dimSource)
            dimOk = dimProbeOk
            replaceLast(dimStep)
            _imageDimensionFailed.value = !dimOk
            coroutineContext.ensureActive()

            val hostDesc = imageHostDesc()
            log("图片代理路由: $hostDesc")
            push(TestStep(strRes(R.string.network_test_dl_route), hostDesc, StepStatus.INFO))

            push(TestStep(strRes(R.string.network_test_dl_illust), strRes(R.string.network_test_downloading), StepStatus.RUNNING))
            val (illustStep, illustSlow) = downloadImageStep(strRes(R.string.network_test_dl_illust), illustUrl)
            replaceLast(illustStep)
            coroutineContext.ensureActive()
            push(TestStep(strRes(R.string.network_test_dl_avatar), strRes(R.string.network_test_downloading), StepStatus.RUNNING))
            // 头像只有几 KB，传输耗时恒小，不做「下载缓慢」判定（吞吐对小文件无意义）。
            val (avatarStep, avatarSlow) = downloadImageStep(strRes(R.string.network_test_dl_avatar), avatarUrl, judgeSpeed = false)
            replaceLast(avatarStep)

            downloadSlow = illustSlow || avatarSlow
            _imageDownloadSlow.value = downloadSlow

            val cardStatus = when {
                steps.any { it.status == StepStatus.FAIL } -> TargetStatus.FAILED
                steps.any { it.status == StepStatus.EXTREME_LATENCY } -> TargetStatus.EXTREME_LATENCY
                steps.any { it.status == StepStatus.HIGH_LATENCY } -> TargetStatus.HIGH_LATENCY
                downloadSlow -> TargetStatus.DEGRADED
                else -> TargetStatus.OK
            }
            imageDownloadFailed = cardStatus == TargetStatus.FAILED
            imageDownloadLatency = cardStatus.takeIf {
                it == TargetStatus.HIGH_LATENCY || it == TargetStatus.EXTREME_LATENCY
            }
            log(
                "图片下载结果: $cardStatus · 尺寸探测=${if (dimOk) "成功" else "失败"}" +
                    " · 下载缓慢=$downloadSlow",
            )
            _imageDownloadReport.value =
                TargetReport(
                    title,
                    sub,
                    cardStatus,
                    steps.toList(),
                    extraPill = if (dimOk) null else Shaft.getContext().getString(R.string.network_test_dim_probe_failed),
                )
            // http 反代等跳过连通性的图片目标：卡片判定以图片下载探测为准。
            if (imageCardRelyOnDownload) syncImageTargetCard(cardStatus)
        } catch (e: Exception) {
            // 取消必须放行（退出页面 → scope 取消），不能当成「下载阶段异常」落失败卡。
            if (e is CancellationException) throw e
            log("图片下载阶段异常: ${e.javaClass.simpleName}: ${e.message}")
            val failStep = TestStep(
                strRes(R.string.network_test_dl_fail),
                e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""),
                StepStatus.FAIL,
            )
            // 最后一步若还是 running 占位，原位替换成失败，避免占位与失败两条并存。
            if (steps.isNotEmpty() && steps.last().status == StepStatus.RUNNING) {
                replaceLast(failStep)
            } else {
                push(failStep)
            }
            imageDownloadFailed = true
            imageDownloadLatency = null
            _imageDownloadSlow.value = false
            _imageDownloadReport.value =
                TargetReport(
                    title,
                    sub,
                    TargetStatus.FAILED,
                    steps.toList(),
                    extraPill = if (!dimOk) Shaft.getContext().getString(R.string.network_test_dim_probe_failed) else null,
                )
            if (imageCardRelyOnDownload) syncImageTargetCard(TargetStatus.FAILED)
            return false to !dimOk
        } finally {
            _imageDownloadRunning.value = false
        }
        return downloadSlow to !dimOk
    }

    /**
     * 图片下载专用客户端，镜像 Shaft.onCreate 的图片 OkHttpClient：
     * 全局强制 HTTP/1.1；「PIXIV 官方 + (直连 或 安全 DNS)」装 HttpDns 覆写，
     * 其中直连还额外装无 SNI / 信任所有证书，
     * 其它模式（pixiv.cat 等反代、自定义反代）退回系统 DNS + 标准 TLS。
     */
    private fun buildImageDownloadClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .eventListener(ImageRangeRequestTiming.LISTENER)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .protocols(listOf(Protocol.HTTP_1_1))
        if (directConnect && ImageHostManager.isCloudflareEdgeMode()) {
            addCronet(builder)
        } else if (ImageHostManager.isCloudflareEdgeMode()) {
            builder.dns(CfPreferredDns.cloudflareImageEdgeDns())
        } else if ((directConnect || dohEnabled) && !ImageHostManager.requiresStandardClient()) {
            if (directConnect) {
                try {
                    builder.sslSocketFactory(RubySSLSocketFactory(), TrustAllCertManager())
                    builder.hostnameVerifier { _, _ -> true }
                } catch (e: Exception) {
                    Timber.e(e, "image download no-SNI SSL init error")
                }
            }
            builder.dns(HttpDns.getInstance())
        }
        return builder.build().also { activeClients.add(it) }
    }

    /** 网页探测专用客户端，镜像 createWebAPIService：H1.1 + Web 头；直连开启时经 Cronet(QUIC)。 */
    private fun buildWebProbeClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .dns(IPv4OnlyDns)
            .protocols(listOf(Protocol.HTTP_1_1))
            .addInterceptor(WebHeaderInterceptor())
        if (directConnect) addCronet(builder)
        return builder.build().also { activeClients.add(it) }
    }

    /** 下一张真图：HTTP 200 + magic bytes 校验，报告字节数 / TTFB / 数据传输耗时 / 吞吐 / 实际请求 host。
     *  @param judgeSpeed 是否做「下载缓慢」判定：头像只有 ~10KB，测得吞吐几乎全是 RTT 噪声，传 false 跳过。
     *  @return (步骤, 是否下载缓慢)。 */
    private suspend fun downloadImageStep(label: String, rawUrl: String, judgeSpeed: Boolean = true): Pair<TestStep, Boolean> {
        val realUrl = ImageHostManager.rewrite(rawUrl)
        val customImageProxy = ImageHostManager.getMode() == ImageHostManager.Mode.CUSTOM
        val displayRealUrl = if (customImageProxy) maskProxyUrl(realUrl) else realUrl
        val client = buildImageDownloadClient()
        val t0 = System.currentTimeMillis()
        var result: Pair<TestStep, Boolean>
        try {
            val pixivHeaders = PixivHeaders()
            val request = Request.Builder()
                .url(realUrl)
                .header("referer", Params.IMAGE_REFERER)
                .header("user-agent", Params.PHONE_MODEL)
                .header("x-client-time", pixivHeaders.xClientTime)
                .header("x-client-hash", pixivHeaders.xClientHash)
                .get()
                .build()
            val call = ImageHeaderHedgeCall(client, request)
            result = call.execute().use { resp ->
                // TTFB：响应头到达（execute 返回）。注意连接池为 0，每次都是新建连接，
                // 所以这个 TTFB 天然含 TCP+TLS 握手再加一个往返，必然大于握手采样值——
                // 不能套握手的 500/1000ms 阈值，用 IMAGE_TTFB_* 单独一套（见常量注释）。
                val ttfb = System.currentTimeMillis() - t0
                val code = resp.code
                val body = resp.body
                if (body == null) {
                    log("$label: HTTP $code 无响应体")
                    TestStep(label, strRes(R.string.network_test_dl_no_body, code), StepStatus.FAIL) to false
                } else {
                    val transfer = if (code == 200) ParallelRangeTransfer.from(client, resp) else null
                    val (data, truncated) = if (transfer != null && transfer.total <= MAX_IMAGE_DOWNLOAD_BYTES) {
                        val bytes = ByteArray(transfer.total.toInt())
                        transfer.write(call, resp, bytes) { _, _ -> }
                        bytes to false
                    } else {
                        readCapped(body.byteStream(), MAX_IMAGE_DOWNLOAD_BYTES)
                    }
                    val ms = System.currentTimeMillis() - t0
                    val format = imageMagic(data)
                    val sizeTxt = formatBytes(data.size) + if (truncated) "+" else ""
                    // 数据传输时间 = 整包耗时 - TTFB（不含服务端首字节前的处理），吞吐按它算。
                    val transferMs = (ms - ttfb).coerceAtLeast(0)
                    val speedKBs = if (transferMs > 0) data.size * 1000L / transferMs / 1024 else -1L
                    val speedTxt = if (speedKBs >= 0) "${speedKBs}KB/s" else "-"
                    val host = realUrl.substringAfter("://").substringBefore('/')
                    val displayHost = if (customImageProxy) maskProxyUrl(host) else host
                    val ok = code in 200..299 && format != null

                    // 「下载缓慢」按吞吐判，不按绝对毫秒：样例插画只有 ~39KB，新建连接的
                    // TCP 慢启动下光是收完 body 就要 1~2 个 RTT，绝对毫秒阈值等于在量 RTT
                    // 而不是量带宽——RTT 稍高的线路（代理、移动网络）会恒亮「下载缓慢」。
                    // 体积不足 MIN_SPEED_SAMPLE_BYTES（头像 ~10KB）测得的吞吐几乎全是噪声，跳过判定。
                    val slow = judgeSpeed &&
                        data.size >= MIN_SPEED_SAMPLE_BYTES &&
                        speedKBs >= 0 && speedKBs < SLOW_THROUGHPUT_KBS
                    val tags = mutableListOf<String>()
                    if (ok) {
                        if (ttfb > IMAGE_TTFB_EXTREME_MS) {
                            tags.add(strRes(R.string.network_test_dl_tag_extreme))
                        } else if (ttfb > IMAGE_TTFB_HIGH_MS) {
                            tags.add(strRes(R.string.network_test_dl_tag_high))
                        }
                        if (slow) tags.add(strRes(R.string.network_test_dl_tag_slow))
                    }
                    val tagTxt = if (tags.isNotEmpty()) " · " + tags.joinToString(" · ") else ""
                    log(
                        "$label: HTTP $code · ${data.size}B · TTFB ${ttfb}ms · 传输 ${transferMs}ms · $speedTxt · $format$tagTxt · " +
                            "$rawUrl -> $displayRealUrl",
                    )
                    val st = when {
                        !ok -> StepStatus.FAIL
                        ttfb > IMAGE_TTFB_EXTREME_MS -> StepStatus.EXTREME_LATENCY
                        ttfb > IMAGE_TTFB_HIGH_MS -> StepStatus.HIGH_LATENCY
                        slow -> StepStatus.WARN
                        else -> StepStatus.OK
                    }
                    val detail = if (ok) {
                        strRes(R.string.network_test_dl_detail_ok, code, sizeTxt, ttfb, transferMs, speedTxt, format, tagTxt, displayHost)
                    } else {
                        strRes(
                            R.string.network_test_dl_detail_fail,
                            code, sizeTxt, ms,
                            if (format != null) " · $format" else "",
                            displayHost,
                        )
                    }
                    TestStep(label, detail, st) to slow
                }
            }
        } catch (e: Exception) {
            Timber.e(e)
            log("$label: 请求失败 ${e.message}")
            result = TestStep(label, strRes(R.string.network_test_dl_request_failed, "${e.javaClass.simpleName}: ${e.message}"), StepStatus.FAIL) to false
        } finally {
            activeClients.remove(client)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
        return result
    }

    /** 现场抓样例作品的插画地址 + 画师头像地址（匿名 SFW 可用），失败返回 null。 */
    private fun fetchSampleUrls(): Pair<String?, String?> {
        val client = buildWebProbeClient()
        return try {
            var illustUrl: String? = null
            var userId: String? = null
            client.newCall(
                Request.Builder().url("https://www.pixiv.net/ajax/illust/$SAMPLE_ILLUST_ID?lang=zh").get().build(),
            ).execute().use { resp ->
                val json = runCatching { resp.body?.fromJson(probeGson, JsonObject::class.java) }.getOrNull()
                val bodyObj = json?.getAsJsonObject("body")
                val urls = bodyObj?.getAsJsonObject("urls")
                val small = urls?.get("small")?.takeIf { it.isJsonPrimitive }?.asString
                val thumb = urls?.get("thumb")?.takeIf { it.isJsonPrimitive }?.asString
                val regular = urls?.get("regular")?.takeIf { it.isJsonPrimitive }?.asString
                illustUrl = small ?: thumb ?: regular
                userId = bodyObj?.get("userId")?.takeIf { it.isJsonPrimitive }?.asString
            }
            val avatarUrl = userId?.let { fetchAvatarUrl(it, client) }
            illustUrl to avatarUrl
        } catch (e: Exception) {
            Timber.e(e)
            log("现场抓取样例地址失败: ${e.message}")
            null to null
        } finally {
            activeClients.remove(client)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    /** GET /ajax/user/{id} 拿画师头像地址；[client] 为空时自建一个。 */
    private fun fetchAvatarUrl(userId: String, shared: OkHttpClient? = null): String? {
        val client = shared ?: buildWebProbeClient()
        return try {
            client.newCall(
                Request.Builder().url("https://www.pixiv.net/ajax/user/$userId?full=1&lang=zh").get().build(),
            ).execute().use { resp ->
                val json = runCatching { resp.body?.fromJson(probeGson, JsonObject::class.java) }.getOrNull()
                val bodyObj = json?.getAsJsonObject("body")
                bodyObj?.get("image")?.takeIf { it.isJsonPrimitive }?.asString
            }
        } catch (e: Exception) {
            Timber.e(e)
            log("获取画师头像地址失败: ${e.message}")
            null
        } finally {
            if (shared == null) {
                activeClients.remove(client)
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    /**
     * 探测图片尺寸：走网页 ajax /ajax/illust/{id}/pages（每页真实宽高），取第一页即可，
     * 不拉图片本身。@return (步骤, 是否拿到尺寸)。
     */
    private fun probeImageDimensions(source: String): Pair<TestStep, Boolean> {
        val client = buildWebProbeClient()
        val t0 = System.currentTimeMillis()
        return try {
            val request = Request.Builder()
                .url("https://www.pixiv.net/ajax/illust/$SAMPLE_ILLUST_ID/pages?lang=zh")
                .get()
                .build()
            client.newCall(request).execute().use { resp ->
                val ms = System.currentTimeMillis() - t0
                val json = runCatching { resp.body?.fromJson(probeGson, JsonObject::class.java) }.getOrNull()
                val error = json?.get("error")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
                val firstPage = json?.getAsJsonArray("body")?.firstOrNull()?.asJsonObject
                val w = firstPage?.get("width")?.takeIf { it.isJsonPrimitive }?.asInt
                val h = firstPage?.get("height")?.takeIf { it.isJsonPrimitive }?.asInt
                if (!error && w != null && h != null && w > 0 && h > 0) {
                    log("探测图片尺寸: 宽 $w · 高 $h · 第一页 · $source · ${ms}ms")
                    TestStep(strRes(R.string.network_test_dl_dim), strRes(R.string.network_test_dim_ok, w, h, source, ms), StepStatus.OK) to true
                } else {
                    log("探测图片尺寸失败: HTTP ${resp.code} · ${ms}ms · 未拿到第一页宽高")
                    TestStep(
                        strRes(R.string.network_test_dl_dim),
                        strRes(R.string.network_test_dim_no_page, resp.code, ms),
                        StepStatus.WARN,
                    ) to false
                }
            }
        } catch (e: Exception) {
            Timber.e(e)
            log("探测图片尺寸失败: ${e.javaClass.simpleName}: ${e.message}")
            TestStep(
                strRes(R.string.network_test_dl_dim),
                strRes(R.string.network_test_dim_failed, "${e.javaClass.simpleName}: ${e.message}"),
                StepStatus.WARN,
            ) to false
        } finally {
            activeClients.remove(client)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private fun imageHostDesc(): String = when (ImageHostManager.getMode()) {
        ImageHostManager.Mode.PIXIV -> strRes(R.string.network_test_route_official)
        ImageHostManager.Mode.PIXIV_CF -> strRes(R.string.image_host_pixiv_cf)
        ImageHostManager.Mode.PIXIV_CAT -> strRes(R.string.network_test_route_cat)
        ImageHostManager.Mode.PIXIV_RE -> strRes(R.string.network_test_route_re)
        ImageHostManager.Mode.PIXIV_NL -> strRes(R.string.network_test_route_nl)
        ImageHostManager.Mode.CUSTOM -> {
            val host = ImageHostManager.getCustomHost()
            if (host.isEmpty()) strRes(R.string.network_test_route_custom_none) else strRes(R.string.network_test_route_custom, maskProxyUrl(host))
        }
    }

    /** 当前图片代理的完整域名；官方模式返回 null。自定义反代从 URL 前缀抽取 host[:port]。 */
    private fun imageProxyDomain(): String? = when (ImageHostManager.getMode()) {
        ImageHostManager.Mode.PIXIV, ImageHostManager.Mode.PIXIV_CF -> null
        ImageHostManager.Mode.PIXIV_CAT -> "i.pixiv.cat"
        ImageHostManager.Mode.PIXIV_RE -> "i.pixiv.re"
        ImageHostManager.Mode.PIXIV_NL -> "i.pixiv.nl"
        ImageHostManager.Mode.CUSTOM -> {
            val host = ImageHostManager.getCustomHost().trim()
            if (host.isEmpty()) {
                null
            } else {
                host.substringAfter("://").substringBefore('/').substringBefore('?')
            }
        }
    }

    /** 最多读 [max] 字节，返回 (数据, 是否被截断)。 */
    private fun readCapped(input: InputStream, max: Int): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream(minOf(max, 8192))
        val buf = ByteArray(8192)
        var truncated = false
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (total + n > max) {
                out.write(buf, 0, max - total)
                truncated = true
                break
            }
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray() to truncated
    }

    /** 根据 magic bytes 识别图片格式，不是图片返回 null。 */
    private fun imageMagic(b: ByteArray): String? {
        if (b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) return "JPEG"
        if (b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()) return "PNG"
        if (b.size >= 12 && b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte()
            && b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() && b[10] == 'B'.code.toByte() && b[11] == 'P'.code.toByte()) return "WebP"
        if (b.size >= 4 && b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == '8'.code.toByte()) return "GIF"
        return null
    }

    private fun formatBytes(n: Int): String = when {
        n >= 1024 * 1024 -> String.format("%.1fMB", n / 1024f / 1024f)
        n >= 1024 -> "${n / 1024}KB"
        else -> "${n}B"
    }

    // ---- 作品 API 探测（TODO #6b）----

    fun probeIllust(id: Long) {
        if (!_illustRunning.compareAndSet(false, true)) return

        viewModelScope.launch(Dispatchers.IO) {
            val title = strRes(R.string.network_test_illust_title, id)
            val sub = strRes(R.string.network_test_illust_sub)
            val steps = mutableListOf<TestStep>()
            fun push(step: TestStep) {
                steps.add(step)
                _illustReport.value = TargetReport(title, sub, TargetStatus.RUNNING, steps.toList())
            }
            try {
                val t0 = System.currentTimeMillis()
                val resp = Client.appApi.getIllust(id)
                val ms = System.currentTimeMillis() - t0
                val il = resp.illust
                if (il == null) {
                    push(TestStep(strRes(R.string.network_test_illust_api_step), strRes(R.string.network_test_illust_no_illust, ms), StepStatus.FAIL))
                    _illustReport.value = TargetReport(title, sub, TargetStatus.FAILED, steps.toList())
                    return@launch
                }
                push(TestStep(strRes(R.string.network_test_illust_api_step), strRes(R.string.network_test_illust_ok, ms), StepStatus.OK))
                push(
                    TestStep(
                        strRes(R.string.network_test_illust_title_type),
                        "${il.title ?: "—"} · ${typeLabel(il.type)}",
                        StepStatus.INFO,
                    ),
                )
                val captionLen = il.caption?.replace(Regex("<[^>]*>"), "")?.trim()?.length ?: 0
                push(
                    TestStep(
                        strRes(R.string.network_test_illust_caption),
                        if (captionLen > 0) strRes(R.string.network_test_illust_caption_yes, captionLen) else strRes(R.string.network_test_illust_caption_no),
                        if (captionLen > 0) StepStatus.OK else StepStatus.INFO,
                    ),
                )
                push(TestStep(strRes(R.string.network_test_illust_pages), strRes(R.string.network_test_illust_pages_n, il.page_count), StepStatus.INFO))
                push(
                    TestStep(
                        strRes(R.string.network_test_illust_resolution),
                        strRes(R.string.network_test_illust_resolution_n, il.width, il.height),
                        StepStatus.INFO,
                    ),
                )
                val orig = il.meta_single_page?.original_image_url
                    ?: il.meta_pages?.firstOrNull()?.image_urls?.original
                    ?: il.image_urls?.original
                val ext = orig?.substringAfterLast('.', "")?.takeIf { it.isNotBlank() }?.uppercase()
                    ?: strRes(R.string.network_test_unknown)
                push(
                    TestStep(
                        strRes(R.string.network_test_illust_format),
                        if (orig != null) strRes(R.string.network_test_illust_format_yes, ext)
                        else strRes(R.string.network_test_illust_format_no, ext),
                        if (orig != null) StepStatus.OK else StepStatus.WARN,
                    ),
                )
                val flags = buildList {
                    if (il.illust_ai_type == 2) add(strRes(R.string.network_test_illust_flag_ai))
                    if ((il.x_restrict ?: 0) > 0) add(strRes(R.string.network_test_illust_flag_r18))
                    if (il.is_muted == true) add(strRes(R.string.network_test_illust_flag_muted))
                }
                if (flags.isNotEmpty()) push(TestStep(strRes(R.string.network_test_illust_flags), flags.joinToString(" · "), StepStatus.INFO))
                _illustReport.value = TargetReport(title, sub, TargetStatus.OK, steps.toList())
            } catch (e: Exception) {
                // Client.appApi.getIllust 是 suspend，onCleared 取消时会真的走到这里——
                // 必须放行 CancellationException，不能写入「API 请求失败: CancellationException」。
                if (e is CancellationException) throw e
                push(
                    TestStep(
                        strRes(R.string.network_test_illust_api_failed),
                        e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""),
                        StepStatus.FAIL,
                    ),
                )
                _illustReport.value = TargetReport(title, sub, TargetStatus.FAILED, steps.toList())
            } finally {
                _illustRunning.value = false
            }
        }
    }

    private fun typeLabel(type: String?): String = when (type) {
        "illust" -> strRes(R.string.network_test_type_illust)
        "manga" -> strRes(R.string.network_test_type_manga)
        "ugoira" -> strRes(R.string.network_test_type_ugoira)
        else -> type ?: strRes(R.string.network_test_unknown)
    }

    // ---- 状态发布 ----

    private fun addTarget(report: TargetReport): Int {
        work.add(report)
        publish()
        return work.size - 1
    }

    private fun addStep(idx: Int, step: TestStep) {
        work[idx] = work[idx].copy(steps = work[idx].steps + step)
        publish()
    }

    private fun updateStep(idx: Int, stepIdx: Int, detail: String?, status: StepStatus) {
        val report = work[idx]
        if (stepIdx !in report.steps.indices) return
        val steps = report.steps.toMutableList()
        steps[stepIdx] = steps[stepIdx].copy(detail = detail, status = status)
        work[idx] = report.copy(steps = steps)
        publish()
    }

    private fun setStatus(idx: Int, status: TargetStatus) {
        work[idx] = work[idx].copy(status = status)
        publish()
    }

    /** 图片目标跳过连通性（http 反代）时，把该卡状态回写为图片下载探测的结果。 */
    private fun syncImageTargetCard(status: TargetStatus) {
        val title = imageTargetTitle ?: return
        val imageIdx = work.indexOfFirst { it.title == title }
        if (imageIdx >= 0) {
            // 下载成功 → 卡仍显示「跳过」（连通性没测）；失败 / 降级 / 延迟 → 清掉「跳过」
            // 覆盖，用标准文案（失败时总览随后覆盖为红底「图片无法加载」）。
            val override = if (status == TargetStatus.OK) strRes(R.string.network_test_pill_skipped) else null
            work[imageIdx] = work[imageIdx].copy(status = status, statusPillOverride = override)
            publish()
        }
    }

    /** 把握手 avg/max 耗时标到卡片副标题，方便一眼看到每个端点的延迟。 */
    private fun appendLatencyToSubtitle(idx: Int, avgMs: Int, maxMs: Int) {
        work[idx] = work[idx].copy(subtitle = work[idx].subtitle + " · avg ${avgMs}ms · max ${maxMs}ms")
        publish()
    }

    private fun publish() {
        _targets.value = work.toList()
    }

    private fun log(line: String) {
        rawBuilder.append(line).append('\n')
        _rawLog.value = rawBuilder.toString()
    }

    private fun onOff(v: Boolean) = if (v) "开" else "关"

    /** 取字符串资源：本页用户可见文案已全部抽到 res，多语言时逐条翻译即可。 */
    private fun strRes(id: Int, vararg args: Any?): String = Shaft.getContext().getString(id, *args)

    private fun buildPollutionMessage(domains: List<String>, doh: Boolean, direct: Boolean): String {
        val head = strRes(R.string.network_test_pollution_dialog_head) +
            domains.joinToString("\n") { strRes(R.string.network_test_pollution_dialog_item, it) }
        val tail = if (doh && direct) {
            strRes(R.string.network_test_pollution_dialog_tail_both)
        } else if (direct) {
            strRes(R.string.network_test_pollution_dialog_tail_direct)
        } else {
            strRes(R.string.network_test_pollution_dialog_tail_other)
        }
        return head + tail
    }

    companion object {
        /** app 主 API 域名：它失败即总览判「网络不可用」，且否决「网络勉强可用」。 */
        private const val APP_API_HOST = "app-api.pixiv.net"

        /** 转发路径探测用的原始 pixiv URL：交给 [AppApiProxyInterceptor.rewrite] 改写成代理地址。 */
        private const val APP_API_PROBE_URL = "https://app-api.pixiv.net/v1/illust/ranking?mode=day"
        private const val OAUTH_PROBE_URL = "https://oauth.secure.pixiv.net/auth/token"

        /** Cloudflare 的 trace 端点：回显本次请求命中的边缘节点（`colo=`）与客户端地区（`loc=`）。 */
        private const val TRACE_PATH = "/cdn-cgi/trace"

        /**
         * trace 请求的整体上限。**必须是 callTimeout** —— 直连路径走 [CronetInterceptor]，
         * 它只认 callTimeout，connect/read/write 三个超时对它完全无效。
         */
        private const val TRACE_TIMEOUT_SECONDS = 5L

        /** 非 trace / 非预期 /health 正文（如 CF 或认证页 HTML）进日志时的截断长度，避免整页 HTML 灌进原始日志。 */
        private const val TRACE_LOG_SNIPPET = 200

        /** `/health` 响应体读取上限，防止劫持/认证页返回超大响应体耗尽内存。 */
        private const val MAX_HEALTH_RESPONSE_BYTES = 64 * 1024

        /**
         * 总览 CLEAN 小字按段拼接：fake-ip 去掉「DNS解析」段；未选中图片模块时不拼接
         * 「尺寸探测 / 图片下载」段，避免局部测试给出未执行检测的假结论。
         */
        internal fun buildCleanOverallSub(
            ctx: android.content.Context,
            fakeIpDetected: Boolean,
            imageSelected: Boolean,
            imageDimFailed: Boolean,
            imageSlow: Boolean,
        ): String {
            val segs = mutableListOf<String>()
            if (!fakeIpDetected) segs.add(ctx.getString(R.string.network_test_clean_seg_dns))
            if (imageSelected) {
                segs.add(ctx.getString(R.string.network_test_clean_seg_handshake))
                if (!imageDimFailed) segs.add(ctx.getString(R.string.network_test_clean_seg_dim))
                segs.add(
                    ctx.getString(
                        if (imageSlow) R.string.network_test_clean_seg_download_slow
                        else R.string.network_test_clean_seg_download_ok,
                    ),
                )
            } else {
                segs.add(ctx.getString(R.string.network_test_clean_seg_handshake_ok))
            }
            var base = segs.joinToString(ctx.getString(R.string.network_test_clean_seg_sep))
            if (imageSelected && imageDimFailed) {
                base += "\n" + ctx.getString(R.string.network_test_dim_probe_failed_impact)
            }
            return base
        }

        // 代理 fake-ip 模式返回的占位段：不可路由，命中即说明 DNS 被代理接管，测连通无意义。
        private val FAKE_IP_CIDRS = listOf(
            "198.18.0.0/15",   // RFC 2544 基准测试段（Clash / Surge / sing-box 默认 fake-ip 段）
            "192.0.2.0/24",    // RFC 5737 TEST-NET-1
            "198.51.100.0/24", // RFC 5737 TEST-NET-2
            "203.0.113.0/24",  // RFC 5737 TEST-NET-3
        )

        private fun isFakeIp(ip: String): Boolean = FAKE_IP_CIDRS.any { isIpInCidr(ip, it) }

        /** 是否官方 Pixiv 域名：只有这些域名在无代理时不该出现公网 IPv6。 */
        private fun isPixivDomain(host: String): Boolean =
            host == APP_API_HOST || host == "www.pixiv.net"

        /**
         * 是否 NAT64/DNS64 按该目标的官方 IPv4 合成出来的地址。
         *
         * IPv6-only 网络上 Android 解析器（netd）会按 RFC 7050 发现的前缀给只有 A 记录的域名
         * 合成 AAAA。前缀常常是运营商自有的（NSP），落在全球单播段里，只认 64:ff9b::/96 挡不住。
         * 改成看嵌入的 IPv4 本身：落在该目标的官方 CIDR 白名单里，就是正常合成而非污染
         * ——被投毒的 IPv6 几乎不可能在 RFC 6052 的某个偏移上正好嵌一个合法官方 IPv4。
         */
        private fun isNat64Synthesized(addr: Inet6Address, cidrs: List<String>?): Boolean {
            if (cidrs == null) return false
            return nat64EmbeddedIpv4Candidates(addr).any { v4 -> cidrs.any { isIpInCidr(v4, it) } }
        }

        /**
         * 是否公网 IPv6。
         *
         * 用于「官方 Pixiv 域名出现 IPv6 即视为 DNS 污染」的判断；先排除回环 / 链路本地 /
         * 站点本地 / 组播 / ULA / 文档段 / NAT64 等非公网地址，避免 fake-ip 给的假 IPv6
         * 被误判成污染。[cidrs] 为该目标的官方 IPv4 段，用来识别运营商前缀的 NAT64 合成地址。
         */
        private fun isPublicIpv6(addr: InetAddress, cidrs: List<String>?): Boolean {
            if (addr !is Inet6Address) return false
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress ||
                addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress
            ) {
                return false
            }
            if (isNat64Synthesized(addr, cidrs)) return false
            val host = addr.hostAddress?.lowercase() ?: return false
            return !host.startsWith("fc") && !host.startsWith("fd") &&
                !host.startsWith("64:ff9b:") && !host.startsWith("2001:db8:") &&
                !host.startsWith("::ffff:")
        }

        /** 一次解析系统 DNS 结果，统一拆出后面各步要用的字段。[cidrs] 为该目标的官方 IPv4 段。 */
        private fun analyzeSysDns(addrs: List<InetAddress>, cidrs: List<String>?): SysDnsResult {
            val ipv4 = addrs.filterIsInstance<Inet4Address>()
            val ipv6 = addrs.filterIsInstance<Inet6Address>()
            return SysDnsResult(
                all = addrs,
                ipv4 = ipv4,
                ipv6 = ipv6,
                fakeIps = ipv4.mapNotNull { it.hostAddress }.filter { isFakeIp(it) },
                publicIpv6 = ipv6.filter { isPublicIpv6(it, cidrs) },
            )
        }

        /** 握手 avg 超过该阈值判定为「高延迟」。 */
        private const val HIGH_LATENCY_MS = 500

        /** 握手 max 超过该阈值判定为「超高延迟」（红底）。 */
        private const val EXTREME_LATENCY_MS = 1000

        // 图片下载的 TTFB 单独一套阈值，不复用上面的握手阈值：下载客户端连接池为 0，
        // 每次都新建连接，TTFB = TCP+TLS 握手 + 请求往返 + 服务端处理，天然比握手采样值大
        // 一个量级。实测健康线路（本机直出）到 i.pximg.net 的 TTFB 约 400ms，
        // 套 500/1000ms 会让正常用户满屏「高延迟」。取约 2.5 倍余量。
        /** 图片下载 TTFB 超过该阈值判定为「高延迟」。 */
        private const val IMAGE_TTFB_HIGH_MS = 1000

        /** 图片下载 TTFB 超过该阈值判定为「超高延迟」（红底）。 */
        private const val IMAGE_TTFB_EXTREME_MS = 2000

        /** 图片下载吞吐低于该值（KB/s）判定为「下载缓慢」。样本只有 ~39KB 且连接是新建的，
         *  TCP 慢启动会明显压低测得吞吐，阈值取得足够低——只抓真正糟糕的链路，不抓 RTT 抖动。 */
        private const val SLOW_THROUGHPUT_KBS = 50

        /** 小于该体积的响应不做吞吐判定：头像仅 ~10KB，测出来的 KB/s 几乎全是 RTT 噪声。 */
        private const val MIN_SPEED_SAMPLE_BYTES = 20 * 1024

        /**
         * 图片下载探测用的内置样例作品（仓库既有数据，SFW、长期稳定）与其兜底地址。
         *
         * 注意：这是硬编码的第三方内容依赖，若该作品将来被删除 / R-18 化 / 改版式，
         * 网页探测（/ajax/illust/{id}）与尺寸探测（/ajax/illust/{id}/pages）会拿不到
         * 实时数据，退化到下面的内置兜底地址 —— 探测仍能跑，但「图片代理路由」卡片
         * 的样本代表性下降。更换样例时需同步三处：SAMPLE_ILLUST_ID、
         * FALLBACK_ILLUST_URL、FALLBACK_AVATAR_URL。
         */
        private const val SAMPLE_ILLUST_ID = 73949833L
        private const val MAX_IMAGE_DOWNLOAD_BYTES = 1024 * 1024
        private const val FALLBACK_ILLUST_URL =
            "https://i.pximg.net/c/540x540_70/img-master/img/2019/03/30/16/33/50/73949833_p0_master1200.jpg"
        private const val FALLBACK_AVATAR_URL =
            "https://i.pximg.net/user-profile/img/2017/04/27/10/00/38/12474975_a0a699ea19f387df0f98bc5a9b7d26d3_170.png"

        // app-api.pixiv.net 在 Cloudflare CDN 后，复用 CloudflareIpv4Ranges 唯一事实源。
        private val PIXIV_CIDRS = CloudflareIpv4Ranges.CIDRS

        // i.pximg.net 仍在 Pixiv Japan 自有基础设施（210.140.x）。
        private val PXIMG_CIDRS = listOf(
            "210.140.92.0/24", "210.140.131.0/24", "210.140.139.0/24", "210.140.140.0/24",
            "210.140.141.0/24", "210.140.142.0/24", "210.140.143.0/24", "210.140.144.0/24",
            "210.140.145.0/24", "210.140.146.0/24", "210.140.147.0/24", "210.140.148.0/24",
            "210.140.149.0/24", "210.140.150.0/24",
        )

        private fun isIpInCidr(ip: String, cidr: String): Boolean =
            CloudflareIpv4Ranges.isIpInCidr(ip, cidr)
    }
}
