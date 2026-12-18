package ceui.lisa.http

import android.content.Context
import android.net.http.X509TrustManagerExtensions
import android.os.Build
import androidx.annotation.Keep
import com.getkeepsafe.relinker.ReLinker
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import timber.log.Timber

/**
 * 与编译期修补后的 `arm64-v8a/libcronet.143.0.7445.0.so` 配合工作的原生 JNI 桥接。
 *
 * 非 arm64 ABI 或单元测试环境下自动安全降级为不可用（不抛出 `UnsatisfiedLinkError`）。
 */
internal object CronetEchNative {

    private const val TAG = "CronetEchNative"
    private const val LIB_NAME = "shaft_cronet_ech"

    data class ObservationSnapshot(
        val obsSeq: Long,
        val retrySeq: Long,
        val lastIsQuic: Boolean,
        val lastAccepted: Boolean,
        val lastRejected: Boolean,
        val tcpAcceptedCount: Long,
        val tcpRejectedCount: Long,
        val quicAcceptedCount: Long,
        val quicRejectedCount: Long,
        val lastRetryIsQuic: Boolean = false,
        val runHits: Long = 0L,
        val runEchHits: Long = 0L,
        val lastHsFlags: Long = 0L,
        val lastHsDiag: Long = 0L,
        val quicRetrySeq: Long = 0L,
        val tcpRetrySeq: Long = 0L,
    )

    @Volatile
    private var libraryLoaded = false

    @Volatile
    private var hooksInstalled = false

    @Volatile
    var lastCfVerifyDetail: String? = null
        private set

    fun isArm64Device(): Boolean = Build.SUPPORTED_ABIS.any { it.equals("arm64-v8a", ignoreCase = true) }

    fun ensureLoaded(context: Context? = null): Boolean {
        if (libraryLoaded) return true
        if (!isArm64Device()) return false
        synchronized(this) {
            if (libraryLoaded) return true
            val loaded = runCatching {
                if (context != null) {
                    ReLinker.loadLibrary(context, LIB_NAME)
                } else {
                    System.loadLibrary(LIB_NAME)
                }
                true
            }.getOrElse { err ->
                Timber.tag(TAG).w(err, "Failed to load %s", LIB_NAME)
                false
            }
            libraryLoaded = loaded
            return loaded
        }
    }

    fun ensureHooksInstalled(context: Context? = null): Boolean {
        if (hooksInstalled) return true
        if (!ensureLoaded(context)) return false
        val ok = runCatching { nativeInstallHooks() }.getOrDefault(false)
        if (ok) {
            hooksInstalled = true
        }
        return ok
    }

    fun configure(
        echEnabled: Boolean,
        tcpEchEnabled: Boolean,
        quicEchEnabled: Boolean,
        echConfigList: ByteArray?,
    ) {
        if (!libraryLoaded) return
        runCatching {
            nativeConfigure(echEnabled, tcpEchEnabled, quicEchEnabled, echConfigList)
        }
    }

    fun setTcpProbeConfigOverride(echConfigList: ByteArray?) {
        if (!libraryLoaded) return
        runCatching {
            nativeSetTcpProbeConfigOverride(echConfigList)
        }
    }

    fun setQuicProbeConfigOverride(echConfigList: ByteArray?) {
        if (!libraryLoaded) return
        runCatching {
            nativeSetQuicProbeConfigOverride(echConfigList)
        }
    }

    fun setQuicAllowCfFallback(allow: Boolean) {
        if (!libraryLoaded) return
        runCatching {
            nativeSetQuicAllowCfFallback(allow)
        }
    }

    fun getLastRetryConfigs(): ByteArray? {
        if (!libraryLoaded) return null
        return runCatching { nativeGetLastRetryConfigs() }.getOrNull()
    }

    fun getQuicRetryConfigs(): ByteArray? {
        if (!libraryLoaded) return null
        return runCatching { nativeGetQuicRetryConfigs() }.getOrNull()
    }

    fun getTcpRetryConfigs(): ByteArray? {
        if (!libraryLoaded) return null
        return runCatching { nativeGetTcpRetryConfigs() }.getOrNull()
    }

    fun getLastSslError(): String? {
        if (!libraryLoaded) return null
        return runCatching { nativeGetLastSslError() }.getOrNull()
    }

