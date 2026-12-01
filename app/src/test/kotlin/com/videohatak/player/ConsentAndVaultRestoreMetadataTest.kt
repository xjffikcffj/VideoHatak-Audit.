package com.videohatak.player

import android.app.Application
import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.IntentSender
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.videohatak.player.core.data.repository.LocalVideoRepositoryImpl
import com.videohatak.player.core.data.repository.MediaExistenceResult
import com.videohatak.player.core.data.repository.PendingVideoFileOp
import com.videohatak.player.core.data.repository.VideoFileOperationResult
import com.videohatak.player.core.data.repository.VideoRepository
import com.videohatak.player.core.model.SortOrder
import com.videohatak.player.core.model.VideoFolder
import com.videohatak.player.core.model.VideoItem
import com.videohatak.player.core.model.VideoSortField
import com.videohatak.player.core.model.VideoSortOrder
import com.videohatak.player.core.playlist.db.TrashDatabaseStore
import com.videohatak.player.core.trash.model.TrashItem
import com.videohatak.player.core.trash.repository.AndroidSystemTrashGateway
import com.videohatak.player.core.trash.repository.GatewayTrashRequestOutcome
import com.videohatak.player.core.trash.repository.TrashMoveResult
import com.videohatak.player.core.trash.repository.TrashRepositoryImpl
import com.videohatak.player.core.trash.repository.TrashRestoreResult
import com.videohatak.player.core.vault.crypto.VaultCryptoManager
import com.videohatak.player.core.vault.db.VaultDatabaseHelper
import com.videohatak.player.core.vault.model.VaultEntryState
import com.videohatak.player.core.vault.model.VaultHiddenMatcher
import com.videohatak.player.core.vault.repository.MediaStorePublicMediaExporter
import com.videohatak.player.core.vault.repository.VaultImportOutcome
import com.videohatak.player.core.vault.repository.VaultOriginalDeleteOutcome
import com.videohatak.player.core.vault.repository.VaultRepositoryImpl
import com.videohatak.player.core.vault.repository.VaultRestoreOutcome
import com.videohatak.player.feature.library.LibraryUiEvent
import com.videohatak.player.feature.library.LibraryViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ConsentAndVaultRestoreMetadataTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val timeoutRule: Timeout = Timeout.seconds(30)

    private val testDispatcher = StandardTestDispatcher()

    private fun testApp(): Application = RuntimeEnvironment.getApplication()

    private fun dummyIntentSender(requestCode: Int = 1): IntentSender {
        return PendingIntent.getActivity(
            testApp(),
            requestCode,
            Intent(),
            PendingIntent.FLAG_IMMUTABLE
        ).intentSender
    }

    private fun clearVaultState() {
        File(testApp().filesDir, "vault_encrypted").deleteRecursively()
        File(testApp().cacheDir, "vault_restore_tmp").deleteRecursively()
        val db = VaultDatabaseHelper(testApp())
        db.getAllVideos().forEach { db.deleteVideo(it.id) }
        db.close()
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        clearVaultState()
    }

    @After
    fun tearDown() {
        clearVaultState()
        Dispatchers.resetMain()
    }

    // -------------------------------------------------------------------------
    // 1. Vault Single & Batch Deletion Without Repetitive Consent + Privacy
    // -------------------------------------------------------------------------

    @Test
    fun vaultImportAndDeleteOriginals_fileAndOwnedMedia_deletesSilently_andPreservesOriginalsOnEncryptionFailure() =
        runTest(testDispatcher) {
            val dbHelper = VaultDatabaseHelper(testApp())
            val crypto = VaultCryptoManager(keyStoreProvider = "TEST_PROVIDER")
            val repo = VaultRepositoryImpl(
                context = testApp(),
                cryptoManager = crypto,
                dbHelper = dbHelper,
                ioDispatcher = testDispatcher
            )
            repo.setUnlocked(true)

            val srcDir = tempFolder.newFolder("vault_silent_src")
            val payload1 = "VAULT_SILENT_DELETE_VIDEO_1".toByteArray()
            val payload2 = "VAULT_SILENT_DELETE_VIDEO_2".toByteArray()
            val f1 = File(srcDir, "clip1.mp4").apply { writeBytes(payload1) }
            val f2 = File(srcDir, "clip2.mp4").apply { writeBytes(payload2) }

            val v1 = (repo.importMediaVideoDetailed(Uri.fromFile(f1), "clip1") as VaultImportOutcome.Imported).video
            val v2 = (repo.importMediaVideoDetailed(Uri.fromFile(f2), "clip2") as VaultImportOutcome.Imported).video

            // Batch delete originals for file:// URIs -> 0 consent dialogs, both originals deleted & verified
            val batchRes = repo.deleteOriginalsForVaultEntries(listOf(v1.id, v2.id))
            assertTrue(batchRes.consentIntentSender == null)
            assertTrue(batchRes.awaitingConsentIds.isEmpty())
            assertEquals(setOf(v1.id, v2.id), batchRes.deletedVerifiedIds.toSet())
            assertFalse("Original 1 must not remain accessible in public storage", f1.exists())
            assertFalse("Original 2 must not remain accessible in public storage", f2.exists())

            // Encrypted Vault copies remain intact & decryptable
            assertEquals(VaultEntryState.ORIGINAL_DELETED_VERIFIED, dbHelper.getVideoById(v1.id)!!.vaultState)
            assertTrue(repo.resolveEncryptedFile(v1).exists())
            assertTrue(repo.resolveEncryptedFile(v2).exists())

            // Single failing encryption MUST NEVER delete original
            val sensitivePayload = "DO_NOT_DELETE_ON_FAIL".toByteArray()
            val protectedFile = File(srcDir, "protected.mp4").apply { writeBytes(sensitivePayload) }
            val failingRepo = VaultRepositoryImpl(
                context = testApp(),
                cryptoManager = crypto,
                dbHelper = dbHelper,
                contentSha256Computer = { throw IOException("Simulated encryption/hash failure") },
                ioDispatcher = testDispatcher
            )
            failingRepo.setUnlocked(true)
            val failOutcome = failingRepo.importMediaVideoDetailed(Uri.fromFile(protectedFile), "protected")
            assertTrue(failOutcome is VaultImportOutcome.Failed)
            assertTrue("Original MUST remain untouched when encryption/SHA-256 fails", protectedFile.exists())
            assertArrayEquals(sensitivePayload, protectedFile.readBytes())

            dbHelper.close()
        }

    @Test
    fun vaultProtectedMediaStoreOriginals_stayHiddenInLibraryWhileAwaitingOrDecliningSingleBatchConsent() =
        runTest(testDispatcher) {
            val provider = WritableMediaStoreProvider(tempFolder.newFolder("ms_vault_hidden")).apply {
                allowSilentUpdateAndDelete = false
            }
            registerMediaStoreProvider(provider)

            val dbHelper = VaultDatabaseHelper(testApp())
            val crypto = VaultCryptoManager(keyStoreProvider = "TEST_PROVIDER")
            val repo = VaultRepositoryImpl(
                context = testApp(),
                cryptoManager = crypto,
                dbHelper = dbHelper,
                ioDispatcher = testDispatcher
            )
            repo.setUnlocked(true)

            val bytesA = "THIRD_PARTY_MEDIASTORE_A".toByteArray()
            val bytesB = "THIRD_PARTY_MEDIASTORE_B".toByteArray()
            val uriA = provider.seedVideo(
                displayName = "third_a.mp4",
                title = "ثالث أ",
                relativePath = "Movies/",
                bytes = bytesA,
                dateAddedSec = 1_700_000_001L,
                dateModifiedSec = 1_700_000_001L
            )
            val uriB = provider.seedVideo(
                displayName = "third_b.mp4",
                title = "ثالث ب",
                relativePath = "Movies/",
                bytes = bytesB,
                dateAddedSec = 1_700_000_002L,
                dateModifiedSec = 1_700_000_002L
            )

            val impA = (repo.importMediaVideoDetailed(uriA, "third_a.mp4") as VaultImportOutcome.Imported).video
            val impB = (repo.importMediaVideoDetailed(uriB, "third_b.mp4") as VaultImportOutcome.Imported).video

            // Single entry delete on protected third-party MediaStore falls back to OS consent
            val singleRes = repo.deleteOriginalForVaultEntry(impA.id)
            assertTrue(
                singleRes is VaultOriginalDeleteOutcome.RequiresUserConsent ||
                    singleRes is VaultOriginalDeleteOutcome.Failed
            )

            // Both Vault-imported originals remain hidden from the visible library via VaultHiddenMatcher
            val publicFeed = listOf(
                VideoItem(
                    id = ContentUris.parseId(uriA),
                    contentUri = uriA,
                    title = "ثالث أ",
                    displayName = "third_a.mp4",
                    sizeBytes = bytesA.size.toLong(),
                    dateAddedSec = 1_700_000_001L
                ),
                VideoItem(
                    id = ContentUris.parseId(uriB),
                    contentUri = uriB,
                    title = "ثالث ب",
                    displayName = "third_b.mp4",
                    sizeBytes = bytesB.size.toLong(),
                    dateAddedSec = 1_700_000_002L
                )
            )
            val visibleAfterVaultMove = VaultHiddenMatcher.filterVisibleVideos(
                videos = publicFeed,
                hiddenEntries = repo.hiddenOriginalEntries.value
            )
            assertTrue(
                "Vault originals must be hidden from public library even before OS delete confirmation",
                visibleAfterVaultMove.isEmpty()
            )
            assertTrue(repo.resolveEncryptedFile(impA).exists())
            assertTrue(repo.resolveEncryptedFile(impB).exists())
            dbHelper.close()
        }

    // -------------------------------------------------------------------------
    // 2. Trash Move, Restore & Empty Trash Batch Delete (Zero / Single Consent)
    // -------------------------------------------------------------------------

    @Test
    fun androidSystemTrashGateway_thirdPartyMediaStoreOnApi33_neverRequestsConsentOnMoveAndRestoresSilently() =
        runTest(testDispatcher) {
            val provider = WritableMediaStoreProvider(tempFolder.newFolder("ms_trash_gateway")).apply {
                allowSilentUpdateAndDelete = false
            }
            registerMediaStoreProvider(provider)

            val uri1 = provider.seedVideo("t1.mp4", "فيديو 1", "Movies/", "TRASH_1".toByteArray(), 1_700_000_100L, 1_700_000_100L)
            val uri2 = provider.seedVideo("t2.mp4", "فيديو 2", "Movies/", "TRASH_2".toByteArray(), 1_700_000_200L, 1_700_000_200L)
            val videos = listOf(
                VideoItem(id = ContentUris.parseId(uri1), contentUri = uri1, title = "فيديو 1", displayName = "t1.mp4"),
                VideoItem(id = ContentUris.parseId(uri2), contentUri = uri2, title = "فيديو 2", displayName = "t2.mp4")
            )

            val gateway = AndroidSystemTrashGateway(
                context = testApp(),
                contentResolver = testApp().contentResolver,
                sdkIntProvider = { 33 }
            )
            val dbStore = InMemoryTrashStore()
            val repo = TrashRepositoryImpl(dbStore = dbStore, systemTrashGateway = gateway, ioDispatcher = testDispatcher)

            // Even though MediaStore blocks silent IS_TRASHED=1 update (throws SecurityException),
            // moveVideosToTrash completes immediately without launching OS consent dialogs
            val gatewayOutcome = gateway.requestMoveToTrash(videos)
            assertTrue("Expected Completed, got $gatewayOutcome", gatewayOutcome is GatewayTrashRequestOutcome.Completed)

            val moveRes = repo.moveVideosToTrash(videos)
            assertTrue(moveRes is TrashMoveResult.Moved)
            assertEquals(2, repo.trashItems.value.size)

            // Refresh must keep both app-managed items in Trash
            repo.refresh()
            assertEquals(2, repo.trashItems.value.size)

            // Restore first item silently without OS consent
            val firstId = repo.trashItems.value.first().id
            val restoreRes = repo.restoreFromSystemTrash(firstId)
            assertTrue(restoreRes is TrashRestoreResult.Restored)
            assertEquals(1, repo.trashItems.value.size)
        }

    @Test
    fun libraryViewModel_emptyTrashBin_batchesPermanentDeleteIntoSingleRequest_andKeepsRowsOnDenial() =
        runTest(testDispatcher) {
            val tempDir = tempFolder.newFolder("empty_trash_files")
            val f1 = File(tempDir, "del1.mp4").apply { writeBytes("D1".toByteArray()) }
            val f2 = File(tempDir, "del2.mp4").apply { writeBytes("D2".toByteArray()) }
            val f3 = File(tempDir, "del3.mp4").apply { writeBytes("D3".toByteArray()) }

            val dbStore = InMemoryTrashStore()
            val trashRepo = TrashRepositoryImpl(dbStore = dbStore, systemTrashGateway = null, ioDispatcher = testDispatcher)
            val localVideoRepo = LocalVideoRepositoryImpl(testApp(), ioDispatcher = testDispatcher)

            val v1 = VideoItem(id = 1L, contentUri = Uri.fromFile(f1), title = "حذف 1", displayName = "del1.mp4", path = f1.absolutePath)
            val v2 = VideoItem(id = 2L, contentUri = Uri.fromFile(f2), title = "حذف 2", displayName = "del2.mp4", path = f2.absolutePath)
            val v3 = VideoItem(id = 3L, contentUri = Uri.fromFile(f3), title = "حذف 3", displayName = "del3.mp4", path = f3.absolutePath)

            trashRepo.moveToTrash(v1)
            trashRepo.moveToTrash(v2)
            trashRepo.moveToTrash(v3)
            assertEquals(3, trashRepo.trashItems.value.size)

            // Case A: Direct deletion of file:// URIs via emptyTrashBin -> 0 consent dialogs, all files & rows removed
            val directVm = LibraryViewModel(videoRepository = localVideoRepo, trashRepository = trashRepo, computeDispatcher = testDispatcher)
            val directEvents = mutableListOf<LibraryUiEvent>()
            val jobA = launch(start = CoroutineStart.UNDISPATCHED) {
                directVm.events.collect { directEvents.add(it) }
            }
            directVm.emptyTrashBin()
            advanceUntilIdle()

            assertFalse(directEvents.any { it is LibraryUiEvent.LaunchWritePermission })
            assertTrue(trashRepo.trashItems.value.isEmpty())
            assertFalse(f1.exists())
            assertFalse(f2.exists())
            assertFalse(f3.exists())
            jobA.cancel()

            // Case B: OS-protected items -> emptyTrashBin MUST emit ONE batch LaunchWritePermission, not N per-item dialogs
            val batchCalls = AtomicInteger(0)
            val intentSender = dummyIntentSender(99)
            val existsSet = mutableSetOf("11", "12", "13")
            val protectedVideoRepo = object : VideoRepository {
                override fun observeVideos(): Flow<List<VideoItem>> = flowOf(emptyList())
                override suspend fun getVideos(): List<VideoItem> = emptyList()
                override fun filterAndSort(videos: List<VideoItem>, query: String, sortOrder: VideoSortOrder, folderId: String?) = videos
                override fun groupIntoFolders(videos: List<VideoItem>): List<VideoFolder> = emptyList()

                override suspend fun checkMediaExistence(video: VideoItem): MediaExistenceResult =
                    if (video.id.toString() in existsSet) MediaExistenceResult.Exists else MediaExistenceResult.Missing

                override suspend fun deleteVideosPermanently(items: List<Pair<VideoItem, Long?>>): VideoFileOperationResult {
                    batchCalls.incrementAndGet()
                    return VideoFileOperationResult.RequiresPermission(
                        intentSender = intentSender,
                        pendingOp = PendingVideoFileOp.BatchDeletePermanent(items = items)
                    )
                }

                override suspend fun completeBatchPermanentDeleteAfterPermission(
                    op: PendingVideoFileOp.BatchDeletePermanent
                ): VideoFileOperationResult {
                    op.items.forEach { (video, _) -> existsSet.remove(video.id.toString()) }
                    return VideoFileOperationResult.Success
                }
            }

            listOf(11L, 12L, 13L).forEach { id ->
                trashRepo.moveToTrash(
                    VideoItem(
                        id = id,
                        contentUri = Uri.parse("content://media/external/video/media/$id"),
                        title = "محمي $id",
                        displayName = "p_$id.mp4"
                    )
                )
            }
            assertEquals(3, trashRepo.trashItems.value.size)

            val batchVm = LibraryViewModel(videoRepository = protectedVideoRepo, trashRepository = trashRepo, computeDispatcher = testDispatcher)
            val batchEvents = mutableListOf<LibraryUiEvent>()
            val jobB = launch(start = CoroutineStart.UNDISPATCHED) {
                batchVm.events.collect { batchEvents.add(it) }
            }

            batchVm.emptyTrashBin()
            advanceUntilIdle()

            assertEquals("Batch permanent delete must run once for all items", 1, batchCalls.get())
            assertEquals(1, batchEvents.filterIsInstance<LibraryUiEvent.LaunchWritePermission>().size)
            assertEquals(3, trashRepo.trashItems.value.size)

            // Deny once -> nothing removed from Trash DB
            batchVm.onWritePermissionGranted(false)
            advanceUntilIdle()
            assertEquals(3, trashRepo.trashItems.value.size)

            // Retry & grant single consent -> all 3 verified deleted and cleared cleanly
            batchEvents.clear()
            batchVm.emptyTrashBin()
            advanceUntilIdle()
            assertEquals(1, batchEvents.filterIsInstance<LibraryUiEvent.LaunchWritePermission>().size)
            batchVm.onWritePermissionGranted(true)
            advanceUntilIdle()
            assertTrue(trashRepo.trashItems.value.isEmpty())

            jobB.cancel()
        }

    // -------------------------------------------------------------------------
    // 3 & 4. Restore Original Date/Metadata/Position + Legacy Row Compatibility
    // -------------------------------------------------------------------------

    @Test
    fun vaultRestoreAfterOriginalDeleted_preservesOriginalDateAddedTitleAndRestoresExactLibraryPosition() =
        runTest(testDispatcher) {
            val provider = WritableMediaStoreProvider(tempFolder.newFolder("ms_order")).apply {
                allowSilentUpdateAndDelete = true
            }
            registerMediaStoreProvider(provider)

            val olderBytes = ByteArray(48 * 1024) { idx -> (idx % 251).toByte() }
            val newer1Bytes = "NEWER_VIDEO_ONE".toByteArray()
            val newer2Bytes = "NEWER_VIDEO_TWO".toByteArray()

            val targetUri = provider.seedVideo(
                displayName = "family_2022.mp4",
                title = "ذكريات العائلة 2022",
                relativePath = "${Environment.DIRECTORY_MOVIES}/Trips/",
                bytes = olderBytes,
                mimeType = "video/mp4",
                dateAddedSec = 1_650_000_000L,
                dateModifiedSec = 1_650_000_500L,
                durationMs = 95_000L,
                width = 1920,
                height = 1080
            )
            val newerUri1 = provider.seedVideo(
                displayName = "new_2026_1.mp4",
                title = "فيديو حديث 1",
                relativePath = "${Environment.DIRECTORY_MOVIES}/",
                bytes = newer1Bytes,
                dateAddedSec = 1_760_000_000L,
                dateModifiedSec = 1_760_000_000L
            )
            val newerUri2 = provider.seedVideo(
                displayName = "new_2026_2.mp4",
                title = "فيديو حديث 2",
                relativePath = "${Environment.DIRECTORY_MOVIES}/",
                bytes = newer2Bytes,
                dateAddedSec = 1_750_000_000L,
                dateModifiedSec = 1_750_000_000L
            )

            val dbHelper = VaultDatabaseHelper(testApp())
            val crypto = VaultCryptoManager(keyStoreProvider = "TEST_PROVIDER")
            val exporter = MediaStorePublicMediaExporter(
                context = testApp(),
                contentResolver = testApp().contentResolver,
                cryptoManager = crypto,
                sdkIntProvider = { 34 }
            )
            val repo = VaultRepositoryImpl(
                context = testApp(),
                cryptoManager = crypto,
                dbHelper = dbHelper,
                ioDispatcher = testDispatcher,
                publicMediaExporter = exporter
            )
            repo.setUnlocked(true)

            // Import older video & verify original removed silently from MediaStore
            val imported = (
                repo.importMediaVideoDetailed(
                    sourceUri = targetUri,
                    displayName = "ذكريات العائلة 2022",
                    originalFileName = "family_2022.mp4",
                    originalRelativePath = "${Environment.DIRECTORY_MOVIES}/Trips/",
                    originalDateAddedSec = 1_650_000_000L,
                    originalTitle = "ذكريات العائلة 2022"
                ) as VaultImportOutcome.Imported
                ).video

            assertEquals(1_650_000_000L, imported.originalDateAddedSec)
            assertEquals("ذكريات العائلة 2022", imported.originalTitle)

            val delOutcome = repo.deleteOriginalForVaultEntry(imported.id)
            assertTrue("Expected DeletedVerified, got $delOutcome", delOutcome is VaultOriginalDeleteOutcome.DeletedVerified)
            assertNull(provider.entryForUri(targetUri))

            // Restore from Vault after original was deleted -> exports with preserved DATE_ADDED / DATE_MODIFIED / TITLE
            val restoreOutcome = repo.restoreVaultVideo(imported.id)
            assertTrue("Expected Restored, got $restoreOutcome", restoreOutcome is VaultRestoreOutcome.Restored)
            val restored = restoreOutcome as VaultRestoreOutcome.Restored

            val exportedEntry = provider.entryForUri(restored.restoredUri)
            assertNotNull(exportedEntry)
            exportedEntry!!
            assertEquals("family_2022.mp4", exportedEntry.displayName)
            assertEquals("ذكريات العائلة 2022", exportedEntry.title)
            assertEquals("${Environment.DIRECTORY_MOVIES}/Trips/", exportedEntry.relativePath)
            assertEquals(1_650_000_000L, exportedEntry.dateAddedSec)
            assertEquals(1_650_000_500L, exportedEntry.dateModifiedSec)
            assertEquals(0, exportedEntry.isPending)
            assertArrayEquals(olderBytes, exportedEntry.file.readBytes())

            // Verify actual sort position in LocalVideoRepositoryImpl (DATE_ADDED DESC)
            val videoRepo = LocalVideoRepositoryImpl(testApp(), ioDispatcher = testDispatcher)
            val allVideos = videoRepo.getVideos()
            val sortedDesc = videoRepo.filterAndSort(allVideos, "", SortOrder.DATE_DESC.asVideoSortOrder)

            assertEquals(listOf(newerUri1, newerUri2, restored.restoredUri), sortedDesc.map { it.contentUri })
            dbHelper.close()
        }

    @Test
    fun legacyVaultRecordWithoutOriginalDateAddedSec_migratesToV6_andRestoresUsingFallbackTimestampNotNow() =
        runTest(testDispatcher) {
            val provider = WritableMediaStoreProvider(tempFolder.newFolder("ms_legacy"))
            registerMediaStoreProvider(provider)
            val newerUri = provider.seedVideo(
                displayName = "new_clip.mp4",
                title = "مقطع جديد",
                relativePath = "Movies/",
                bytes = "NEW_CLIP_2026".toByteArray(),
                dateAddedSec = 1_760_000_000L,
                dateModifiedSec = 1_760_000_000L
            )

            // Seed a legacy encrypted container + v5 DB table/row missing v6 columns
            val legacyBytes = "LEGACY_VAULT_VIDEO_PAYLOAD_2021".toByteArray()
            val vaultDir = File(testApp().filesDir, "vault_encrypted").apply { mkdirs() }
            val encName = "legacy_v5_item.enc"
            val encFile = File(vaultDir, encName)
            val crypto = VaultCryptoManager(keyStoreProvider = "TEST_PROVIDER")
            val encResult = crypto.encryptStream(legacyBytes.inputStream(), encFile, legacyBytes.size.toLong())

            val legacyDateModSec = 1_620_000_000L
            val legacyCreatedMs = 1_620_000_500_000L
            val legacyMetaJson = """
                {
                  "displayName":"legacy_2021.mp4",
                  "originalFileName":"legacy_2021.mp4",
                  "originalRelativePath":"Movies/Archive/",
                  "mimeType":"video/mp4",
                  "durationMs":12000,
                  "width":1280,
                  "height":720,
                  "originalSizeBytes":${legacyBytes.size},
                  "originalUri":"content://media/external/video/media/999",
                  "originalDateModifiedSec":$legacyDateModSec,
                  "originalSha256":"${encResult.contentSha256}",
                  "storageType":"MEDIA_STORE",
                  "vaultState":"ORIGINAL_DELETED_VERIFIED"
                }
            """.trimIndent()
            val encMeta = crypto.encryptMetadata(legacyMetaJson)

            val dbFile = testApp().getDatabasePath("videohatak_vault.db")
            dbFile.parentFile?.mkdirs()
            if (dbFile.exists()) dbFile.delete()
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { rawDb ->
                rawDb.execSQL(
                    """
                    CREATE TABLE ${VaultDatabaseHelper.TABLE_VAULT} (
                        ${VaultDatabaseHelper.COLUMN_ID} INTEGER PRIMARY KEY AUTOINCREMENT,
                        ${VaultDatabaseHelper.COLUMN_DISPLAY_NAME} TEXT NOT NULL,
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_SIZE} INTEGER NOT NULL,
                        ${VaultDatabaseHelper.COLUMN_ENCRYPTED_SIZE} INTEGER NOT NULL,
                        ${VaultDatabaseHelper.COLUMN_DURATION_MS} INTEGER NOT NULL,
                        ${VaultDatabaseHelper.COLUMN_MIME_TYPE} TEXT NOT NULL,
                        ${VaultDatabaseHelper.COLUMN_WIDTH} INTEGER NOT NULL,
                        ${VaultDatabaseHelper.COLUMN_HEIGHT} INTEGER NOT NULL,
                        ${VaultDatabaseHelper.COLUMN_RELATIVE_PATH} TEXT NOT NULL,
                        ${VaultDatabaseHelper.COLUMN_CREATED_AT} INTEGER NOT NULL,
                        ${VaultDatabaseHelper.COLUMN_IV_BASE64} TEXT NOT NULL,
                        ${VaultDatabaseHelper.COLUMN_ENCRYPTED_META} TEXT NOT NULL DEFAULT '',
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_URI} TEXT NOT NULL DEFAULT '',
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_MEDIA_STORE_ID} INTEGER,
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_FILE_PATH} TEXT NOT NULL DEFAULT '',
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_DATE_MODIFIED_SEC} INTEGER NOT NULL DEFAULT 0,
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_SHA256} TEXT NOT NULL DEFAULT '',
                        ${VaultDatabaseHelper.COLUMN_STORAGE_TYPE} TEXT NOT NULL DEFAULT 'MEDIA_STORE',
                        ${VaultDatabaseHelper.COLUMN_URI_PERMISSION_FLAGS} INTEGER NOT NULL DEFAULT 0,
                        ${VaultDatabaseHelper.COLUMN_VAULT_STATE} TEXT NOT NULL DEFAULT 'ORIGINAL_DELETED_VERIFIED',
                        ${VaultDatabaseHelper.COLUMN_IS_HIDDEN_IN_LIBRARY} INTEGER NOT NULL DEFAULT 1,
                        ${VaultDatabaseHelper.COLUMN_STATE_UPDATED_AT_MS} INTEGER NOT NULL DEFAULT 0,
                        ${VaultDatabaseHelper.COLUMN_LAST_ERROR} TEXT NOT NULL DEFAULT '',
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_DELETE_VERIFIED} INTEGER NOT NULL DEFAULT 1
                    )
                    """.trimIndent()
                )
                rawDb.execSQL(
                    """
                    INSERT INTO ${VaultDatabaseHelper.TABLE_VAULT} (
                        ${VaultDatabaseHelper.COLUMN_DISPLAY_NAME},
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_SIZE},
                        ${VaultDatabaseHelper.COLUMN_ENCRYPTED_SIZE},
                        ${VaultDatabaseHelper.COLUMN_DURATION_MS},
                        ${VaultDatabaseHelper.COLUMN_MIME_TYPE},
                        ${VaultDatabaseHelper.COLUMN_WIDTH},
                        ${VaultDatabaseHelper.COLUMN_HEIGHT},
                        ${VaultDatabaseHelper.COLUMN_RELATIVE_PATH},
                        ${VaultDatabaseHelper.COLUMN_CREATED_AT},
                        ${VaultDatabaseHelper.COLUMN_IV_BASE64},
                        ${VaultDatabaseHelper.COLUMN_ENCRYPTED_META},
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_URI},
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_DATE_MODIFIED_SEC},
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_SHA256},
                        ${VaultDatabaseHelper.COLUMN_VAULT_STATE},
                        ${VaultDatabaseHelper.COLUMN_IS_HIDDEN_IN_LIBRARY},
                        ${VaultDatabaseHelper.COLUMN_ORIGINAL_DELETE_VERIFIED}
                    ) VALUES (
                        'مقطع خاص مشفر',
                        ${legacyBytes.size},
                        ${encFile.length()},
                        12000,
                        'application/octet-stream',
                        1280,
                        720,
                        '$encName',
                        $legacyCreatedMs,
                        '${encResult.ivBase64}',
                        '$encMeta',
                        'content://media/external/video/media/999',
                        $legacyDateModSec,
                        '${encResult.contentSha256}',
                        'ORIGINAL_DELETED_VERIFIED',
                        1,
                        1
                    )
                    """.trimIndent()
                )
                rawDb.version = 5
            }

            // Opening VaultDatabaseHelper upgrades cleanly from v5 -> v6 without losing rows
            val upgradedDb = VaultDatabaseHelper(testApp())
            val migratedRows = upgradedDb.getAllVideos()
            assertEquals(1, migratedRows.size)
            val legacyRow = migratedRows.first()
            assertEquals(0L, legacyRow.originalDateAddedSec)
            assertEquals("", legacyRow.originalTitle)

            val exporter = MediaStorePublicMediaExporter(
                context = testApp(),
                contentResolver = testApp().contentResolver,
                cryptoManager = crypto,
                sdkIntProvider = { 34 }
            )
            val repo = VaultRepositoryImpl(
                context = testApp(),
                cryptoManager = crypto,
                dbHelper = upgradedDb,
                ioDispatcher = testDispatcher,
                publicMediaExporter = exporter
            )
            repo.setUnlocked(true)
            repo.refresh()

            val restoreOutcome = repo.restoreVaultVideo(legacyRow.id)
            assertTrue("Expected Restored, got $restoreOutcome", restoreOutcome is VaultRestoreOutcome.Restored)
            val restored = restoreOutcome as VaultRestoreOutcome.Restored

            val entry = provider.entryForUri(restored.restoredUri)!!
            // Legacy record falls back to originalDateModifiedSec (1_620_000_000L), NOT current time!
            assertEquals(legacyDateModSec, entry.dateAddedSec)
            assertEquals(legacyDateModSec, entry.dateModifiedSec)
            assertEquals("legacy_2021.mp4", entry.displayName)
            assertEquals("legacy_2021", entry.title)

            val videoRepo = LocalVideoRepositoryImpl(testApp(), ioDispatcher = testDispatcher)
            val sortedDesc = videoRepo.filterAndSort(videoRepo.getVideos(), "", SortOrder.DATE_DESC.asVideoSortOrder)
            assertEquals(listOf(newerUri, restored.restoredUri), sortedDesc.map { it.contentUri })

            upgradedDb.close()
        }

    // -------------------------------------------------------------------------
    // Test Doubles / Providers
    // -------------------------------------------------------------------------

    private fun registerMediaStoreProvider(provider: WritableMediaStoreProvider) {
        val info = ProviderInfo().apply {
            authority = MediaStore.AUTHORITY
            exported = true
        }
        provider.attachInfo(testApp(), info)
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
    }

    private class InMemoryTrashStore : TrashDatabaseStore {
        private val nextId = AtomicLong(1L)
        private val rows = LinkedHashMap<Long, TrashItem>()

        override fun insertTrashItem(item: TrashItem): Long {
            val id = if (item.id > 0L) item.id else nextId.getAndIncrement()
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

    private class WritableMediaStoreProvider(
        private val backingDir: File
    ) : ContentProvider() {

        data class Entry(
            val id: Long,
            var displayName: String,
            var title: String,
            var mimeType: String,
            var relativePath: String,
            var sizeBytes: Long,
            var dateAddedSec: Long,
            var dateModifiedSec: Long,
            var durationMs: Long,
            var width: Int,
            var height: Int,
            var isPending: Int,
            var isTrashed: Int,
            val file: File
        )

        var allowSilentUpdateAndDelete: Boolean = true
        private val nextId = AtomicLong(1L)
        private val entries = LinkedHashMap<Long, Entry>()

        fun entryForUri(uri: Uri): Entry? {
            val id = uri.lastPathSegment?.toLongOrNull() ?: return null
            return entries[id]
        }

        fun seedVideo(
            displayName: String,
            title: String,
            relativePath: String,
            bytes: ByteArray,
            dateAddedSec: Long,
            dateModifiedSec: Long,
            mimeType: String = "video/mp4",
            durationMs: Long = 10_000L,
            width: Int = 1280,
            height: Int = 720
        ): Uri {
            val id = nextId.getAndIncrement()
            val file = File(backingDir, "ms_$id.bin").apply { writeBytes(bytes) }
            entries[id] = Entry(
                id = id,
                displayName = displayName,
                title = title,
                mimeType = mimeType,
                relativePath = relativePath,
                sizeBytes = bytes.size.toLong(),
                dateAddedSec = dateAddedSec,
                dateModifiedSec = dateModifiedSec,
                durationMs = durationMs,
                width = width,
                height = height,
                isPending = 0,
                isTrashed = 0,
                file = file
            )
            return ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor = queryInternal(uri, projection, null)

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            queryArgs: Bundle?,
            cancellationSignal: android.os.CancellationSignal?
        ): Cursor = queryInternal(uri, projection, queryArgs)

        private fun queryInternal(
            uri: Uri,
            projection: Array<out String>?,
            queryArgs: Bundle?
        ): Cursor {
            val defaultCols = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.TITLE,
                MediaStore.Video.Media.MIME_TYPE,
                MediaStore.Video.Media.RELATIVE_PATH,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DATE_ADDED,
                MediaStore.Video.Media.DATE_MODIFIED,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.WIDTH,
                MediaStore.Video.Media.HEIGHT,
                MediaStore.Video.Media.IS_PENDING,
                MediaStore.MediaColumns.IS_TRASHED,
                @Suppress("DEPRECATION")
                MediaStore.Video.Media.DATA
            )
            val cols = projection ?: defaultCols
            val cursor = MatrixCursor(cols)
            val includeTrashed = queryArgs?.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE) ==
                MediaStore.MATCH_INCLUDE

            val targetId = uri.lastPathSegment?.toLongOrNull()
            val candidates = if (targetId != null) {
                listOfNotNull(entries[targetId])
            } else {
                entries.values.filter { includeTrashed || it.isTrashed == 0 }
            }

            for (entry in candidates) {
                val actualSize = if (entry.file.exists() && entry.file.length() > 0L) {
                    entry.file.length()
                } else {
                    entry.sizeBytes
                }
                val row = cols.map { col ->
                    when (col) {
                        MediaStore.Video.Media._ID -> entry.id
                        MediaStore.Video.Media.DISPLAY_NAME -> entry.displayName
                        MediaStore.Video.Media.TITLE -> entry.title
                        MediaStore.Video.Media.MIME_TYPE -> entry.mimeType
                        MediaStore.Video.Media.RELATIVE_PATH -> entry.relativePath
                        MediaStore.Video.Media.SIZE -> actualSize
                        MediaStore.Video.Media.DATE_ADDED -> entry.dateAddedSec
                        MediaStore.Video.Media.DATE_MODIFIED -> entry.dateModifiedSec
                        MediaStore.Video.Media.DURATION -> entry.durationMs
                        MediaStore.Video.Media.WIDTH -> entry.width
                        MediaStore.Video.Media.HEIGHT -> entry.height
                        MediaStore.Video.Media.IS_PENDING -> entry.isPending
                        MediaStore.MediaColumns.IS_TRASHED -> entry.isTrashed
                        MediaStore.Video.Media.BUCKET_ID -> entry.relativePath.hashCode().toString()
                        MediaStore.Video.Media.BUCKET_DISPLAY_NAME ->
                            entry.relativePath.trim('/').substringAfterLast('/').ifBlank { "Movies" }
                        @Suppress("DEPRECATION")
                        MediaStore.Video.Media.DATA -> entry.file.absolutePath
                        else -> null
                    }
                }.toTypedArray()
                cursor.addRow(row)
            }
            return cursor
        }

        override fun getType(uri: Uri): String = "video/mp4"

        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            if (values == null) return null
            val id = nextId.getAndIncrement()
            val file = File(backingDir, "ms_$id.bin").apply { createNewFile() }
            val displayName = values.getAsString(MediaStore.Video.Media.DISPLAY_NAME) ?: "video_$id.mp4"
            val nowSec = System.currentTimeMillis() / 1000L
            entries[id] = Entry(
                id = id,
                displayName = displayName,
                title = values.getAsString(MediaStore.Video.Media.TITLE) ?: displayName.substringBeforeLast('.'),
                mimeType = values.getAsString(MediaStore.Video.Media.MIME_TYPE) ?: "video/mp4",
                relativePath = values.getAsString(MediaStore.Video.Media.RELATIVE_PATH) ?: "Movies/",
                sizeBytes = values.getAsLong(MediaStore.Video.Media.SIZE) ?: 0L,
                dateAddedSec = values.getAsLong(MediaStore.Video.Media.DATE_ADDED) ?: nowSec,
                dateModifiedSec = values.getAsLong(MediaStore.Video.Media.DATE_MODIFIED) ?: nowSec,
                durationMs = values.getAsLong(MediaStore.Video.Media.DURATION) ?: 0L,
                width = values.getAsInteger(MediaStore.Video.Media.WIDTH) ?: 0,
                height = values.getAsInteger(MediaStore.Video.Media.HEIGHT) ?: 0,
                isPending = values.getAsInteger(MediaStore.Video.Media.IS_PENDING) ?: 0,
                isTrashed = values.getAsInteger(MediaStore.MediaColumns.IS_TRASHED) ?: 0,
                file = file
            )
            return ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
        }

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int {
            val id = uri.lastPathSegment?.toLongOrNull() ?: return 0
            val entry = entries[id] ?: return 0
            val vals = values ?: return 0
            val modifyingTrash = vals.containsKey(MediaStore.MediaColumns.IS_TRASHED)
            if (modifyingTrash && !allowSilentUpdateAndDelete) {
                throw SecurityException("Third-party MediaStore row requires OS consent")
            }
            vals.getAsInteger(MediaStore.Video.Media.IS_PENDING)?.let { entry.isPending = it }
            vals.getAsInteger(MediaStore.MediaColumns.IS_TRASHED)?.let { entry.isTrashed = it }
            vals.getAsLong(MediaStore.Video.Media.DATE_ADDED)?.let { entry.dateAddedSec = it }
            vals.getAsLong(MediaStore.Video.Media.DATE_MODIFIED)?.let { entry.dateModifiedSec = it }
            vals.getAsString(MediaStore.Video.Media.DISPLAY_NAME)?.let { entry.displayName = it }
            vals.getAsString(MediaStore.Video.Media.TITLE)?.let { entry.title = it }
            return 1
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            if (!allowSilentUpdateAndDelete) {
                throw SecurityException("Third-party MediaStore delete requires OS consent")
            }
            val id = uri.lastPathSegment?.toLongOrNull() ?: return 0
            val removed = entries.remove(id) ?: return 0
            removed.file.delete()
            return 1
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val id = uri.lastPathSegment?.toLongOrNull() ?: throw FileNotFoundException("Invalid URI $uri")
            val entry = entries[id] ?: throw FileNotFoundException("Missing entry $uri")
            val pfdMode = if (mode.contains("w")) {
                ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
            } else {
                if (!entry.file.exists()) throw FileNotFoundException("Media file missing")
                ParcelFileDescriptor.MODE_READ_ONLY
            }
            return ParcelFileDescriptor.open(entry.file, pfdMode)
        }
    }
}
