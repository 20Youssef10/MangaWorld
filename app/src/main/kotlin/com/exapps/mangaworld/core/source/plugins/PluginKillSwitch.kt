package com.exapps.mangaworld.core.source.plugins

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.erdtman.jcs.JsonCanonicalizer
import java.time.Instant

/**
 * Phase 2B kill-switches (plan §8.11): per-`(id, version)` revocation,
 * engine-level cutoff, and the Lab panic button (`disableAllCustoms`).
 *
 * Transport is Remote Config (`plugin_kill_switch` JSON) — revocation is a
 * fail-closed (disabling) direction, so an authenticated-dashboard transport is
 * sufficient; installation/updates still require signatures either way.
 *
 * Scope discipline (2B): revocation applies to REMOTE/OVERRIDE payloads only
 * (records in the plugin index). The former Remote Config
 * `source_<id>_enabled` per-source kill-switch was removed in the 10.0.0
 * cutover and no RC per-source switch remains; a payload with no index
 * record can only be disabled by an app release.
 *
 * Fail-closed top level (2026-12-15): the only recognised top-level keys are
 * `revoked`, `disabledEngines` and `disableAllCustoms` — exactly the fields
 * [Policy] consumes. Any other top-level key (including a typo such as
 * `revokde`, which used to parse as a valid empty policy) is [ParseResult.Malformed]:
 * the sweep aborts and approvals hold, the same handling as every other
 * structural error. Coordination requirement: a new top-level key must NOT
 * be published publisher-side until app support for it has shipped (and the
 * fleet has adopted it). Publishing early is safe in the fail-closed
 * direction — new builds abort sweeps rather than silently ignoring the key,
 * old builds ignore it — but it buys no containment until the supporting
 * build is the floor. Nested unknown fields are out of scope: this parser
 * reads named fields only below the top level, as before.
 *
 * Signed envelope (FE-06, Wave-1F): the NEW Remote Config key
 * `plugin_kill_switch_signed` carries
 * `{v,serial,issuedAt,minAppVersion?,policy,signature}` where `policy` is
 * exactly the legacy shape above and canonical bytes are JCS minus
 * `signature` (the manifest pattern). Only CONTROL keys may sign it
 * (`PluginTrust.isControlSigner` — `official-2` in production); a manifest
 * key (`official-1`) signing it is rejected. The legacy key is NEVER
 * reshaped: old builds would read an envelope as a valid empty policy
 * (fail-open) and top-level-closed builds would abort (see the
 * coordination note above). Dual-read resolution ([resolveResult]):
 * signed-present-and-valid supersedes legacy; signed-present-and-invalid
 * is Malformed (fail closed, no silent legacy fallback); signed-absent
 * reads legacy unchanged; signed-ignored (known `v`, unmet
 * `minAppVersion`) applies NO policy from either key — the publisher's
 * floor gate, not an unsigned copy, is the enforcement story for such
 * builds. Serials are monotonic with a persisted high-water mark
 * (serial + canonical hash): rollback and same-serial/different-hash
 * replays are Malformed, same-serial/same-hash is idempotent Valid.
 *
 * Pure JVM-safe.
 */
object PluginKillSwitch {

    /** Remote Config transport key (legacy unsigned policy — never reshape; see class KDoc). */
    const val RC_KEY = "plugin_kill_switch"

    /** Remote Config transport key for the control-signed envelope (Wave-1F). */
    const val RC_SIGNED_KEY = "plugin_kill_switch_signed"

    data class Revocation(val id: String, val version: Int? = null)

    data class Policy(
        val revoked: List<Revocation> = emptyList(),
        val disabledEngines: Set<SourceEngine> = emptySet(),
        val disableAllCustoms: Boolean = false
    ) {
        companion object {
            val EMPTY = Policy()
        }
    }

