package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.scriptshared.ScriptBridgeException
import com.exapps.mangaworld.core.source.scriptshared.ScriptException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException

/**
 * JNI upcall surface for the WAMR shim (`wasm_jni.cpp`): the native
 * `mw_*` callbacks copy guest-string bytes and call these static methods
 * with the per-call session handle. All policy stays here (and in
 * [WasmBridgeSession]): strict UTF-8 decoding, quota charges, header
 * rules and freeze §1.4 error-code recording — identical to the semantics
 * the retired Chicory host handles implemented inline in `WasmRunner`.
 *
 * Return contract with the shim:
 * - byte-returning imports: bytes on success, `null` on refusal (the shim
 *   then reads [lastErrorCode] and returns the error sentinel);
 * - int-returning imports (`mw_parse`/`mw_log`): handle/0 on success,
 *   `-code` on refusal.
 *
 * [CancellationException] from a fetch racing guest termination is
 * recorded as quota and reported as a refusal: the native termination
 * unwinds the guest right after, so the recorded code never reaches a
 * DTO surface. It must not escape across JNI.
 *
 * Session identity: an opaque monotonic id in a concurrent map
 * (register/unregister bracket every guest call). Handles are only ever
 * presented by the shim on the guest thread that owns the session.
 */
object WasmBridgeDispatch {

    private val sessions = ConcurrentHashMap<Long, WasmBridgeSession>()
    private val nextId = AtomicLong(1)

    fun register(session: WasmBridgeSession): Long {
        val id = nextId.getAndIncrement()
        sessions[id] = session
        return id
    }

    /**
     * Allocates a fresh session/termination token WITHOUT registering
     * (FE-04): `WasmRunner` allocates before dispatch so its watchdog can
     * name exactly one call; the engine then [register]s the session
     * under this token. Tokens come from the one global sequence, so
     * concurrent runners/engines can never collide in this registry or
     * in the shim's live-instance map.
     */
    fun allocateToken(): Long = nextId.getAndIncrement()

    /** Registers [session] under a pre-allocated [token] (see [allocateToken]). */
    fun register(session: WasmBridgeSession, token: Long): Long {
        sessions[token] = session
        return token
    }

    fun unregister(handle: Long) {
        sessions.remove(handle)
    }

    @JvmStatic
    fun lastErrorCode(handle: Long): Int = sessions[handle]?.lastImportErrorCode ?: 0

    @JvmStatic
    fun recordError(handle: Long, code: Int) {
        sessions[handle]?.recordImportError(code)
    }

    @JvmStatic
    fun mwFetch(
        handle: Long,
        method: ByteArray,
        url: ByteArray,
        body: ByteArray,
        headersJson: ByteArray
    ): ByteArray? {
        val session = sessions[handle] ?: return null
        return dispatch(session) {
            val methodText = decodeGuestUtf8(method)
                ?: throw ScriptBridgeException("guest string is not valid UTF-8")
            val urlText = decodeGuestUtf8(url)
                ?: throw ScriptBridgeException("guest string is not valid UTF-8")
            val headersText = decodeGuestUtf8(headersJson)
                ?: throw ScriptBridgeException("guest string is not valid UTF-8")
            val headers = session.parseHeadersJson(headersText)
            session.fetch(methodText, urlText, body, headers)
        }
    }

    @JvmStatic
    fun mwParse(handle: Long, html: ByteArray, base: ByteArray?): Int {
        val session = sessions[handle] ?: return -WasmContract.MW_ERR_BRIDGE
        return dispatchInt(session) {
            val htmlText = decodeGuestUtf8(html)
                ?: throw ScriptBridgeException("guest string is not valid UTF-8")
            // Null base = guest passed length 0 (freeze §1.3 default rule).
            val baseText = base?.let {
                decodeGuestUtf8(it)
                    ?: throw ScriptBridgeException("guest string is not valid UTF-8")
            }
            session.parse(htmlText, baseText).toLong()
        }
    }

    @JvmStatic
    fun mwSelectText(handle: Long, docHandle: Int, selector: ByteArray): ByteArray? =
        selectBytes(handle, docHandle, selector) { session, doc, sel ->
            session.encodeStringArray(session.selectText(doc, sel))
        }

