package com.exapps.mangaworld.core.source.plugins

import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMultibinds

/**
 * 10.0.0 cutover: the 17 builtin `@Binds @IntoMap` lines were deregistered;
 * every source now serves from its signed payload via the sync engine.
 * This module remains solely to declare the `@IntoMultibinds` map that
 * [SourceRegistry]'s constructor requests — with zero contributions Dagger
 * provides the empty map. Builtin plugin classes stay in tree (unreferenced
 * by DI) until Phase 8 deletes them.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SourcePluginModule {

    @IntoMultibinds
    abstract fun plugins(): Map<String, SourcePlugin>
}
