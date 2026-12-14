package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.source.plugins.PluginKillSwitch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C-10: kill-switch parsing matches the manifest parser's discipline — byte
 * cap before parsing, strict duplicate rejection, revocation-list cap.
 * Transport is dashboard-credential-gated RC, so this is robustness (a
 * bloated payload degrades every sync), not remote exploit defense.
 */
class PluginKillSwitchTest {

    @Test
    fun validPolicyParses() {
        val policy = PluginKillSwitch.parse(
            """{"revoked":[{"id":"badsrc","version":2}],"disabledEngines":["madara"],"disableAllCustoms":true}"""
        )
        assertEquals(1, policy.revoked.size)
        assertEquals("badsrc", policy.revoked[0].id)
        assertEquals(2, policy.revoked[0].version)
        assertTrue(policy.disabledEngines.isNotEmpty())
        assertTrue(policy.disableAllCustoms)
    }

    @Test
    fun blankIsEmptyPolicy() {
        assertEquals(PluginKillSwitch.Policy.EMPTY, PluginKillSwitch.parse(null))
        assertEquals(PluginKillSwitch.Policy.EMPTY, PluginKillSwitch.parse("  "))
    }

    @Test
    fun oversizePayloadFailsClosedToEmpty() {
        assertEquals(
            PluginKillSwitch.Policy.EMPTY,
            PluginKillSwitch.parse("x".repeat(PluginKillSwitch.MAX_KILLSWITCH_JSON_BYTES + 1))
        )
    }

    @Test
    fun duplicateKeysFailClosedToEmpty() {
        assertEquals(
            PluginKillSwitch.Policy.EMPTY,
            PluginKillSwitch.parse("""{"revoked":[],"revoked":[]}""")
        )
    }

    @Test
    fun overCapRevocationListIsMalformedNotValid() {
        // M-3/D-4: >256 revocations must fail closed as Malformed (the sweep
        // aborts), never degrade to Valid(EMPTY) while engine kills apply.
        // The lenient parse() wrapper still collapses to EMPTY by contract.
        val many = (1..(PluginKillSwitch.MAX_REVOCATIONS + 1))
            .joinToString(",") { """{"id":"s$it"}""" }
        val json = """{"revoked":[$many]}"""
        assertTrue(
            PluginKillSwitch.parseResult(json) is PluginKillSwitch.ParseResult.Malformed
        )
        assertEquals(PluginKillSwitch.Policy.EMPTY, PluginKillSwitch.parse(json))
    }

    @Test
    fun invalidRevocationEntryIsMalformedNotSkipped() {
        // M-3/D-4: an entry with an invalid id used to be silently dropped,
        // so a typo'd revocation no-opped while the sweep proceeded. The
        // strict decision path now refuses the whole policy.
        val json = """{"revoked":[{"id":"BAD ID"},{"id":"good","version":3}]}"""
        assertTrue(
            PluginKillSwitch.parseResult(json) is PluginKillSwitch.ParseResult.Malformed
        )
        assertEquals(PluginKillSwitch.Policy.EMPTY, PluginKillSwitch.parse(json))
    }

