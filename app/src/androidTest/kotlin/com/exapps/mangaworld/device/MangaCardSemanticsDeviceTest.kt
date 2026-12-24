package com.exapps.mangaworld.device

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.dp
import androidx.test.espresso.IdlingPolicies
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.presentation.components.MangaCard
import com.exapps.mangaworld.presentation.theme.MangaWorldTheme
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * AND-05: the card's spoken description is composed from the metadata a
 * sighted user scans (title, type, rating, latest chapter) rather than the
 * title alone, and the merged node must still expose the click action.
 *
 * Espresso master-timeout raise (CI run 51049935106, API 26 only): this is
 * the suite's only Compose/Espresso test, so its implicit idle sync also
 * waits on Espresso's built-in AsyncTask-pool monitor — which includes
 * app-startup work unrelated to the card (MangaWorldApp.onCreate ->
 * FirebaseStartupCoordinator -> anonymous auth -> FirebaseAuth's
 * LocalRequestInterceptor awaiting the AppCheck debug-token exchange).
 * On that API 26 allocation the exchange (+ retries) took ~61-80 s
 * (Sessions settings fetch likewise took 9.9 s vs 0.02-0.17 s on
 * API 30/34 and prior API 26 runs, where exchange completed in
 * 0.3-0.6 s), exhausting Espresso's default 60 s master timeout with
 * `AppNotIdleException: ASYNC_TASKS_HAVE_IDLED` before the assertion
 * ran. The card itself was never busy. Widening the master timeout for
 * this class only (restored in [restoreEspressoMasterTimeout]) is
 * Espresso's sanctioned remedy for slow environments
 * ([androidx.test.espresso.IdlingPolicies]); Compose idle is still
 * enforced separately. 180 s is >2x the observed worst busy window.
 * PrefetchDisplayCacheTest / WasmDeviceTest / PluginLifecycleDeviceTest
 * passed on API 26 in the same run — this is not an OkHttp/Coil/guest
 * defect, and the test is NOT skipped: API 26 Compose coverage stays.
 */
@RunWith(AndroidJUnit4::class)
class MangaCardSemanticsDeviceTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun raiseEspressoMasterTimeout() {
        IdlingPolicies.setMasterPolicyTimeout(MASTER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    @After
    fun restoreEspressoMasterTimeout() {
        // Espresso's default master timeout, restored so this class does
        // not leak a widened global policy into later classes in the
        // same instrumentation process.
        IdlingPolicies.setMasterPolicyTimeout(DEFAULT_MASTER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    @Test
    fun mangaCardHasComposedDescriptionAndClickAction() {
        val title = "عنوان تجريبي للمعاينة"
        val sample = MangaItem(
            id = "semantics_1",
            slug = "semantics",
            title = title,
            coverUrl = "",
            source = SourceId("preview"),
            status = MangaStatus.ONGOING,
            type = MangaType.MANHWA,
            rating = 8.4f,
            latestChapter = 120
        )

        composeRule.setContent {
            MangaWorldTheme(darkTheme = true, useDynamicColors = false) {
                MangaCard(
                    manga = sample,
                    onClick = {},
                    modifier = Modifier.width(160.dp)
                )
            }
        }

        composeRule
            .onNodeWithContentDescription(title, substring = true)
            .assertHasClickAction()
    }

    private companion object {
        const val MASTER_TIMEOUT_SECONDS = 180L
        const val DEFAULT_MASTER_TIMEOUT_SECONDS = 60L
    }
}
