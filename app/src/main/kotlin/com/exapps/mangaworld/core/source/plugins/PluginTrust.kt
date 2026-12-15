package com.exapps.mangaworld.core.source.plugins

import com.fasterxml.jackson.databind.node.ObjectNode
import org.erdtman.jcs.JsonCanonicalizer
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64

/**
 * Phase 2A trust root: pinned official keys, RC rotation with cross-signing,
 * trust-age enforcement, and production [HostCapabilities].
 *
 * Rules (plan §3 signing spec + Rev.3):
 * - The APK-pinned `official-1` key is always trusted. It can only be replaced
 *   by rotation, never by an unsigned payload.
 * - Remote Config is transport only: a newly trusted keyId is accepted ONLY with a
 *   rotation announcement cross-signed by a currently-trusted key
 *   ("K2 valid from T"). A compromised dashboard/RC credential alone cannot
 *   introduce a trusted key.
 * - Trust age: downloaded sync data (rotation announcements, remote manifests)
 *   older than [MAX_TRUST_AGE_DAYS] against `issuedAt`/`validFrom` is rejected.
 *   Bundled payloads (APK-shipped pilots/builtins) are trusted via the APK
 *   signature instead — age does not apply to them.
 * - Revocation (Wave-1F, FE-05): the capability-separated pinned control key
 *   `official-2` signs ONLY key-revocation payloads and signed kill-switch
 *   envelopes ([parseKeyRevocationResult], `PluginKillSwitch` signed parse).
 *   It is NOT in the manifest pin set ([pinnedKeys]) and `ManifestParser`
 *   rejects it explicitly, so `resolveTrustedKeys` can never admit it as a
 *   manifest signer. A revocation names a successor manifest key in the same
 *   signed payload; a payload with no successor, or one revoking a control
 *   key itself, is malformed — revocation can never brick the device into a
 *   keyless state via this path.
 *
 * Pure JVM-safe (no Android, no Firebase) so rotation/age logic is unit-testable.
 */
object PluginTrust {

    const val OFFICIAL_KEY_ID = "official-1"

    /** Raw 32-byte Ed25519 public key, base64. Generated 2026-09-24; private key lives in dashboard secrets, never in repo. */
    const val OFFICIAL_PUBLIC_KEY_B64 = "o01gRyLfjV9Zxuo8rOxYB/kdMvPt9mLHbv/tKN9k9FM="

    const val OFFICIAL2_KEY_ID = "official-2"

    /**
     * Raw 32-byte Ed25519 public key, base64. Generated 2026-12-15 (Wave-1F
     * D5 ceremony); private key lives ONLY in the gitignored offline custody
     * copy `tmp/secrets/plugin-signing-official-2/`, never in repo/Vercel.
     * CONTROL capability only — see class KDoc. Deliberately absent from
     * [pinnedKeys]: a manifest signed by `official-2` must not verify.
     */
    const val OFFICIAL2_PUBLIC_KEY_B64 = "MlUrv3qvorZ1gpGU6yFBcm3Ai2WhJ9TpkD6PyYbPGsQ="

    /** Remote Config transport key for control-signed key-revocation payloads. */
    const val RC_KEY_REVOCATION_KEY = "plugin_key_revocation_signed"

    /** Future-issuedAt tolerance for control payloads (48 h, audit FE-06). No expiry: staleness must never resurrect a revoked key. */
    const val MAX_CONTROL_FUTURE_SKEW_MS = 48L * 60 * 60 * 1000

    const val MAX_KEY_REVOCATION_JSON_BYTES = 64 * 1024
    const val MAX_REVOKED_KEY_IDS = 16

    /** Maximum age of downloaded trust data (rotation announcements). Bundled payloads exempt. */
    const val MAX_TRUST_AGE_DAYS = 90L
        /** C-10 bound: rotation payloads are a handful of keys. */
        const val MAX_ROTATION_JSON_BYTES = 64 * 1024
        const val MAX_ROTATION_ENTRIES = 16

    /** Remote Config transport key carrying rotation announcements (JSON, see [parseRotationConfig]). */
    const val RC_ROTATION_KEY = "plugin_key_rotation"

    /** Pinned MANIFEST trust set: always present, rotation-independent. `official-2` is deliberately absent (control only). */
    fun pinnedKeys(): Map<String, ByteArray> = mapOf(
        OFFICIAL_KEY_ID to Base64.getDecoder().decode(OFFICIAL_PUBLIC_KEY_B64)
    )

