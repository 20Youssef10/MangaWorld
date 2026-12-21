package com.exapps.mangaworld.core.source.sync

import com.exapps.mangaworld.core.source.plugins.PluginKillSwitch

/**
 * Wave-1F dual-read policy resolution extracted from PluginSyncEngine
 * (behaviour-preserving): high-water persistence against [EtagStore].
 */
internal object PluginSyncPolicyResolver {

    /**
     * Wave-1F dual-read kill-switch resolution with high-water
     * persistence: a Valid signed envelope with a NEWER serial persists
     * (serial, hash) before its policy is applied; idempotent replays
     * (same serial+hash) and Ignored envelopes never move the mark.
     */
    fun resolveKillPolicy(
        etags: EtagStore,
        legacyJson: String?,
        signedJson: String?,
        appVersion: String
    ): PluginKillSwitch.ResolveResult {
        val result = PluginKillSwitch.resolveResult(
            legacyJson = legacyJson,
            signedJson = signedJson,
            highWaterSerial = etags.getKillSwitchSerial(),
            highWaterHashHex = etags.getKillSwitchHash(),
            appVersion = appVersion
        )
        if (result is PluginKillSwitch.ResolveResult.Valid) {
            val envelope = result.signed
            if (envelope != null && envelope.serial > etags.getKillSwitchSerial()) {
                etags.setKillSwitchHighWater(envelope.serial, envelope.canonicalHashHex)
            }
        }
        return result
    }

    /** Wave-1F key-revocation resolution with high-water persistence (same discipline as [resolveKillPolicy]). */
    fun resolveKeyRevocation(
        etags: EtagStore,
        log: (String) -> Unit,
        revocationJson: String?,
        appVersion: String
    ): com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult {
        val result = com.exapps.mangaworld.core.source.plugins.PluginTrust.parseKeyRevocationResult(
            rcJson = revocationJson,
            highWaterSerial = etags.getKeyRevocationSerial(),
            highWaterHashHex = etags.getKeyRevocationHash(),
            appVersion = appVersion
        )
        if (result is com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult.Valid &&
            result.revocation.serial > etags.getKeyRevocationSerial()
        ) {
            etags.setKeyRevocationHighWater(
                result.revocation.serial, result.revocation.canonicalHashHex
            )
            log(
                "key revocation accepted: serial=${result.revocation.serial} " +
                    "revoked=${result.revocation.revokedKeyIds.joinToString(",")} " +
                    "successor=${result.revocation.successorKeyId}"
            )
        }
        return result
    }
}
