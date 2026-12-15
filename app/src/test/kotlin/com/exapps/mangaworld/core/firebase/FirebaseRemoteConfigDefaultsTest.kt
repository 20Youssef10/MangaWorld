package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.data.SettingsRepositoryImpl
import com.exapps.mangaworld.core.data.local.AppPreferences
import com.exapps.mangaworld.domain.model.AppSettings
import com.google.android.gms.tasks.Tasks
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Remote Config no longer carries any per-source or scraper-runtime keys:
 * timeouts/retry are constants in [FirebaseNetworkInterceptor], base URLs
 * are descriptor/code literals, and enabled sources are purely local
 * (DataStore). Legacy fetched values under the old families must therefore
 * be inert — never read, never seeded as defaults, and never subtracted
 * from the locally stored enabled-source set.
 *
 * Retained Remote Config (update gate, plugin trust/kill transports)
 * must still apply exactly as before. The dead UI/community/engagement
 * keys (home layout variant, remote alert, engagement tier thresholds,
 * and the app-side banned-keywords read — server moderation owns that
 * live parameter now) must never be re-seeded.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FirebaseRemoteConfigDefaultsTest {

    /** Faithful Firebase value semantics: fetched/activated wins, then defaults, then zero/empty. */
    private class FakeRc {
        val defaults = mutableMapOf<String, Any>()
        val fetched = mutableMapOf<String, Any?>()
        val rc: FirebaseRemoteConfig = mockk<FirebaseRemoteConfig>(relaxed = true).apply {
            every { setConfigSettingsAsync(any()) } answers { Tasks.forResult(null) }
            every { setDefaultsAsync(any<Map<String, Any>>()) } answers {
                defaults.putAll(firstArg())
                Tasks.forResult(null)
            }
            every { fetchAndActivate() } answers { Tasks.forResult(true) }
            every { getString(any()) } answers { keyed(firstArg()) as String }
            every { getLong(any()) } answers { keyed(firstArg()) as Long }
        }

        @Suppress("UNCHECKED_CAST")
        private fun keyed(key: String): Any = when (val v = fetched[key] ?: defaults[key]) {
            is Boolean -> v
            is String -> v
            is Number -> v.toLong()
            else -> if (key.endsWith("_seconds") || key.endsWith("_ms")) 0L
            else ""
        }
    }

    private fun manager(fake: FakeRc) = FirebaseRemoteConfigManager(
        ioDispatcher = UnconfinedTestDispatcher(),
        remoteConfig = fake.rc
    ).also {
        // JVM: android.util.Log stubs throw "not mocked", and refresh() logs the
        // FetchStatus. Same sink-injection convention as the other manager tests.
        it.log = {}
    }

    @Test
    fun defaultsContainNoSourceOrScraperKeys() = runTest {
        val fake = FakeRc()
        val manager = manager(fake)
        manager.refresh()

        assertFalse(
            "no source_*/scraper_* defaults may be seeded, got ${fake.defaults.keys}",
            fake.defaults.keys.any { it.startsWith("source_") || it.startsWith("scraper_") }
        )
        // Retained families stay seeded.
        assertTrue(fake.defaults.containsKey("min_supported_version"))
        assertTrue(fake.defaults.containsKey("latest_version"))
        assertTrue(fake.defaults.containsKey("update_url"))
        assertTrue(fake.defaults.containsKey("plugin_kill_switch"))
        assertTrue(fake.defaults.containsKey("plugin_key_rotation"))
        // Wave-1F signed transports are seeded inert (empty = absent).
        assertTrue(fake.defaults.containsKey("plugin_kill_switch_signed"))
        assertTrue(fake.defaults.containsKey("plugin_key_revocation_signed"))
        // Removed keys must not be re-seeded: the home layout is hardcoded,
        // there is no remote banner, engagement tiers are compile-time
        // constants, and banned-keywords moderation is server-side only
        // (dashboard lib/moderation.ts reads the live parameter).
        assertFalse(fake.defaults.containsKey("home_layout_variant"))
        assertFalse(fake.defaults.containsKey("remote_alert_message"))
        assertFalse(fake.defaults.containsKey("engagement_tier_warming_ms"))
        assertFalse(fake.defaults.containsKey("engagement_tier_active_ms"))
        assertFalse(fake.defaults.containsKey("engagement_tier_avid_ms"))
        assertFalse(fake.defaults.containsKey("community_banned_keywords"))
        // The seeded-only push-monitor key was removed: no app code (and no
        // named current dependency) reads it, so it must not be re-seeded.
        assertFalse(fake.defaults.containsKey("enable_push_monitor_broadcast"))
    }

    @Test
    fun legacyFetchedSourceKeysAreInertForAppSettings() = runTest {
        val fake = FakeRc()
        // Legacy live-template values (deletion from the live template is a
        // later slice): the app must not read them any more.
        fake.fetched["source_hijala_enabled"] = false
        fake.fetched["source_azora_base_url"] = "https://evil.example.com"
        fake.fetched["source_azora_api_host"] = "evil.example.com"
        fake.fetched["scraper_retry_count"] = 0L
        val manager = manager(fake)
        manager.refresh()

        // The locally stored enabled set is returned unsubtracted.
        val expected = AppSettings(enabledSources = setOf("hijala", "azora"))
        val prefs: AppPreferences = mockk(relaxed = true) {
            every { appSettings } returns flowOf(expected)
        }
        val repo = SettingsRepositoryImpl(prefs)
        assertEquals(expected, repo.getAppSettings().first())
        assertEquals(setOf("hijala", "azora"), repo.getAppSettings().first().enabledSources)
    }

    @Test
    fun retainedUpdateGateAndPluginTransportsStillApply() = runTest {
        val fake = FakeRc()
        fake.fetched["min_supported_version"] = "9.0.0"
        fake.fetched["latest_version"] = "10.0.0"
        fake.fetched["plugin_kill_switch"] = """{"v":1}"""
        fake.fetched["plugin_kill_switch_signed"] = """{"v":1,"serial":1}"""
        fake.fetched["plugin_key_revocation_signed"] = """{"v":1,"serial":1}"""
        val manager = manager(fake)
        manager.refresh()

        assertEquals("9.0.0", manager.updateGateConfig.value.minSupportedVersion)
        assertEquals("10.0.0", manager.updateGateConfig.value.latestVersion)
        assertEquals("""{"v":1}""", manager.pluginKillSwitchJson())
        assertEquals("""{"v":1,"serial":1}""", manager.pluginKillSwitchSignedJson())
        assertEquals("""{"v":1,"serial":1}""", manager.pluginKeyRevocationSignedJson())
    }
}
