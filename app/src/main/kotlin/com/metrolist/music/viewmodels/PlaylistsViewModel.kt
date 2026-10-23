/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:OptIn(ExperimentalCoroutinesApi::class)

package com.metrolist.music.viewmodels

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metrolist.music.constants.AddToPlaylistSortDescendingKey
import com.metrolist.music.constants.AddToPlaylistSortTypeKey
import com.metrolist.music.constants.LocalFilesEnabledKey
import com.metrolist.music.constants.PlaylistSortType
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.extensions.toEnum
import com.metrolist.music.saraswati.localmedia.LocalFiles
import com.metrolist.music.saraswati.localmedia.localAccess
import com.metrolist.music.utils.SyncUtils
import com.metrolist.music.utils.dataStore
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class PlaylistsViewModel
@Inject
constructor(
    @ApplicationContext context: Context,
    database: MusicDatabase,
    private val syncUtils: SyncUtils,
) : ViewModel() {
    // SARASWATI: fix wave P5a C2 follow-up — the add-to-playlist picker shows each target playlist's
    // songCount, which must drop hidden local songs the same way every other songCount surface does.
    val allPlaylists =
        context.dataStore.data
            .map {
                Triple(
                    it[AddToPlaylistSortTypeKey].toEnum(PlaylistSortType.CREATE_DATE),
                    it[AddToPlaylistSortDescendingKey] ?: true,
                    LocalFiles.enabled(it[LocalFilesEnabledKey], localAccess(context)),
                )
            }.distinctUntilChanged()
            .flatMapLatest { (sortType, descending, localFilesEnabled) ->
                database.playlists(sortType, descending, localFilesEnabled)
            }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    // Suspend function that waits for sync to complete
    suspend fun sync() {
        syncUtils.syncSavedPlaylists()
    }
}
