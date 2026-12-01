package com.videohatak.player

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentSender
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import com.videohatak.player.core.model.VideoItem
import com.videohatak.player.core.playback.PlaybackMode
import com.videohatak.player.core.playback.PlaybackPositionManager
import com.videohatak.player.core.playback.PlaybackPreferencesRepositoryImpl
import com.videohatak.player.core.playback.PlayerOrientationMode
import com.videohatak.player.core.playback.VideoPlayerManager
import com.videohatak.player.core.playlist.db.TrashDatabaseStore
import com.videohatak.player.core.trash.model.TrashItem
import com.videohatak.player.core.trash.repository.GatewayRestoreRequestOutcome
import com.videohatak.player.core.trash.repository.GatewayTrashRequestOutcome
import com.videohatak.player.core.trash.repository.MediaStoreTrashState
import com.videohatak.player.core.trash.repository.SystemTrashGateway
import com.videohatak.player.core.trash.repository.TrashMoveResult
import com.videohatak.player.core.trash.repository.TrashRepositoryImpl
import com.videohatak.player.core.trash.repository.TrashRestoreResult
import com.videohatak.player.core.vault.model.VaultEntryState
import com.videohatak.player.core.vault.model.VaultVideo
import com.videohatak.player.core.vault.model.toVideoItem
import com.videohatak.player.core.vault.thumbnail.VaultThumbnailLoader
import com.videohatak.player.feature.player.PlayerViewModel
import com.videohatak.player.feature.player.resolveOrientationRestoreOnExitPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AuditDeferredFiveFixesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val tempFiles = mutableListOf<File>()
    private val activeScopes = mutableListOf<CoroutineScope>()
    private val activeManagers = mutableListOf<PlaybackPositionManager>()
    private val activePlayerManagers = mutableListOf<VideoPlayerManager>()
    private val activeViewModelStores = mutableListOf<ViewModelStore>()

    private fun testApp(): Application = RuntimeEnvironment.getApplication()

    private fun createScope(): CoroutineScope {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        activeScopes.add(scope)
        return scope
    }

    private fun createDataStore(scope: CoroutineScope, prefix: String = "deferred5_"): DataStore<Preferences> {
        val file = File.createTempFile(prefix, ".preferences_pb")
        file.deleteOnExit()
        tempFiles.add(file)
        return PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
    }

    private inline fun <reified T : ViewModel> createManagedViewModel(
        crossinline creator: () -> T
    ): T {
        val store = ViewModelStore().also { activeViewModelStores.add(it) }
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <VM : ViewModel> create(modelClass: Class<VM>): VM = creator() as VM
        }
        return ViewModelProvider(store, factory)[T::class.java]
    }

    private fun createDummyIntentSender(): IntentSender {
        return PendingIntent.getActivity(
            testApp(),
            0,
            Intent(),
            PendingIntent.FLAG_IMMUTABLE
        ).intentSender
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        VaultThumbnailLoader.clearAll(testApp())
    }

    @After
    fun tearDown() {
        try {
            VaultThumbnailLoader.clearAll(testApp())
            activeViewModelStores.forEach { runCatching { it.clear() } }
            activeViewModelStores.clear()
            activePlayerManagers.forEach { runCatching { it.release() } }
            activePlayerManagers.clear()
            runCatching { testDispatcher.scheduler.advanceUntilIdle() }
            runBlocking {
                activeManagers.forEach { runCatching { it.shutdown(500L) } }
                activeManagers.clear()
                activeScopes.forEach { scope ->
                    runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
                    runCatching { scope.cancel() }
                }
                activeScopes.clear()
            }
            runCatching { testDispatcher.scheduler.advanceUntilIdle() }
        } finally {
            Dispatchers.resetMain()
            tempFiles.forEach { if (it.exists()) it.delete() }
            tempFiles.clear()
        }
    }

    // -------------------------------------------------------------------------
    // Fix 1: Main UI Static Portrait + Preserved PlayerOrientationMode
    // -------------------------------------------------------------------------

    @Test
    fun fix1_mainUiLockedPortrait_playerModesPreserved_andExitRestoresPortrait() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, MainActivity.MAIN_APP_ORIENTATION)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, PlayerOrientationMode.PORTRAIT.activityOrientation)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, PlayerOrientationMode.LANDSCAPE.activityOrientation)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR, PlayerOrientationMode.AUTO.activityOrientation)

        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            resolveOrientationRestoreOnExitPlayer(
                isMainActivity = true,
                orientationBeforePlayer = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            )
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            MainActivity.resolveOrientationSyncTarget(
                isInPlayerScreen = false,
                currentRequestedOrientation = PlayerOrientationMode.AUTO.activityOrientation
            )
        )
        assertNull(
            MainActivity.resolveOrientationSyncTarget(
                isInPlayerScreen = true,
                currentRequestedOrientation = PlayerOrientationMode.LANDSCAPE.activityOrientation
            )
        )
    }

    // -------------------------------------------------------------------------
    // Fixes 2 & 3: MediaStore Trash Consent, Rejection, Sync & Restore
    // -------------------------------------------------------------------------

    private class InMemoryTrashDbStore : TrashDatabaseStore {
        val rows = linkedMapOf<Long, TrashItem>()
        private var nextId = 1L

        override fun insertTrashItem(item: TrashItem): Long {
            val id = if (item.id > 0L) item.id else nextId++
            if (id >= nextId) nextId = id + 1L
            rows[id] = item.copy(id = id)
            return id
        }

        override fun getAllTrashItems(): List<TrashItem> =
            rows.values.sortedByDescending { it.trashedAtEpochMs }

        override fun deleteTrashItemById(id: Long): Int =
            if (rows.remove(id) != null) 1 else 0

        override fun clearAllTrashItems(): Int {
            val count = rows.size
            rows.clear()
            return count
        }
    }

    private class FakeSystemTrashGateway(
        private val intentSender: IntentSender
    ) : SystemTrashGateway {
        val states = mutableMapOf<String, MediaStoreTrashState>()
        val externalTrashed = mutableListOf<TrashItem>()
        var silentTrashAllowed = false
        var consentGrantedPendingMove = false
        var consentGrantedPendingRestore = false

        override fun requestMoveToTrash(videos: List<VideoItem>): GatewayTrashRequestOutcome {
            if (videos.isEmpty()) {
                return GatewayTrashRequestOutcome.Failed("لا توجد مقاطع صالحة للنقل إلى سلة المحذوفات")
            }
            val alreadyTrashed = mutableListOf<VideoItem>()
            val appManaged = mutableListOf<VideoItem>()
            var missing = 0
            for (v in videos) {
                when (states[v.contentUri.toString()]) {
                    MediaStoreTrashState.NOT_FOUND -> missing++
                    MediaStoreTrashState.TRASHED -> alreadyTrashed.add(v)
                    else -> {
                        if (silentTrashAllowed) {
                            states[v.contentUri.toString()] = MediaStoreTrashState.TRASHED
                            alreadyTrashed.add(v)
                        } else {
                            appManaged.add(v)
                        }
                    }
                }
            }
            if (alreadyTrashed.isEmpty() && appManaged.isEmpty()) {
                return GatewayTrashRequestOutcome.Failed(
                    if (missing > 0) "ملف الفيديو غير موجود على الجهاز"
                    else "تعذر نقل الفيديو إلى سلة المحذوفات"
                )
            }
            return GatewayTrashRequestOutcome.Completed(
                trashedVideos = alreadyTrashed,
                localOnlyVideos = appManaged,
                failedCount = missing
            )
        }

        override fun verifyMovedToTrash(videos: List<VideoItem>): List<VideoItem> {
            return videos.filter { video ->
                if (consentGrantedPendingMove) {
                    states[video.contentUri.toString()] = MediaStoreTrashState.TRASHED
                }
                states[video.contentUri.toString()] == MediaStoreTrashState.TRASHED
            }
        }

        override fun requestRestoreFromTrash(item: TrashItem): GatewayRestoreRequestOutcome {
            return when (states[item.contentUri]) {
                MediaStoreTrashState.NOT_FOUND -> GatewayRestoreRequestOutcome.MissingOnDevice
                MediaStoreTrashState.ACTIVE -> GatewayRestoreRequestOutcome.Restored
                MediaStoreTrashState.TRASHED -> GatewayRestoreRequestOutcome.NeedsConsent(intentSender)
                else -> GatewayRestoreRequestOutcome.Failed("تعذر التحقق من حالة الملف")
            }
        }

        override fun verifyRestoredToActive(item: TrashItem): GatewayRestoreRequestOutcome {
            if (states[item.contentUri] == MediaStoreTrashState.NOT_FOUND) {
                return GatewayRestoreRequestOutcome.MissingOnDevice
            }
            if (consentGrantedPendingRestore) {
                states[item.contentUri] = MediaStoreTrashState.ACTIVE
                externalTrashed.removeAll { it.contentUri == item.contentUri }
                return GatewayRestoreRequestOutcome.Restored
            }
            return GatewayRestoreRequestOutcome.NeedsConsent(intentSender)
        }

        override fun queryExternallyTrashedItems(): List<TrashItem> = externalTrashed.toList()

        override fun inspectMediaStoreTrashState(contentUri: String): MediaStoreTrashState =
            states[contentUri] ?: MediaStoreTrashState.UNVERIFIABLE
    }

    @Test
    fun fix2_mediaStoreTrashMovesWithoutConsentDialog_andSurvivesRefreshWhileActive() = runTest(testDispatcher) {
        val db = InMemoryTrashDbStore()
        val gateway = FakeSystemTrashGateway(createDummyIntentSender())
        val repo = TrashRepositoryImpl(dbStore = db, systemTrashGateway = gateway, ioDispatcher = testDispatcher)

        val video = VideoItem(
            id = 101L,
            contentUri = Uri.parse("content://media/external/video/media/101"),
            title = "اختبار السلة",
            displayName = "trash_test.mp4",
            durationMs = 15_000L,
            sizeBytes = 2_048L,
            path = "/storage/emulated/0/Movies/trash_test.mp4"
        )
        gateway.states[video.contentUri.toString()] = MediaStoreTrashState.ACTIVE

        // Step 1: Move completes immediately without OS consent dialog
        val moved = repo.moveVideosToTrash(listOf(video))
        assertTrue("Expected Moved without consent dialog, got $moved", moved is TrashMoveResult.Moved)
        assertEquals(1, repo.trashItems.value.size)
        assertTrue(video.contentUri.toString() in repo.trashedUris.value)

        // Step 2: Refresh MUST preserve app-managed trashed items whose OS state stays ACTIVE
        repo.refresh()
        assertEquals(1, repo.trashItems.value.size)

        // Step 3: Restoring app-managed ACTIVE item succeeds immediately without consent dialog
        val trashId = repo.trashItems.value.first().id
        val restored = repo.restoreFromSystemTrash(trashId)
        assertTrue(restored is TrashRestoreResult.Restored)
        assertTrue(repo.trashItems.value.isEmpty())
    }

    @Test
    fun fix3_refreshDiscoversExternalTrash_prunesExternalRestore_andRestoreRequiresSystemSuccess() = runTest(testDispatcher) {
        val db = InMemoryTrashDbStore()
        val gateway = FakeSystemTrashGateway(createDummyIntentSender())
        val externalUri = "content://media/external/video/media/301"
        val externalItem = TrashItem(
            id = 0L,
            videoId = 301L,
            title = "محذوف خارجي",
            displayName = "external_trashed.mp4",
            durationMs = 20_000L,
            sizeBytes = 4_096L,
            mimeType = "video/mp4",
            bucketId = "movies",
            bucketDisplayName = "Movies",
            width = 1920,
            height = 1080,
            dateAddedSec = 1_700_000_000L,
            contentUri = externalUri,
            filePath = "/storage/emulated/0/Movies/external_trashed.mp4",
            trashedAtEpochMs = 1_750_000_000_000L
        )
        gateway.externalTrashed.add(externalItem)
        gateway.states[externalUri] = MediaStoreTrashState.TRASHED

        val repo = TrashRepositoryImpl(dbStore = db, systemTrashGateway = gateway, ioDispatcher = testDispatcher)
        repo.refresh()

        assertEquals(1, repo.trashItems.value.size)
        val discoveredId = repo.trashItems.value.first().id

        // External OS-trashed item requires OS consent when silent update is forbidden -> denied preserves DB row
        val restoreReq = repo.restoreFromSystemTrash(discoveredId)
        assertTrue(restoreReq is TrashRestoreResult.RequiresUserConsent)
        assertEquals(1, repo.trashItems.value.size)

        val deniedRestore = repo.finalizeRestoreFromTrashAfterConsent(discoveredId, granted = false)
        assertTrue(deniedRestore is TrashRestoreResult.Failed)
        assertEquals(1, repo.trashItems.value.size)

        // Grant consent -> system restores file -> DB row deleted
        gateway.consentGrantedPendingRestore = true
        val restored = repo.finalizeRestoreFromTrashAfterConsent(discoveredId, granted = true)
        assertTrue(restored is TrashRestoreResult.Restored)
        assertTrue(repo.trashItems.value.isEmpty())

        // External trash item restored in system Gallery is pruned automatically on refresh
        val externalRestoredUri = "content://media/external/video/media/303"
        gateway.externalTrashed.add(externalItem.copy(videoId = 303L, contentUri = externalRestoredUri))
        gateway.states[externalRestoredUri] = MediaStoreTrashState.TRASHED
        repo.refresh()
        assertTrue(repo.trashItems.value.any { it.contentUri == externalRestoredUri })
        gateway.externalTrashed.removeAll { it.contentUri == externalRestoredUri }
        gateway.states[externalRestoredUri] = MediaStoreTrashState.ACTIVE
        repo.refresh()
        assertTrue(repo.trashItems.value.none { it.contentUri == externalRestoredUri })

        // Seed stale DB record whose MediaStore state was permanently deleted externally -> refresh prunes it
        val missingUri = "content://media/external/video/media/302"
        db.insertTrashItem(externalItem.copy(id = 99L, videoId = 302L, contentUri = missingUri))
        gateway.states[missingUri] = MediaStoreTrashState.NOT_FOUND
        repo.refresh()
        assertTrue(repo.trashItems.value.none { it.contentUri == missingUri })
    }

    // -------------------------------------------------------------------------
    // Fix 4: Isolated VaultThumbnailLoader Cache & Immediate Lock Wipe
    // -------------------------------------------------------------------------

    @Test
    fun fix4_vaultThumbnailLoader_blocksWhenLocked_wipesCacheAndTmpDirImmediately() = runTest(testDispatcher) {
        val video = VaultVideo(
            id = 42L,
            displayName = "خاص",
            originalSizeBytes = 1024L,
            encryptedSizeBytes = 1280L,
            durationMs = 5_000L,
            relativeEncryptedPath = "vault_42.enc",
            createdAtEpochMs = 1_750_000_000_000L,
            vaultState = VaultEntryState.ORIGINAL_DELETED_VERIFIED
        )
        val sampleBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        var unlocked = false

        // When locked, decoding MUST NOT return or cache anything
        val lockedResult = VaultThumbnailLoader.loadThumbnailInternal(
            video = video,
            isUnlockedProvider = { unlocked },
            ioDispatcher = testDispatcher,
            decoder = { sampleBmp }
        )
        assertNull(lockedResult)
        assertNull(VaultThumbnailLoader.getCached(video.id, isUnlocked = false))

        // When unlocked, decodes and caches by video.id
        unlocked = true
        val unlockedResult = VaultThumbnailLoader.loadThumbnailInternal(
            video = video,
            isUnlockedProvider = { unlocked },
            ioDispatcher = testDispatcher,
            decoder = { sampleBmp }
        )
        assertNotNull(unlockedResult)
        assertNotNull(VaultThumbnailLoader.getCached(video.id, isUnlocked = true))

        // Simulate private scratch temp dir file and verify clearAll wipes both LRU and scratch files
        val tmpDir = File(testApp().cacheDir, "vault_thumb_tmp").apply { mkdirs() }
        val scratchFile = File(tmpDir, "leftover.tmp").apply { writeText("secret") }

        unlocked = false
        VaultThumbnailLoader.clearAll(testApp())

        assertNull(VaultThumbnailLoader.getCached(video.id, isUnlocked = true))
        assertFalse(scratchFile.exists())
    }

    // -------------------------------------------------------------------------
    // Fix 5: Next/Previous Vault Queue Navigation with Strict Isolation
    // -------------------------------------------------------------------------

    private class VaultTestExoPlayer : InvocationHandler {
        var currentPosition: Long = 0L
        var duration: Long = 60_000L
        var currentMediaItemIndex: Int = 0
        var playbackState: Int = Player.STATE_READY
        var isPlaying: Boolean = false
        var repeatMode: Int = Player.REPEAT_MODE_OFF
        var shuffleModeEnabled: Boolean = false
        var pauseAtEndOfMediaItems: Boolean = false
        var playWhenReady: Boolean = false
        val mediaItems = mutableListOf<MediaItem>()
        val listeners = mutableListOf<Player.Listener>()

        val exoPlayer: ExoPlayer = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java),
            this
        ) as ExoPlayer

        override fun invoke(proxy: Any?, method: Method, args: Array<out Any>?): Any? {
            val nonNullArgs = args ?: emptyArray()
            return when (method.name) {
                "addListener" -> {
                    listeners.add(nonNullArgs[0] as Player.Listener)
                    null
                }
                "removeListener" -> {
                    listeners.remove(nonNullArgs[0] as Player.Listener)
                    null
                }
                "getCurrentPosition" -> currentPosition
                "getDuration" -> duration
                "getBufferedPosition" -> 0L
                "getCurrentMediaItemIndex" -> currentMediaItemIndex
                "getPlaybackState" -> playbackState
                "isPlaying" -> isPlaying
                "play" -> {
                    isPlaying = true
                    null
                }
                "pause" -> {
                    isPlaying = false
                    null
                }
                "stop" -> {
                    isPlaying = false
                    null
                }
                "clearMediaItems" -> {
                    mediaItems.clear()
                    null
                }
                "setMediaItems" -> {
                    @Suppress("UNCHECKED_CAST")
                    val items = nonNullArgs[0] as List<MediaItem>
                    mediaItems.clear()
                    mediaItems.addAll(items)
                    if (nonNullArgs.size >= 2) currentMediaItemIndex = nonNullArgs[1] as Int
                    if (nonNullArgs.size >= 3) currentPosition = nonNullArgs[2] as Long
                    null
                }
                "setMediaItem" -> {
                    mediaItems.clear()
                    mediaItems.add(nonNullArgs[0] as MediaItem)
                    currentMediaItemIndex = 0
                    null
                }
                "setShuffleOrder" -> null
                "setShuffleModeEnabled" -> {
                    shuffleModeEnabled = nonNullArgs[0] as Boolean
                    null
                }
                "getShuffleModeEnabled" -> shuffleModeEnabled
                "setRepeatMode" -> {
                    repeatMode = nonNullArgs[0] as Int
                    null
                }
                "getRepeatMode" -> repeatMode
                "setPauseAtEndOfMediaItems" -> {
                    pauseAtEndOfMediaItems = nonNullArgs[0] as Boolean
                    null
                }
                "getPauseAtEndOfMediaItems" -> pauseAtEndOfMediaItems
                "setPlayWhenReady" -> {
                    playWhenReady = nonNullArgs[0] as Boolean
                    null
                }
                "getPlayWhenReady" -> playWhenReady
                "getPlaybackParameters" -> PlaybackParameters(1f)
                "hasNextMediaItem" -> currentMediaItemIndex < mediaItems.size - 1
                "hasPreviousMediaItem" -> currentMediaItemIndex > 0
                "seekToNextMediaItem" -> {
                    if (currentMediaItemIndex < mediaItems.size - 1) {
                        currentMediaItemIndex++
                        val item = mediaItems[currentMediaItemIndex]
                        listeners.forEach {
                            it.onMediaItemTransition(item, Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
                        }
                    }
                    null
                }
                "seekToPreviousMediaItem" -> {
                    if (currentMediaItemIndex > 0) {
                        currentMediaItemIndex--
                        val item = mediaItems[currentMediaItemIndex]
                        listeners.forEach {
                            it.onMediaItemTransition(item, Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
                        }
                    }
                    null
                }
                "getMediaItemCount" -> mediaItems.size
                "getCurrentMediaItem" -> mediaItems.getOrNull(currentMediaItemIndex)
                "seekTo" -> {
                    currentPosition = if (nonNullArgs.size == 1) nonNullArgs[0] as Long else nonNullArgs[1] as Long
                    null
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === nonNullArgs.getOrNull(0)
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Double::class.javaPrimitiveType -> 0.0
                    else -> null
                }
            }
        }
    }

    @Test
    fun fix5_vaultPlaybackQueuesVaultVideos_supportsNextPrevious_andPreservesStrictIsolation() = runBlocking {
        val scope = createScope()
        val prefsRepo = PlaybackPreferencesRepositoryImpl(createDataStore(scope, "fix5_"))
        val posManager = PlaybackPositionManager(prefsRepo, scope).also { activeManagers.add(it) }
        val fakePlayer = VaultTestExoPlayer()
        val playerManager = VideoPlayerManager.createForTesting(fakePlayer.exoPlayer).also {
            activePlayerManagers.add(it)
        }
        val vm = createManagedViewModel {
            PlayerViewModel(testApp(), playerManager, prefsRepo, posManager, null, null)
        }

        val v1 = VaultVideo(1L, "السر الأول", 100L, 128L, 10_000L, relativeEncryptedPath = "v1.enc", createdAtEpochMs = 1L).toVideoItem()
        val v2 = VaultVideo(2L, "السر الثاني", 100L, 128L, 20_000L, relativeEncryptedPath = "v2.enc", createdAtEpochMs = 2L).toVideoItem()
        val v3 = VaultVideo(3L, "السر الثالث", 100L, 128L, 30_000L, relativeEncryptedPath = "v3.enc", createdAtEpochMs = 3L).toVideoItem()
        val strayPublic = VideoItem(
            id = 999L,
            contentUri = Uri.parse("content://media/external/video/media/999"),
            title = "Public Video",
            displayName = "public.mp4"
        )

        // Launch starting at v2 inside mixed list -> strayPublic MUST be filtered out cleanly
        vm.playVideoInContext(v2, listOf(v1, v2, strayPublic, v3))
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(3, fakePlayer.mediaItems.size)
        assertEquals(1, fakePlayer.currentMediaItemIndex)
        assertTrue(vm.uiState.value.hasNextMediaItem)
        assertTrue(vm.uiState.value.hasPreviousMediaItem)
        assertEquals("السر الثاني", vm.uiState.value.title)
        assertNull(vm.uiState.value.activePlaylistId)

        // All queued MediaItems keep privacy-masked metadata (never expose private titles to MediaSession/OS)
        fakePlayer.mediaItems.forEach { mediaItem ->
            assertNull(mediaItem.mediaMetadata.title)
        }

        // Next -> switches cleanly to v3
        assertTrue(vm.nextTrack())
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(v3.contentUri, vm.uiState.value.mediaUri)
        assertEquals(v3.id, vm.currentVideo?.id)
        assertEquals("السر الثالث", vm.uiState.value.title)
        assertFalse(vm.uiState.value.hasNextMediaItem)
        assertTrue(vm.uiState.value.hasPreviousMediaItem)

        // Previous twice -> switches back to v1
        assertTrue(vm.previousTrack())
        assertTrue(vm.previousTrack())
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(v1.contentUri, vm.uiState.value.mediaUri)
        assertEquals(v1.id, vm.currentVideo?.id)
        assertEquals("السر الأول", vm.uiState.value.title)
        assertTrue(vm.uiState.value.hasNextMediaItem)
        assertFalse(vm.uiState.value.hasPreviousMediaItem)

        // Public queue excludes stray Vault items
        val publicQueue = listOf(
            strayPublic,
            strayPublic.copy(id = 1000L, contentUri = Uri.parse("content://media/external/video/media/1000")),
            v1
        )
        vm.playVideoInContext(strayPublic, publicQueue)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, fakePlayer.mediaItems.size)
        assertTrue(fakePlayer.mediaItems.none { it.localConfiguration?.uri?.scheme == "vault" })
    }
}
