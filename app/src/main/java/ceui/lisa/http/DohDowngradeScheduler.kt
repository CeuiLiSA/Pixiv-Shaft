package ceui.lisa.http

import android.app.Activity
import android.app.Application
import android.os.Bundle
import ceui.lisa.utils.Common
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * DoH 全域超时降级与恢复探测器：
 * - 当整轮 DoH 顺序全部超时失败时，触发全 App 生命周期全域降级（直接走内置兜底 IP）；
 * - 网络变化后 10s 静默独立探测一轮，并重置 10 分钟周期探测等待；
 * - 全 App 生命周期每 10 分钟静默探测一次；
 * - 进入后台后停止探测，回到前台再恢复调度。
 */
internal class DohDowngradeScheduler(
    private val timerScheduler: TimerScheduler = DefaultTimerScheduler(),
    private val shouldRunProbe: () -> Boolean = { true },
    private val probeRunner: () -> Boolean,
    private val onRecovered: () -> Unit = {},
) {

    interface TimerHandle {
        fun cancel()
    }

    interface TimerScheduler {
        fun schedule(delayMs: Long, task: Runnable): TimerHandle
    }

    private class DefaultTimerScheduler : TimerScheduler {
        private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "doh-downgrade-probe").apply { isDaemon = true }
        }

        override fun schedule(delayMs: Long, task: Runnable): TimerHandle {
            val future: ScheduledFuture<*> = executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
            return object : TimerHandle {
                override fun cancel() {
                    future.cancel(false)
                }
            }
        }
    }

    private val lock = Any()

    @Volatile
    var isDowngraded: Boolean = false
        private set

    @Volatile
    var isForeground: Boolean = true
        private set

    constructor(
        shouldRunProbe: () -> Boolean,
        probeRunner: () -> Boolean,
        onRecovered: () -> Unit,
    ) : this(
        timerScheduler = DefaultTimerScheduler(),
        shouldRunProbe = shouldRunProbe,
        probeRunner = probeRunner,
        onRecovered = onRecovered,
    )

    private var probeInFlight: Boolean = false
    private var networkProbeHandle: TimerHandle? = null
    private var periodicHandle: TimerHandle? = null

    fun onAllTimedOut() {
        synchronized(lock) {
            if (!isDowngraded) {
                isDowngraded = true
                Common.showLog("HttpDns DoH all timed out -> global fallback downgrade enabled")
            }
            if (isForeground && periodicHandle == null) {
                schedulePeriodicLocked()
            }
        }
    }

    fun onNetworkChanged() {
        synchronized(lock) {
            networkProbeHandle?.cancel()
            networkProbeHandle = null
            // 网络变化后重置 10 分钟等待
            periodicHandle?.cancel()
            periodicHandle = null
            if (isDowngraded && isForeground) {
                networkProbeHandle = timerScheduler.schedule(NETWORK_CHANGE_PROBE_DELAY_MS) {
                    runProbe(isPeriodic = false)
                }
                schedulePeriodicLocked()
            }
        }
    }

    fun onForeground() {
        synchronized(lock) {
            isForeground = true
            if (isDowngraded && periodicHandle == null) {
                schedulePeriodicLocked()
            }
        }
    }

    fun onBackground() {
        synchronized(lock) {
            isForeground = false
            networkProbeHandle?.cancel()
            networkProbeHandle = null
            periodicHandle?.cancel()
            periodicHandle = null
        }
    }

    fun reset() {
        synchronized(lock) {
            isDowngraded = false
            networkProbeHandle?.cancel()
            networkProbeHandle = null
            periodicHandle?.cancel()
            periodicHandle = null
        }
    }

    private fun schedulePeriodicLocked() {
        periodicHandle?.cancel()
        periodicHandle = timerScheduler.schedule(PERIODIC_PROBE_INTERVAL_MS) {
            runProbe(isPeriodic = true)
        }
    }

    private fun runProbe(isPeriodic: Boolean) {
        synchronized(lock) {
            if (isPeriodic) {
                periodicHandle = null
            } else {
                networkProbeHandle = null
            }
            if (!isDowngraded || !isForeground || !shouldRunProbe() || probeInFlight) {
                if (isPeriodic && isDowngraded && isForeground && periodicHandle == null) {
                    schedulePeriodicLocked()
                }
                return
            }
            probeInFlight = true
        }

        var recovered = false
        try {
            recovered = probeRunner()
        } catch (_: Throwable) {
            recovered = false
        } finally {
            var shouldNotifyRecovered = false
            synchronized(lock) {
                probeInFlight = false
                if (recovered) {
                    isDowngraded = false
                    networkProbeHandle?.cancel()
                    networkProbeHandle = null
                    periodicHandle?.cancel()
                    periodicHandle = null
                    shouldNotifyRecovered = true
                    Common.showLog("HttpDns DoH probe succeeded -> recovered from global downgrade")
                } else if (isPeriodic && isDowngraded && isForeground && periodicHandle == null) {
                    schedulePeriodicLocked()
                }
            }
            if (shouldNotifyRecovered) {
                onRecovered()
            }
        }
    }

    companion object {
        const val NETWORK_CHANGE_PROBE_DELAY_MS: Long = 10_000L
        const val PERIODIC_PROBE_INTERVAL_MS: Long = 10 * 60 * 1000L

        @Volatile
        private var lifecycleObserverInstalled = false

        @JvmStatic
        fun installLifecycleObserver(
            application: Application,
            onStart: Runnable,
            onStop: Runnable,
        ) {
            if (lifecycleObserverInstalled) return
            lifecycleObserverInstalled = true
            application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                private var startedCount = 0

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit

                override fun onActivityStarted(activity: Activity) {
                    if (startedCount == 0) {
                        onStart.run()
                    }
                    startedCount++
                }

                override fun onActivityStopped(activity: Activity) {
                    startedCount = (startedCount - 1).coerceAtLeast(0)
                    if (startedCount == 0 && !activity.isChangingConfigurations) {
                        onStop.run()
                    }
                }
            })
        }
    }
}