    /** Pinned CONTROL trust set (kill-switch envelopes + key revocations only). Never a manifest signer. */
    fun pinnedControlKeys(): Map<String, ByteArray> = mapOf(
        OFFICIAL2_KEY_ID to Base64.getDecoder().decode(OFFICIAL2_PUBLIC_KEY_B64)
    )

    /** Union of both pin sets, for diagnostics/tests that must name every pin. Verifiers must use the capability-specific set, never this. */
    fun allPinnedKeys(): Map<String, ByteArray> = pinnedKeys() + pinnedControlKeys()

    /**
     * True when [keyId] may sign CONTROL payloads: present in [controlKeys]
     * and not a pinned manifest key. The second clause is the capability
     * separation even against a caller that passes the wrong map: an
     * `official-1`-signed control payload is rejected by construction.
     */
    fun isControlSigner(keyId: String, controlKeys: Map<String, ByteArray>): Boolean =
        keyId in controlKeys && keyId !in pinnedKeys()

    /**
     * Trust-age gate for *downloaded* data anchored at an ISO-8601 instant.
     * Unparseable anchors fail closed. [nowMs] is injectable for tests.
     */
    fun isFresh(anchorIso: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val anchor = runCatching { Instant.parse(anchorIso).toEpochMilli() }.getOrNull()
            ?: return false
        if (anchor > nowMs) return false
        return nowMs - anchor <= MAX_TRUST_AGE_DAYS * 24 * 60 * 60 * 1000L
    }

