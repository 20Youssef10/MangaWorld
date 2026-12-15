package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.source.plugins.ManifestParser
import com.exapps.mangaworld.core.source.plugins.ManifestResult
import com.exapps.mangaworld.core.source.plugins.PluginTrust
import org.erdtman.jcs.JsonCanonicalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.util.Base64

/**
 * Wave-1F (FE-05): control-signed key revocation. The revoked key must be
 * refused for new manifests, `official-2` must never sign manifests, and
 * a revocation without a successor (or revoking the control key itself)
 * must never validate.
 */
class PluginKeyRevocationTest {

    private val nowMs = java.time.Instant.parse("2026-12-15T12:00:00Z").toEpochMilli()
    private val issuedAt = "2026-12-15T00:00:00Z"

    private fun signed(unsignedJson: String, keyPair: KeyPair, keyId: String): String {
        val canonical = JsonCanonicalizer(unsignedJson).getEncodedString()
            .toByteArray(Charsets.UTF_8)
        val sig = PluginTestFixtures.sign(keyPair.private, canonical)
        return unsignedJson.trim().dropLast(1) +
            ",\"signature\":\"ed25519:$keyId:${Base64.getEncoder().encodeToString(sig)}\"}"
    }

    private fun revocation(
        signer: KeyPair,
        signerKeyId: String = "official-2",
        serial: Long = 1,
        revoked: List<String> = listOf("official-1"),
        successor: Pair<String, ByteArray>? = null,
        minAppVersion: String? = null
    ): String {
        val successorKp = successor
        val successorPart = if (successorKp == null) "" else {
            val pubB64 = Base64.getEncoder().encodeToString(successorKp.second)
            ",\"successor\":{\"keyId\":\"${successorKp.first}\",\"publicKeyB64\":\"$pubB64\"}"
        }
        val minPart = minAppVersion?.let { ",\"minAppVersion\":\"$it\"" } ?: ""
        val revokedJson = revoked.joinToString(",") { "\"$it\"" }
        val unsigned = "{\"v\":1,\"serial\":$serial,\"issuedAt\":\"$issuedAt\"$minPart," +
            "\"revokedKeyIds\":[$revokedJson]$successorPart}"
        return signed(unsigned, signer, signerKeyId)
    }

    private fun parse(
        json: String?,
        controlKeys: Map<String, ByteArray>,
        highWaterSerial: Long = 0L,
        highWaterHash: String? = null,
        appVersion: String = "10.0.0"
    ) = PluginTrust.parseKeyRevocationResult(
        json, controlKeys, highWaterSerial, highWaterHash, appVersion, nowMs
    )

    @Test
    fun revokedKeyIsRefusedForNewManifests() {
        val ctrl = PluginTestFixtures.generateKeyPair()
        val controlKeys = mapOf("official-2" to PluginTestFixtures.rawPublicKey(ctrl.public))
        val successorKp = PluginTestFixtures.generateKeyPair()
        val json = revocation(
            ctrl,
            successor = "official-3" to PluginTestFixtures.rawPublicKey(successorKp.public)
        )
        val parsed = parse(json, controlKeys)
        assertTrue(parsed is PluginTrust.KeyRevocationResult.Valid)
        val rev = (parsed as PluginTrust.KeyRevocationResult.Valid).revocation
        assertEquals(listOf("official-1"), rev.revokedKeyIds)
        assertEquals("official-3", rev.successorKeyId)

        val applied = PluginTrust.applyKeyRevocation(PluginTrust.pinnedKeys(), rev)
        assertFalse(applied.containsKey("official-1"))
        assertEquals(setOf("official-3"), applied.keys)

        // A manifest signed by the revoked key no longer verifies.
        val oldKp = PluginTestFixtures.generateKeyPair()
        val parser = ManifestParser(applied, host = PluginTestFixtures.HOST)
        val result = parser.parseAndVerify(
            PluginTestFixtures.signManifest(
                PluginTestFixtures.manifestTree(), "official-1", oldKp.private
            )
        )
        assertTrue(result is ManifestResult.Invalid)
    }

    @Test
    fun official2CannotSignManifests() {
        val ctrl = PluginTestFixtures.generateKeyPair()
        val parser = ManifestParser(
            mapOf("official-2" to PluginTestFixtures.rawPublicKey(ctrl.public)),
            host = PluginTestFixtures.HOST
        )
        val result = parser.parseAndVerify(
            PluginTestFixtures.signManifest(
                PluginTestFixtures.manifestTree(), "official-2", ctrl.private
            )
        )
        assertTrue(result is ManifestResult.Invalid)
        assertEquals(
            com.exapps.mangaworld.core.source.plugins.ManifestInvalidReason.UNKNOWN_KEY_ID,
            (result as ManifestResult.Invalid).reason
        )
        // And rotation must not admit the control key as a manifest key.
        assertFalse(PluginTrust.pinnedKeys().containsKey("official-2"))
    }

    @Test
    fun successorIsRequiredAndLastKeyCannotBeRevoked() {
        val ctrl = PluginTestFixtures.generateKeyPair()
        val controlKeys = mapOf("official-2" to PluginTestFixtures.rawPublicKey(ctrl.public))
        val successorKp = PluginTestFixtures.generateKeyPair()
        val successor = "official-3" to PluginTestFixtures.rawPublicKey(successorKp.public)

        // No successor: malformed (this is also the revoke-the-last-key shape).
        assertTrue(
            parse(revocation(ctrl, successor = null), controlKeys)
                is PluginTrust.KeyRevocationResult.Malformed
        )
        // Revoking the control key itself through its own payload: malformed.
        assertTrue(
            parse(
                revocation(ctrl, revoked = listOf("official-2"), successor = successor),
                controlKeys
            ) is PluginTrust.KeyRevocationResult.Malformed
        )
        // Successor that is itself revoked in the same payload: malformed.
        assertTrue(
            parse(
                revocation(
                    ctrl,
                    revoked = listOf("official-1", "official-3"),
                    successor = successor
                ),
                controlKeys
            ) is PluginTrust.KeyRevocationResult.Malformed
        )
    }

    @Test
    fun manifestKeyCannotSignRevocationAndRollbackIsRejected() {
        val ctrl = PluginTestFixtures.generateKeyPair()
        val manifestKp = PluginTestFixtures.generateKeyPair()
        val controlKeys = mapOf(
            "official-2" to PluginTestFixtures.rawPublicKey(ctrl.public),
            "official-1" to PluginTestFixtures.rawPublicKey(manifestKp.public)
        )
        val successorKp = PluginTestFixtures.generateKeyPair()
        val successor = "official-3" to PluginTestFixtures.rawPublicKey(successorKp.public)

        val byManifestKey = revocation(manifestKp, signerKeyId = "official-1", successor = successor)
        assertTrue(parse(byManifestKey, controlKeys) is PluginTrust.KeyRevocationResult.Malformed)

        val json = revocation(ctrl, serial = 3, successor = successor)
        val first = parse(json, controlKeys)
        assertTrue(first is PluginTrust.KeyRevocationResult.Valid)
        val hash = (first as PluginTrust.KeyRevocationResult.Valid).revocation.canonicalHashHex
        assertTrue(
            parse(json, controlKeys, highWaterSerial = 3, highWaterHash = hash)
                is PluginTrust.KeyRevocationResult.Valid
        )
        assertTrue(
            parse(json, controlKeys, highWaterSerial = 4, highWaterHash = "00")
                is PluginTrust.KeyRevocationResult.Malformed
        )
    }
}
