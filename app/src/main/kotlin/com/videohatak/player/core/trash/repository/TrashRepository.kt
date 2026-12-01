package com.videohatak.player.core.trash.repository

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.database.getIntOrNull
import androidx.core.database.getLongOrNull
import androidx.core.database.getStringOrNull
import com.videohatak.player.core.model.VideoItem
import com.videohatak.player.core.permission.PermissionHelper
import com.videohatak.player.core.permission.VideoPermissionStatus
import com.videohatak.player.core.playback.service.MediaNotificationPrivacy
import com.videohatak.player.core.playlist.db.TrashDatabaseStore
import com.videohatak.player.core.playlist.db.VideoHatakDatabaseHelper
import com.videohatak.player.core.trash.model.TrashItem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

sealed interface TrashMoveResult {
    data class Moved(
        val savedItems: List<TrashItem>,
        val failedCount: Int = 0
    ) : TrashMoveResult

    data class RequiresUserConsent(
        val intentSender: IntentSender,
        val consentVideos: List<VideoItem>,
        val alreadyMovedItems: List<TrashItem> = emptyList(),
        val localOnlyVideos: List<VideoItem> = emptyList()
    ) : TrashMoveResult

    data class Failed(val message: String) : TrashMoveResult
}

sealed interface TrashRestoreResult {
    data class Restored(val item: TrashItem) : TrashRestoreResult
    data class RequiresUserConsent(
        val intentSender: IntentSender,
        val item: TrashItem
    ) : TrashRestoreResult

    data class MissingOnDevice(val item: TrashItem) : TrashRestoreResult
    data class Failed(val message: String) : TrashRestoreResult
}

internal enum class MediaStoreTrashState {
    TRASHED,
    ACTIVE,
    NOT_FOUND,
    UNVERIFIABLE
}

internal sealed interface GatewayTrashRequestOutcome {
    data class Completed(
        val trashedVideos: List<VideoItem>,
        val localOnlyVideos: List<VideoItem> = emptyList(),
        val failedCount: Int = 0
    ) : GatewayTrashRequestOutcome

    data class NeedsConsent(
        val intentSender: IntentSender,
        val consentVideos: List<VideoItem>,
        val alreadyTrashedVideos: List<VideoItem> = emptyList(),
        val localOnlyVideos: List<VideoItem> = emptyList()
    ) : GatewayTrashRequestOutcome

    data class Failed(val message: String) : GatewayTrashRequestOutcome
}

internal sealed interface GatewayRestoreRequestOutcome {
    data object Restored : GatewayRestoreRequestOutcome
    data class NeedsConsent(val intentSender: IntentSender) : GatewayRestoreRequestOutcome
    data object MissingOnDevice : GatewayRestoreRequestOutcome
    data class Failed(val message: String) : GatewayRestoreRequestOutcome
}

internal interface SystemTrashGateway {
    fun requestMoveToTrash(videos: List<VideoItem>): GatewayTrashRequestOutcome
    fun verifyMovedToTrash(videos: List<VideoItem>): List<VideoItem>
    fun requestRestoreFromTrash(item: TrashItem): GatewayRestoreRequestOutcome
    fun verifyRestoredToActive(item: TrashItem): GatewayRestoreRequestOutcome
    fun queryExternallyTrashedItems(): List<TrashItem>?
    fun inspectMediaStoreTrashState(contentUri: String): MediaStoreTrashState
}

