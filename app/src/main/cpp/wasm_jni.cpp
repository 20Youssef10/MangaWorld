// Train A slice 7: JNI shim between the Kotlin WasmRunner seam and WAMR.
//
// One shared library (libmangaworld_wasm.so) = WAMR fast-interpreter runtime
// + this file. The shim owns NO guest-policy logic: every `mw_*` host import
// copies its guest-string bytes and upcalls the Kotlin WasmBridgeDispatch
// (WasmBridgeSession semantics, quotas and error codes stay Kotlin-side,
// exactly as the retired Chicory path). This file only:
//   - loads/validates a module once per runner (shape gate, freeze §1.2),
//   - instantiates a FRESH guest instance per call with the Q15 page cap,
//   - copies ctx in via the guest's own mw_alloc, invokes mw_invoke,
//     reads the packed (ptr,len) result out (freeze §1.2 packing:
//     bits 0..31 ptr, bits 32..63 len),
//   - allocs host-return buffers through the guest's mw_alloc export
//     (re-entrant call_wasm from inside a host callback — the one WAMR
//     behaviour the API 26 device gate must prove; see decision record),
//   - maps native failures onto WasmNativeException codes (see
//     WamrNativeException in WamrGuestEngine.kt), and
//   - honours wasm_runtime_terminate from a watchdog thread (token map).
//
// Instruction metering (WAMR_BUILD_INSTRUCTION_METERING=1) backs the freeze
// Q2 fuel backstop: the limit is set per exec_env from Kotlin; exceeding it
// traps with an "instruction count" exception, classified FUEL below.

#include <jni.h>

#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <unordered_map>

extern "C" {
#include "wasm_export.h"
#include "wasm.h"  // vendored internal header: WASMFuncType layout for shape checks

// Internal (non-exported) accessor, defined in wasm_runtime_common.c and
// linked into this same library; declared here to avoid pulling the whole
// internal header chain into the shim. Signature mirrors
// core/iwasm/common/wasm_runtime_common.h (function, Wasm_Module_Bytecode=0).
WASMFuncType* wasm_runtime_get_function_type(const void* function,
                                             uint32_t module_type);
}  // extern "C"

namespace {

// Kotlin-side error codes (mirror WasmContract mw_* codes for recordError).
constexpr int32_t kErrBridge = 1;
constexpr int32_t kErrQuota = 3;

// WasmNativeException codes (mirror WamrNativeException in Kotlin).
constexpr int32_t kCodeParse = 1;
constexpr int32_t kCodeIllegalImport = 2;
constexpr int32_t kCodeInitialTooLarge = 3;
constexpr int32_t kCodeNoMemory = 4;
constexpr int32_t kCodeBadAlloc = 5;
constexpr int32_t kCodeBadInvoke = 6;
constexpr int32_t kCodeTrapGeneric = 10;
constexpr int32_t kCodeTrapFuel = 11;
constexpr int32_t kCodeAllocCtx = 12;
constexpr int32_t kCodeNullResult = 13;
constexpr int32_t kCodeResultTooLarge = 14;
constexpr int32_t kCodeResultOutOfBounds = 15;
constexpr int32_t kCodeInstantiateFailed = 16;

JavaVM* g_vm = nullptr;
jclass g_dispatchClass = nullptr;        // WasmBridgeDispatch (global ref)
jclass g_exceptionClass = nullptr;       // WasmNativeException (global ref)
jmethodID g_ctorException = nullptr;     // (I by java/lang/String;)V
jmethodID g_dispatchFetch = nullptr;
jmethodID g_dispatchParse = nullptr;
jmethodID g_dispatchSelectText = nullptr;
jmethodID g_dispatchSelectAttr = nullptr;
jmethodID g_dispatchSelectHtml = nullptr;
jmethodID g_dispatchResolveUrl = nullptr;
jmethodID g_dispatchLog = nullptr;
jmethodID g_dispatchLastErrorCode = nullptr;
jmethodID g_dispatchRecordError = nullptr;

thread_local jlong tls_session_handle = 0;

std::mutex g_terminateMutex;
std::unordered_map<jlong, wasm_module_inst_t> g_liveInstances;

void throwNativeError(JNIEnv* env, int32_t code, const std::string& message) {
    if (g_exceptionClass == nullptr || g_ctorException == nullptr) return;
    jstring jmsg = env->NewStringUTF(message.c_str());
    jthrowable ex = static_cast<jthrowable>(
        env->NewObject(g_exceptionClass, g_ctorException, code, jmsg));
    if (jmsg != nullptr) env->DeleteLocalRef(jmsg);
    if (ex != nullptr) {
        env->Throw(static_cast<jthrowable>(ex));
        env->DeleteLocalRef(ex);
    }
}

bool consumePendingException(JNIEnv* env) {
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return true;
    }
    return false;
}

