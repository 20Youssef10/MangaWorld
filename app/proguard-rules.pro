# ── Jsoup ──────────────────────────────────────────────────────────────────────
-keep public class org.jsoup.** { *; }

# ── OkHttp ─────────────────────────────────────────────────────────────────────
-dontwarn okhttp3.**
-dontwarn okio.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase
-keep class okhttp3.** { *; }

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
