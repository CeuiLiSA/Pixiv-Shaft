package ceui.lisa.http

import android.content.Context
import ceui.lisa.activities.Shaft

/**
 * 试验性 ECH 配置管理门面：无状态转发给 [CronetInterceptor] 持有的 [CronetEdgeRouter]
 * 与 [SystemDnsEchResolver]，供设置页与管理面板调用。
 */
internal object CronetEchManager {

    fun peekStoredConfig(): CronetEchConfigStore.StoredEchConfig =
        CronetEchConfigStore.loadOrSeed(CronetEchConfigStore.MmkvPersistence())

    fun getConfigSnapshot(context: Context): CronetEchCoordinator.ConfigSnapshot {
        val router = CronetInterceptor.getRouter(context.applicationContext ?: context)
        val snap = router.getEchConfigSnapshot()
        if (snap != null) return snap
        val stored = peekStoredConfig()
        return CronetEchCoordinator.ConfigSnapshot(
            configBytes = stored.bytes,
            configBase64 = CronetEchConfigStore.encodeBase64(stored.bytes),
            configHex = CronetEchConfigStore.encodeHex(stored.bytes),
            source = stored.source,
            updatedAtMs = stored.updatedAtMs,
            tryEchEnabled = Shaft.sSettings != null && Shaft.sSettings.isTryEch,
            directConnectEnabled = Shaft.sSettings != null && Shaft.sSettings.isDirectConnect,
            nativeHooksAvailable = CronetEchNative.isArm64Device(),
            activeForQuic = false,
            fallbackPlainQuic = false,
            tcpAcceptedCount = 0L,
            tcpRejectedCount = 0L,
            quicAcceptedCount = 0L,
            quicRejectedCount = 0L,
            lastAccepted = false,
            lastIsQuic = false,
        )
    }

    fun applyConfig(
        context: Context,
        bytes: ByteArray,
        source: String = CronetEchConfigStore.SOURCE_MANUAL_IMPORT,
    ): CronetEchCoordinator.ApplyConfigResult? =
        CronetInterceptor.getRouter(context.applicationContext ?: context).applyEchConfig(bytes, source)

    fun resetToSeed(context: Context): CronetEchCoordinator.ApplyConfigResult? =
        CronetInterceptor.getRouter(context.applicationContext ?: context).resetEchConfigToSeed()

    fun testTcpExchange(
        context: Context,
        forceRetryProbe: Boolean = false,
        cancelCheck: () -> Boolean = { false },
    ): CronetEchCoordinator.TcpExchangeTestResult? =
        CronetInterceptor.getRouter(context.applicationContext ?: context).testEchTcpExchange(
            forceRetryProbe = forceRetryProbe,
            cancelCheck = cancelCheck,
        )

    fun testQuicExchange(
        context: Context,
        forceRetryProbe: Boolean = false,
        cancelCheck: () -> Boolean = { false },
    ): CronetEchCoordinator.TcpExchangeTestResult? =
        CronetInterceptor.getRouter(context.applicationContext ?: context).testEchQuicExchange(
            forceRetryProbe = forceRetryProbe,
            cancelCheck = cancelCheck,
        )

    fun testSystemDns(
        context: Context,
        cancelCheck: () -> Boolean = { false },
    ): SystemDnsEchResolver.ProbeResult =
        SystemDnsEchResolver.probeEchConfigListBlocking(
            context = context.applicationContext ?: context,
            timeoutMs = CronetEchCoordinator.SYSTEM_DNS_TIMEOUT_MS,
            cancelCheck = cancelCheck,
        )
}
