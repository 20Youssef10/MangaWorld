package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.source.plugins.PluginKillSwitch
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import org.erdtman.jcs.JsonCanonicalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.util.Base64

/**
 * Wave-1F (FE-06): signed kill-switch envelope dual-read. Legacy
 * `plugin_kill_switch` parsing is unchanged; the NEW signed key must be
 * control-signed, monotonic, and fail closed when present-but-invalid.
 */
class SignedKillSwitchTest {

    private val nowMs = java.time.Instant.parse("2026-12-15T12:00:00Z").toEpochMilli()
    private val issuedAt = "2026-12-15T00:00:00Z"

    private fun canonical(json: String): ByteArray =
        JsonCanonicalizer(json).getEncodedString().toByteArray(Charsets.UTF_8)

    private fun signed(
        unsignedJson: String,
        keyPair: KeyPair,
        keyId: String
    ): String {
        val sig = PluginTestFixtures.sign(keyPair.private, canonical(unsignedJson))
        val trimmed = unsignedJson.trim()
        return trimmed.dropLast(1) +
            ",\"signature\":\"ed25519:$keyId:${Base64.getEncoder().encodeToString(sig)}\"}"
    }

    private fun envelope(
        keyPair: KeyPair,
        keyId: String = "official-2",
        serial: Long = 1,
        v: Int = 1,
        policy: String = """{"disabledEngines":["wasm"]}""",
        minAppVersion: String? = null,
        issued: String = issuedAt
    ): String {
        val minPart = minAppVersion?.let { ",\"minAppVersion\":\"$it\"" } ?: ""
        val unsigned = "{\"v\":$v,\"serial\":$serial,\"issuedAt\":\"$issued\"$minPart,\"policy\":$policy}"
        return signed(unsigned, keyPair, keyId)
    }

    private fun parse(
        json: String?,
        controlKeys: Map<String, ByteArray>,
        highWaterSerial: Long = 0L,
        highWaterHash: String? = null,
        appVersion: String = "10.0.0"
    ) = PluginKillSwitch.parseSignedResult(
        json, controlKeys, highWaterSerial, highWaterHash, appVersion, nowMs
    )

    @Test
    fun validSignedEnvelopeSupersedesLegacy() {
        val ctrl = PluginTestFixtures.generateKeyPair()
        val controlKeys = mapOf("official-2" to PluginTestFixtures.rawPublicKey(ctrl.public))
        val json = envelope(ctrl, serial = 7)

        val resolved = PluginKillSwitch.resolveResult(
            legacyJson = """{"disabledEngines":["madara"]}""",
            signedJson = json,
            controlKeys = controlKeys,
            appVersion = "10.0.0",
            nowMs = nowMs
        )
        assertTrue(resolved is PluginKillSwitch.ResolveResult.Valid)
        val valid = resolved as PluginKillSwitch.ResolveResult.Valid
        assertEquals(setOf(SourceEngine.WASM), valid.policy.disabledEngines)
        assertNotNull(valid.signed)
        assertEquals(7L, valid.signed!!.serial)
        assertEquals("official-2", valid.signed!!.signedByKeyId)
    }

    @Test
    fun unsignedNewKeyIsRejectedAndNeverFallsBack() {
        val ctrl = PluginTestFixtures.generateKeyPair()
        val controlKeys = mapOf("official-2" to PluginTestFixtures.rawPublicKey(ctrl.public))
        // NEW key present but with NO signature field at all.
        val unsigned = """{"v":1,"serial":1,"issuedAt":"$issuedAt","policy":{"disabledEngines":["wasm"]}}"""
        assertTrue(parse(unsigned, controlKeys) is PluginKillSwitch.SignedParseResult.Malformed)

        val resolved = PluginKillSwitch.resolveResult(
            legacyJson = """{"disabledEngines":["madara"]}""",
            signedJson = unsigned,
            controlKeys = controlKeys,
            appVersion = "10.0.0",
            nowMs = nowMs
        )
        assertTrue(
            "present-invalid signed must fail closed, not downgrade to legacy",
            resolved is PluginKillSwitch.ResolveResult.Malformed
        )
    }