internal class AndroidSystemTrashGateway(
    private val context: Context,
    private val contentResolver: ContentResolver = context.contentResolver,
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }
) : SystemTrashGateway {

    private fun isMediaStoreVideoUri(uri: Uri?): Boolean {
        if (uri == null) return false
        return uri.scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) &&
            MediaStore.AUTHORITY.equals(uri.authority, ignoreCase = true)
    }

    override fun inspectMediaStoreTrashState(contentUri: String): MediaStoreTrashState {
        if (sdkIntProvider() < Build.VERSION_CODES.R) {
            return MediaStoreTrashState.UNVERIFIABLE
        }
        val uri = runCatching { Uri.parse(contentUri) }.getOrNull()
        if (!isMediaStoreVideoUri(uri) || uri == null) {
            return MediaStoreTrashState.UNVERIFIABLE
        }
        return try {
            val queryArgs = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            }
            val queriedState = contentResolver.query(
                uri,
                arrayOf(MediaStore.Video.Media._ID, MediaStore.MediaColumns.IS_TRASHED),
                queryArgs,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val trashedCol = cursor.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED)
                val isTrashed = if (trashedCol >= 0 && !cursor.isNull(trashedCol)) {
                    cursor.getInt(trashedCol) == 1
                } else {
                    false
                }
                if (isTrashed) MediaStoreTrashState.TRASHED else MediaStoreTrashState.ACTIVE
            }
            if (queriedState != null) {
                return queriedState
            }
            try {
                val opened = contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
                if (!opened && PermissionHelper.checkPermissionStatus(context) is VideoPermissionStatus.FullAccess) {
                    MediaStoreTrashState.NOT_FOUND
                } else {
                    MediaStoreTrashState.UNVERIFIABLE
                }
            } catch (_: FileNotFoundException) {
                MediaStoreTrashState.NOT_FOUND
            } catch (_: SecurityException) {
                MediaStoreTrashState.UNVERIFIABLE
            } catch (_: Exception) {
                MediaStoreTrashState.UNVERIFIABLE
            }
        } catch (_: FileNotFoundException) {
            MediaStoreTrashState.NOT_FOUND
        } catch (_: IllegalArgumentException) {
            MediaStoreTrashState.NOT_FOUND
        } catch (_: SecurityException) {
            MediaStoreTrashState.UNVERIFIABLE
        } catch (_: Exception) {
            MediaStoreTrashState.UNVERIFIABLE
        }
    }

    override fun requestMoveToTrash(videos: List<VideoItem>): GatewayTrashRequestOutcome {
        val candidates = videos.filter {
            !MediaNotificationPrivacy.isVaultVideo(it) && it.contentUri.toString().isNotBlank()
        }
        if (candidates.isEmpty()) {
            return GatewayTrashRequestOutcome.Failed("لا توجد مقاطع صالحة للنقل إلى سلة المحذوفات")
        }

        if (sdkIntProvider() < Build.VERSION_CODES.R) {
            // Android 10 and below have no OS MediaStore IS_TRASHED API: preserve non-MediaStore / legacy handling without File.delete()
            return GatewayTrashRequestOutcome.Completed(
                trashedVideos = emptyList(),
                localOnlyVideos = candidates,
                failedCount = 0
            )
        }

        val mediaStoreVideos = candidates.filter { isMediaStoreVideoUri(it.contentUri) }
        val nonMediaStoreVideos = candidates.filterNot { isMediaStoreVideoUri(it.contentUri) }

        val alreadyTrashed = mutableListOf<VideoItem>()
        val appManagedTrash = mutableListOf<VideoItem>()
        var missingCount = 0

        val trashValues = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_TRASHED, 1)
        }

        for (video in mediaStoreVideos) {
            when (inspectMediaStoreTrashState(video.contentUri.toString())) {
                MediaStoreTrashState.TRASHED -> {
                    alreadyTrashed.add(video)
                }
                MediaStoreTrashState.NOT_FOUND -> {
                    missingCount++
                }
                MediaStoreTrashState.ACTIVE,
                MediaStoreTrashState.UNVERIFIABLE -> {
                    // Attempt silent MediaStore trash only when the app owns the item.
                    // Never launch MediaStore.createTrashRequest() on move so moving videos
                    // to Trash works silently without per-action OS confirmation dialogs.
                    try {
                        contentResolver.update(video.contentUri, trashValues, null, null)
                    } catch (_: SecurityException) {
                    } catch (_: Exception) {
                    }
                    when (inspectMediaStoreTrashState(video.contentUri.toString())) {
                        MediaStoreTrashState.TRASHED -> alreadyTrashed.add(video)
                        MediaStoreTrashState.NOT_FOUND -> missingCount++
                        MediaStoreTrashState.ACTIVE,
                        MediaStoreTrashState.UNVERIFIABLE -> appManagedTrash.add(video)
                    }
                }
            }
        }

        val combinedLocalTrash = (nonMediaStoreVideos + appManagedTrash)
            .distinctBy { it.contentUri.toString() }

        if (alreadyTrashed.isEmpty() && combinedLocalTrash.isEmpty()) {
            return GatewayTrashRequestOutcome.Failed(
                if (missingCount > 0) "ملف الفيديو غير موجود على الجهاز"
                else "تعذر نقل الفيديو إلى سلة المحذوفات"
            )
        }

        return GatewayTrashRequestOutcome.Completed(
            trashedVideos = alreadyTrashed,
            localOnlyVideos = combinedLocalTrash,
            failedCount = missingCount
        )
    }

    override fun verifyMovedToTrash(videos: List<VideoItem>): List<VideoItem> {
        if (sdkIntProvider() < Build.VERSION_CODES.R) return emptyList()
        return videos.filter { video ->
            isMediaStoreVideoUri(video.contentUri) &&
                inspectMediaStoreTrashState(video.contentUri.toString()) == MediaStoreTrashState.TRASHED
        }
    }

    override fun requestRestoreFromTrash(item: TrashItem): GatewayRestoreRequestOutcome {
        val uri = runCatching { Uri.parse(item.contentUri) }.getOrNull()
        if (sdkIntProvider() < Build.VERSION_CODES.R || !isMediaStoreVideoUri(uri) || uri == null) {
            return GatewayRestoreRequestOutcome.Restored
        }

        when (inspectMediaStoreTrashState(item.contentUri)) {
            MediaStoreTrashState.NOT_FOUND -> return GatewayRestoreRequestOutcome.MissingOnDevice
            MediaStoreTrashState.ACTIVE -> return GatewayRestoreRequestOutcome.Restored
            MediaStoreTrashState.TRASHED,
            MediaStoreTrashState.UNVERIFIABLE -> Unit
        }

        val restoreValues = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_TRASHED, 0)
        }
        try {
            contentResolver.update(uri, restoreValues, null, null)
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }

        val stateAfterSilentUpdate = inspectMediaStoreTrashState(item.contentUri)
        when (stateAfterSilentUpdate) {
            MediaStoreTrashState.ACTIVE -> return GatewayRestoreRequestOutcome.Restored
            MediaStoreTrashState.NOT_FOUND -> return GatewayRestoreRequestOutcome.MissingOnDevice
            MediaStoreTrashState.UNVERIFIABLE -> return GatewayRestoreRequestOutcome.Failed(
                "تعذر التحقق من حالة الملف لاستعادته بسبب قيود الصلاحيات"
            )
            MediaStoreTrashState.TRASHED -> Unit
        }

        // Only request OS trash-restore consent when the file is genuinely marked IS_TRASHED=1
        // in Android MediaStore by another app (Android 11+ prohibits silent IS_TRASHED=0 on
        // non-owner MediaStore rows without user consent).
        return try {
            val pi = MediaStore.createTrashRequest(contentResolver, listOf(uri), false)
            GatewayRestoreRequestOutcome.NeedsConsent(pi.intentSender)
        } catch (e: FileNotFoundException) {
            GatewayRestoreRequestOutcome.MissingOnDevice
        } catch (e: IllegalArgumentException) {
            if (inspectMediaStoreTrashState(item.contentUri) == MediaStoreTrashState.NOT_FOUND) {
                GatewayRestoreRequestOutcome.MissingOnDevice
            } else {
                GatewayRestoreRequestOutcome.Failed(
                    e.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "تعذر طلب موافقة النظام لاستعادة الفيديو"
                )
            }
        } catch (e: Exception) {
            GatewayRestoreRequestOutcome.Failed(
                e.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "تعذر استعادة الفيديو من سلة مهملات النظام"
            )
        }
    }

    override fun verifyRestoredToActive(item: TrashItem): GatewayRestoreRequestOutcome {
        val uri = runCatching { Uri.parse(item.contentUri) }.getOrNull()
        if (sdkIntProvider() < Build.VERSION_CODES.R || !isMediaStoreVideoUri(uri) || uri == null) {
            return GatewayRestoreRequestOutcome.Restored
        }
        return when (inspectMediaStoreTrashState(item.contentUri)) {
            MediaStoreTrashState.ACTIVE -> GatewayRestoreRequestOutcome.Restored
            MediaStoreTrashState.NOT_FOUND -> GatewayRestoreRequestOutcome.MissingOnDevice
            MediaStoreTrashState.TRASHED,
            MediaStoreTrashState.UNVERIFIABLE -> GatewayRestoreRequestOutcome.Failed(
                "لم تكتمل استعادة الفيديو من سلة مهملات النظام"
            )
        }
    }

    override fun queryExternallyTrashedItems(): List<TrashItem>? {
        if (sdkIntProvider() < Build.VERSION_CODES.R) return null
        val permStatus = PermissionHelper.checkPermissionStatus(context)
        if (!PermissionHelper.hasAnyAccess(permStatus)) return null

        val result = mutableListOf<TrashItem>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.TITLE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.MIME_TYPE,
            MediaStore.Video.Media.BUCKET_ID,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATE_MODIFIED,
            @Suppress("DEPRECATION")
            MediaStore.Video.Media.DATA,
            MediaStore.MediaColumns.IS_TRASHED
        )

        val queryArgs = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                "${MediaStore.MediaColumns.IS_TRASHED} = ?"
            )
            putStringArray(
                ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                arrayOf("1")
            )
            putString(
                ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
            )
        }

        return try {
            contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                queryArgs,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                val titleCol = cursor.getColumnIndex(MediaStore.Video.Media.TITLE)
                val durCol = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
                val sizeCol = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
                val mimeCol = cursor.getColumnIndex(MediaStore.Video.Media.MIME_TYPE)
                val bucketIdCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_ID)
                val bucketNameCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                val widthCol = cursor.getColumnIndex(MediaStore.Video.Media.WIDTH)
                val heightCol = cursor.getColumnIndex(MediaStore.Video.Media.HEIGHT)
                val dateAddedCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
                val dateModCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
                @Suppress("DEPRECATION")
                val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                val isTrashedCol = cursor.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED)

                while (cursor.moveToNext()) {
                    val isTrashed = if (isTrashedCol >= 0) (cursor.getIntOrNull(isTrashedCol) == 1) else false
                    if (!isTrashed) continue
                    val id = cursor.getLongOrNull(idCol) ?: continue
                    val displayName = cursor.getStringOrNull(nameCol).orEmpty()
                    val rawTitle = cursor.getStringOrNull(titleCol).orEmpty()
                    val title = rawTitle.ifBlank {
                        displayName.substringBeforeLast('.').ifBlank { "فيديو في سلة النظام" }
                    }
                    val dateAddedSec = cursor.getLongOrNull(dateAddedCol) ?: 0L
                    val dateModSec = cursor.getLongOrNull(dateModCol) ?: 0L
                    val trashedAtMs = (dateModSec * 1000L).takeIf { it > 0L }
                        ?: (dateAddedSec * 1000L).takeIf { it > 0L }
                        ?: System.currentTimeMillis()
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        id
                    ).toString()

                    result.add(
                        TrashItem(
                            id = 0L,
                            videoId = id,
                            title = title,
                            displayName = displayName.ifBlank { title },
                            durationMs = cursor.getLongOrNull(durCol) ?: 0L,
                            sizeBytes = cursor.getLongOrNull(sizeCol) ?: 0L,
                            mimeType = cursor.getStringOrNull(mimeCol) ?: "video/*",
                            bucketId = cursor.getStringOrNull(bucketIdCol) ?: "system_trash",
                            bucketDisplayName = cursor.getStringOrNull(bucketNameCol) ?: "سلة مهملات النظام",
                            width = cursor.getIntOrNull(widthCol) ?: 0,
                            height = cursor.getIntOrNull(heightCol) ?: 0,
                            dateAddedSec = dateAddedSec,
                            contentUri = contentUri,
                            filePath = cursor.getStringOrNull(dataCol).orEmpty(),
                            trashedAtEpochMs = trashedAtMs
                        )
                    )
                }
            }
            result
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }
}

