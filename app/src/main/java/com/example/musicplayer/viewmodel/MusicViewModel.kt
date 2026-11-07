package com.example.musicplayer.viewmodel

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.database.ContentObserver
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import com.example.musicplayer.data.LyricsFetcher
import com.example.musicplayer.data.MusicRepository
import com.example.musicplayer.data.Playlist
import com.example.musicplayer.data.Queue
import com.example.musicplayer.data.QueueItem
import com.example.musicplayer.data.Song
import com.example.musicplayer.player.PlaybackManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

/**
 * Refactored to allow dependency injection for testing.
 */
class MusicViewModel(
    private var repository: MusicRepository? = null,
    private var playbackManager: PlaybackManager? = null
) : ViewModel() {

    enum class SortOrder { DATE_ADDED, TITLE, ARTIST, MOST_PLAYED }

    private val _songs = MutableStateFlow<List<Song>>(emptyList())
    val songs: StateFlow<List<Song>> = _songs

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists

    private val _queues = MutableStateFlow<List<Queue>>(emptyList())
    val queues: StateFlow<List<Queue>> = _queues

    private val _activeQueue = MutableStateFlow<List<QueueItem>>(emptyList())
    val activeQueue: StateFlow<List<QueueItem>> = _activeQueue

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery

    private val _sortOrder = MutableStateFlow(SortOrder.TITLE)
    val sortOrder: StateFlow<SortOrder> = _sortOrder

    private val _selectedTab = MutableStateFlow(0)
    val selectedTab: StateFlow<Int> = _selectedTab

    private val _recentlyPlayed = MutableStateFlow<List<Song>>(emptyList())

    private val _excludeWhatsAppAudio = MutableStateFlow(true)
    val excludeWhatsAppAudio: StateFlow<Boolean> = _excludeWhatsAppAudio

    private val _excludeCallRecordings = MutableStateFlow(true)
    val excludeCallRecordings: StateFlow<Boolean> = _excludeCallRecordings

    private val _excludeVoiceRecordings = MutableStateFlow(true)
    val excludeVoiceRecordings: StateFlow<Boolean> = _excludeVoiceRecordings

    private val _excludedFolders = MutableStateFlow<Set<String>>(emptySet())
    val excludedFolders: StateFlow<Set<String>> = _excludedFolders

    private val _lyricsMap = MutableStateFlow<Map<Long, String>>(emptyMap())
    val lyricsMap: StateFlow<Map<Long, String>> = _lyricsMap

    private val _isFetchingLyrics = MutableStateFlow(false)
    val isFetchingLyrics: StateFlow<Boolean> = _isFetchingLyrics

    private val _syncLyricsEnabled = MutableStateFlow(true)
    val syncLyricsEnabled: StateFlow<Boolean> = _syncLyricsEnabled

    private val effectiveSongs: StateFlow<List<Song>> = combine(
        _songs,
        _excludeWhatsAppAudio,
        _excludeCallRecordings,
        _excludeVoiceRecordings,
        _excludedFolders
    ) { songs, excludeWhatsApp, excludeCalls, excludeVoice, excludedFolders ->
        songs.filterNot { song ->
            val folderLower = song.parentFolder.lowercase()
            val pathLower = song.fullPath.lowercase()

            // 1. Exclude explicitly hidden/excluded folders
            if (song.parentFolder in excludedFolders) return@filterNot true

            // 2. Filter WhatsApp Audio & Voice Notes
            if (excludeWhatsApp && (
                folderLower.contains("whatsapp") ||
                pathLower.contains("whatsapp") ||
                pathLower.contains("voice notes")
            )) return@filterNot true

            // 3. Filter Call Recordings
            if (excludeCalls && (
                folderLower.contains("call") ||
                pathLower.contains("call_rec") ||
                pathLower.contains("callrecord") ||
                pathLower.contains("call_recording") ||
                pathLower.contains("phone_record")
            )) return@filterNot true

            // 4. Filter Voice & Sound Recordings (including date-timestamp voice memos like 20261024_201714.aac)
            if (excludeVoice) {
                val titleLower = song.title.lowercase()
                val isRecorderFolder = folderLower.contains("recorder") ||
                        folderLower.contains("recordings") ||
                        pathLower.contains("sound_recorder") ||
                        pathLower.contains("voice_recorder") ||
                        pathLower.contains("audio_recorder")

                val isTimestampRecording = pathLower.matches(Regex("""(?i).*(19|20)\d{6}_\d{6}.*\.(aac|m4a|amr|3gp|wav|ogg)""")) ||
                        titleLower.matches(Regex("""(?i).*(19|20)\d{6}_\d{6}.*""")) ||
                        pathLower.contains("rec_20") || pathLower.contains("aud_20") ||
                        pathLower.contains("voice_20") || pathLower.contains("record_20")

                if (isRecorderFolder || isTimestampRecording) return@filterNot true
            }

            false
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredSongs: StateFlow<List<Song>> = combine(effectiveSongs, _searchQuery, _sortOrder) { songs, query, sort ->
        val filtered = if (query.isBlank()) songs
        else songs.filter { it.title.contains(query, true) || it.artist.contains(query, true) || it.album.contains(query, true) }

        when (sort) {
            SortOrder.DATE_ADDED -> filtered.sortedByDescending { it.dateAdded }
            SortOrder.TITLE -> filtered.sortedBy { it.title }
            SortOrder.ARTIST -> filtered.sortedBy { it.artist }
            SortOrder.MOST_PLAYED -> filtered.sortedByDescending { it.playCount }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val folders: StateFlow<Map<String, List<Song>>> = effectiveSongs.map { songs ->
        songs.groupBy { it.parentFolder }.filterKeys { it.isNotBlank() && it != "Unknown" }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val recentlyPlayed: StateFlow<List<Song>> = combine(_recentlyPlayed, effectiveSongs) { recent, songs ->
        val songMap = songs.associateBy { it.id }
        recent.mapNotNull { songMap[it.id] }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    
    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState

    private val _controller = MutableStateFlow<Player?>(null)
    val controller: StateFlow<Player?> = _controller.asStateFlow()

    private var progressJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var refreshJob: Job? = null

    private var appContext: Context? = null
    private var mediaStoreObserver: ContentObserver? = null

    data class PlaybackState(
        val isPlaying: Boolean = false,
        val currentTitle: String = "Not Playing",
        val currentArtist: String = "",
        val currentDuration: Long = 0L,
        val currentPosition: Long = 0L,
        val shuffleModeEnabled: Boolean = false,
        val repeatMode: Int = Player.REPEAT_MODE_OFF,
        val playbackSpeed: Float = 1.0f,
        val currentSong: Song? = null,
        val sleepTimerRemaining: Int? = null
    )

    fun init(context: Context) {
        if (repository == null) {
            repository = MusicRepository(context)
        }
        if (playbackManager == null) {
            playbackManager = PlaybackManager(context)
            playbackManager?.init { player ->
                _controller.value = player
                setupControllerListener(player)
                updateActiveQueue(player)
            }
        }
        if (mediaStoreObserver == null) {
            appContext = context.applicationContext
            registerMediaStoreObserver()
        }
        loadStoredMetadata()
    }

    private fun registerMediaStoreObserver() {
        val context = appContext ?: return
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                refreshJob?.cancel()
                refreshJob = viewModelScope.launch {
                    delay(800)
                    loadSongs(context)
                }
            }
        }
        context.contentResolver.registerContentObserver(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            true,
            observer
        )
        mediaStoreObserver = observer
    }

    private fun loadStoredMetadata() {
        viewModelScope.launch {
            repository?.let { repo ->
                _playlists.value = repo.getPlaylists().first()
                _queues.value = repo.getQueues().first()
                val recentIds = repo.getRecentlyPlayedIds().first()
                _recentlyPlayed.value = _songs.value.filter { it.id in recentIds }
                _excludeWhatsAppAudio.value = repo.getExcludeWhatsAppAudio().first()
                _excludeCallRecordings.value = repo.getExcludeCallRecordings().first()
                _excludeVoiceRecordings.value = repo.getExcludeVoiceRecordings().first()
                _excludedFolders.value = repo.getExcludedFolders().first()
            }
        }
        viewModelScope.launch {
            repository?.getLyrics()?.collect { _lyricsMap.value = it }
        }
        viewModelScope.launch {
            repository?.getSyncLyricsEnabled()?.collect { _syncLyricsEnabled.value = it }
        }
    }

    fun setExcludeCallRecordings(exclude: Boolean) {
        _excludeCallRecordings.value = exclude
        viewModelScope.launch { repository?.saveExcludeCallRecordings(exclude) }
    }

    fun setExcludeVoiceRecordings(exclude: Boolean) {
        _excludeVoiceRecordings.value = exclude
        viewModelScope.launch { repository?.saveExcludeVoiceRecordings(exclude) }
    }

    fun toggleExcludeFolder(folderName: String) {
        val current = _excludedFolders.value
        val updated = if (folderName in current) current - folderName else current + folderName
        _excludedFolders.value = updated
        viewModelScope.launch { repository?.saveExcludedFolders(updated) }
    }

    fun restoreFolder(folderName: String) {
        val updated = _excludedFolders.value - folderName
        _excludedFolders.value = updated
        viewModelScope.launch { repository?.saveExcludedFolders(updated) }
    }

    fun setSyncLyricsEnabled(enabled: Boolean) {
        _syncLyricsEnabled.value = enabled
        viewModelScope.launch { repository?.saveSyncLyricsEnabled(enabled) }
    }

    fun saveLyrics(songId: Long, lyricsText: String) {
        viewModelScope.launch {
            repository?.saveLyrics(songId, lyricsText)
        }
    }

    fun fetchLyricsOnline(song: Song, onResult: ((Boolean) -> Unit)? = null) {
        viewModelScope.launch {
            _isFetchingLyrics.value = true
            val fetched = LyricsFetcher.fetchLyrics(song.title, song.artist)
            if (!fetched.isNullOrBlank()) {
                saveLyrics(song.id, fetched)
                onResult?.invoke(true)
            } else {
                onResult?.invoke(false)
            }
            _isFetchingLyrics.value = false
        }
    }

    fun setExcludeWhatsAppAudio(exclude: Boolean) {
        _excludeWhatsAppAudio.value = exclude
        viewModelScope.launch { repository?.saveExcludeWhatsAppAudio(exclude) }
    }

    private fun setupControllerListener(player: Player) {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePlaybackState(player)
                if (isPlaying) startProgressTracking(player) else stopProgressTracking()
            }
            override fun onMediaMetadataChanged(metadata: MediaMetadata) { updatePlaybackState(player) }
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                updateActiveQueue(player)
                updatePlaybackState(player)
            }
            override fun onShuffleModeEnabledChanged(enabled: Boolean) { updatePlaybackState(player) }
            override fun onRepeatModeChanged(mode: Int) { updatePlaybackState(player) }
            override fun onPlaybackParametersChanged(params: PlaybackParameters) { updatePlaybackState(player) }
            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) { updatePlaybackState(player) }
        })
        updatePlaybackState(player)
    }

    private var updateQueueJob: Job? = null

    private fun updateActiveQueue(player: Player) {
        updateQueueJob?.cancel()
        val currentSongs = _songs.value
        val itemCount = player.mediaItemCount
        if (itemCount == 0) {
            _activeQueue.value = emptyList()
            return
        }

        updateQueueJob = viewModelScope.launch(Dispatchers.Default) {
            val songMap = currentSongs.associateBy { it.id }
            val queue = ArrayList<QueueItem>(itemCount)
            for (i in 0 until itemCount) {
                val item = runCatching { player.getMediaItemAt(i) }.getOrNull() ?: break
                val mediaId = item.mediaId
                val songId = mediaId.split("|").firstOrNull()?.toLongOrNull()
                    ?: item.mediaMetadata.extras?.getLong("songId")
                
                val song = songMap[songId]
                if (song != null) {
                    queue.add(QueueItem(queueId = mediaId, song = song))
                }
            }
            _activeQueue.value = queue
        }
    }

    private fun updatePlaybackState(player: Player) {
        val mediaId = player.currentMediaItem?.mediaId ?: ""
        val songId = mediaId.split("|").firstOrNull()?.toLongOrNull()
        val currentSong = _songs.value.find { it.id == songId }

        if (currentSong != null && currentSong.id != _playbackState.value.currentSong?.id) {
            addToRecentlyPlayed(currentSong)
            incrementPlayCount(currentSong)
        }

        val hasValidItem = player.currentMediaItem != null && currentSong != null

        _playbackState.value = _playbackState.value.copy(
            isPlaying = if (hasValidItem) player.isPlaying else false,
            currentTitle = if (hasValidItem) (player.currentMediaItem?.mediaMetadata?.title?.toString() ?: "Not Playing") else "Not Playing",
            currentArtist = if (hasValidItem) (player.currentMediaItem?.mediaMetadata?.artist?.toString() ?: "") else "",
            currentDuration = if (hasValidItem) player.duration.coerceAtLeast(0L) else 0L,
            currentPosition = if (hasValidItem) player.currentPosition.coerceAtLeast(0L) else 0L,
            shuffleModeEnabled = player.shuffleModeEnabled,
            repeatMode = player.repeatMode,
            playbackSpeed = player.playbackParameters.speed,
            currentSong = currentSong
        )
    }

    private fun addToRecentlyPlayed(song: Song) {
        val updated = (_recentlyPlayed.value.toMutableList().apply { removeAll { it.id == song.id }; add(0, song) }).take(10)
        _recentlyPlayed.value = updated
        viewModelScope.launch { repository?.saveRecentlyPlayedIds(updated.map { it.id }) }
    }

    private fun incrementPlayCount(song: Song) {
        _songs.value = _songs.value.map { if (it.id == song.id) it.copy(playCount = it.playCount + 1) else it }
        viewModelScope.launch {
            repository?.let { repo ->
                val counts = repo.getPlayCounts().first().toMutableMap()
                counts[song.id] = (counts[song.id] ?: 0) + 1
                repo.savePlayCounts(counts)
            }
        }
    }

    private fun startProgressTracking(player: Player) {
        progressJob?.cancel()
        progressJob = viewModelScope.launch {
            while (true) {
                updatePlaybackState(player)
                delay(200)
            }
        }
    }

    private fun stopProgressTracking() { progressJob?.cancel() }

    fun onSearchQueryChanged(query: String) { _searchQuery.value = query }
    fun onSortOrderChanged(order: SortOrder) { _sortOrder.value = order }
    fun onSelectedTabChanged(index: Int) { _selectedTab.value = index }

    fun toggleFavorite(song: Song) {
        val updated = _songs.value.map { if (it.id == song.id) it.copy(isFavorite = !it.isFavorite) else it }
        _songs.value = updated
        val updatedSong = updated.find { it.id == song.id } ?: song
        viewModelScope.launch { repository?.saveFavorites(updated.filter { it.isFavorite }.map { it.id }.toSet()) }

        val controller = _controller.value
        val mediaId = controller?.currentMediaItem?.mediaId ?: ""
        val currentTag = mediaId.substringAfter('|').substringAfter('|')
            .ifEmpty { controller?.currentMediaItem?.mediaMetadata?.extras?.getString("tag") ?: "" }

        if (currentTag == "playlist|favorites") {
            if (updatedSong.isFavorite) {
                playbackManager?.playNext(updatedSong, tag = "playlist|favorites")
            } else {
                playbackManager?.removeSongFromQueue(updatedSong.id)
            }
        }
    }

    fun playSong(song: Song) = filteredSongs.value.let { list -> 
        val targetIndex = list.indexOfFirst { it.id == song.id }
        val index = if (targetIndex != -1) targetIndex else 0
        playbackManager?.play(list, index, false, tag = "context") 
    }
    fun shuffleAll() = playbackManager?.play(effectiveSongs.value, 0, true, tag = "context")
    
    fun playPlaylist(playlist: Playlist, song: Song? = null) {
        val list = _songs.value.filter { it.id in playlist.songIds }
        if (list.isEmpty()) return
        val targetIndex = if (song != null) list.indexOfFirst { it.id == song.id } else 0
        val index = if (targetIndex != -1) targetIndex else 0
        playbackManager?.play(list, index, false, tag = "playlist|${playlist.id}")
    }

    fun togglePlayPause() = playbackManager?.togglePlayPause()
    fun skipNext() = playbackManager?.skipNext()
    fun skipPrevious() = playbackManager?.skipPrevious()
    fun seekTo(pos: Long) = playbackManager?.seekTo(pos)
    fun toggleShuffle() = playbackManager?.toggleShuffle()
    fun setPlaybackSpeed(speed: Float) = playbackManager?.setSpeed(speed)
    fun toggleRepeat() = playbackManager?.toggleRepeat()

    fun setAsRingtone(context: Context, song: Song) {
        if (Settings.System.canWrite(context)) {
            try {
                RingtoneManager.setActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE, song.contentUri)
                Toast.makeText(context, "\"${song.title}\" set as ringtone", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(context, "Failed to set ringtone", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(context, "Please grant permission to modify system settings to set ringtone", Toast.LENGTH_LONG).show()
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun deleteSong(context: Context, song: Song, onIntentSenderRequired: (IntentSender) -> Unit, onDeleted: () -> Unit = {}) {
        viewModelScope.launch {
            playbackManager?.removeSongFromQueue(song.id)
            val intentSender = repository?.deleteSong(context, song)
            if (intentSender != null) {
                onIntentSenderRequired(intentSender)
            } else {
                loadSongs(context)
                onDeleted()
            }
        }
    }

    fun onSongDeleted(context: Context) {
        viewModelScope.launch {
            loadSongs(context)
        }
    }

    fun setSleepTimer(minutes: Int?) {
        sleepTimerJob?.cancel()
        if (minutes == null) {
            _playbackState.value = _playbackState.value.copy(sleepTimerRemaining = null)
            return
        }

        _playbackState.value = _playbackState.value.copy(sleepTimerRemaining = minutes)
        sleepTimerJob = viewModelScope.launch {
            var remaining = minutes
            while (remaining > 0) {
                delay(60000)
                remaining--
                _playbackState.value = _playbackState.value.copy(sleepTimerRemaining = remaining)
            }
            playbackManager?.pause()
            _playbackState.value = _playbackState.value.copy(sleepTimerRemaining = null)
        }
    }

    fun createPlaylist(name: String) {
        val cleaned = name.trim()
        if (cleaned.isBlank()) return
        val updated = _playlists.value + Playlist(name = cleaned)
        _playlists.value = updated
        viewModelScope.launch { repository?.savePlaylists(updated) }
    }

    fun addSongToPlaylist(song: Song, playlistId: String): Boolean {
        val playlist = _playlists.value.find { it.id == playlistId } ?: return false
        if (song.id in playlist.songIds) {
            return false
        }
        val updated = _playlists.value.map { if (it.id == playlistId) it.copy(songIds = it.songIds + song.id) else it }
        _playlists.value = updated
        viewModelScope.launch { repository?.savePlaylists(updated) }

        val controller = _controller.value
        val mediaId = controller?.currentMediaItem?.mediaId ?: ""
        val currentTag = mediaId.substringAfter('|').substringAfter('|')
            .ifEmpty { controller?.currentMediaItem?.mediaMetadata?.extras?.getString("tag") ?: "" }

        if (currentTag == "playlist|$playlistId") {
            playbackManager?.playNext(song, tag = "playlist|$playlistId")
        }

        return true
    }

    fun enqueueSong(song: Song) {
        playbackManager?.appendToQueue(song)
    }

    fun playNext(song: Song) {
        playbackManager?.playNext(song)
    }

    fun createQueue(name: String) {
        val cleaned = name.trim()
        if (cleaned.isBlank()) return
        val updated = _queues.value + Queue(name = cleaned)
        _queues.value = updated
        viewModelScope.launch { repository?.saveQueues(updated) }
    }

    fun addSongToQueue(song: Song, queueId: String) {
        val updated = _queues.value.map { if (it.id == queueId && song.id !in it.songIds) it.copy(songIds = it.songIds + song.id) else it }
        _queues.value = updated
        viewModelScope.launch { repository?.saveQueues(updated) }
        enqueueSong(song)
    }

    fun addSongToQueue(song: Song) {
        enqueueSong(song)
    }

    fun playQueue(queue: Queue, song: Song? = null) {
        val list = _songs.value.filter { it.id in queue.songIds }
        if (list.isEmpty()) return
        playbackManager?.play(list, if (song != null) list.indexOf(song).coerceAtLeast(0) else 0, false, tag = "context")
    }

    fun clearActiveQueue() {
        playbackManager?.clearQueue()
    }

    fun removeFromActiveQueue(queueItem: QueueItem) {
        val controller = _controller.value ?: return
        for (i in 0 until controller.mediaItemCount) {
            if (controller.getMediaItemAt(i).mediaId == queueItem.queueId) {
                playbackManager?.removeFromQueue(i)
                break
            }
        }
    }

    fun playFromActiveQueue(queueItem: QueueItem) {
        val controller = _controller.value ?: return
        for (i in 0 until controller.mediaItemCount) {
            if (controller.getMediaItemAt(i).mediaId == queueItem.queueId) {
                controller.seekTo(i, 0)
                controller.play()
                break
            }
        }
    }

    fun playExternalUri(uri: Uri) { playbackManager?.playUri(uri) }

    fun loadSongs(context: Context) {
        viewModelScope.launch {
            _isLoading.value = true
            try {
                _songs.value = repository?.fetchAllSongs() ?: emptyList()
                loadStoredMetadata()
                _controller.value?.let { player ->
                    updatePlaybackState(player)
                    updateActiveQueue(player)
                }
            } catch (e: Exception) {
                _songs.value = emptyList()
            } finally {
                _isLoading.value = false
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        playbackManager?.release()
        sleepTimerJob?.cancel()
        refreshJob?.cancel()
        mediaStoreObserver?.let { appContext?.contentResolver?.unregisterContentObserver(it) }
    }
}