    @JvmStatic
    fun mwSelectAttr(handle: Long, docHandle: Int, selector: ByteArray, attr: ByteArray): ByteArray? =
        selectBytes(handle, docHandle, selector, attr) { session, doc, sel, at ->
            session.encodeStringArray(session.selectAttr(doc, sel, at))
        }

    @JvmStatic
    fun mwSelectHtml(handle: Long, docHandle: Int, selector: ByteArray): ByteArray? =
        selectBytes(handle, docHandle, selector) { session, doc, sel ->
            session.encodeStringArray(session.selectHtml(doc, sel))
        }

    @JvmStatic
    fun mwResolveUrl(handle: Long, docHandle: Int, href: ByteArray): ByteArray? {
        val session = sessions[handle] ?: return null
        return dispatch(session) {
            val hrefText = decodeGuestUtf8(href)
                ?: throw ScriptBridgeException("guest string is not valid UTF-8")
            session.resolveUrl(docHandle, hrefText).toByteArray(Charsets.UTF_8)
        }
    }

    @JvmStatic
    fun mwLog(handle: Long, level: ByteArray?, msg: ByteArray): Int {
        val session = sessions[handle] ?: return -WasmContract.MW_ERR_BRIDGE
        return dispatchInt(session) {
            val levelText = level?.let {
                decodeGuestUtf8(it)
                    ?: throw ScriptBridgeException("guest string is not valid UTF-8")
            }
            val msgText = decodeGuestUtf8(msg)
                ?: throw ScriptBridgeException("guest string is not valid UTF-8")
            session.log(levelText, msgText)
            0L
        }
    }

    // ─── Plumbing ────────────────────────────────────────────────────────────

    private fun selectBytes(
        handle: Long,
        docHandle: Int,
        selector: ByteArray,
        block: (WasmBridgeSession, Int, String) -> String
    ): ByteArray? {
        val session = sessions[handle] ?: return null
        return dispatch(session) {
            val sel = decodeGuestUtf8(selector)
                ?: throw ScriptBridgeException("guest string is not valid UTF-8")
            block(session, docHandle, sel).toByteArray(Charsets.UTF_8)
        }
    }

    private fun selectBytes(
        handle: Long,
        docHandle: Int,
        selector: ByteArray,
        attr: ByteArray,
        block: (WasmBridgeSession, Int, String, String) -> String
    ): ByteArray? {
        val session = sessions[handle] ?: return null
        return dispatch(session) {
            val sel = decodeGuestUtf8(selector)
                ?: throw ScriptBridgeException("guest string is not valid UTF-8")
            val at = decodeGuestUtf8(attr)
                ?: throw ScriptBridgeException("guest string is not valid UTF-8")
            block(session, docHandle, sel, at).toByteArray(Charsets.UTF_8)
        }
    }

    private fun dispatch(session: WasmBridgeSession, block: () -> ByteArray): ByteArray? =
        try {
            block()
        } catch (e: CancellationException) {
            session.recordImportError(WasmContract.MW_ERR_QUOTA)
            null
        } catch (e: ScriptException) {
            session.recordImportError(WasmContract.codeForException(e))
            null
        } catch (e: Exception) {
            session.recordImportError(WasmContract.MW_ERR_BRIDGE)
            null
        }

    private fun dispatchInt(session: WasmBridgeSession, block: () -> Long): Int =
        try {
            block().toInt()
        } catch (e: CancellationException) {
            session.recordImportError(WasmContract.MW_ERR_QUOTA)
            -WasmContract.MW_ERR_QUOTA
        } catch (e: ScriptException) {
            val code = WasmContract.codeForException(e)
            session.recordImportError(code)
            -code
        } catch (e: Exception) {
            session.recordImportError(WasmContract.MW_ERR_BRIDGE)
            -WasmContract.MW_ERR_BRIDGE
        }
}

/** Strict UTF-8 decode for guest strings; null on malformed input. */
internal fun decodeGuestUtf8(bytes: ByteArray): String? = try {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
} catch (e: CharacterCodingException) {
    null
}