interface TrashRepository {
    val trashItems: StateFlow<List<TrashItem>>
    val trashedUris: StateFlow<Set<String>>
    val trashError: StateFlow<String?>

    suspend fun refresh()
    suspend fun moveToTrash(video: VideoItem): TrashItem?
    suspend fun restoreFromTrash(trashId: Long): TrashItem?
    suspend fun removeRecord(trashId: Long): Boolean
    suspend fun clearAllRecords()
    fun clearError()

    suspend fun moveVideosToTrash(videos: List<VideoItem>): TrashMoveResult {
        if (videos.isEmpty()) return TrashMoveResult.Failed("لم يتم تحديد مقاطع فيديو")
        val saved = mutableListOf<TrashItem>()
        var failed = 0
        for (video in videos) {
            val item = moveToTrash(video)
            if (item != null) saved.add(item) else failed++
        }
        return if (saved.isNotEmpty()) {
            TrashMoveResult.Moved(savedItems = saved, failedCount = failed)
        } else {
            TrashMoveResult.Failed(trashError.value ?: "تعذر نقل الفيديو إلى سلة المحذوفات")
        }
    }

    suspend fun finalizeMoveToTrashAfterConsent(
        consentVideos: List<VideoItem>,
        localOnlyVideos: List<VideoItem> = emptyList(),
        granted: Boolean
    ): TrashMoveResult {
        return if (!granted) {
            TrashMoveResult.Failed("لم يتم منح موافقة النقل إلى سلة مهملات النظام")
        } else {
            moveVideosToTrash(consentVideos + localOnlyVideos)
        }
    }