    @Test
    fun manifestKeyAndForgedSignaturesAreRejected() {
        val ctrl = PluginTestFixtures.generateKeyPair()
        val manifestKp = PluginTestFixtures.generateKeyPair()
        val controlKeys = mapOf(
            "official-2" to PluginTestFixtures.rawPublicKey(ctrl.public),
            // Even if a caller passes the manifest key in the map, the
            // capability check must still refuse it as a control signer.
            "official-1" to PluginTestFixtures.rawPublicKey(manifestKp.public)
        )
        val byManifestKey = envelope(manifestKp, keyId = "official-1")
        assertTrue(parse(byManifestKey, controlKeys) is PluginKillSwitch.SignedParseResult.Malformed)

        val forged = envelope(manifestKp, keyId = "official-2")
        assertTrue(parse(forged, controlKeys) is PluginKillSwitch.SignedParseResult.Malformed)

        val good = envelope(ctrl)
        val tampered = good.replace("\"wasm\"", "\"madara\"")
        assertTrue(parse(tampered, controlKeys) is PluginKillSwitch.SignedParseResult.Malformed)
    }

    @Test
    fun serialRollbackAndReuseAreRejectedIdempotentReplayAccepted() {
        val ctrl = PluginTestFixtures.generateKeyPair()
        val controlKeys = mapOf("official-2" to PluginTestFixtures.rawPublicKey(ctrl.public))
        val json = envelope(ctrl, serial = 5)
        val first = parse(json, controlKeys)
        assertTrue(first is PluginKillSwitch.SignedParseResult.Valid)
        val hash = (first as PluginKillSwitch.SignedParseResult.Valid).envelope.canonicalHashHex

        // Idempotent re-delivery of the current envelope: Valid.
        assertTrue(
            parse(json, controlKeys, highWaterSerial = 5, highWaterHash = hash)
                is PluginKillSwitch.SignedParseResult.Valid
        )
        // Rollback (republished older payload lifting revocations): rejected.
        assertTrue(
            parse(json, controlKeys, highWaterSerial = 6, highWaterHash = "00")
                is PluginKillSwitch.SignedParseResult.Malformed
        )
        // Same serial, different payload: rejected.
        val other = envelope(ctrl, serial = 5, policy = """{"disableAllCustoms":true}""")
        assertTrue(
            parse(other, controlKeys, highWaterSerial = 5, highWaterHash = hash)
                is PluginKillSwitch.SignedParseResult.Malformed
        )
    }

    @Test
    fun unknownEnvelopeVersionAbortsButUnmetMinVersionIgnores() {
        val ctrl = PluginTestFixtures.generateKeyPair()
        val controlKeys = mapOf("official-2" to PluginTestFixtures.rawPublicKey(ctrl.public))

        val futureV = envelope(ctrl, v = 2)
        assertTrue(
            "unknown v must be Malformed (abort), even when correctly signed",
            parse(futureV, controlKeys) is PluginKillSwitch.SignedParseResult.Malformed
        )

        val gated = envelope(ctrl, minAppVersion = "99.0.0")
        assertTrue(
            parse(gated, controlKeys, appVersion = "9.9.2")
                is PluginKillSwitch.SignedParseResult.Ignored
        )
        val resolved = PluginKillSwitch.resolveResult(
            legacyJson = """{"disabledEngines":["madara"]}""",
            signedJson = gated,
            controlKeys = controlKeys,
            appVersion = "9.9.2",
            nowMs = nowMs
        )
        assertTrue(
            "ignored signed envelope applies no policy from either key",
            resolved is PluginKillSwitch.ResolveResult.Ignored
        )
    }

    @Test
    fun farFutureIssuedAtIsRejected() {
        val ctrl = PluginTestFixtures.generateKeyPair()
        val controlKeys = mapOf("official-2" to PluginTestFixtures.rawPublicKey(ctrl.public))
        val json = envelope(ctrl, issued = "2026-12-20T00:00:00Z")
        assertTrue(parse(json, controlKeys) is PluginKillSwitch.SignedParseResult.Malformed)
    }

    @Test
    fun legacyKeyStillParsesWhenSignedAbsent() {
        val legacy = PluginKillSwitch.parseResult("""{"disabledEngines":["wasm"]}""")
        assertTrue(legacy is PluginKillSwitch.ParseResult.Valid)
        assertEquals(
            setOf(SourceEngine.WASM),
            (legacy as PluginKillSwitch.ParseResult.Valid).policy.disabledEngines
        )
        val resolved = PluginKillSwitch.resolveResult(
            legacyJson = """{"revoked":[{"id":"hijala","version":6}]}""",
            signedJson = null,
            appVersion = "10.0.0",
            nowMs = nowMs
        )
        assertTrue(resolved is PluginKillSwitch.ResolveResult.Valid)
        assertTrue(
            PluginKillSwitch.isRevoked(
                (resolved as PluginKillSwitch.ResolveResult.Valid).policy, "hijala", 6
            )
        )
    }
}