jbyteArray bytesToJByteArray(JNIEnv* env, const uint8_t* data, uint32_t len) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(len));
    if (arr == nullptr) return nullptr;
    if (len > 0 && data != nullptr) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(len),
                                reinterpret_cast<const jbyte*>(data));
    }
    return arr;
}

void recordError(JNIEnv* env, jlong handle, int32_t code) {
    env->CallStaticVoidMethod(g_dispatchClass, g_dispatchRecordError, handle, code);
    consumePendingException(env);
}

int32_t lastErrorCode(JNIEnv* env, jlong handle) {
    jint code = env->CallStaticIntMethod(g_dispatchClass, g_dispatchLastErrorCode, handle);
    if (consumePendingException(env)) return kErrBridge;
    return code != 0 ? code : kErrBridge;
}

// Copies `len` bytes into guest memory through the guest's own mw_alloc
// export (freeze §1.2: host-returned buffers come from the guest allocator)
// and writes the frozen packed form. Returns false on allocation failure
// (quota sentinel is the caller's job, after recording the error).
bool allocAndCopy(wasm_exec_env_t env, wasm_module_inst_t inst, const uint8_t* data,
                  uint32_t len, uint64_t* outPacked) {
    wasm_function_inst_t alloc =
        wasm_runtime_lookup_function(inst, "mw_alloc");
    if (alloc == nullptr) return false;
    uint32_t argv[1] = {len};
    if (!wasm_runtime_call_wasm(env, alloc, 1, argv)) {
        wasm_runtime_clear_exception(inst);
        return false;
    }
    uint32_t ptr = argv[0];
    if (ptr == 0) return false;
    void* native = wasm_runtime_addr_app_to_native(inst, ptr);
    if (native == nullptr) return false;
    if (len > 0 &&
        wasm_runtime_addr_app_to_native(inst, static_cast<uint64_t>(ptr) + len - 1) == nullptr) {
        return false;
    }
    if (len > 0) std::memcpy(native, data, len);
    *outPacked = (static_cast<uint64_t>(len) << 32) | static_cast<uint64_t>(ptr);
    return true;
}

uint64_t errorSentinel(int32_t code) {
    return static_cast<uint64_t>(static_cast<uint32_t>(code)) << 32;
}

// Shared packed-return path for byte-returning imports: `result` is the
// Kotlin dispatch outcome (nullptr jobject = refusal already recorded).
uint64_t packedFromResult(JNIEnv* env, wasm_exec_env_t exec_env, jlong handle,
                          jbyteArray result) {
    if (result == nullptr) {
        return errorSentinel(lastErrorCode(env, handle));
    }
    jsize len = env->GetArrayLength(result);
    if (len < 0) {
        recordError(env, handle, kErrBridge);
        return errorSentinel(kErrBridge);
    }
    uint8_t* bytes = nullptr;
    if (len > 0) {
        bytes = reinterpret_cast<uint8_t*>(
            env->GetByteArrayElements(result, nullptr));
        if (bytes == nullptr) {
            consumePendingException(env);
            recordError(env, handle, kErrBridge);
            return errorSentinel(kErrBridge);
        }
    }
    wasm_module_inst_t inst = wasm_runtime_get_module_inst(exec_env);
    uint64_t packed = 0;
    bool ok = allocAndCopy(exec_env, inst, bytes, static_cast<uint32_t>(len), &packed);
    if (bytes != nullptr) env->ReleaseByteArrayElements(result, reinterpret_cast<jbyte*>(bytes), JNI_ABORT);
    env->DeleteLocalRef(result);
    if (!ok) {
        // Allocation refusal under the guest cap is a quota error (freeze §1.4).
        recordError(env, handle, kErrQuota);
        return errorSentinel(kErrQuota);
    }
    return packed;
}