    private val mapper = ObjectMapper()
        .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)

    /** C-10 bound: revocation lists are small; unbounded lists cost a Room read per entry per sync. */
    const val MAX_KILLSWITCH_JSON_BYTES = 64 * 1024
    const val MAX_REVOCATIONS = 256
    private val ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")

    /**
     * The exact top-level keys this parser consumes (mirrors the [Policy]
     * fields above). Anything else at the top level is Malformed — see the
     * class KDoc for the publisher/app coordination requirement.
     */
    private val ALLOWED_TOP_LEVEL_KEYS = setOf("revoked", "disabledEngines", "disableAllCustoms")

    /**
     * Parse outcome, and the difference that matters (v9.2.5, audit B11).
     *
     * "No kill-switch configured" and "kill-switch present but unreadable" are
     * NOT the same thing: both used to collapse to [Policy.EMPTY], so a
     * corrupted or hostile RC payload silently disabled every revocation and
     * engine kill while looking identical to "nothing configured". Callers must
     * refuse to act on [Malformed].
     */
    sealed interface ParseResult {
        data object Absent : ParseResult
        data class Valid(val policy: Policy) : ParseResult
        data class Malformed(val reason: String) : ParseResult
    }

    /**
     * Strict parse for decision points. Absent → no policy; anything present
     * but unreadable → [ParseResult.Malformed] so callers fail closed instead of
     * silently acting as if no kill-switch existed.
     */
    fun parseResult(rcJson: String?): ParseResult {
        if (rcJson.isNullOrBlank()) return ParseResult.Absent
        if (rcJson.toByteArray(Charsets.UTF_8).size > MAX_KILLSWITCH_JSON_BYTES) {
            return ParseResult.Malformed("payload exceeds ${MAX_KILLSWITCH_JSON_BYTES}B")
        }
        return runCatching {
            val root = mapper.readTree(rcJson)
            if (!root.isObject) return ParseResult.Malformed("not an object")
            // Unknown top-level keys fail CLOSED (2026-12-15): a typo'd
            // operator key must not parse as a valid (empty) policy while
            // the intended revocation silently no-ops. The reason carries a
            // bounded slice of the offending name only.
            for (field in root.fieldNames()) {
                if (field !in ALLOWED_TOP_LEVEL_KEYS) {
                    return ParseResult.Malformed("unknown top-level key '${field.take(32)}'")
                }
            }
            parsePolicyObject(root)
        }.getOrElse { e -> ParseResult.Malformed(e.message?.take(80) ?: e.javaClass.simpleName) }
    }

    /**
     * Parses one policy object (the legacy top level, or the signed
     * envelope's nested `policy` — identical closed shape). Structural
     * errors fail CLOSED as Malformed (M-3/D-4): a present-but-oversized /
     * wrong-typed / partially-invalid policy must never degrade into a
     * Valid partial policy.
     */
    private fun parsePolicyObject(root: JsonNode): ParseResult {
            for (field in root.fieldNames()) {
                if (field !in ALLOWED_TOP_LEVEL_KEYS) {
                    return ParseResult.Malformed("unknown top-level key '${field.take(32)}'")
                }
            }
            val revoked = mutableListOf<Revocation>()
            val revokedNode = root.get("revoked")
            if (revokedNode != null) {
                if (!revokedNode.isArray) {
                    return ParseResult.Malformed("revoked must be an array")
                }
                if (revokedNode.size() > MAX_REVOCATIONS) {
                    return ParseResult.Malformed(
                        "revoked exceeds $MAX_REVOCATIONS entries"
                    )
                }
                for (node in revokedNode) {
                    if (!node.isObject) {
                        return ParseResult.Malformed("revoked entry must be an object")
                    }
                    val id = node.get("id")?.takeIf { it.isTextual }?.asText()
                        ?.takeIf { ID_REGEX.matches(it) }
                        ?: return ParseResult.Malformed("revoked entry has invalid id")
                    val versionNode = node.get("version")
                    val version = if (versionNode == null) {
                        null
                    } else if (versionNode.isInt && versionNode.asInt() >= 1) {
                        versionNode.asInt()
                    } else {
                        return ParseResult.Malformed("revoked entry has invalid version")
                    }
                    revoked += Revocation(id, version)
                }
            }
            val engines = mutableSetOf<SourceEngine>()
            val enginesNode = root.get("disabledEngines")
            if (enginesNode != null) {
                if (!enginesNode.isArray) {
                    return ParseResult.Malformed("disabledEngines must be an array")
                }
                for (node in enginesNode) {
                    val name = node.takeIf { it.isTextual }?.asText()
                        ?: return ParseResult.Malformed("disabledEngines entry must be text")
                    val engine = SourceEngine.fromSerialName(name.lowercase())
                        ?: return ParseResult.Malformed("unknown engine '$name'")
                    engines += engine
                }
            }
            val customsNode = root.get("disableAllCustoms")
            val customs = if (customsNode == null) {
                false
            } else if (customsNode.isBoolean) {
                customsNode.asBoolean()
            } else {
                return ParseResult.Malformed("disableAllCustoms must be a boolean")
            }
            return ParseResult.Valid(
                Policy(revoked = revoked, disabledEngines = engines, disableAllCustoms = customs)
            )
    }

    // ─── Signed envelope (FE-06, Wave-1F) ────────────────────────────────────

    /** A verified signed envelope. [canonicalHashHex] fingerprints the JCS-minus-signature bytes for the persisted high-water mark. */
    data class SignedEnvelope(
        val serial: Long,
        val issuedAt: String,
        val minAppVersion: String?,
        val policy: Policy,
        val signedByKeyId: String,
        val canonicalHashHex: String
    )

    sealed interface SignedParseResult {
        data object Absent : SignedParseResult
        data class Valid(val envelope: SignedEnvelope) : SignedParseResult

        /** Known `v`, correctly signed, but `minAppVersion` is above this build: ignore (telemetry), do NOT advance the high-water mark. */
        data class Ignored(val reason: String) : SignedParseResult

        /** Present but unusable (bad/unsigned/wrong-capability signature, unknown `v`, serial rollback/reuse): fail closed. */
        data class Malformed(val reason: String) : SignedParseResult
    }

    /** Dual-read resolution outcome (signed key + legacy key). */
    sealed interface ResolveResult {
        data object Absent : ResolveResult

        /** [signed] is non-null when the policy came from the signed envelope (caller persists its serial+hash). */
        data class Valid(val policy: Policy, val signed: SignedEnvelope? = null) : ResolveResult

        /** Signed envelope present, known `v`, unmet `minAppVersion`: NO policy applies (see class KDoc). */
        data class Ignored(val reason: String) : ResolveResult

        data class Malformed(val reason: String) : ResolveResult
    }

    private val ENVELOPE_TOP_KEYS = setOf("v", "serial", "issuedAt", "minAppVersion", "policy", "signature")
    private val APP_VERSION_REGEX = Regex("^\\d+\\.\\d+\\.\\d+$")

    /**
     * Strict parse + verify of a signed kill-switch envelope. See class
     * KDoc for the full contract; mirrors [PluginTrust.parseKeyRevocationResult]
     * serial/capability discipline.
     */
    fun parseSignedResult(
        rcJson: String?,
        controlKeys: Map<String, ByteArray> = PluginTrust.pinnedControlKeys(),
        highWaterSerial: Long = 0L,
        highWaterHashHex: String? = null,
        appVersion: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): SignedParseResult {
        fun malformed(reason: String): SignedParseResult =
            SignedParseResult.Malformed(reason.take(120))
        if (rcJson.isNullOrBlank()) return SignedParseResult.Absent
        if (rcJson.toByteArray(Charsets.UTF_8).size > MAX_KILLSWITCH_JSON_BYTES) {
            return malformed("payload exceeds ${MAX_KILLSWITCH_JSON_BYTES}B")
        }
        val root = try {
            mapper.readTree(rcJson)
        } catch (e: Exception) {
            return malformed(e.message?.take(80) ?: "unparseable")
        }
        if (!root.isObject) return malformed("not an object")
        for (field in root.fieldNames()) {
            if (field !in ENVELOPE_TOP_KEYS) {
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
        if (issuedMs > nowMs + PluginTrust.MAX_CONTROL_FUTURE_SKEW_MS) {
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
        if (!PluginTrust.isControlSigner(parsed.keyId, controlKeys)) {
            return malformed("signer is not a control key")
        }
        val policyNode = root.get("policy") ?: return malformed("missing policy")
        if (!policyNode.isObject) return malformed("policy must be an object")
        val obj = root as ObjectNode
        obj.remove("signature")
        val canonical = try {
            JsonCanonicalizer(mapper.writeValueAsString(obj)).getEncodedString()
                .toByteArray(Charsets.UTF_8)
        } catch (_: Exception) {
            return malformed("canonicalization failed")
        }
        val signerPub = controlKeys[parsed.keyId] ?: return malformed("unknown control key")
        if (!PluginCrypto.verify(signerPub, canonical, parsed.signature)) {
            return malformed("bad signature")
        }
        val hashHex = PluginTrust.controlHashHex(canonical)
        if (serial < highWaterSerial) return malformed("serial rollback")
        if (serial == highWaterSerial) {
            if (highWaterHashHex == null || !highWaterHashHex.equals(hashHex, ignoreCase = true)) {
                return malformed("serial reuse with different payload")
            }
        }
        if (minAppVersion != null && appVersion != null &&
            EngineCompatibility.compareVersions(appVersion, minAppVersion) < 0
        ) {
            return SignedParseResult.Ignored("requires app $minAppVersion (have $appVersion)")
        }
        val policy = when (val p = parsePolicyObject(policyNode)) {
            is ParseResult.Valid -> p.policy
            is ParseResult.Malformed -> return malformed(p.reason)
            ParseResult.Absent -> return malformed("policy absent")
        }
        return SignedParseResult.Valid(
            SignedEnvelope(serial, issuedAt, minAppVersion, policy, parsed.keyId, hashHex)
        )
    }

    /**
     * Dual-read resolution: signed-present-valid supersedes legacy,
     * signed-present-invalid is Malformed (fail closed — never silently
     * downgrade to the unsigned key), signed-absent reads legacy exactly
     * as [parseResult] always has.
     */
    fun resolveResult(
        legacyJson: String?,
        signedJson: String?,
        controlKeys: Map<String, ByteArray> = PluginTrust.pinnedControlKeys(),
        highWaterSerial: Long = 0L,
        highWaterHashHex: String? = null,
        appVersion: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): ResolveResult {
        return when (val signed = parseSignedResult(
            signedJson, controlKeys, highWaterSerial, highWaterHashHex, appVersion, nowMs
        )) {
            SignedParseResult.Absent -> when (val legacy = parseResult(legacyJson)) {
                is ParseResult.Valid -> ResolveResult.Valid(legacy.policy)
                ParseResult.Absent -> ResolveResult.Absent
                is ParseResult.Malformed -> ResolveResult.Malformed(legacy.reason)
            }
            is SignedParseResult.Valid -> ResolveResult.Valid(signed.envelope.policy, signed.envelope)
            is SignedParseResult.Ignored -> ResolveResult.Ignored(signed.reason)
            is SignedParseResult.Malformed -> ResolveResult.Malformed(signed.reason)
        }
    }

    /**
     * Convenience parse for non-decision call sites (tests, diagnostics):
     * collapses Absent and Malformed to [Policy.EMPTY]. NEVER use it where a
     * revocation must be enforced — use [parseResult].
     */
    fun parse(rcJson: String?): Policy = when (val r = parseResult(rcJson)) {
        is ParseResult.Valid -> r.policy
        ParseResult.Absent -> Policy.EMPTY
        is ParseResult.Malformed -> Policy.EMPTY
    }

    /** True when [id]/[version] is revoked (null version revokes all versions). */
    fun isRevoked(policy: Policy, id: String, version: Int?): Boolean =
        policy.revoked.any { it.id == id && (it.version == null || it.version == version) }
}
