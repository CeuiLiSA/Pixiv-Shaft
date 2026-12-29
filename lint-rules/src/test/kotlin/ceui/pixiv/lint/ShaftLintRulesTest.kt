package ceui.pixiv.lint

import com.android.tools.lint.checks.infrastructure.ProjectDescription
import com.android.tools.lint.checks.infrastructure.TestFiles.java
import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import com.android.tools.lint.checks.infrastructure.TestLintTask.lint
import com.android.tools.lint.checks.infrastructure.TestMode
import org.junit.Test

class ShaftLintRulesTest {

    private val stubs = arrayOf(
        kotlin(
            """
            package androidx.localbroadcastmanager.content
            class LocalBroadcastManager {
                companion object {
                    fun getInstance(ctx: Any): LocalBroadcastManager = TODO()
                }
            }
            """,
        ).indented(),
        kotlin(
            """
            package androidx.lifecycle
            open class LiveData<T>
            open class MutableLiveData<T>(value: T? = null) : LiveData<T>()
            open class MediatorLiveData<T> : MutableLiveData<T>()
            open class ViewModel
            """,
        ).indented(),
        kotlin(
            """
            package kotlinx.coroutines.flow
            interface Flow<out T>
            interface SharedFlow<out T> : Flow<T>
            interface MutableSharedFlow<T> : SharedFlow<T>
            interface StateFlow<out T> : SharedFlow<T>
            interface MutableStateFlow<T> : StateFlow<T>, MutableSharedFlow<T>
            fun <T> MutableStateFlow(value: T): MutableStateFlow<T> = TODO()
            """,
        ).indented(),
        kotlin(
            """
            package dagger.hilt.android
            annotation class AndroidEntryPoint
            """,
        ).indented(),
        java(
            """
            package ceui.lisa.activities;
            public class Shaft {
                public static Object sSettings;
                public static Object getContext() { return null; }
            }
            """,
        ).indented(),
        kotlin(
            """
            package ceui.pixiv.services
            import android.content.Context
            interface ServicesProvider
            fun Context.appServices(): ServicesProvider = TODO()
            """,
        ).indented().to("src/ceui/pixiv/services/ServiceProvider.kt"),
    )

    @Test
    fun `bans LocalBroadcastManager imports and calls but ignores comments and strings`() {
        lint()
            .issues(CommunicationDetector.LOCAL_BROADCAST_MANAGER)
            .testModes(TestMode.DEFAULT)
            .files(
                *stubs,
                kotlin(
                    """
                    package ceui.pixiv.sample
                    import androidx.localbroadcastmanager.content.LocalBroadcastManager as Lbm

                    class BadSender(private val ctx: Any) {
                        fun send() {
                            Lbm.getInstance(ctx)
                        }
                    }
                    """,
                ).indented(),
                kotlin(
                    """
                    package ceui.pixiv.sample

                    /** Replaces legacy LocalBroadcastManager with AppEventBus. */
                    class CleanSender {
                        val doc = "LocalBroadcastManager is deprecated"
                    }
                    """,
                ).indented(),
            )
            .run()
            .expectErrorCount(2)
            .expectContains("[ShaftLocalBroadcastManager]")
    }

    @Test
    fun `flags mixing LiveData and StateFlow outside bridge allowlist`() {
        lint()
            .issues(
                ReactiveArchitectureDetector.MIXED_LIVEDATA_AND_FLOW,
                ReactiveArchitectureDetector.NEW_LIVEDATA_IN_PIXIV,
            )
            .testModes(TestMode.DEFAULT)
            .files(
                *stubs,
                kotlin(
                    """
                    package ceui.pixiv.sample
                    import androidx.lifecycle.MutableLiveData
                    import kotlinx.coroutines.flow.MutableStateFlow

                    class BadMixed {
                        val legacy = MutableLiveData(1)
                        val modern = MutableStateFlow(1)
                    }
                    """,
                ).indented(),
                // Explicit bridge allowlist (ObjectPool.kt) is permitted to mirror LiveData over StateFlow.
                kotlin(
                    """
                    package ceui.pixiv.cache
                    import androidx.lifecycle.MutableLiveData
                    import kotlinx.coroutines.flow.MutableStateFlow

                    object ObjectPool {
                        val live = MutableLiveData(1)
                        val flow = MutableStateFlow(1)
                    }
                    """,
                ).indented().to("src/ceui/pixiv/cache/ObjectPool.kt"),
                // Comments mentioning LiveData must not trigger false positives.
                kotlin(
                    """
                    package ceui.pixiv.sample
                    import kotlinx.coroutines.flow.MutableStateFlow

                    /** Migrated from LiveData to StateFlow. */
                    class CleanFlow {
                        val flow = MutableStateFlow(1)
                    }
                    """,
                ).indented(),
                // AndroidX Fragment.viewLifecycleOwnerLiveData is a framework lifecycle API, not app LiveData.
                kotlin(
                    """
                    package androidx.fragment.app
                    import androidx.lifecycle.LiveData
                    open class Fragment {
                        fun getViewLifecycleOwnerLiveData(): LiveData<Any> = TODO()
                    }
                    """,
                ).indented(),
                kotlin(
                    """
                    package ceui.pixiv.sample
                    import androidx.fragment.app.Fragment
                    import kotlinx.coroutines.flow.MutableStateFlow

                    class CleanFragment : Fragment() {
                        val state = MutableStateFlow(1)
                        fun check() = getViewLifecycleOwnerLiveData()
                    }
                    """,
                ).indented(),
            )
            .run()
            .expectErrorCount(2)
            .expectContains("[ShaftMixedLiveDataAndFlow]")
            .expectContains("[ShaftNewLiveDataInPixiv]")
    }