const char* exceptionText(wasm_module_inst_t inst) {
    const char* ex = wasm_runtime_get_exception(inst);
    return ex != nullptr ? ex : "wasm trap";
}

}  // namespace

// ─── mw_* host imports (registered for module "mw" at JNI_OnLoad) ───────────
// Signatures use WAMR's checked-pointer form: `*~` = (ptr, len) pair whose
// bounds the runtime checks before the upcall; the callback receives host
// pointers into guest memory. Return codes mirror WasmContract (freeze §1.4).

extern "C" {

static int64_t mw_fetch_cb(wasm_exec_env_t env, char* method, uint32_t method_len,
                           char* url, uint32_t url_len, char* body, uint32_t body_len,
                           char* headers, uint32_t headers_len) {
    JNIEnv* env2 = nullptr;
    if (g_vm == nullptr || g_vm->GetEnv(reinterpret_cast<void**>(&env2), JNI_VERSION_1_6) != JNI_OK ||
        env2 == nullptr) {
        return static_cast<int64_t>(errorSentinel(kErrBridge));
    }
    jbyteArray m = bytesToJByteArray(env2, reinterpret_cast<uint8_t*>(method), method_len);
    jbyteArray u = bytesToJByteArray(env2, reinterpret_cast<uint8_t*>(url), url_len);
    jbyteArray b = bytesToJByteArray(env2, reinterpret_cast<uint8_t*>(body), body_len);
    jbyteArray h = bytesToJByteArray(env2, reinterpret_cast<uint8_t*>(headers), headers_len);
    auto result = static_cast<jbyteArray>(env2->CallStaticObjectMethod(
        g_dispatchClass, g_dispatchFetch, tls_session_handle, m, u, b, h));
    if (m) env2->DeleteLocalRef(m);
    if (u) env2->DeleteLocalRef(u);
    if (b) env2->DeleteLocalRef(b);
    if (h) env2->DeleteLocalRef(h);
    if (consumePendingException(env2)) result = nullptr;
    return static_cast<int64_t>(packedFromResult(env2, env, tls_session_handle, result));
}

static int32_t mw_parse_cb(wasm_exec_env_t env, char* html, uint32_t html_len,
                           char* base, uint32_t base_len) {
    (void)env;
    JNIEnv* env2 = nullptr;
    if (g_vm == nullptr || g_vm->GetEnv(reinterpret_cast<void**>(&env2), JNI_VERSION_1_6) != JNI_OK ||
        env2 == nullptr) {
        return -kErrBridge;
    }
    jbyteArray h = bytesToJByteArray(env2, reinterpret_cast<uint8_t*>(html), html_len);
    jbyteArray b = base_len == 0
        ? nullptr
        : bytesToJByteArray(env2, reinterpret_cast<uint8_t*>(base), base_len);
    jint rc = env2->CallStaticIntMethod(g_dispatchClass, g_dispatchParse,
                                        tls_session_handle, h, b);
    if (h) env2->DeleteLocalRef(h);
    if (b) env2->DeleteLocalRef(b);
    if (consumePendingException(env2)) return -lastErrorCode(env2, tls_session_handle);
    return rc;
}

static int64_t select_common(wasm_exec_env_t env, jmethodID method, int32_t handle,
                             char* sel, uint32_t sel_len, char* attr, uint32_t attr_len,
                             bool hasAttr) {
    JNIEnv* env2 = nullptr;
    if (g_vm == nullptr || g_vm->GetEnv(reinterpret_cast<void**>(&env2), JNI_VERSION_1_6) != JNI_OK ||
        env2 == nullptr) {
        return static_cast<int64_t>(errorSentinel(kErrBridge));
    }
    jbyteArray s = bytesToJByteArray(env2, reinterpret_cast<uint8_t*>(sel), sel_len);
    jbyteArray result = nullptr;
    if (hasAttr) {
        jbyteArray a = bytesToJByteArray(env2, reinterpret_cast<uint8_t*>(attr), attr_len);
        result = static_cast<jbyteArray>(
            env2->CallStaticObjectMethod(g_dispatchClass, method, tls_session_handle,
                                         static_cast<jint>(handle), s, a));
        if (a) env2->DeleteLocalRef(a);
    } else {
        result = static_cast<jbyteArray>(
            env2->CallStaticObjectMethod(g_dispatchClass, method, tls_session_handle,
                                         static_cast<jint>(handle), s));
    }
    if (s) env2->DeleteLocalRef(s);
    if (consumePendingException(env2)) result = nullptr;
    return static_cast<int64_t>(packedFromResult(env2, env, tls_session_handle, result));
}

static int64_t mw_select_text_cb(wasm_exec_env_t env, int32_t handle, char* sel,
                                 uint32_t sel_len) {
    return select_common(env, g_dispatchSelectText, handle, sel, sel_len, nullptr, 0, false);
}

static int64_t mw_select_attr_cb(wasm_exec_env_t env, int32_t handle, char* sel,
                                 uint32_t sel_len, char* attr, uint32_t attr_len) {
    return select_common(env, g_dispatchSelectAttr, handle, sel, sel_len, attr, attr_len, true);
}

static int64_t mw_select_html_cb(wasm_exec_env_t env, int32_t handle, char* sel,
                                 uint32_t sel_len) {
    return select_common(env, g_dispatchSelectHtml, handle, sel, sel_len, nullptr, 0, false);
}

static int64_t mw_resolve_url_cb(wasm_exec_env_t env, int32_t handle, char* href,
                                 uint32_t href_len) {
    return select_common(env, g_dispatchResolveUrl, handle, href, href_len, nullptr, 0, false);
}

static int32_t mw_log_cb(wasm_exec_env_t env, char* level, uint32_t level_len,
                         char* msg, uint32_t msg_len) {
    (void)env;
    JNIEnv* env2 = nullptr;
    if (g_vm == nullptr || g_vm->GetEnv(reinterpret_cast<void**>(&env2), JNI_VERSION_1_6) != JNI_OK ||
        env2 == nullptr) {
        return -kErrBridge;
    }
    jbyteArray l = level_len == 0
        ? nullptr
        : bytesToJByteArray(env2, reinterpret_cast<uint8_t*>(level), level_len);
    jbyteArray m = bytesToJByteArray(env2, reinterpret_cast<uint8_t*>(msg), msg_len);
    jint rc = env2->CallStaticIntMethod(g_dispatchClass, g_dispatchLog,
                                        tls_session_handle, l, m);
    if (l) env2->DeleteLocalRef(l);
    if (m) env2->DeleteLocalRef(m);
    if (consumePendingException(env2)) return -lastErrorCode(env2, tls_session_handle);
    return rc;
}

}  // extern "C"