    @Test
    fun wrongTypedAndUnknownEntriesAreMalformed() {
        // Wrong-typed revocation entry (not an object), numeric id, textual
        // or zero version (zero used to widen to "revoke all versions").
        assertTrue(
            PluginKillSwitch.parseResult("""{"revoked":["badsrc"]}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
        assertTrue(
            PluginKillSwitch.parseResult("""{"revoked":[{"id":7}]}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
        assertTrue(
            PluginKillSwitch.parseResult("""{"revoked":[{"id":"ok","version":"3"}]}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
        assertTrue(
            PluginKillSwitch.parseResult("""{"revoked":[{"id":"ok","version":0}]}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
        // Non-array revoked / disabledEngines.
        assertTrue(
            PluginKillSwitch.parseResult("""{"revoked":{"id":"x"}}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
        assertTrue(
            PluginKillSwitch.parseResult("""{"disabledEngines":"madara"}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
        // Unknown engine name and non-textual engine entry.
        assertTrue(
            PluginKillSwitch.parseResult("""{"disabledEngines":["nope"]}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
        assertTrue(
            PluginKillSwitch.parseResult("""{"disabledEngines":[7]}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
        // Non-boolean panic-button flag.
        assertTrue(
            PluginKillSwitch.parseResult("""{"disableAllCustoms":"yes"}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
    }

    @Test
    fun unknownTopLevelKeyIsMalformedNotValid() {
        // 2026-12-15: a typo'd operator key ("revokde") used to parse as a
        // valid empty policy — the intended revocation silently no-opped
        // while the sweep proceeded. Assert on parseResult (the decision
        // path), never only on the collapsing parse().
        assertTrue(
            PluginKillSwitch.parseResult("""{"revokde":[{"id":"badsrc"}]}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
        // Unknown keys are Malformed even alongside valid known keys —
        // the whole policy is refused, never partially applied.
        assertTrue(
            PluginKillSwitch.parseResult("""{"revoked":[{"id":"badsrc"}],"bogus":true}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
        // Key matching is exact and case-sensitive.
        assertTrue(
            PluginKillSwitch.parseResult("""{"Revoked":[]}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
        assertTrue(
            PluginKillSwitch.parseResult("""{"v":1}""")
                is PluginKillSwitch.ParseResult.Malformed
        )
    }

    @Test
    fun eachKnownTopLevelKeyStillParses() {
        // revoked alone.
        val revokedOnly = PluginKillSwitch.parseResult("""{"revoked":[{"id":"badsrc","version":2}]}""")
        assertTrue(revokedOnly is PluginKillSwitch.ParseResult.Valid)
        assertEquals(2, (revokedOnly as PluginKillSwitch.ParseResult.Valid).policy.revoked[0].version)
        // disabledEngines alone.
        val enginesOnly = PluginKillSwitch.parseResult("""{"disabledEngines":["madara"]}""")
        assertTrue(enginesOnly is PluginKillSwitch.ParseResult.Valid)
        assertTrue((enginesOnly as PluginKillSwitch.ParseResult.Valid).policy.disabledEngines.isNotEmpty())
        // disableAllCustoms alone.
        val customsOnly = PluginKillSwitch.parseResult("""{"disableAllCustoms":true}""")
        assertTrue(customsOnly is PluginKillSwitch.ParseResult.Valid)
        assertTrue((customsOnly as PluginKillSwitch.ParseResult.Valid).policy.disableAllCustoms)
        // All three known keys together (the runbook publish shape).
        val all = PluginKillSwitch.parseResult(
            """{"revoked":[{"id":"badsrc"}],"disabledEngines":["wasm"],"disableAllCustoms":false}"""
        )
        assertTrue(all is PluginKillSwitch.ParseResult.Valid)
        // An empty object carries no unknown keys: still Valid(EMPTY),
        // distinct from an absent payload.
        val emptyObject = PluginKillSwitch.parseResult("""{}""")
        assertTrue(emptyObject is PluginKillSwitch.ParseResult.Valid)
        assertEquals(
            PluginKillSwitch.Policy.EMPTY,
            (emptyObject as PluginKillSwitch.ParseResult.Valid).policy
        )
    }

    @Test
    fun missingPayloadStillAbsentOnStrictPath() {
        // The Absent/Malformed distinction is unchanged by the top-level
        // key check: no payload at all is still Absent, never Malformed.
        assertTrue(PluginKillSwitch.parseResult(null) is PluginKillSwitch.ParseResult.Absent)
        assertTrue(PluginKillSwitch.parseResult("  ") is PluginKillSwitch.ParseResult.Absent)
        assertTrue(PluginKillSwitch.parseResult("") is PluginKillSwitch.ParseResult.Absent)
    }

    @Test
    fun oversizePayloadIsMalformedOnStrictPath() {
        // Byte-cap path was already Malformed; pin it on parseResult (the
        // decision path), not only via the collapsing parse() above.
        assertTrue(
            PluginKillSwitch.parseResult(
                "x".repeat(PluginKillSwitch.MAX_KILLSWITCH_JSON_BYTES + 1)
            ) is PluginKillSwitch.ParseResult.Malformed
        )
    }
}
