package com.exapps.mangaworld.core.data.local

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * M-11: the uniform DataStore corruption operator shared by AppPreferences
 * and every sister Preferences store (ReadingStatsStore, CollectionManager,
 * ReadingGoalsStore, WidgetSnapshotStore). The stores themselves are bound
 * to Context-backed DataStore delegates with no JVM harness, so the policy
 * is pinned here at the operator seam they all route through.
 */
class AppPreferencesCorruptionTest {

    @Test
    fun ioFailureEmitsEmptyPreferences() {
        val result = runBlocking {
            flow<Preferences> { throw IOException("corrupt file") }
                .catchCorruptionToEmpty("test")
                .first()
        }
        assertTrue(result.asMap().isEmpty())
    }

    // ACC-11 (INVERTED): corruption must FAIL CLOSED for the biometric
    // lock — the AppPreferences operator emits the locked sentinel, never
    // the empty-preferences default (which read as lock-disabled).
    @Test
    fun ioFailureEmitsBiometricLockedSentinelForAppPreferences() {
        val result = runBlocking {
            flow<Preferences> { throw IOException("corrupt file") }
                .catchCorruptionToBiometricLocked("test")
                .first()
        }
        assertEquals(true, result[AppPreferences.KEY_BIOMETRIC_LOCK])
    }

    @Test
    fun healthyAbsentBiometricKeyStaysAbsentSoNeverEnabledReadsFalse() {
        val result = runBlocking {
            flow<Preferences> { emit(emptyPreferences()) }
                .catchCorruptionToBiometricLocked("test")
                .first()
        }
        // Distinguish corruption from never-set: a healthy store without
        // the key stays absent, and AppSettings maps absent -> false.
        assertNull(result[AppPreferences.KEY_BIOMETRIC_LOCK])
    }

    @Test
    fun healthyEmissionPassesThroughUnchanged() {
        val result = runBlocking {
            flow<Preferences> { emit(emptyPreferences()) }
                .catchCorruptionToEmpty("test")
                .first()
        }
        assertTrue(result.asMap().isEmpty())
    }

    @Test
    fun nonIoFailurePropagatesInsteadOfMasqueradingAsEmpty() {
        try {
            runBlocking {
                flow<Preferences> { throw IllegalStateException("programming error") }
                    .catchCorruptionToEmpty("test")
                    .first()
            }
            fail("expected IllegalStateException to propagate")
        } catch (e: IllegalStateException) {
            // Expected: only IOException (incl. CorruptionException) degrades.
        }
    }
}