namespace {

NativeSymbol kMwSymbols[] = {
    {"mw_fetch", reinterpret_cast<void*>(&mw_fetch_cb), "(*~*~*~*~)I", nullptr},
    {"mw_parse", reinterpret_cast<void*>(&mw_parse_cb), "(*~*~)i", nullptr},
    {"mw_select_text", reinterpret_cast<void*>(&mw_select_text_cb), "(i*~)I", nullptr},
    {"mw_select_attr", reinterpret_cast<void*>(&mw_select_attr_cb), "(i*~*~)I", nullptr},
    {"mw_select_html", reinterpret_cast<void*>(&mw_select_html_cb), "(i*~)I", nullptr},
    {"mw_resolve_url", reinterpret_cast<void*>(&mw_resolve_url_cb), "(i*~)I", nullptr},
    {"mw_log", reinterpret_cast<void*>(&mw_log_cb), "(*~*~)i", nullptr},
};

bool funcTypeIs(wasm_function_inst_t func, const uint8_t* expected_params,
                uint32_t param_count, const uint8_t* expected_results,
                uint32_t result_count) {
    // WASMFuncType layout (vendored wasm.h): param_count, result_count,
    // then `types[]` = params followed by results (single-byte codes).
    const WASMFuncType* type =
        wasm_runtime_get_function_type(func, Wasm_Module_Bytecode);
    if (type == nullptr) return false;
    if (type->param_count != param_count || type->result_count != result_count) return false;
    for (uint32_t i = 0; i < param_count; i++) {
        if (type->types[i] != expected_params[i]) return false;
    }
    for (uint32_t i = 0; i < result_count; i++) {
        if (type->types[param_count + i] != expected_results[i]) return false;
    }
    return true;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    (void)reserved;
    g_vm = vm;
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || env == nullptr) {
        return JNI_ERR;
    }
    // WAMR must be initialised before ANY runtime API (register_natives
    // allocates through wasm_runtime_malloc). Missing this call was the
    // slice-7 device failure (CI run 48731554162): register_natives failed
    // with "memory hasn't been initialized" and OnLoad returned JNI_ERR.
    if (!wasm_runtime_init()) {
        return JNI_ERR;
    }
    jclass dispatch = env->FindClass(
        "com/exapps/mangaworld/core/source/wasm/WasmBridgeDispatch");
    if (dispatch == nullptr) return JNI_ERR;
    g_dispatchClass = static_cast<jclass>(env->NewGlobalRef(dispatch));
    env->DeleteLocalRef(dispatch);

