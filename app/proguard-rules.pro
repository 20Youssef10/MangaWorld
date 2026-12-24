# ── Jsoup ──────────────────────────────────────────────────────────────────────
# REMOVED (FE-19 trial): blanket `-keep public class org.jsoup.**`. Verified:
# jsoup 1.24.1 ships META-INF/proguard/org.jsoup_jsoup.pro containing only
# `-dontwarn com.google.re2j.**` (optional safelist dep) — no keeps. App code
# uses only the public API (Jsoup.parse/select) directly, so reachability
# keeps what runs; no reflection over jsoup internals in app code.

# ── OkHttp ─────────────────────────────────────────────────────────────────────
-dontwarn okhttp3.**
-dontwarn okio.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase
# REMOVED (FE-19 trial): blanket `-keep class okhttp3.** { *; }`. Verified:
# okhttp-android 5.5.1 AAR consumer proguard.txt is dontwarn-only (library is
# R8-safe by reachability); app code uses only the public API (no
# okhttp3.internal imports in app/src/main — grep-verified). The targeted
# PublicSuffixDatabase keepnames above is retained.

# ── Rhino: REMOVED at 10.0.0 cutover ─────────────────────────────────────────
# The Rhino keep/dontwarn block that lived here was deleted with the engine
# (libs.rhino dependency removed); no org.mozilla.javascript class ships.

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
# RETAINED (FE-19 trial): generated *_Impl classes are located reflectively
# by RoomDatabase.Builder (Class.forName on the "<Database>_Impl" name), so
# the RoomDatabase-subclass + no-arg-constructor keeps are load-bearing.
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
# RETAINED (FE-19 trial, conservative): blanket dagger.hilt.** keep STAYS.
# Verified hilt-android 2.61 AAR consumer proguard.txt keeps only the
# reflective @EntryPoint casts (allowobfuscation/allowshrinking); the
# generated-component/component-manager surface is reflective in ways a
# release-build-only proof cannot exercise on-device, so narrowing it
# without a device smoke is not defensible.
-keep class dagger.hilt.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager$FragmentContextWrapper { *; }

# ── Coil ───────────────────────────────────────────────────────────────────────
# REMOVED (FE-19 trial): `-dontwarn coil.**` + `-keep class coil.** { *; }`.
# DEAD rules: the app is on Coil 3 (io.coil-kt.coil3 3.7.0), whose classes
# live under coil3.**, so these Coil-2-package rules matched nothing — yet
# minified releases shipped and ran without any coil3 blanket keep (the
# status-quo proof). No replacement keep added (that would EXPAND keeps
# beyond the shipped baseline); Coil3 shrinking is reachability-driven.

# ── Firebase ───────────────────────────────────────────────────────────────────
# REMOVED (FE-19 trial): blanket `-keep class com.google.firebase.** { *; }`.
# Verified consumer proguard.txt ships in firebase-common 23.0.0,
# firebase-firestore 27.3.0, firebase-auth 25.0.0 (proto field keeps) and
# firebase-crashlytics 21.1.1 (BOM 35.3.0 pins) — auto-applied from the
# AARs. Reflection targets are APP classes (entity/SyncTombstone keeps
# below); Firebase init is manifest/AndroidX-Startup driven.
-dontwarn com.google.firebase.**

# ── Glance / Widgets ──────────────────────────────────────────────────────────
# REMOVED (FE-19 trial): blanket `-keep class androidx.glance.** { *; }`.
# Verified: glance 1.2.0 AAR consumer proguard.txt states "Intentionally
# empty proguard rules to indicate this library is safe to shrink".
-dontwarn androidx.glance.**

# ── Compose ────────────────────────────────────────────────────────────────────
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}

# ── App models ─────────────────────────────────────────────────────────────────
# RETAINED (FE-19 trial): domain.model.** keep STAYS, with justification —
# enum CONSTANT names of domain enums are persisted by name (DataStore
# theme/mode values matched via `name`, saved-filter sort/status via
# valueOf(name)); obfuscating the classes/constants would silently break
# stored-value round-trips. Models also cross to Glance widgets/intents.
-keep class com.exapps.mangaworld.domain.model.** { *; }
# Phase 8 deletion: the theme/builtin scraper classes are gone; only the
# stellarsaber flavour stack + shared text/telemetry helpers survive in
# this package, kept explicitly (no blanket package keep remains).
-keep class com.exapps.mangaworld.core.data.remote.scraper.StellarCrypto { *; }
-keep class com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore { *; }
-keep class com.exapps.mangaworld.core.data.remote.scraper.StellarDecryptInterceptor { *; }
-keep class com.exapps.mangaworld.core.data.remote.scraper.StellarFlavourKeyFetcher { *; }
-keep class com.exapps.mangaworld.core.data.remote.scraper.ScraperText { *; }
-keep class com.exapps.mangaworld.core.data.remote.scraper.ScraperTelemetry { *; }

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

# ── General ────────────────────────────────────────────────────────────────────
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-optimizationpasses 5
-dontusemixedcaseclassnames
-verbose
