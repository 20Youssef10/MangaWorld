package com.exapps.mangaworld.core.source.sync

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PrefsEtagStore @Inject constructor(
    @ApplicationContext context: Context
) : EtagStore {
    private val prefs = context.getSharedPreferences("plugin_sync", Context.MODE_PRIVATE)

    override fun get(): String? = prefs.getString(KEY, null)

    override fun set(etag: String?) {
        prefs.edit().putString(KEY, etag).apply()
    }

    override fun getUnresolved(): Set<String> =
        prefs.getStringSet(UNRESOLVED_KEY, null).orEmpty()

    override fun setUnresolved(ids: Set<String>) {
        prefs.edit().putStringSet(UNRESOLVED_KEY, ids.toSet()).apply()
    }

    override fun getKillSwitchSerial(): Long = prefs.getLong(KILL_SERIAL_KEY, 0L)

    override fun getKillSwitchHash(): String? = prefs.getString(KILL_HASH_KEY, null)

    override fun setKillSwitchHighWater(serial: Long, hash: String) {
        prefs.edit().putLong(KILL_SERIAL_KEY, serial).putString(KILL_HASH_KEY, hash).apply()
    }

    override fun getKeyRevocationSerial(): Long = prefs.getLong(REVOC_SERIAL_KEY, 0L)

    override fun getKeyRevocationHash(): String? = prefs.getString(REVOC_HASH_KEY, null)

    override fun setKeyRevocationHighWater(serial: Long, hash: String) {
        prefs.edit().putLong(REVOC_SERIAL_KEY, serial).putString(REVOC_HASH_KEY, hash).apply()
    }

    companion object {
        private const val KEY = "index_etag"
        private const val UNRESOLVED_KEY = "unresolved_ids"
        private const val KILL_SERIAL_KEY = "kill_switch_signed_serial"
        private const val KILL_HASH_KEY = "kill_switch_signed_hash"
        private const val REVOC_SERIAL_KEY = "key_revocation_serial"
        private const val REVOC_HASH_KEY = "key_revocation_hash"
    }
}
