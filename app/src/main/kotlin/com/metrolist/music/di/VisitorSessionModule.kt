/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

// SARASWATI: stale-session fix — binds the real backend the visitorData refresher runs on.
package com.metrolist.music.di

import com.metrolist.music.saraswati.session.InnerTubeXVisitorBackend
import com.metrolist.music.saraswati.session.VisitorSessionBackend
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class VisitorSessionModule {
    @Binds
    abstract fun bindVisitorSessionBackend(impl: InnerTubeXVisitorBackend): VisitorSessionBackend
}