    @Test
    fun `warns on suspend runCatching without CancellationException guard`() {
        lint()
            .issues(ReactiveArchitectureDetector.SUSPEND_RUN_CATCHING)
            .testModes(TestMode.DEFAULT)
            .files(
                kotlin(
                    """
                    package ceui.pixiv.sample
                    import java.util.concurrent.CancellationException

                    suspend fun remoteCall(): String = "ok"
                    fun parseJson(): String = "ok"

                    suspend fun badSuspend(): Result<String> = runCatching {
                        remoteCall()
                    }

                    suspend fun safeNonSuspendWork(): Result<String> = runCatching {
                        parseJson()
                    }

                    suspend fun safeWithRethrow(): Result<String> = runCatching {
                        remoteCall()
                    }.onFailure {
                        if (it is CancellationException) throw it
                    }
                    """,
                ).indented(),
            )
            .run()
            .expectWarningCount(1)
            .expectContains("[ShaftSuspendRunCatching]")
    }

    @Test
    fun `requires AndroidEntryPoint on concrete app Activities but skips abstract and library Activities`() {
        val appProject = ProjectDescription()
            .name("app")
            .type(ProjectDescription.Type.APP)
            .files(
                *stubs,
                kotlin(
                    """
                    package ceui.pixiv.ui
                    import android.app.Activity
                    import dagger.hilt.android.AndroidEntryPoint

                    abstract class BaseSampleActivity : Activity()

                    @AndroidEntryPoint
                    class GoodActivity : BaseSampleActivity()

                    class MissingAnnotationActivity : BaseSampleActivity()
                    """,
                ).indented(),
            )

        lint()
            .issues(ActivityEntryPointDetector.ACTIVITY_MISSING_ANDROID_ENTRY_POINT)
            .testModes(TestMode.DEFAULT)
            .projects(appProject)
            .run()
            .expectErrorCount(1)
            .expectContains("[ShaftActivityMissingAndroidEntryPoint]")
            .expectContains("MissingAnnotationActivity")

        val libProject = ProjectDescription()
            .name("applock")
            .type(ProjectDescription.Type.LIBRARY)
            .files(
                *stubs,
                kotlin(
                    """
                    package ceui.pixiv.applock
                    import android.app.Activity

                    class AppLockActivity : Activity()
                    """,
                ).indented(),
            )

        lint()
            .issues(ActivityEntryPointDetector.ACTIVITY_MISSING_ANDROID_ENTRY_POINT)
            .testModes(TestMode.DEFAULT)
            .projects(libProject)
            .run()
            .expectClean()
    }

    @Test
    fun `blocks new appServices calls and enforces zero tolerance in Activities and ViewModels`() {
        lint()
            .issues(DependencyInjectionDetector.LEGACY_APP_SERVICES)
            .testModes(TestMode.DEFAULT)
            .files(
                *stubs,
                kotlin(
                    """
                    package ceui.pixiv.ui
                    import android.app.Activity
                    import android.content.Context
                    import androidx.lifecycle.ViewModel
                    import ceui.pixiv.services.appServices

                    class BadActivity : Activity() {
                        fun load() {
                            appServices()
                        }
                    }

                    class BadVm(private val ctx: Context) : ViewModel() {
                        fun load() {
                            ctx.appServices()
                        }
                    }

                    class BadHelper(private val ctx: Context) {
                        fun load() {
                            ctx.appServices()
                        }
                    }
                    """,
                ).indented(),
            )
            .run()
            .expectErrorCount(3)
            .expectContains("[ShaftLegacyAppServices]")
    }

    @Test
    fun `enforces ServicesModule appServices back-reference ceiling`() {
        lint()
            .issues(DependencyInjectionDetector.LEGACY_APP_SERVICES)
            .testModes(TestMode.DEFAULT)
            .files(
                *stubs,
                kotlin(
                    """
                    package ceui.pixiv.services
                    import android.content.Context

                    object ServicesModule {
                        fun a(c: Context) = c.appServices()
                        fun b(c: Context) = c.appServices()
                        fun c(c: Context) = c.appServices()
                        fun d(c: Context) = c.appServices()
                    }
                    """,
                ).indented().to("src/ceui/pixiv/services/ServicesModule.kt"),
            )
            .run()
            .expectErrorCount(1)
            .expectContains("expected <= 3 appServices() calls, found 4")
    }

    @Test
    fun `blocks new static Shaft references in ceui pixiv while ignoring KDoc and type checks`() {
        lint()
            .issues(DependencyInjectionDetector.STATIC_SHAFT_ACCESS)
            .testModes(TestMode.DEFAULT)
            .files(
                *stubs,
                kotlin(
                    """
                    package ceui.pixiv.feature
                    import ceui.lisa.activities.Shaft

                    class BadReader {
                        val settings = Shaft.sSettings
                        val ctx = Shaft.getContext()
                    }

                    /** Mentions Shaft.sSettings in docs only. */
                    class SafeTypeCheck {
                        fun check(app: Any): Boolean = app is Shaft
                    }
                    """,
                ).indented(),
            )
            .run()
            .expectErrorCount(2)
            .expectContains("[ShaftStaticFieldAccess]")
    }
}
