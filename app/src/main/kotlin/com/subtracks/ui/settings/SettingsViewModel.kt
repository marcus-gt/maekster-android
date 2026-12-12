package com.subtracks.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.subtracks.data.lyrics.LyricsSource
import com.subtracks.data.model.Source
import com.subtracks.data.net.NetworkMode
import com.subtracks.data.prefs.DEFAULT_SYNC_INTERVAL_MINUTES
import com.subtracks.data.prefs.DiscoverLayout
import com.subtracks.data.prefs.HomeLayout
import com.subtracks.data.prefs.LyricsPreferences
import com.subtracks.data.prefs.ReplayGainMode
import com.subtracks.data.prefs.SortNameMode
import com.subtracks.data.prefs.StreamQuality
import com.subtracks.data.prefs.SyncMode
import com.subtracks.data.prefs.ThemeMode
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.source.DEFAULT_FETCH_CONCURRENCY
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(
    private val sourceRepository: SourceRepository,
    private val userPreferences: UserPreferences,
) : ViewModel() {
    val lyrics = userPreferences.lyrics().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LyricsPreferences())

    fun setLyricsSource(source: LyricsSource) {
        viewModelScope.launch { userPreferences.setLyricsSource(source) }
    }

    fun setLrclibAllowed(allowed: Boolean) {
        viewModelScope.launch { userPreferences.setLrclibAllowed(allowed) }
    }

    fun setShowCurrentLyricLine(show: Boolean) {
        viewModelScope.launch { userPreferences.setShowCurrentLyricLine(show) }
    }

    fun setLyricsTimingOffsetMs(offset: Int) {
        viewModelScope.launch { userPreferences.setLyricsTimingOffsetMs(offset) }
    }

    val sources: StateFlow<List<Source>> =
        sourceRepository.sources().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val needsSignIn: StateFlow<Set<Long>> =
        sourceRepository.sourcesNeedingSignIn().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    val activeSourceId: StateFlow<Long?> =
        sourceRepository.activeSourceId().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val wifiQuality: StateFlow<StreamQuality> =
        userPreferences
            .streamQuality(NetworkMode.Wifi)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), StreamQuality())

    val mobileQuality: StateFlow<StreamQuality> =
        userPreferences
            .streamQuality(NetworkMode.Mobile)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), StreamQuality())

    val downloadQuality: StateFlow<StreamQuality> =
        userPreferences
            .downloadQuality()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), StreamQuality())

    val downloadOverMetered: StateFlow<Boolean> =
        userPreferences
            .downloadOverMetered()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val syncConcurrency: StateFlow<Int> =
        userPreferences
            .syncConcurrency()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DEFAULT_FETCH_CONCURRENCY)

    val syncMode: StateFlow<SyncMode> =
        userPreferences
            .syncMode()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SyncMode.WifiOnly)

    val syncIntervalMinutes: StateFlow<Int> =
        userPreferences
            .syncIntervalMinutes()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DEFAULT_SYNC_INTERVAL_MINUTES)

    val scrobbling: StateFlow<Boolean> =
        userPreferences
            .scrobbling()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val replayGainMode: StateFlow<ReplayGainMode> =
        userPreferences
            .replayGainMode()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ReplayGainMode.Auto)

    val replayGainPreamp: StateFlow<Float> =
        userPreferences
            .replayGainPreampDb()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0f)

    val sortNameMode: StateFlow<SortNameMode> =
        userPreferences
            .sortNameMode()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SortNameMode.Name)

    val keepScreenOn: StateFlow<Boolean> =
        userPreferences
            .keepScreenOn()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val themeMode: StateFlow<ThemeMode> =
        userPreferences
            .themeMode()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ThemeMode.System)

    val materialYou: StateFlow<Boolean> =
        userPreferences
            .materialYou()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val homeLayout = userPreferences.homeLayout().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeLayout())

    fun setHomeLayout(layout: HomeLayout) {
        viewModelScope.launch { userPreferences.setHomeLayout(layout) }
    }

    val discoverLayout =
        userPreferences.discoverLayout().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DiscoverLayout())
    val stopMusicOnSwipeAway =
        userPreferences.stopMusicOnSwipeAway().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setStopMusicOnSwipeAway(enabled: Boolean) {
        viewModelScope.launch { userPreferences.setStopMusicOnSwipeAway(enabled) }
    }

    val autoplaySimilar = userPreferences.autoplaySimilar().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val freshReleasesEnabled = userPreferences.freshReleasesEnabled().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val externalArtistImagesEnabled =
        userPreferences.externalArtistImagesEnabled().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setDiscoverLayout(layout: DiscoverLayout) {
        viewModelScope.launch { userPreferences.setDiscoverLayout(layout) }
    }

    fun setAutoplaySimilar(enabled: Boolean) {
        viewModelScope.launch { userPreferences.setAutoplaySimilar(enabled) }
    }

    fun setFreshReleasesEnabled(enabled: Boolean) {
        viewModelScope.launch { userPreferences.setFreshReleasesEnabled(enabled) }
    }

    fun setExternalArtistImagesEnabled(enabled: Boolean) {
        viewModelScope.launch { userPreferences.setExternalArtistImagesEnabled(enabled) }
    }

    val offline: StateFlow<Boolean> = sourceRepository.offline

    val verboseLogging: StateFlow<Boolean> =
        userPreferences
            .verboseLogging()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setOfflineMode(enabled: Boolean) {
        sourceRepository.setOfflineMode(enabled)
    }

    fun setVerboseLogging(enabled: Boolean) {
        viewModelScope.launch { userPreferences.setVerboseLogging(enabled) }
    }

    fun selectSource(id: Long) {
        viewModelScope.launch { sourceRepository.selectSource(id) }
    }

    fun setWifiQuality(quality: StreamQuality) {
        viewModelScope.launch { userPreferences.setStreamQuality(NetworkMode.Wifi, quality) }
    }

    fun setMobileQuality(quality: StreamQuality) {
        viewModelScope.launch { userPreferences.setStreamQuality(NetworkMode.Mobile, quality) }
    }

    fun setDownloadQuality(quality: StreamQuality) {
        viewModelScope.launch { userPreferences.setDownloadQuality(quality) }
    }

    fun setDownloadOverMetered(allowed: Boolean) {
        viewModelScope.launch { userPreferences.setDownloadOverMetered(allowed) }
    }

    fun setSyncConcurrency(value: Int) {
        viewModelScope.launch { userPreferences.setSyncConcurrency(value) }
    }

    fun setSyncMode(mode: SyncMode) {
        viewModelScope.launch { userPreferences.setSyncMode(mode) }
    }

    fun setSyncIntervalMinutes(value: Int) {
        viewModelScope.launch { userPreferences.setSyncIntervalMinutes(value) }
    }

    fun setScrobbling(enabled: Boolean) {
        viewModelScope.launch { userPreferences.setScrobbling(enabled) }
    }

    fun setReplayGainMode(mode: ReplayGainMode) {
        viewModelScope.launch { userPreferences.setReplayGainMode(mode) }
    }

    fun setReplayGainPreamp(value: Float) {
        viewModelScope.launch { userPreferences.setReplayGainPreampDb(value) }
    }

    fun setKeepScreenOn(enabled: Boolean) {
        viewModelScope.launch { userPreferences.setKeepScreenOn(enabled) }
    }

    fun setSortNameMode(mode: SortNameMode) {
        viewModelScope.launch { userPreferences.setSortNameMode(mode) }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { userPreferences.setThemeMode(mode) }
    }

    fun setMaterialYou(enabled: Boolean) {
        viewModelScope.launch { userPreferences.setMaterialYou(enabled) }
    }
}
