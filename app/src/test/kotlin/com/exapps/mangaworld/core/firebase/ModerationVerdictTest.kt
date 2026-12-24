package com.exapps.mangaworld.core.firebase

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the moderation fail-open/blocked split (audit-25 bundle Item 1):
 * an explicit server `allowed=false` verdict on a 2xx response BLOCKS
 * (previously the interpreting require() sat inside the fail-open catch
 * and its IllegalArgumentException was swallowed, so banned content
 * posted). Every transport-shaped failure — non-2xx, missing field,
 * unparseable body — stays fail-open. The full validateModeration path
 * has no JVM seam (FirebaseAuth/FirebaseFirestore singletons + Android
 * Context in CommunityWriteHelpers' supertype chain), so the verdict
 * interpretation is extracted pure and pinned here.
 */
class ModerationVerdictTest {

    @Test
    fun explicitBlockedVerdictBlocks() {
        assertTrue(moderationVerdictBlocks(200, """{"allowed":false}"""))
    }

    @Test
    fun explicitAllowedVerdictPasses() {
        assertFalse(moderationVerdictBlocks(200, """{"allowed":true}"""))
    }

    @Test
    fun missingAllowedFieldFailsOpen() {
        assertFalse(moderationVerdictBlocks(200, """{}"""))
    }

    @Test
    fun unparseableBodyFailsOpen() {
        assertFalse(moderationVerdictBlocks(200, "not json"))
    }

    @Test
    fun non2xxFailsOpenEvenWhenBodySaysBlocked() {
        assertFalse(moderationVerdictBlocks(500, """{"allowed":false}"""))
        assertFalse(moderationVerdictBlocks(403, """{"allowed":false}"""))
    }
}