    /**
     * Cross-signed rotation announcement: "key [newKeyId] valid from [validFrom]".
     * Canonical bytes are JCS of `{"newKeyId","newPublicKeyB64","validFrom"}` (sorted —
     * that literal order); the signature header names the *superseded* (old) key id.
     */
    data class RotationAnnouncement(
        val newKeyId: String,
        val newPublicKey: ByteArray,
        val validFrom: String,
        val signedByKeyId: String,
        val signature: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is RotationAnnouncement) return false
            return newKeyId == other.newKeyId && newPublicKey.contentEquals(other.newPublicKey) &&
                validFrom == other.validFrom && signedByKeyId == other.signedByKeyId &&
                signature.contentEquals(other.signature)
        }

        override fun hashCode(): Int {
            var r = newKeyId.hashCode()
            r = 31 * r + newPublicKey.contentHashCode()
            r = 31 * r + validFrom.hashCode()
            r = 31 * r + signedByKeyId.hashCode()
            r = 31 * r + signature.contentHashCode()
            return r
        }
    }

    /** Exact canonical bytes a rotation announcement is signed over (JCS, sorted keys). */
    fun rotationCanonicalBytes(newKeyId: String, newPublicKeyB64: String, validFrom: String): ByteArray =
        ("{\"newKeyId\":\"${jcsEscape(newKeyId)}\"," +
            "\"newPublicKeyB64\":\"${jcsEscape(newPublicKeyB64)}\"," +
            "\"validFrom\":\"${jcsEscape(validFrom)}\"}")
            .toByteArray(Charsets.UTF_8)

    private fun jcsEscape(s: String): String = buildString {
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
    }

    /**
     * Verifies one announcement against the *currently* trusted set. The signer must
     * already be trusted (cross-sign rule); the anchor must be fresh and parseable.
     */
    fun verifyRotation(
        announcement: RotationAnnouncement,
        trustedKeys: Map<String, ByteArray>,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        // Capability separation: the control key neither signs manifest-key
        // rotations nor can be introduced as a manifest key by rotation.
        if (announcement.signedByKeyId == OFFICIAL2_KEY_ID) return false
        if (announcement.newKeyId == OFFICIAL2_KEY_ID) return false
        val oldKey = trustedKeys[announcement.signedByKeyId] ?: return false
        if (!isFresh(announcement.validFrom, nowMs)) return false
        if (!Regex("^[A-Za-z0-9_-]{1,32}$").matches(announcement.newKeyId)) return false
        if (announcement.newPublicKey.size != PluginCrypto.RAW_PUBLIC_KEY_BYTES) return false
        val canonical = rotationCanonicalBytes(
            announcement.newKeyId,
            Base64.getEncoder().encodeToString(announcement.newPublicKey),
            announcement.validFrom
        )
        return PluginCrypto.verify(oldKey, canonical, announcement.signature)
    }

    /**
     * Merges pinned keys with authenticated RC additions. RC JSON shape:
     * `{"add":[{"newKeyId","newPublicKeyB64","validFrom","signedBy","signature"}]}` where
     * `signature` is `ed25519:<signedBy>:<base64>`. Additions apply in order so a
     * chained rotation (K1→K2→K3) resolves within one payload. Unknown/malformed/freshness
     * failures are skipped, never fatal — pinned trust always survives.
     */
    private val strictMapper = com.fasterxml.jackson.databind.ObjectMapper()
        .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)

    fun resolveTrustedKeys(
        pinned: Map<String, ByteArray> = pinnedKeys(),
        rcJson: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Map<String, ByteArray> {
        if (rcJson.isNullOrBlank()) return pinned
        // C-10: trust-adjacent parsing matches the manifest parser's
        // discipline — byte cap before parsing, strict duplicate rejection,
        // entry cap (a bloated RC payload degrades every sync otherwise).
        if (rcJson.toByteArray(Charsets.UTF_8).size > MAX_ROTATION_JSON_BYTES) return pinned
        val merged = pinned.toMutableMap()
        val root = runCatching {
            strictMapper.readTree(rcJson)
        }.getOrNull() ?: return merged
        val adds = root.get("add")?.takeIf { it.isArray } ?: return merged
        if (adds.size() > MAX_ROTATION_ENTRIES) return merged
        for (node in adds) {
            val ann = parseAnnouncement(node) ?: continue
            if (verifyRotation(ann, merged, nowMs)) {
                merged[ann.newKeyId] = ann.newPublicKey
            }
        }
        return merged
    }

    private fun parseAnnouncement(node: com.fasterxml.jackson.databind.JsonNode): RotationAnnouncement? {
        val newKeyId = node.get("newKeyId")?.takeIf { it.isTextual }?.asText() ?: return null
        val pubB64 = node.get("newPublicKeyB64")?.takeIf { it.isTextual }?.asText() ?: return null
        val validFrom = node.get("validFrom")?.takeIf { it.isTextual }?.asText() ?: return null
        val sigHeader = node.get("signature")?.takeIf { it.isTextual }?.asText() ?: return null
        val parsed = PluginCrypto.parseSignatureHeader(sigHeader) ?: return null
        val pub = runCatching { Base64.getDecoder().decode(pubB64) }.getOrNull() ?: return null
        return RotationAnnouncement(
            newKeyId = newKeyId,
            newPublicKey = pub,
            validFrom = validFrom,
            signedByKeyId = parsed.keyId,
            signature = parsed.signature
        )
    }

    // ─── Control-signed key revocation (FE-05, Wave-1F) ─────────────────────

    /**
     * A verified key-revocation payload: revoke [revokedKeyIds] from the
     * MANIFEST trust set, install [successorKeyId]/[successorPublicKey] in
     * their place. [canonicalHashHex] is the SHA-256 of the JCS bytes minus
     * `signature` — the high-water fingerprint callers persist.
     */
    data class KeyRevocation(
        val serial: Long,
        val issuedAt: String,
        val minAppVersion: String?,
        val revokedKeyIds: List<String>,
        val successorKeyId: String,
        val successorPublicKey: ByteArray,
        val signedByKeyId: String,
        val canonicalHashHex: String
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is KeyRevocation) return false
            return serial == other.serial && issuedAt == other.issuedAt &&
                minAppVersion == other.minAppVersion && revokedKeyIds == other.revokedKeyIds &&
                successorKeyId == other.successorKeyId &&
                successorPublicKey.contentEquals(other.successorPublicKey) &&
                signedByKeyId == other.signedByKeyId && canonicalHashHex == other.canonicalHashHex
        }

        override fun hashCode(): Int {
            var r = serial.hashCode()
            r = 31 * r + issuedAt.hashCode()
            r = 31 * r + (minAppVersion?.hashCode() ?: 0)
            r = 31 * r + revokedKeyIds.hashCode()
            r = 31 * r + successorKeyId.hashCode()
            r = 31 * r + successorPublicKey.contentHashCode()
            r = 31 * r + signedByKeyId.hashCode()
            r = 31 * r + canonicalHashHex.hashCode()
            return r
        }
    }

    sealed interface KeyRevocationResult {
        data object Absent : KeyRevocationResult
        data class Valid(val revocation: KeyRevocation) : KeyRevocationResult

        /** Known format, correctly signed, but `minAppVersion` is above this build: ignore (caller telemetry), never abort. */
        data class Ignored(val reason: String) : KeyRevocationResult

        /** Present but unusable: callers must fail closed (abort sweep / hold approvals), never fall back silently. */
        data class Malformed(val reason: String) : KeyRevocationResult
    }

    private val REVOCATION_KEY_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,32}$")
    private val APP_VERSION_REGEX = Regex("^\\d+\\.\\d+\\.\\d+$")
    private val REVOCATION_TOP_KEYS = setOf(
        "v", "serial", "issuedAt", "minAppVersion", "revokedKeyIds", "successor", "signature"
    )

    /** SHA-256 hex of canonical control-payload bytes (high-water fingerprint). */
    internal fun controlHashHex(canonical: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(canonical)
            .joinToString("") { "%02x".format(it) }

    /**
     * Strict parse + verify of a control-signed key-revocation payload.
     * Shape: `{v,serial,issuedAt,minAppVersion?,revokedKeyIds,successor{keyId,
     * publicKeyB64},signature}`; canonical bytes are JCS minus `signature`.
     * Serial discipline (shared with the signed kill-switch): `serial <
     * highWater` or `== highWater` with a different hash is Malformed
     * (rollback/replay); `==` with the same hash is an idempotent Valid.
     * Unknown `v` is Malformed; known `v` with unmet `minAppVersion` is
     * Ignored. A successor is REQUIRED, the successor may not itself be
     * revoked, and control keys may not be revoked through this payload —
     * the signer cannot brick trust into a keyless state.
     */
    fun parseKeyRevocationResult(
        rcJson: String?,
        controlKeys: Map<String, ByteArray> = pinnedControlKeys(),
        highWaterSerial: Long = 0L,
        highWaterHashHex: String? = null,
        appVersion: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): KeyRevocationResult {
        fun malformed(reason: String): KeyRevocationResult =
            KeyRevocationResult.Malformed(reason.take(120))
        if (rcJson.isNullOrBlank()) return KeyRevocationResult.Absent
        if (rcJson.toByteArray(Charsets.UTF_8).size > MAX_KEY_REVOCATION_JSON_BYTES) {
            return malformed("payload exceeds ${MAX_KEY_REVOCATION_JSON_BYTES}B")
        }
        val root = try {
            strictMapper.readTree(rcJson)
        } catch (e: Exception) {
            return malformed(e.message?.take(80) ?: "unparseable")
        }
        if (!root.isObject) return malformed("not an object")
        for (field in root.fieldNames()) {
            if (field !in REVOCATION_TOP_KEYS) {
                return malformed("unknown top-level key '${field.take(32)}'")
            }
        }
        val vNode = root.get("v")
        if (vNode == null || !vNode.isInt || vNode.asInt() != 1) {
            return malformed("unsupported envelope v")
        }
        val serialNode = root.get("serial")
        if (serialNode == null || !serialNode.isIntegralNumber || serialNode.asLong() < 1L) {
            return malformed("bad serial")
        }
        val serial = serialNode.asLong()
        val issuedAt = root.get("issuedAt")?.takeIf { it.isTextual }?.asText()
            ?: return malformed("missing issuedAt")
        val issuedMs = try {
            Instant.parse(issuedAt).toEpochMilli()
        } catch (_: Exception) {
            return malformed("bad issuedAt")
        }
        if (issuedMs > nowMs + MAX_CONTROL_FUTURE_SKEW_MS) {
            return malformed("issuedAt too far in the future")
        }
        val minAppVersion = root.get("minAppVersion")?.let { node ->
            if (!node.isTextual || !APP_VERSION_REGEX.matches(node.asText())) {
                return malformed("bad minAppVersion")
            }
            node.asText()
        }
        val sigHeader = root.get("signature")?.takeIf { it.isTextual }?.asText()
            ?: return malformed("missing signature")
        val parsed = PluginCrypto.parseSignatureHeader(sigHeader)
            ?: return malformed("bad signature shape")
        if (!isControlSigner(parsed.keyId, controlKeys)) {
            return malformed("signer is not a control key")
        }
        val obj = root as ObjectNode
        obj.remove("signature")
        val canonical = try {
            JsonCanonicalizer(strictMapper.writeValueAsString(obj)).getEncodedString()
                .toByteArray(Charsets.UTF_8)
        } catch (_: Exception) {
            return malformed("canonicalization failed")
        }
        val signerPub = controlKeys[parsed.keyId] ?: return malformed("unknown control key")
        if (!PluginCrypto.verify(signerPub, canonical, parsed.signature)) {
            return malformed("bad signature")
        }
        val hashHex = controlHashHex(canonical)
        if (serial < highWaterSerial) return malformed("serial rollback")
        if (serial == highWaterSerial) {
            if (highWaterHashHex == null || !highWaterHashHex.equals(hashHex, ignoreCase = true)) {
                return malformed("serial reuse with different payload")
            }
        }
        if (minAppVersion != null && appVersion != null &&
            EngineCompatibility.compareVersions(appVersion, minAppVersion) < 0
        ) {
            return KeyRevocationResult.Ignored(
                "requires app $minAppVersion (have $appVersion)"
            )
        }
        val revokedNode = root.get("revokedKeyIds")
        if (revokedNode == null || !revokedNode.isArray ||
            revokedNode.size() == 0 || revokedNode.size() > MAX_REVOKED_KEY_IDS
        ) {
            return malformed("bad revokedKeyIds")
        }
        val revoked = mutableListOf<String>()
        for (node in revokedNode) {
            val kid = node.takeIf { it.isTextual }?.asText()
                ?.takeIf { REVOCATION_KEY_ID_REGEX.matches(it) }
                ?: return malformed("bad revokedKeyIds entry")
            if (kid in revoked) return malformed("duplicate revokedKeyIds entry")
            // Capability separation, not raw map membership (same defence as
            // isControlSigner): a manifest key mis-filed in [controlKeys]
            // (e.g. official-1 in a union map) must stay revocable — that is
            // the primary revocation target.
            if (isControlSigner(kid, controlKeys)) return malformed("cannot revoke a control key")
            revoked += kid
        }
        val successor = root.get("successor")
            ?: return malformed("successor required")
        if (!successor.isObject) return malformed("successor must be an object")
        for (field in successor.fieldNames()) {
            if (field !in setOf("keyId", "publicKeyB64")) {
                return malformed("unknown successor key '${field.take(32)}'")
            }
        }
        val successorId = successor.get("keyId")?.takeIf { it.isTextual }?.asText()
            ?.takeIf { REVOCATION_KEY_ID_REGEX.matches(it) }
            ?: return malformed("bad successor keyId")
        if (successorId in revoked) return malformed("successor is itself revoked")
        if (isControlSigner(successorId, controlKeys)) {
            return malformed("successor must not be a control key")
        }
        val successorPubB64 = successor.get("publicKeyB64")?.takeIf { it.isTextual }?.asText()
            ?: return malformed("missing successor publicKeyB64")
        val successorPub = try {
            Base64.getDecoder().decode(successorPubB64)
        } catch (_: Exception) {
            return malformed("bad successor publicKeyB64")
        }
        if (successorPub.size != PluginCrypto.RAW_PUBLIC_KEY_BYTES) {
            return malformed("bad successor public key length")
        }
        return KeyRevocationResult.Valid(
            KeyRevocation(
                serial = serial,
                issuedAt = issuedAt,
                minAppVersion = minAppVersion,
                revokedKeyIds = revoked,
                successorKeyId = successorId,
                successorPublicKey = successorPub,
                signedByKeyId = parsed.keyId,
                canonicalHashHex = hashHex
            )
        )
    }

    /**
     * Applies a verified revocation to a MANIFEST trust set: revoked ids are
     * removed and the successor installed. The result is never empty — the
     * successor requirement makes the last-key case unrepresentable — and
     * the `require` keeps that invariant loud if a future caller constructs
     * a [KeyRevocation] by hand.
     */
    fun applyKeyRevocation(
        trustedKeys: Map<String, ByteArray>,
        revocation: KeyRevocation
    ): Map<String, ByteArray> {
        val result = trustedKeys.filterKeys { it !in revocation.revokedKeyIds }.toMutableMap()
        result[revocation.successorKeyId] = revocation.successorPublicKey
        require(result.isNotEmpty()) { "key revocation would leave no manifest trust key" }
        return result
    }

    /**
     * Production compatibility surface: every theme/API engine at contract v1,
     * (SCRIPT removed at the 10.0.0 cutover — script manifests decline
     * INCOMPATIBLE at the compat gate on this build)
     * and WASM at wasmApi 1 (Train A slice 2: Chicory runtime per the Phase 0
     * decision record; the API 26/R8 gates for the 9.9.0 tag are recorded there).
     */
    fun productionCapabilities(appVersion: String): HostCapabilities = HostCapabilities(
        appVersion = appVersion,
        supportedEngines = mapOf(
            SourceEngine.MADARA to 1..1,
            SourceEngine.MANGAREADER to 1..1,
            SourceEngine.ASTRO to 1..1,
            SourceEngine.API to 1..1,
            SourceEngine.WASM to 1..1
        ),
        supportedBridgeApi = 1,
        supportedWasmApi = 1
    )
}
