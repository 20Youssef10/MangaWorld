package com.exapps.mangaworld.core.source.plugins

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * 10.0.0 cutover: the 17 builtin `@Binds @IntoMap` lines were deregistered
 * and zero contributions to `Map<String, SourcePlugin>` remain anywhere in
 * main (grep-verified: `di/Modules.kt`'s `IntoMap` import serves its own
 * plain repository binds, not this map). A bare `@IntoMultibinds`
 * declaration does not survive Hilt KSP in this setup (CI run 48942474411:
 * unimplemented abstract method + unresolvable `IntoMultibinds`), and with
 * no multibinding declared at all Dagger would leave `SourceRegistry`'s
 * constructor map unsatisfied — so this concrete module provides the empty
 * map explicitly, mirroring the registry constructor's parameter type
 * exactly (`Map<String, @JvmSuppressWildcards SourcePlugin>`).
 * [SourceRegistry] seeds its active map from it (empty in production);
 * test fakes construct the registry directly with their own seed maps.
 * The builtin plugin classes were deleted at Phase 8 (all ids serve
 * signed WASM payloads; the registry starts empty and sync/bootstraps
 * register rollouts).
 */
@Module
@InstallIn(SingletonComponent::class)
object SourcePluginModule {

    @Provides
    @Singleton
    fun plugins(): Map<String, @JvmSuppressWildcards SourcePlugin> = emptyMap()
}
