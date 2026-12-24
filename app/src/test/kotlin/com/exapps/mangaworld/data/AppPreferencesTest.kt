package com.exapps.mangaworld.data

import androidx.datastore.preferences.core.preferencesOf
import com.exapps.mangaworld.core.data.local.AppPreferences
import com.exapps.mangaworld.core.data.local.removeAccountScopedSettings
import org.junit.Assert.*
import org.junit.Test

// NOTE: only the static cookieKey helper is unit-testable on JVM — the
// DataStore flows are covered on-device (FTL androidTest); JVM stays to the static helper.
class AppPreferencesTest {
    @Test
    fun cookieKey_returnsCorrectKey() {
        val key = AppPreferences.cookieKey("example.com")
        assertEquals("cookie_example.com", key.name)
    }

    @Test
    fun cookieKey_differentDomains_differentKeys() {
        val key1 = AppPreferences.cookieKey("domain1.com")
        val key2 = AppPreferences.cookieKey("domain2.com")
        assertNotEquals(key1.name, key2.name)
    }

    // ─── M-1: resetAccountScopedSettings pure key list ─────────────────────
    // The suspend wrapper delegates to this MutablePreferences extension;
    // AppPreferences.resetAccountScopedSettings() is what the account-switch
    // wipe must call (after the pre-wipe snapshot, before first pull/push).

    @Test
    fun removeAccountScopedSettings_removesSyncedKeysAndWatermarks() {
        val prefs = preferencesOf(
            // Round-3 C L-2: secureReaderEnabled is a synced user-doc
            // field (unlike device-local biometric) — removed here; the
            // reset runs before first merge so the new account's doc
            // restores its own value before any push.
            AppPreferences.KEY_SECURE_READER to true,
            AppPreferences.KEY_THEME to "LIGHT",
            AppPreferences.KEY_ENABLED_SOURCES to "azora,asq3",
            AppPreferences.KEY_DYNAMIC_COLORS to false,
            // Theme customisation resets with the theme keys (defaults
            // dark_core / no accent / DEFAULT / STANDARD for the new account).
            AppPreferences.KEY_THEME_PRESET to "paper",
            AppPreferences.KEY_CUSTOM_ACCENT to 0xFF112233L,
            AppPreferences.KEY_THEME_SHAPE to "SHARP",
            AppPreferences.KEY_THEME_DENSITY to "COMPACT",
            AppPreferences.KEY_NOTIFICATION_MODE to "INSTANT",
            AppPreferences.KEY_AUTO_CLEANUP to true,
            AppPreferences.KEY_CLEANUP_HOURS to 48,
            AppPreferences.KEY_IMAGE_CACHE_LIMIT_MB to 500,
            AppPreferences.KEY_CONTENT_BLACKLIST to "blocked-slug",
            AppPreferences.KEY_SPOILER_COLLAPSE_DEFAULT to false,
            AppPreferences.KEY_MUTED_USERS to "uid-1",
            AppPreferences.KEY_READER_MODE to "PAGED",
            AppPreferences.KEY_BRIGHTNESS to 0.5f,
            AppPreferences.KEY_PAGE_SPACING to 4,
            AppPreferences.KEY_SETTINGS_APPLIED_AT to 123L,
            AppPreferences.KEY_SETTINGS_READER_APPLIED_AT to 456L,
            AppPreferences.KEY_LAST_POSITIONS_PUSH to 789L,
            AppPreferences.KEY_SYNC_TOMBSTONES to "[]",
            // ACC-06: the public-library flag is the outgoing account's
            // privacy choice — removed, restoring the private default.
            AppPreferences.KEY_SHOW_LIBRARY_PUBLIC to true,
            // ACC-06: site session cookies are per-account bearer state.
            AppPreferences.cookieKey("example.com") to "session-cookie",
            AppPreferences.cookieKey("cdn.example.net") to "cf-clearance"
        ).toMutablePreferences()

        prefs.removeAccountScopedSettings()

        assertNull(prefs[AppPreferences.KEY_SECURE_READER])
        assertNull(prefs[AppPreferences.KEY_THEME])
        assertNull(prefs[AppPreferences.KEY_ENABLED_SOURCES])
        assertNull(prefs[AppPreferences.KEY_DYNAMIC_COLORS])
        assertNull(prefs[AppPreferences.KEY_THEME_PRESET])
        assertNull(prefs[AppPreferences.KEY_CUSTOM_ACCENT])
        assertNull(prefs[AppPreferences.KEY_THEME_SHAPE])
        assertNull(prefs[AppPreferences.KEY_THEME_DENSITY])
        assertNull(prefs[AppPreferences.KEY_NOTIFICATION_MODE])
        assertNull(prefs[AppPreferences.KEY_AUTO_CLEANUP])
        assertNull(prefs[AppPreferences.KEY_CLEANUP_HOURS])
        assertNull(prefs[AppPreferences.KEY_IMAGE_CACHE_LIMIT_MB])
        assertNull(prefs[AppPreferences.KEY_CONTENT_BLACKLIST])
        assertNull(prefs[AppPreferences.KEY_SPOILER_COLLAPSE_DEFAULT])
        assertNull(prefs[AppPreferences.KEY_MUTED_USERS])
        assertNull(prefs[AppPreferences.KEY_READER_MODE])
        assertNull(prefs[AppPreferences.KEY_BRIGHTNESS])
        assertNull(prefs[AppPreferences.KEY_PAGE_SPACING])
        assertNull(prefs[AppPreferences.KEY_SETTINGS_APPLIED_AT])
        assertNull(prefs[AppPreferences.KEY_SETTINGS_READER_APPLIED_AT])
        assertNull(prefs[AppPreferences.KEY_LAST_POSITIONS_PUSH])
        assertNull(prefs[AppPreferences.KEY_SYNC_TOMBSTONES])
        assertNull(prefs[AppPreferences.KEY_SHOW_LIBRARY_PUBLIC])
        assertNull(prefs[AppPreferences.cookieKey("example.com")])
        assertNull(prefs[AppPreferences.cookieKey("cdn.example.net")])
    }