    fun getObservationSnapshot(): ObservationSnapshot {
        if (!libraryLoaded) {
            return ObservationSnapshot(0L, 0L, false, false, false, 0L, 0L, 0L, 0L, false)
        }
        val arr = runCatching { nativeGetObservationSnapshot() }.getOrNull()
        if (arr == null || arr.size < 9) {
            return ObservationSnapshot(0L, 0L, false, false, false, 0L, 0L, 0L, 0L, false)
        }
        return ObservationSnapshot(
            obsSeq = arr[0],
            retrySeq = arr[1],
            lastIsQuic = arr[2] != 0L,
            lastAccepted = arr[3] != 0L,
            lastRejected = arr[4] != 0L,
            tcpAcceptedCount = arr[5],
            tcpRejectedCount = arr[6],
            quicAcceptedCount = arr[7],
            quicRejectedCount = arr[8],
            lastRetryIsQuic = arr.size >= 10 && arr[9] != 0L,
            runHits = if (arr.size >= 11) arr[10] else 0L,
            runEchHits = if (arr.size >= 12) arr[11] else 0L,
            lastHsFlags = if (arr.size >= 13) arr[12] else 0L,
            lastHsDiag = if (arr.size >= 14) arr[13] else 0L,
            quicRetrySeq = if (arr.size >= 15) arr[14] else 0L,
            tcpRetrySeq = if (arr.size >= 16) arr[15] else 0L,
        )
    }

    /**
     * QUIC ECH 握手证书校验失败时，校验服务端回落的证书是否为受系统根证书信任的
     * Cloudflare ECH 兜底证书（SAN 含 `cloudflare-ech.com`）。
     */
    @Keep
    @JvmStatic
    fun verifyCloudflareFallbackCertChain(derChain: Array<ByteArray>?): Boolean {
        if (derChain == null || derChain.isEmpty()) {
            lastCfVerifyDetail = "empty"
            return false
        }
        return try {
            val cf = CertificateFactory.getInstance("X.509")
            val certs = Array(derChain.size) { idx ->
                cf.generateCertificate(ByteArrayInputStream(derChain[idx])) as X509Certificate
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            if (tm == null) {
                lastCfVerifyDetail = "no_tm"
                return false
            }
            val authType = when (certs[0].publicKey.algorithm.uppercase(Locale.US)) {
                "EC", "ECDSA" -> "ECDHE_ECDSA"
                else -> "ECDHE_RSA"
            }
            X509TrustManagerExtensions(tm).checkServerTrusted(certs, authType, "cloudflare-ech.com")
            val sans = certs[0].subjectAlternativeNames
            if (sans == null) {
                lastCfVerifyDetail = "no_san"
                return false
            }
            val dnsNames = sans.mapNotNull { entry ->
                val type = (entry.getOrNull(0) as? Number)?.toInt()
                if (type == 2) (entry.getOrNull(1) as? String)?.lowercase(Locale.US) else null
            }
            val matched = dnsNames.any { name ->
                name == "cloudflare-ech.com"
            }
            if (matched) {
                lastCfVerifyDetail = "ok"
                true
            } else {
                lastCfVerifyDetail = "san_mismatch:${dnsNames.joinToString(",")}"
                false
            }
        } catch (t: Throwable) {
            lastCfVerifyDetail = "err:${t.javaClass.simpleName}:${t.message}"
            false
        }
    }

    @JvmStatic
    private external fun nativeInstallHooks(): Boolean

    @JvmStatic
    private external fun nativeConfigure(
        echEnabled: Boolean,
        tcpEchEnabled: Boolean,
        quicEchEnabled: Boolean,
        echConfigList: ByteArray?,
    )

    @JvmStatic
    private external fun nativeSetTcpProbeConfigOverride(echConfigList: ByteArray?)

    @JvmStatic
    private external fun nativeSetQuicProbeConfigOverride(echConfigList: ByteArray?)

    @JvmStatic
    private external fun nativeSetQuicAllowCfFallback(allow: Boolean)

    @JvmStatic
    private external fun nativeGetLastRetryConfigs(): ByteArray?

    @JvmStatic
    private external fun nativeGetQuicRetryConfigs(): ByteArray?

    @JvmStatic
    private external fun nativeGetTcpRetryConfigs(): ByteArray?

    @JvmStatic
    private external fun nativeGetLastSslError(): String?

    @JvmStatic
    private external fun nativeGetObservationSnapshot(): LongArray
}
