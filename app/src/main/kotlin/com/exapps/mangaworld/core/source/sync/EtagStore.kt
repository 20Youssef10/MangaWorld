package com.exapps.mangaworld.core.source.sync

/**
 * Conditional-poll ETag storage. SharedPreferences in prod, fake in tests.
 * A stored ETag is only a cache validator — never trust, only bandwidth.
 */
interface EtagStore {
    fun get(): String?
    fun set(etag: String?)

    /**
     * v9.1.5 anti-304-lock: ids whose last full sweep ended non-terminal
     * (Failed / RolledBack). While non-empty the sweep skips `If-None-Match`
     * so a 304 can never suppress their retry; recomputed after every full
     * sweep, untouched by 304 short-circuits and aborts. Default no-ops keep
     * existing fakes compiling with unchanged behavior.
     */
    fun getUnresolved(): Set<String> = emptySet()
    fun setUnresolved(ids: Set<String>) = Unit

    /**
     * Wave-1F (FE-05/FE-06) monotonic high-water marks for control-signed
     * payloads: highest accepted serial + canonical hash for the signed
     * kill-switch envelope and for key revocations (separate namespaces).
     * Defaults keep existing test fakes compiling with no persistence
     * (serial 0 = nothing accepted yet; a valid payload re-accepts
     * idempotently each sweep).
     */
    fun getKillSwitchSerial(): Long = 0L
    fun getKillSwitchHash(): String? = null
    fun setKillSwitchHighWater(serial: Long, hash: String) = Unit
    fun getKeyRevocationSerial(): Long = 0L
    fun getKeyRevocationHash(): String? = null
    fun setKeyRevocationHighWater(serial: Long, hash: String) = Unit
}