    @Test
    fun removeAccountScopedSettings_preservesDeviceLocalKeys() {
        val prefs = preferencesOf(
            AppPreferences.KEY_BIOMETRIC_LOCK to true,
            AppPreferences.KEY_ONBOARDING_DONE to true,
            AppPreferences.KEY_DOWNLOAD_WIFI_ONLY to false,
            AppPreferences.KEY_NOTIFICATIONS to false,
            AppPreferences.KEY_NOTIFY_COMMENTS to false,
            AppPreferences.KEY_FAVORITE_GENRES to "action",
            AppPreferences.KEY_READING_LIST_STATUS to "reading",
            AppPreferences.KEY_LAST_SOURCE_ID to "asq3",
            AppPreferences.KEY_TAP_LEFT_ACTION to "NEXT_PAGE"
            // NOTE: cookie_* keys are NOT preserved any more (ACC-06) —
            // their removal is asserted in the synced-keys test above.
        ).toMutablePreferences()

        prefs.removeAccountScopedSettings()

        assertEquals(true, prefs[AppPreferences.KEY_BIOMETRIC_LOCK])
        // KEY_SHOW_LIBRARY_PUBLIC is no longer preserved (ACC-06) — its
        // removal is asserted in the synced-keys test above.
        assertEquals(true, prefs[AppPreferences.KEY_ONBOARDING_DONE])
        assertEquals(false, prefs[AppPreferences.KEY_DOWNLOAD_WIFI_ONLY])
        assertEquals(false, prefs[AppPreferences.KEY_NOTIFICATIONS])
        assertEquals(false, prefs[AppPreferences.KEY_NOTIFY_COMMENTS])
        assertEquals("action", prefs[AppPreferences.KEY_FAVORITE_GENRES])
        assertEquals("reading", prefs[AppPreferences.KEY_READING_LIST_STATUS])
        assertEquals("asq3", prefs[AppPreferences.KEY_LAST_SOURCE_ID])
        assertEquals("NEXT_PAGE", prefs[AppPreferences.KEY_TAP_LEFT_ACTION])
    }

    @Test
    fun cookieKey_edgeCases() {
        // Case and whitespace variants of one domain share one key; distinct
        // hosts (incl. subdomains) never collide.
        assertEquals(
            AppPreferences.cookieKey("Example.COM").name,
            AppPreferences.cookieKey("example.com").name
        )
        assertNotEquals(
            AppPreferences.cookieKey("example.com").name,
            AppPreferences.cookieKey("sub.example.com").name
        )
    }
}