    g_dispatchFetch = env->GetStaticMethodID(g_dispatchClass, "mwFetch", "(J[B[B[B[B)[B");
    g_dispatchParse = env->GetStaticMethodID(g_dispatchClass, "mwParse", "(J[B[B)I");
    g_dispatchSelectText =
        env->GetStaticMethodID(g_dispatchClass, "mwSelectText", "(JI[B)[B");
    g_dispatchSelectAttr =
        env->GetStaticMethodID(g_dispatchClass, "mwSelectAttr", "(JI[B[B)[B");
    g_dispatchSelectHtml =
        env->GetStaticMethodID(g_dispatchClass, "mwSelectHtml", "(JI[B)[B");
    g_dispatchResolveUrl =
        env->GetStaticMethodID(g_dispatchClass, "mwResolveUrl", "(JI[B)[B");
    g_dispatchLog = env->GetStaticMethodID(g_dispatchClass, "mwLog", "(J[B[B)I");
    g_dispatchLastErrorCode =
        env->GetStaticMethodID(g_dispatchClass, "lastErrorCode", "(J)I");
    g_dispatchRecordError =
        env->GetStaticMethodID(g_dispatchClass, "recordError", "(JI)V");

    jclass exc = env->FindClass(
        "com/exapps/mangaworld/core/source/wasm/WasmNativeException");
    if (exc == nullptr) return JNI_ERR;
    g_exceptionClass = static_cast<jclass>(env->NewGlobalRef(exc));
    env->DeleteLocalRef(exc);
    g_ctorException = env->GetMethodID(g_exceptionClass, "<init>", "(ILjava/lang/String;)V");

    if (g_ctorException == nullptr || g_dispatchFetch == nullptr ||
        g_dispatchParse == nullptr || g_dispatchSelectText == nullptr ||
        g_dispatchSelectAttr == nullptr || g_dispatchSelectHtml == nullptr ||
        g_dispatchResolveUrl == nullptr || g_dispatchLog == nullptr ||
        g_dispatchLastErrorCode == nullptr || g_dispatchRecordError == nullptr) {
        return JNI_ERR;
    }

