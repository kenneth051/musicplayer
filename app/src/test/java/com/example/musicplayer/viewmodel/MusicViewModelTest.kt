package com.example.musicplayer.viewmodel

import com.example.musicplayer.data.MusicRepository
import com.example.musicplayer.data.Playlist
import com.example.musicplayer.data.Song
import com.example.musicplayer.player.PlaybackManager
import io.mockk.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MusicViewModelTest {

    private val repository: MusicRepository = mockk()
    private val playbackManager: PlaybackManager = mockk(relaxed = true)
    private lateinit var viewModel: MusicViewModel
    
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        
        coEvery { repository.getPlaylists() } returns flowOf(emptyList())
        coEvery { repository.getQueues() } returns flowOf(emptyList())
        coEvery { repository.getRecentlyPlayedIds() } returns flowOf(emptyList())
        coEvery { repository.getExcludeWhatsAppAudio() } returns flowOf(true)
        coEvery { repository.getExcludeCallRecordings() } returns flowOf(true)
        coEvery { repository.getExcludeVoiceRecordings() } returns flowOf(true)
        coEvery { repository.getExcludedFolders() } returns flowOf(emptySet())
        coEvery { repository.getSyncLyricsEnabled() } returns flowOf(true)
        coEvery { repository.getLyrics() } returns flowOf(emptyMap())
        coEvery { repository.fetchAllSongs() } returns emptyList()
        
        viewModel = MusicViewModel(repository, playbackManager)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `loadSongs updates songs and isLoading state`() = runTest {
        val testSongs = listOf(
            Song(1, "Title 1", "Artist 1", mockk(), 100, "Album 1")
        )
        coEvery { repository.fetchAllSongs() } returns testSongs
        
        viewModel.loadSongs(mockk())
        advanceUntilIdle()
        
        assertEquals(testSongs, viewModel.songs.value)
        assertEquals(false, viewModel.isLoading.value)
    }

    @Test
    fun `onSearchQueryChanged updates filtered songs`() = runTest {
        val testSongs = listOf(
            Song(1, "Alpha", "Artist 1", mockk(), 100, "Album 1"),
            Song(2, "Beta", "Artist 2", mockk(), 100, "Album 2")
        )
        coEvery { repository.fetchAllSongs() } returns testSongs
        
        val collectJob = backgroundScope.launch {
            viewModel.filteredSongs.collect {}
        }
        
        viewModel.loadSongs(mockk())
        advanceUntilIdle()
        
        viewModel.onSearchQueryChanged("Alpha")
        advanceUntilIdle()
        
        val filtered = viewModel.filteredSongs.value
        assertEquals(1, filtered.size)
        assertEquals("Alpha", filtered[0].title)
        
        collectJob.cancel()
    }

    @Test
    fun `toggleFavorite calls repository to save`() = runTest {
        val song = Song(1, "Title", "Artist", mockk(), 100, "Album", isFavorite = false)
        
        coEvery { repository.fetchAllSongs() } returns listOf(song)
        coEvery { repository.saveFavorites(any()) } just Runs
        
        viewModel.loadSongs(mockk())
        advanceUntilIdle()
        
        viewModel.toggleFavorite(viewModel.songs.value[0])
        advanceUntilIdle()
        
        coVerify { repository.saveFavorites(setOf(1L)) }
        assertEquals(true, viewModel.songs.value[0].isFavorite)
    }

    @Test
    fun `createPlaylist adds to list and saves`() = runTest {
        coEvery { repository.savePlaylists(any()) } just Runs
        
        viewModel.createPlaylist("New Party Mix")
        advanceUntilIdle()
        
        assertEquals(1, viewModel.playlists.value.size)
        assertEquals("New Party Mix", viewModel.playlists.value[0].name)
        coVerify { repository.savePlaylists(any()) }
    }

    @Test
    fun `setSleepTimer updates state and then pauses playback after time`() = runTest {
        // Use a smaller time for testing if possible or mock delay
        viewModel.setSleepTimer(1) // 1 minute
        
        assertEquals(1, viewModel.playbackState.value.sleepTimerRemaining)
        
        // Advance time by 61 seconds to trigger the loop
        advanceTimeBy(61000)
        
        coVerify { playbackManager.pause() }
        assertNull(viewModel.playbackState.value.sleepTimerRemaining)
    }

    @Test
    fun `deleteSong removes song from playback queue and deletes from repository`() = runTest {
        val song = Song(1, "Title", "Artist", mockk(), 100, "Album")
        coEvery { repository.deleteSong(any(), song) } returns null
        coEvery { repository.fetchAllSongs() } returns emptyList()

        var onDeletedCalled = false
        viewModel.deleteSong(mockk(), song, onIntentSenderRequired = {}, onDeleted = { onDeletedCalled = true })
        advanceUntilIdle()

        coVerify { playbackManager.removeSongFromQueue(1L) }
        coVerify { repository.deleteSong(any(), song) }
        assertEquals(true, onDeletedCalled)
    }

    @Test
    fun `setSyncLyricsEnabled updates state and saves to repository`() = runTest {
        coEvery { repository.saveSyncLyricsEnabled(any()) } just Runs

        viewModel.setSyncLyricsEnabled(false)
        advanceUntilIdle()

        assertEquals(false, viewModel.syncLyricsEnabled.value)
        coVerify { repository.saveSyncLyricsEnabled(false) }
    }

    @Test
    fun `filterVoiceRecordings excludes timestamped audio files like 20261024_201714 aac`() = runTest {
        val musicSong = Song(1, "Track 1", "Artist 1", mockk(), 100, "Album 1", parentFolder = "Download", fullPath = "/storage/emulated/0/Download/song.mp3")
        val timestampRecording = Song(2, "20261024_201714", "Artist 2", mockk(), 100, "Album 2", parentFolder = "Download", fullPath = "/storage/emulated/0/Download/20261024_201714.aac")

        coEvery { repository.fetchAllSongs() } returns listOf(musicSong, timestampRecording)

        val collectJob = backgroundScope.launch {
            viewModel.filteredSongs.collect {}
        }

        viewModel.loadSongs(mockk())
        advanceUntilIdle()

        val filtered = viewModel.filteredSongs.value
        assertEquals(1, filtered.size)
        assertEquals(1L, filtered[0].id)

        collectJob.cancel()
    }

    @Test
    fun `toggleExcludeFolder excludes specific folder`() = runTest {
        coEvery { repository.saveExcludedFolders(any()) } just Runs
        val songInDownload = Song(1, "Track 1", "Artist 1", mockk(), 100, "Album 1", parentFolder = "Download", fullPath = "/storage/emulated/0/Download/song.mp3")

        coEvery { repository.fetchAllSongs() } returns listOf(songInDownload)

        val collectJob = backgroundScope.launch {
            viewModel.filteredSongs.collect {}
        }

        viewModel.loadSongs(mockk())
        advanceUntilIdle()

        viewModel.toggleExcludeFolder("Download")
        advanceUntilIdle()

        assertEquals(0, viewModel.filteredSongs.value.size)
        coVerify { repository.saveExcludedFolders(setOf("Download")) }

        collectJob.cancel()
    }
}
