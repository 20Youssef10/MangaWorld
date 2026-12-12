# ── Jsoup ──────────────────────────────────────────────────────────────────────
-keep public class org.jsoup.** { *; }

# ── OkHttp ─────────────────────────────────────────────────────────────────────
-dontwarn okhttp3.**
-dontwarn okio.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase
-keep class okhttp3.** { *; }

# ── Rhino (Phase 3 script sandbox) ─────────────────────────────────────────────
# java.beans is referenced by JavaToJSONConverters but never reached: no Java
# object crosses the bridge (results are validated primitives; a leaked host
# object is a hard failure). Likewise the tools/debugger GUI (java.awt) is
# unreachable from interpreter-only operation — R8 strips it; these dontwarns
# cover the analysis order, not kept code. Deliberately NO broad keep here: one
# kept the whole runtime (including the Swing debugger) and failed the release
# build on java.awt. Reachable interpreter code is kept via our direct
# references (Context/ContextFactory/Scriptable*/BaseFunction/...).
-dontwarn java.beans.**
-dontwarn java.awt.**
# Reflective names (v9.1.6): Rhino locates these by exact class-name STRING via
# Kit.classOrNull, so R8 must neither rename NOR strip them — our direct
# references don't cover them. Verified against rhino-1.7.15 sources:
# - VMBridge.makeInstance probes VMBridge_custom, then jdk18.VMBridge_jdk18.
#   When both miss, <clinit> throws IllegalStateException, and EVERY
#   Context.enter dies with ExceptionInInitializerError — the exact 9.1.5
#   fleet failure (manonga canary: `sync manonga failed:
#   java.lang.ExceptionInInitializerError: null`). Full -keep (not just
#   -keepnames): newInstanceOrNull needs the no-arg constructor to survive too.
# - Context.createCompiler/createInterpreter probe optimizer.Codegen (skipped
#   at optimizationLevel=-1, stays stripped) and Interpreter (used: keep).
# - ScriptRuntime lazily loads RegExp/Continuation/typed-arrays by literal;
#   XML* only registers when FEATURE_E4X is on (ours is off — not kept).
# v9.2.2: the bridge additionally defines NativeRegExp eagerly via a direct
# NativeRegExp.init call (no string lookup), because the lazy path
# (LazilyLoadedCtor init -> buildClassCtor -> re-entrant self-read)
# throws IllegalStateException("RegExp") on R8 builds. The keeps below
# remain required for the string-probed names (RegExpImpl etc.).
# - Regex pre-compilation (CodeGenerator.generateRegExpLiterals, shared by the
#   interpreter path) resolves its engine via Context.getRegExpProxy, which
#   probes the literal "org.mozilla.javascript.regexp.RegExpImpl". When that
#   misses, EVERY script containing a regex literal fails to compile with
#   msg.no.regexp ("Regular expressions are not available") — the exact 9.1.6
#   fleet failure (manonga source.js regex literals). Hence regexp.** above.
# - Bridge functions extend BaseFunction directly (no InterfaceAdapter, so no
#   JavaAdapter bytecode path). tools/debugger + tools/shell + optimizer +
#   xml + commonjs stay stripped.
-keep class org.mozilla.javascript.VMBridge { *; }
-keep class org.mozilla.javascript.jdk18.VMBridge_jdk18 { *; }
-keep class org.mozilla.javascript.Interpreter { *; }
-keep class org.mozilla.javascript.regexp.** { *; }
-keep class org.mozilla.javascript.NativeContinuation { *; }
-keep class org.mozilla.javascript.typedarrays.** { *; }

# ── Chicory: intentionally NO rules (slice 7) ────────────────────────────────
# Chicory is testImplementation-only now (JVM test engine); no Chicory class
# ships in the APK, so the slice-1 rules for its reflective sun.misc.Unsafe
# fence fallback were removed with the demotion. If a future Chicory release
# runs on API 26 and is promoted again, re-derive rules from its sources then.

# ── Kotlin coroutines ──────────────────────────────────────────────────────────
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembernames class kotlinx.** {
    volatile <fields>;
}

# ── Room ───────────────────────────────────────────────────────────────────────
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-keepclassmembers class * extends androidx.room.RoomDatabase {
    <init>(...);
}
-keepclassmembers class * {
    @androidx.room.* <fields>;
}
-dontwarn androidx.room.paging.**

# ── Hilt ───────────────────────────────────────────────────────────────────────
-keepclasseswithmembers class * {
    @dagger.hilt.android.AndroidEntryPoint <methods>;
}
-keep class dagger.hilt.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager$FragmentContextWrapper { *; }

# ── Coil ───────────────────────────────────────────────────────────────────────
-dontwarn coil.**
-keep class coil.** { *; }

# ── Firebase ───────────────────────────────────────────────────────────────────
-keep class com.google.firebase.** { *; }
-dontwarn com.google.firebase.**

# ── Glance / Widgets ──────────────────────────────────────────────────────────
-keep class androidx.glance.** { *; }
-dontwarn androidx.glance.**

# ── Compose ────────────────────────────────────────────────────────────────────
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}

# ── App models ─────────────────────────────────────────────────────────────────
-keep class com.exapps.mangaworld.domain.model.** { *; }
-keep class com.exapps.mangaworld.core.data.remote.scraper.** { *; }

# ── WAMR JNI entry points (release-only failure, run 48894543565) ─────────────
# wasm_jni.cpp JNI_OnLoad looks classes up by LITERAL name via FindClass and
# methods by literal name via GetStaticMethodID/GetMethodID. R8's implicit
# keep for native-method classes saved WamrNative but renamed
# WasmBridgeDispatch (observed -> d7.d in the 9.9.1 release mapping), so
# FindClass failed, JNI_OnLoad returned JNI_ERR, and every wasm guest died
# in release builds only (debug/unminified builds never rename).
# - WasmBridgeDispatch: FindClass wasm_jni.cpp:361; static methods mwFetch /
#   mwParse / mwSelectText / mwSelectAttr / mwSelectHtml / mwResolveUrl /
#   mwLog / lastErrorCode / recordError resolved by name at :367-381.
# - WasmNativeException: FindClass wasm_jni.cpp:383; constructor
#   <init>(ILjava/lang/String;)V resolved at :388.
# - WamrNative: external (native) methods — JNI symbol mangling depends on
#   class AND method names; R8 keeps these only implicitly/config-dependently,
#   so the keep is made explicit as defense in depth.
-keep class com.exapps.mangaworld.core.source.wasm.WasmBridgeDispatch { *; }
-keep class com.exapps.mangaworld.core.source.wasm.WasmNativeException { *; }
-keep class com.exapps.mangaworld.core.source.wasm.WamrNative { *; }

# ── Firestore-serialized data classes (toObject()/toMap() must survive R8) ─────
# Entity POJOs must NEVER be renamed: release builds once stored favorites /
# history / annotations under obfuscated single-letter keys (no readingStatus),
# invisible to every named-field query. Pushes now use explicit maps, but the
# keep stands as a second net for toObject() pulls and any future POJO write.
-keep class com.exapps.mangaworld.core.data.local.entity.** { *; }
-keep class com.exapps.mangaworld.core.data.local.SyncTombstone { *; }
-keep class com.exapps.mangaworld.core.data.AchievementManager$* { *; }

# ── General ────────────────────────────────────────────────────────────────────
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-optimizationpasses 5
-dontusemixedcaseclassnames
-verbose
