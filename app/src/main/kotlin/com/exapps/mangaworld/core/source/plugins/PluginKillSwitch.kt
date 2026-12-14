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
