package com.exapps.mangaworld.core.source.plugins

import com.fasterxml.jackson.databind.ObjectMapper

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
 * Pure JVM-safe.
 */
object PluginKillSwitch {

    /** Remote Config transport key. */
    const val RC_KEY = "plugin_kill_switch"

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
            // M-3/D-4: structural errors fail CLOSED as Malformed, mirroring
            // the byte-cap path. A present-but-oversized / wrong-typed /
            // partially-invalid policy must never degrade into a Valid
            // partial policy (zero revocations with engine kills still
            // applying was the fail-open shape this replaces).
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
            ParseResult.Valid(
                Policy(revoked = revoked, disabledEngines = engines, disableAllCustoms = customs)
            )
        }.getOrElse { e -> ParseResult.Malformed(e.message?.take(80) ?: e.javaClass.simpleName) }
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
