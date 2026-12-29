package ceui.pixiv.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Generates both Startup Profile (`startup-prof.txt`, for R8 DEX layout optimization) and
 * Baseline Profile (`baseline-prof.txt`, for ART AOT compilation) for Pixiv-Shaft.
 *
 * Run on a Gradle Managed Device (default) or a dedicated API 33+ test device:
 * ```
 * ./gradlew :app:generateGithubBaselineProfile
 * ```
 * See `docs/baseline-profile.md` for full generation & verification instructions.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun generateStartupAndHotJourneys() {
        val targetPackage = targetAppId()

        // 1. Cold-start critical path: marked `includeInStartupProfile = true` so R8 packs
        // Application (Shaft), Hilt bootstrap, SplashScreen, and MainActivity inflation classes
        // into the primary classes.dex.
        rule.collect(
            packageName = targetPackage,
            includeInStartupProfile = true,
            profileBlock = {
                pressHome()
                startActivityAndWait()
                device.waitForIdle()
            },
        )

        // 2. Post-startup hot UI journeys: RecyclerView/StaggeredGrid scroll, bottom-bar tab
        // switches, and drawer/search entry. Designed to degrade gracefully whether the device
        // starts on the login gate or an already-signed-in home feed.
        rule.collect(
            packageName = targetPackage,
            includeInStartupProfile = false,
            profileBlock = {
                pressHome()
                startActivityAndWait()
                device.waitForIdle()

                exerciseHomeFeedAndTabs(targetPackage)
            },
        )
    }

    private fun androidx.benchmark.macro.MacrobenchmarkScope.exerciseHomeFeedAndTabs(
        targetPackage: String,
    ) {
        // Scroll any primary feed RecyclerView / ViewPager container if visible.
        val scrollable = device.wait(Until.findObject(By.scrollable(true)), 3_000L)
        if (scrollable != null) {
            scrollable.setGestureMargin(device.displayWidth / 5)
            scrollable.fling(Direction.DOWN)
            device.waitForIdle()
            scrollable.fling(Direction.UP)
            device.waitForIdle()
        }

        // Exercise top-level bottom navigation tabs if present on MainActivity.
        val bottomNav = device.findObject(By.res(targetPackage, "navigation_view"))
        if (bottomNav != null && bottomNav.childCount > 1) {
            val maxTabs = minOf(bottomNav.childCount, 4)
            for (index in 1 until maxTabs) {
                runCatching {
                    bottomNav.children.getOrNull(index)?.click()
                    device.waitForIdle()
                }
            }
            runCatching {
                bottomNav.children.firstOrNull()?.click()
                device.waitForIdle()
            }
        }
    }

    private fun targetAppId(): String =
        InstrumentationRegistry.getArguments().getString("targetAppId")
            ?: error("targetAppId not passed as instrumentation runner arg")
}