    suspend fun restoreFromSystemTrash(trashId: Long): TrashRestoreResult {
        val restored = restoreFromTrash(trashId)
        return if (restored != null) {
            TrashRestoreResult.Restored(restored)
        } else {
            TrashRestoreResult.Failed(trashError.value ?: "تعذر استعادة الفيديو من سلة المحذوفات")
        }
    }

    suspend fun finalizeRestoreFromTrashAfterConsent(
        trashId: Long,
        granted: Boolean
    ): TrashRestoreResult {
        return if (!granted) {
            TrashRestoreResult.Failed("لم يتم منح موافقة استعادة الفيديو من سلة مهملات النظام")
        } else {
            restoreFromSystemTrash(trashId)
        }
    }
}

class TrashRepositoryImpl internal constructor(
    private val dbStore: TrashDatabaseStore,
    private val systemTrashGateway: SystemTrashGateway?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    preloadSync: Boolean = true
) : TrashRepository {

    constructor(
        dbStore: TrashDatabaseStore,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        preloadSync: Boolean = true
    ) : this(
        dbStore = dbStore,
        systemTrashGateway = null,
        ioDispatcher = ioDispatcher,
        preloadSync = preloadSync
    )

    constructor(
        context: Context,
        preloadSync: Boolean = false
    ) : this(
        dbStore = VideoHatakDatabaseHelper(context),
        systemTrashGateway = AndroidSystemTrashGateway(context.applicationContext),
        ioDispatcher = Dispatchers.IO,
        preloadSync = preloadSync
    )

    private val mutex = Mutex()
    private val systemSyncedTrashedUris = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var hasLoadedInitial: Boolean = preloadSync

    private val _trashItems = MutableStateFlow<List<TrashItem>>(emptyList())
    override val trashItems: StateFlow<List<TrashItem>> = _trashItems.asStateFlow()

    private val _trashedUris = MutableStateFlow<Set<String>>(emptySet())
    override val trashedUris: StateFlow<Set<String>> = _trashedUris.asStateFlow()

    private val _trashError = MutableStateFlow<String?>(null)
    override val trashError: StateFlow<String?> = _trashError.asStateFlow()

    init {
        if (preloadSync) {
            loadFromDbSync()
        }
    }

    private fun ensureLoadedLocked() {
        if (!hasLoadedInitial) {
            loadFromDbSync()
        }
    }

    private fun isMediaStoreUriString(uriString: String): Boolean {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        return uri.scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) &&
            MediaStore.AUTHORITY.equals(uri.authority, ignoreCase = true)
    }

    private fun loadFromDbSync() {
        try {
            val list = com.videohatak.player.core.diagnostics.PerformanceDiagnostics.measure(
                operation = "trash_db_read",
                details = { "syncInit=${!hasLoadedInitial}" }
            ) {
                dbStore.getAllTrashItems()
            }
            _trashItems.value = list
            _trashedUris.value = list.mapTo(HashSet(list.size.coerceAtLeast(1))) { it.contentUri }
            _trashError.value = null
            hasLoadedInitial = true
        } catch (e: Exception) {
            // Preserve existing in-memory state instead of silently presenting an empty Trash Bin
            _trashError.value = e.localizedMessage?.takeIf { it.isNotBlank() }
                ?: "تعذر قراءة سجل سلة المحذوفات من قاعدة البيانات"
        }
    }

    private fun persistVideosToDbLocked(videos: List<VideoItem>): List<TrashItem> {
        val saved = mutableListOf<TrashItem>()
        for (video in videos) {
            val uriString = video.contentUri.toString()
            if (uriString.isBlank()) continue
            val existing = _trashItems.value.firstOrNull { it.contentUri == uriString }
            if (existing != null) {
                saved.add(existing)
                continue
            }
            val candidate = TrashItem(
                id = 0L,
                videoId = video.id,
                title = video.title,
                displayName = video.displayName.ifBlank { video.safeTitle },
                durationMs = video.durationMs,
                sizeBytes = video.sizeBytes,
                mimeType = video.mimeType,
                bucketId = video.bucketId,
                bucketDisplayName = video.bucketDisplayName,
                width = video.width,
                height = video.height,
                dateAddedSec = video.dateAddedSec,
                contentUri = uriString,
                filePath = video.path,
                trashedAtEpochMs = System.currentTimeMillis()
            )
            val insertedId = dbStore.insertTrashItem(candidate)
            if (insertedId > 0L) {
                saved.add(candidate.copy(id = insertedId))
            }
        }
        if (saved.isNotEmpty()) {
            loadFromDbSync()
        }
        return saved.map { item ->
            _trashItems.value.firstOrNull { it.contentUri == item.contentUri } ?: item
        }
    }

    private fun syncWithSystemTrashLocked(gateway: SystemTrashGateway) {
        val currentDbItems = try {
            dbStore.getAllTrashItems()
        } catch (_: Exception) {
            return
        }
        val externalTrashed = gateway.queryExternallyTrashedItems() ?: return
        val existingByUri = currentDbItems.associateBy { it.contentUri }
        val externalUris = externalTrashed.mapTo(HashSet(externalTrashed.size.coerceAtLeast(1))) { it.contentUri }

        for (ext in externalTrashed) {
            if (ext.contentUri.isNotBlank()) {
                systemSyncedTrashedUris.add(ext.contentUri)
                if (ext.contentUri !in existingByUri) {
                    runCatching { dbStore.insertTrashItem(ext) }
                }
            }
        }

        for (dbItem in currentDbItems) {
            if (isMediaStoreUriString(dbItem.contentUri) && dbItem.contentUri !in externalUris) {
                when (gateway.inspectMediaStoreTrashState(dbItem.contentUri)) {
                    MediaStoreTrashState.NOT_FOUND -> {
                        systemSyncedTrashedUris.remove(dbItem.contentUri)
                        runCatching { dbStore.deleteTrashItemById(dbItem.id) }
                    }
                    MediaStoreTrashState.ACTIVE -> {
                        // Only prune ACTIVE records that actually originated from OS system trash
                        // (and were later restored externally in Gallery). App-managed trashed videos
                        // stay ACTIVE in MediaStore intentionally and must remain in VideoHatak Trash.
                        if (dbItem.contentUri in systemSyncedTrashedUris) {
                            systemSyncedTrashedUris.remove(dbItem.contentUri)
                            runCatching { dbStore.deleteTrashItemById(dbItem.id) }
                        }
                    }
                    MediaStoreTrashState.TRASHED,
                    MediaStoreTrashState.UNVERIFIABLE -> Unit
                }
            }
        }
    }

    override suspend fun refresh() = withContext(ioDispatcher) {
        mutex.withLock {
            systemTrashGateway?.let { gateway ->
                syncWithSystemTrashLocked(gateway)
            }
            loadFromDbSync()
        }
    }

    override fun clearError() {
        _trashError.value = null
    }

    override suspend fun moveToTrash(video: VideoItem): TrashItem? = withContext(ioDispatcher) {
        val gateway = systemTrashGateway
        if (gateway == null) {
            mutex.withLock {
                ensureLoadedLocked()
                val uriString = video.contentUri.toString()
                if (uriString.isBlank()) {
                    _trashError.value = "مسار الفيديو غير صالح للنقل إلى سلة المحذوفات"
                    return@withLock null
                }
                val existing = _trashItems.value.firstOrNull { it.contentUri == uriString }
                if (existing != null) {
                    return@withLock existing
                }
                return@withLock try {
                    val saved = persistVideosToDbLocked(listOf(video))
                    if (saved.isEmpty()) {
                        _trashError.value = "تعذر حفظ الفيديو في سلة المحذوفات"
                        null
                    } else {
                        _trashError.value = null
                        saved.first()
                    }
                } catch (e: Exception) {
                    _trashError.value = e.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "فشل حفظ الفيديو في سلة المحذوفات"
                    null
                }
            }
        } else {
            when (val res = moveVideosToTrash(listOf(video))) {
                is TrashMoveResult.Moved -> res.savedItems.firstOrNull()
                is TrashMoveResult.RequiresUserConsent -> {
                    _trashError.value = "يتطلب نقل الفيديو موافقة المستخدم من نظام أندرويد"
                    null
                }
                is TrashMoveResult.Failed -> {
                    _trashError.value = res.message
                    null
                }
            }
        }
    }

    override suspend fun moveVideosToTrash(videos: List<VideoItem>): TrashMoveResult = withContext(ioDispatcher) {
        val gateway = systemTrashGateway
        if (gateway == null) {
            return@withContext super.moveVideosToTrash(videos)
        }
        mutex.withLock {
            ensureLoadedLocked()
            val alreadyTrashedUris = _trashedUris.value
            val pendingVideos = videos.filterNot {
                MediaNotificationPrivacy.isVaultVideo(it) || it.contentUri.toString() in alreadyTrashedUris
            }
            if (pendingVideos.isEmpty()) {
                return@withLock TrashMoveResult.Failed("الفيديوهات المحددة موجودة بالفعل في سلة المحذوفات")
            }

            return@withLock when (val outcome = gateway.requestMoveToTrash(pendingVideos)) {
                is GatewayTrashRequestOutcome.Completed -> {
                    val targets = (outcome.trashedVideos + outcome.localOnlyVideos).distinctBy { it.contentUri.toString() }
                    try {
                        val saved = persistVideosToDbLocked(targets)
                        if (saved.isEmpty()) {
                            _trashError.value = "تعذر تسجيل الفيديوهات في سلة المحذوفات"
                            TrashMoveResult.Failed(_trashError.value ?: "تعذر النقل إلى سلة المحذوفات")
                        } else {
                            outcome.trashedVideos.forEach { systemSyncedTrashedUris.add(it.contentUri.toString()) }
                            outcome.localOnlyVideos.forEach { systemSyncedTrashedUris.remove(it.contentUri.toString()) }
                            _trashError.value = null
                            TrashMoveResult.Moved(savedItems = saved, failedCount = outcome.failedCount)
                        }
                    } catch (e: Exception) {
                        _trashError.value = e.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: "فشل تحديث سجل سلة المحذوفات"
                        TrashMoveResult.Failed(_trashError.value ?: "فشل النقل إلى سلة المحذوفات")
                    }
                }
                is GatewayTrashRequestOutcome.NeedsConsent -> {
                    val partialSaved = if (outcome.alreadyTrashedVideos.isNotEmpty()) {
                        runCatching { persistVideosToDbLocked(outcome.alreadyTrashedVideos) }.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                    outcome.alreadyTrashedVideos.forEach { systemSyncedTrashedUris.add(it.contentUri.toString()) }
                    TrashMoveResult.RequiresUserConsent(
                        intentSender = outcome.intentSender,
                        consentVideos = outcome.consentVideos,
                        alreadyMovedItems = partialSaved,
                        localOnlyVideos = outcome.localOnlyVideos
                    )
                }
                is GatewayTrashRequestOutcome.Failed -> {
                    _trashError.value = outcome.message
                    TrashMoveResult.Failed(outcome.message)
                }
            }
        }
    }

    override suspend fun finalizeMoveToTrashAfterConsent(
        consentVideos: List<VideoItem>,
        localOnlyVideos: List<VideoItem>,
        granted: Boolean
    ): TrashMoveResult = withContext(ioDispatcher) {
        val gateway = systemTrashGateway
        if (gateway == null) {
            return@withContext super.finalizeMoveToTrashAfterConsent(consentVideos, localOnlyVideos, granted)
        }
        mutex.withLock {
            ensureLoadedLocked()
            if (!granted) {
                return@withLock TrashMoveResult.Failed(
                    "لم يتم منح موافقة نقل الفيديو إلى سلة مهملات النظام — بقي الفيديو في مكانه الأصلي"
                )
            }
            val verifiedMediaStore = gateway.verifyMovedToTrash(consentVideos)
            val failedMediaStoreCount = (consentVideos.size - verifiedMediaStore.size).coerceAtLeast(0)
            val toPersist = (verifiedMediaStore + localOnlyVideos).distinctBy { it.contentUri.toString() }
            if (toPersist.isEmpty()) {
                val msg = "لم يكتمل نقل الفيديو إلى سلة مهملات النظام — بقي الفيديو في مكانه الأصلي"
                _trashError.value = msg
                return@withLock TrashMoveResult.Failed(msg)
            }
            return@withLock try {
                val saved = persistVideosToDbLocked(toPersist)
                if (saved.isEmpty()) {
                    val msg = "تعذر تحديث سجل سلة المحذوفات بعد النقل"
                    _trashError.value = msg
                    TrashMoveResult.Failed(msg)
                } else {
                    verifiedMediaStore.forEach { systemSyncedTrashedUris.add(it.contentUri.toString()) }
                    localOnlyVideos.forEach { systemSyncedTrashedUris.remove(it.contentUri.toString()) }
                    _trashError.value = null
                    TrashMoveResult.Moved(savedItems = saved, failedCount = failedMediaStoreCount)
                }
            } catch (e: Exception) {
                val msg = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "فشل حفظ سجل سلة المحذوفات"
                _trashError.value = msg
                TrashMoveResult.Failed(msg)
            }
        }
    }

    override suspend fun restoreFromTrash(trashId: Long): TrashItem? = withContext(ioDispatcher) {
        val gateway = systemTrashGateway
        if (gateway == null) {
            mutex.withLock {
                ensureLoadedLocked()
                try {
                    val existing = _trashItems.value.firstOrNull { it.id == trashId }
                        ?: dbStore.getAllTrashItems().firstOrNull { it.id == trashId }
                        ?: return@withLock null
                    val deletedRows = dbStore.deleteTrashItemById(trashId)
                    if (deletedRows > 0) {
                        _trashError.value = null
                        loadFromDbSync()
                        existing
                    } else {
                        _trashError.value = "تعذر تحديث سجل سلة المحذوفات أثناء الاستعادة"
                        null
                    }
                } catch (e: Exception) {
                    _trashError.value = e.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "فشل استعادة السجل من سلة المحذوفات"
                    null
                }
            }
        } else {
            when (val res = restoreFromSystemTrash(trashId)) {
                is TrashRestoreResult.Restored -> res.item
                is TrashRestoreResult.RequiresUserConsent -> {
                    _trashError.value = "تتطلب استعادة الفيديو موافقة المستخدم من نظام أندرويد"
                    null
                }
                is TrashRestoreResult.MissingOnDevice -> {
                    _trashError.value = "لم يعد الفيديو موجودًا على الجهاز"
                    null
                }
                is TrashRestoreResult.Failed -> {
                    _trashError.value = res.message
                    null
                }
            }
        }
    }

    override suspend fun restoreFromSystemTrash(trashId: Long): TrashRestoreResult = withContext(ioDispatcher) {
        val gateway = systemTrashGateway
        if (gateway == null) {
            return@withContext super.restoreFromSystemTrash(trashId)
        }
        mutex.withLock {
            ensureLoadedLocked()
            val existing = _trashItems.value.firstOrNull { it.id == trashId }
                ?: runCatching { dbStore.getAllTrashItems().firstOrNull { it.id == trashId } }.getOrNull()
                ?: return@withLock TrashRestoreResult.Failed("تعذر العثور على السجل داخل سلة المحذوفات")

            return@withLock when (val outcome = gateway.requestRestoreFromTrash(existing)) {
                GatewayRestoreRequestOutcome.Restored -> {
                    try {
                        val deletedRows = dbStore.deleteTrashItemById(trashId)
                        if (deletedRows > 0) {
                            systemSyncedTrashedUris.remove(existing.contentUri)
                            _trashError.value = null
                            loadFromDbSync()
                            TrashRestoreResult.Restored(existing)
                        } else {
                            val msg = "تعذر تحديث سجل سلة المحذوفات بعد الاستعادة"
                            _trashError.value = msg
                            TrashRestoreResult.Failed(msg)
                        }
                    } catch (e: Exception) {
                        val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: "فشل تحديث سجل سلة المحذوفات"
                        _trashError.value = msg
                        TrashRestoreResult.Failed(msg)
                    }
                }
                is GatewayRestoreRequestOutcome.NeedsConsent -> {
                    TrashRestoreResult.RequiresUserConsent(outcome.intentSender, existing)
                }
                GatewayRestoreRequestOutcome.MissingOnDevice -> {
                    TrashRestoreResult.MissingOnDevice(existing)
                }
                is GatewayRestoreRequestOutcome.Failed -> {
                    _trashError.value = outcome.message
                    TrashRestoreResult.Failed(outcome.message)
                }
            }
        }
    }

    override suspend fun finalizeRestoreFromTrashAfterConsent(
        trashId: Long,
        granted: Boolean
    ): TrashRestoreResult = withContext(ioDispatcher) {
        val gateway = systemTrashGateway
        if (gateway == null) {
            return@withContext super.finalizeRestoreFromTrashAfterConsent(trashId, granted)
        }
        mutex.withLock {
            ensureLoadedLocked()
            val existing = _trashItems.value.firstOrNull { it.id == trashId }
                ?: runCatching { dbStore.getAllTrashItems().firstOrNull { it.id == trashId } }.getOrNull()
                ?: return@withLock TrashRestoreResult.Failed("تعذر العثور على السجل داخل سلة المحذوفات")

            if (!granted) {
                return@withLock TrashRestoreResult.Failed("لم يتم منح موافقة استعادة الفيديو من سلة مهملات النظام")
            }

            return@withLock when (val outcome = gateway.verifyRestoredToActive(existing)) {
                GatewayRestoreRequestOutcome.Restored -> {
                    try {
                        val deletedRows = dbStore.deleteTrashItemById(trashId)
                        if (deletedRows > 0) {
                            systemSyncedTrashedUris.remove(existing.contentUri)
                            _trashError.value = null
                            loadFromDbSync()
                            TrashRestoreResult.Restored(existing)
                        } else {
                            val msg = "تعذر تحديث سجل سلة المحذوفات بعد الاستعادة"
                            _trashError.value = msg
                            TrashRestoreResult.Failed(msg)
                        }
                    } catch (e: Exception) {
                        val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: "فشل تحديث سجل سلة المحذوفات"
                        _trashError.value = msg
                        TrashRestoreResult.Failed(msg)
                    }
                }
                GatewayRestoreRequestOutcome.MissingOnDevice -> TrashRestoreResult.MissingOnDevice(existing)
                is GatewayRestoreRequestOutcome.NeedsConsent -> {
                    TrashRestoreResult.Failed("لا تزال الاستعادة بانتظار موافقة النظام")
                }
                is GatewayRestoreRequestOutcome.Failed -> {
                    _trashError.value = outcome.message
                    TrashRestoreResult.Failed(outcome.message)
                }
            }
        }
    }

    override suspend fun removeRecord(trashId: Long): Boolean = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            try {
                val targetUri = _trashItems.value.firstOrNull { it.id == trashId }?.contentUri
                val rows = dbStore.deleteTrashItemById(trashId)
                if (rows > 0 && targetUri != null) {
                    systemSyncedTrashedUris.remove(targetUri)
                }
                _trashError.value = null
                loadFromDbSync()
                rows > 0
            } catch (e: Exception) {
                _trashError.value = e.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "تعذر إزالة السجل من سلة المحذوفات"
                false
            }
        }
    }

    override suspend fun clearAllRecords() = withContext(ioDispatcher) {
        mutex.withLock {
            try {
                dbStore.clearAllTrashItems()
                systemSyncedTrashedUris.clear()
                _trashError.value = null
                loadFromDbSync()
            } catch (e: Exception) {
                _trashError.value = e.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "تعذر إفراغ سجل سلة المحذوفات"
            }
        }
    }
}