    if (!wasm_runtime_register_natives("mw", kMwSymbols,
                                       sizeof(kMwSymbols) / sizeof(kMwSymbols[0]))) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_exapps_mangaworld_core_source_wasm_WamrNative_loadModule(
    JNIEnv* env, jclass clazz, jbyteArray moduleBytes, jint maxPages) {
    (void)clazz;
    jsize len = env->GetArrayLength(moduleBytes);
    uint8_t* buffer = reinterpret_cast<uint8_t*>(
        env->GetByteArrayElements(moduleBytes, nullptr));
    if (buffer == nullptr) {
        consumePendingException(env);
        throwNativeError(env, kCodeParse, "wasm module bytes unreadable");
        return 0;
    }
    char errorBuf[256] = {0};
    LoadArgs loadArgs{};
    loadArgs.no_resolve = true;
    // The JNI byte buffer is released right after load; without this the
    // module would keep pointers into freed memory.
    loadArgs.wasm_binary_freeable = true;
    wasm_module_t module =
        wasm_runtime_load_ex(buffer, static_cast<uint32_t>(len), &loadArgs,
                             errorBuf, sizeof(errorBuf));
    env->ReleaseByteArrayElements(moduleBytes, reinterpret_cast<jbyte*>(buffer), JNI_ABORT);
    if (module == nullptr) {
        throwNativeError(env, kCodeParse,
                         std::string("wasm module failed to parse: ") + errorBuf);
        return 0;
    }
    if (!wasm_runtime_resolve_symbols(module)) {
        wasm_runtime_unload(module);
        throwNativeError(env, kCodeIllegalImport,
                         "wasm import not in contract (only mw.* natives resolve)");
        return 0;
    }
    // Probe instance: shape + initial-memory-cap gate in one instantiation.
    InstantiationArgs args{};
    args.default_stack_size = 0;
    args.host_managed_heap_size = 0;
    args.max_memory_pages = static_cast<uint32_t>(maxPages);
    char instError[256] = {0};
    wasm_module_inst_t probe =
        wasm_runtime_instantiate_ex(module, &args, instError, sizeof(instError));
    if (probe == nullptr) {
        wasm_runtime_unload(module);
        throwNativeError(env, kCodeInitialTooLarge,
                         std::string("wasm instantiate failed: ") + instError);
        return 0;
    }
    const uint8_t i32t = VALUE_TYPE_I32;
    const uint8_t i64t = VALUE_TYPE_I64;
    int32_t failCode = 0;
    const char* failMessage = nullptr;
    if (wasm_runtime_lookup_memory(probe, "memory") == nullptr) {
        failCode = kCodeNoMemory;
        failMessage = "wasm module does not export memory";
    } else {
        wasm_function_inst_t allocFn = wasm_runtime_lookup_function(probe, "mw_alloc");
        const uint8_t allocParams[] = {i32t};
        const uint8_t allocResults[] = {i32t};
        if (allocFn == nullptr ||
            !funcTypeIs(allocFn, allocParams, 1, allocResults, 1)) {
            failCode = kCodeBadAlloc;
            failMessage = "wasm module does not export mw_alloc (i32)->i32";
        } else {
            wasm_function_inst_t invokeFn = wasm_runtime_lookup_function(probe, "mw_invoke");
            const uint8_t invokeParams[] = {i32t, i32t, i32t};
            const uint8_t invokeResults[] = {i64t};
            if (invokeFn == nullptr ||
                !funcTypeIs(invokeFn, invokeParams, 3, invokeResults, 1)) {
                failCode = kCodeBadInvoke;
                failMessage = "wasm module does not export mw_invoke (i32,i32,i32)->i64";
            }
        }
    }
    wasm_runtime_deinstantiate(probe);
    if (failCode != 0) {
        wasm_runtime_unload(module);
        throwNativeError(env, failCode, failMessage);
        return 0;
    }
    return reinterpret_cast<jlong>(module);
}

JNIEXPORT void JNICALL
Java_com_exapps_mangaworld_core_source_wasm_WamrNative_destroyModule(
    JNIEnv* env, jclass clazz, jlong moduleHandle) {
    (void)env;
    (void)clazz;
    // Unload path (OVER-08): the Kotlin engine refcounts in-flight invokes
    // and calls this only at zero live instances (plus terminateAll on
    // close), so unloading under a live instance cannot happen from here.
    // The exec-env / wasm_binary_freeable paths above are adjudicated
    // safe at HEAD and deliberately untouched (audit OVER-08).
    if (moduleHandle != 0) {
        wasm_runtime_unload(reinterpret_cast<wasm_module_t>(moduleHandle));
    }
}

JNIEXPORT jbyteArray JNICALL
Java_com_exapps_mangaworld_core_source_wasm_WamrNative_invoke(
    JNIEnv* env, jclass clazz, jlong moduleHandle, jint entryId, jbyteArray ctxBytes,
    jlong sessionHandle, jint maxPages, jint instructionLimit, jint maxResultBytes) {
    (void)clazz;
    wasm_module_t module = reinterpret_cast<wasm_module_t>(moduleHandle);
    jsize ctxLen = env->GetArrayLength(ctxBytes);
    uint8_t* ctxCopy = nullptr;
    if (ctxLen > 0) {
        ctxCopy = reinterpret_cast<uint8_t*>(env->GetByteArrayElements(ctxBytes, nullptr));
        if (ctxCopy == nullptr) {
            consumePendingException(env);
            throwNativeError(env, kCodeTrapGeneric, "ctx bytes unreadable");
            return nullptr;
        }
    }

    char errorBuf[256] = {0};
    InstantiationArgs args{};
    args.default_stack_size = 0;
    args.host_managed_heap_size = 0;
    args.max_memory_pages = static_cast<uint32_t>(maxPages);
    wasm_module_inst_t inst =
        wasm_runtime_instantiate_ex(module, &args, errorBuf, sizeof(errorBuf));
    if (inst == nullptr) {
        if (ctxCopy != nullptr) {
            env->ReleaseByteArrayElements(ctxBytes, reinterpret_cast<jbyte*>(ctxCopy), JNI_ABORT);
        }
        throwNativeError(env, kCodeInstantiateFailed,
                         std::string("wasm instantiate failed: ") + errorBuf);
        return nullptr;
    }
    auto failWith = [&](int32_t code, const std::string& message) -> jbyteArray {
        wasm_runtime_deinstantiate(inst);
        if (ctxCopy != nullptr) {
            env->ReleaseByteArrayElements(ctxBytes, reinterpret_cast<jbyte*>(ctxCopy), JNI_ABORT);
        }
        throwNativeError(env, code, message);
        return nullptr;
    };

    wasm_exec_env_t execEnv = wasm_runtime_create_exec_env(inst, 64 * 1024);
    if (execEnv == nullptr) {
        return failWith(kCodeInstantiateFailed, "wasm exec env creation failed");
    }
    wasm_runtime_set_instruction_count_limit(execEnv, instructionLimit);
    {
        std::lock_guard<std::mutex> lock(g_terminateMutex);
        g_liveInstances[sessionHandle] = inst;
    }
    tls_session_handle = sessionHandle;

    wasm_function_inst_t allocFn = wasm_runtime_lookup_function(inst, "mw_alloc");
    wasm_function_inst_t invokeFn = wasm_runtime_lookup_function(inst, "mw_invoke");
    jbyteArray result = nullptr;
    int32_t failCode = 0;
    std::string failMessage;

    // Per-thread signal env (slice 7 follow-up): thread_signal_inited is
    // TLS in the vendored posix platform, and wasm_runtime_init() in
    // JNI_OnLoad only initialised the LOADING thread. Embedder-created
    // pool threads must init their own env before first call_wasm or the
    // HW-bound-check path traps "thread signal env not inited"
    // (wasm_runtime.c call_wasm_with_hw_bound_check). Public API per
    // wasm_export.h; idempotent per thread (os_thread_signal_init
    // early-returns once inited), so calling it on every invoke is a
    // TLS check after the first. Deliberately never destroyed per call:
    // handlers are process-global sigaction state, pool threads are
    // long-lived, and destroy/re-init per call would churn them.
    if (!wasm_runtime_init_thread_env()) {
        failCode = kCodeTrapGeneric;
        failMessage = "thread signal env init failed";
    }

    if (allocFn == nullptr || invokeFn == nullptr) {
        if (failCode == 0) {
            failCode = kCodeInstantiateFailed;
            failMessage = "wasm exports missing at invoke";
        }
    } else if (failCode == 0) {
        uint32_t allocArgv[1] = {static_cast<uint32_t>(ctxLen)};
        uint32_t ctxPtr = 0;
        if (!wasm_runtime_call_wasm(execEnv, allocFn, 1, allocArgv)) {
            failCode = kCodeTrapGeneric;
            failMessage = std::string("wasm trap allocating ctx: ") + exceptionText(inst);
        } else if (allocArgv[0] == 0) {
            // Also covers ctxLen == 0: freeze §1.2 requires mw_alloc(0) to
            // return non-zero, so a 0 here is a guest contract violation
            // surfaced as the same quota failure.
            failCode = kCodeAllocCtx;
            failMessage = "wasm guest memory cap reached allocating ctx";
        } else {
            ctxPtr = allocArgv[0];
        }
        if (failCode == 0 && ctxLen > 0) {
            void* native = wasm_runtime_addr_app_to_native(inst, ctxPtr);
            if (native == nullptr ||
                wasm_runtime_addr_app_to_native(
                    inst, static_cast<uint64_t>(ctxPtr) + static_cast<uint32_t>(ctxLen) - 1) == nullptr) {
                failCode = kCodeAllocCtx;
                failMessage = "wasm guest ctx pointer out of bounds";
            } else {
                std::memcpy(native, ctxCopy, static_cast<size_t>(ctxLen));
            }
        }
        if (failCode == 0) {
            uint32_t invokeArgv[4] = {static_cast<uint32_t>(entryId), ctxPtr,
                                      static_cast<uint32_t>(ctxLen), 0};
            if (!wasm_runtime_call_wasm(execEnv, invokeFn, 3, invokeArgv)) {
                std::string ex = exceptionText(inst);
                if (ex.find("instruction") != std::string::npos) {
                    failCode = kCodeTrapFuel;
                    failMessage = "wasm instruction limit exceeded";
                } else {
                    failCode = kCodeTrapGeneric;
                    failMessage = std::string("wasm guest trapped: ") + ex;
                }
            } else {
                // wasm_runtime_call_wasm writes results into argv[0..]
                // (first two slots for an i64 result — wasm_export.h), NOT
                // after the parameters. Reading argv[2]/argv[3] here was
                // the CI run 48763590763 bug: len decoded as the untouched
                // spare slot (0), so every result read back empty.
                uint64_t packed = static_cast<uint64_t>(invokeArgv[0]) |
                    (static_cast<uint64_t>(invokeArgv[1]) << 32);
                uint32_t outPtr = static_cast<uint32_t>(packed & 0xFFFFFFFFULL);
                uint32_t outLen = static_cast<uint32_t>(packed >> 32);
                if (outPtr == 0) {
                    failCode = kCodeNullResult;
                    failMessage = "wasm returned a null result";
                } else if (outLen > static_cast<uint32_t>(maxResultBytes)) {
                    failCode = kCodeResultTooLarge;
                    failMessage = "wasm result too large";
                } else {
                    void* native = wasm_runtime_addr_app_to_native(inst, outPtr);
                    bool inBounds = native != nullptr &&
                        (outLen == 0 ||
                         wasm_runtime_addr_app_to_native(
                             inst, static_cast<uint64_t>(outPtr) + outLen - 1) != nullptr);
                    if (!inBounds) {
                        failCode = kCodeResultOutOfBounds;
                        failMessage = "wasm result out of bounds";
                    } else {
                        result = bytesToJByteArray(
                            env, reinterpret_cast<const uint8_t*>(native), outLen);
                    }
                }
            }
        }
    }

    tls_session_handle = 0;
    {
        std::lock_guard<std::mutex> lock(g_terminateMutex);
        g_liveInstances.erase(sessionHandle);
    }
    wasm_runtime_destroy_exec_env(execEnv);
    if (failCode != 0) {
        return failWith(failCode, failMessage);
    }
    wasm_runtime_deinstantiate(inst);
    if (ctxCopy != nullptr) {
        env->ReleaseByteArrayElements(ctxBytes, reinterpret_cast<jbyte*>(ctxCopy), JNI_ABORT);
    }
    return result;
}

JNIEXPORT void JNICALL
Java_com_exapps_mangaworld_core_source_wasm_WamrNative_terminateByToken(
    JNIEnv* env, jclass clazz, jlong token) {
    (void)env;
    (void)clazz;
    wasm_module_inst_t inst = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_terminateMutex);
        auto it = g_liveInstances.find(token);
        if (it != g_liveInstances.end()) inst = it->second;
    }
    if (inst != nullptr) {
        wasm_runtime_terminate(inst);
    }
}

}  // extern "C"
