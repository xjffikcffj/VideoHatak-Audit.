package com.videohatak.player.feature.library

import android.content.IntentSender
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.videohatak.player.core.data.repository.MediaExistenceResult
import com.videohatak.player.core.data.repository.PendingVideoFileOp
import com.videohatak.player.core.data.repository.VideoFileOperationResult
import com.videohatak.player.core.data.repository.VideoRepository
import com.videohatak.player.core.model.SortOrder
import com.videohatak.player.core.model.VideoFolder
import com.videohatak.player.core.model.VideoItem
import com.videohatak.player.core.permission.PermissionHelper
import com.videohatak.player.core.permission.VideoPermissionStatus
import com.videohatak.player.core.trash.model.TrashItem
import com.videohatak.player.core.trash.repository.TrashMoveResult
import com.videohatak.player.core.trash.repository.TrashRepository
import com.videohatak.player.core.trash.repository.TrashRestoreResult
import com.videohatak.player.core.diagnostics.PerformanceDiagnostics
import com.videohatak.player.core.vault.model.VaultHiddenMatcher
import com.videohatak.player.core.vault.model.VaultHiddenOriginal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

sealed interface LibraryUiEvent {
    data class ShowMessage(val message: String) : LibraryUiEvent
    data class LaunchWritePermission(val intentSender: IntentSender) : LibraryUiEvent
    data class RequestLegacyWritePermission(val permission: String) : LibraryUiEvent
}

class LibraryViewModel(
    private val videoRepository: VideoRepository,
    private val trashRepository: TrashRepository? = null,
    private val scrollStore: LibraryScrollStore? = null,
    private val vaultHiddenEntries: StateFlow<List<VaultHiddenOriginal>> = MutableStateFlow(emptyList()),
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    private val _permissionStatus = MutableStateFlow<VideoPermissionStatus>(VideoPermissionStatus.NotRequested)
    private val _isLoading = MutableStateFlow(false)
    private val _rawVideos = MutableStateFlow<List<VideoItem>>(emptyList())
    private val _errorMessage = MutableStateFlow<String?>(null)

    private val _events = MutableSharedFlow<LibraryUiEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<LibraryUiEvent> = _events.asSharedFlow()

    private var pendingFileOp: PendingVideoFileOp? = null
    private var pendingBulkTrashItems: MutableList<TrashItem> = mutableListOf()
    private var pendingBatchDeleteItems: List<TrashItem> = emptyList()
    private var pendingBulkDeletedCount: Int = 0
    private var pendingBulkFailedCount: Int = 0

    val searchQuery = MutableStateFlow("")
    val sortOrder = MutableStateFlow(SortOrder.DATE_DESC)
    val currentTab = MutableStateFlow(LibraryTab.VIDEOS)
    val selectedFolder = MutableStateFlow<VideoFolder?>(null)

    private val _videosScrollPosition = MutableStateFlow(LibraryScrollPosition())
    val videosScrollPosition: StateFlow<LibraryScrollPosition> = _videosScrollPosition.asStateFlow()

    private val _isVideosScrollLoaded = MutableStateFlow(scrollStore == null)
    val isVideosScrollLoaded: StateFlow<Boolean> = _isVideosScrollLoaded.asStateFlow()

    private val _foldersScrollPosition = MutableStateFlow(LibraryScrollPosition())
    val foldersScrollPosition: StateFlow<LibraryScrollPosition> = _foldersScrollPosition.asStateFlow()

    @Volatile
    private var hasLocalVideosScrollSave = false
    private val videosScrollSaveMutex = Mutex()

    @Volatile
    private var lastHandledPermissionStatus: VideoPermissionStatus = VideoPermissionStatus.NotRequested
    @Volatile
    private var hasCompletedInitialLoad: Boolean = false
    private var loadVideosJob: Job? = null
    private val loadGeneration = AtomicLong(0L)

    init {
        if (scrollStore != null) {
            viewModelScope.launch {
                try {
                    val persisted = scrollStore.videosScrollPosition.first()
                    if (!hasLocalVideosScrollSave) {
                        _videosScrollPosition.value = persisted
                    }
                } finally {
                    _isVideosScrollLoaded.value = true
                }
            }
        }
    }

    val trashItems: StateFlow<List<TrashItem>> =
        trashRepository?.trashItems ?: MutableStateFlow(emptyList())

    val trashError: StateFlow<String?> =
        trashRepository?.trashError ?: MutableStateFlow(null)

    private val _trashExistenceMap = MutableStateFlow<Map<Long, MediaExistenceResult>>(emptyMap())
    val trashExistenceMap: StateFlow<Map<Long, MediaExistenceResult>> = _trashExistenceMap.asStateFlow()

    private val _missingTrashItemPendingRemoval = MutableStateFlow<TrashItem?>(null)
    val missingTrashItemPendingRemoval: StateFlow<TrashItem?> = _missingTrashItemPendingRemoval.asStateFlow()

    private val trashedUrisFlow: StateFlow<Set<String>> =
        trashRepository?.trashedUris ?: MutableStateFlow(emptySet())

    private data class VisibleLibrarySnapshot(
        val visibleVideos: List<VideoItem> = emptyList(),
        val folders: List<VideoFolder> = emptyList()
    )

    private data class FilterInputs(
        val query: String,
        val sort: SortOrder,
        val folderId: String?
    )

    private val visibleSnapshotFlow: SharedFlow<VisibleLibrarySnapshot> = combine(
        _rawVideos,
        trashedUrisFlow,
        vaultHiddenEntries
    ) { videos, trashedUris, vaultHidden ->
        PerformanceDiagnostics.measure(
            operation = "library_visible_and_folders",
            details = { "raw=${videos.size}" }
        ) {
            if (videos.isEmpty()) {
                VisibleLibrarySnapshot()
            } else {
                val visibleNotTrashed = if (trashedUris.isEmpty()) {
                    videos
                } else {
                    videos.filterNot { it.contentUri.toString() in trashedUris }
                }
                val visibleVideos = VaultHiddenMatcher.filterVisibleVideos(visibleNotTrashed, vaultHidden)
                val folders = if (visibleVideos.isEmpty()) {
                    emptyList()
                } else {
                    videoRepository.groupIntoFolders(visibleVideos)
                }
                VisibleLibrarySnapshot(
                    visibleVideos = visibleVideos,
                    folders = folders
                )
            }
        }
    }
        .flowOn(computeDispatcher)
        .distinctUntilChanged()
        .shareIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            replay = 1
        )

    private val filterInputsFlow = combine(
        searchQuery,
        sortOrder,
        selectedFolder.map { it?.bucketId }.distinctUntilChanged()
    ) { query, sort, folderId ->
        FilterInputs(query = query, sort = sort, folderId = folderId)
    }

    private val filteredVideosFlow = combine(
        visibleSnapshotFlow.map { it.visibleVideos }.distinctUntilChanged(),
        filterInputsFlow
    ) { visibleVideos, inputs ->
        PerformanceDiagnostics.measure(
            operation = "library_filter_and_sort",
            details = { "visible=${visibleVideos.size},q=${inputs.query.length}" }
        ) {
            videoRepository.filterAndSort(
                videos = visibleVideos,
                query = inputs.query,
                sortOrder = inputs.sort.asVideoSortOrder,
                folderId = inputs.folderId
            )
        }
    }
        .flowOn(computeDispatcher)
        .distinctUntilChanged()

    val uiState: StateFlow<LibraryUiState> = combine(
        _permissionStatus,
        _isLoading,
        _errorMessage,
        visibleSnapshotFlow,
        filteredVideosFlow
    ) { status, loading, errorMsg, visibleSnapshot, filtered ->
        LibraryUiState(
            permissionStatus = status,
            isLoading = loading,
            allVideos = visibleSnapshot.visibleVideos,
            filteredVideos = filtered,
            folders = visibleSnapshot.folders,
            errorMessage = errorMsg
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = LibraryUiState(isLoading = true)
    )

    init {
        startSelectedFolderSync()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startSelectedFolderSync() {
        viewModelScope.launch {
            selectedFolder
                .map { it?.bucketId }
                .distinctUntilChanged()
                .flatMapLatest { bucketId ->
                    if (bucketId == null) {
                        emptyFlow()
                    } else {
                        visibleSnapshotFlow.map { snapshot ->
                            snapshot.folders.firstOrNull { it.bucketId == bucketId }
                        }
                    }
                }
                .collect { refreshedFolder ->
                    if (selectedFolder.value != refreshedFolder) {
                        selectedFolder.value = refreshedFolder
                    }
                }
        }
    }

    fun onPermissionStatusChanged(status: VideoPermissionStatus) =
        onPermissionStatusChanged(status = status, forceRefresh = false)

    fun onPermissionStatusChanged(status: VideoPermissionStatus, forceRefresh: Boolean) {
        val statusChanged = status != lastHandledPermissionStatus
        lastHandledPermissionStatus = status
        _permissionStatus.value = status

        if (!PermissionHelper.hasAnyAccess(status)) {
            loadVideosJob?.cancel()
            loadVideosJob = null
            _isLoading.value = false
            if (trashRepository != null && !hasCompletedInitialLoad) {
                viewModelScope.launch {
                    trashRepository.refresh()
                }
            }
            return
        }

        val loadAlreadyActive = loadVideosJob?.isActive == true
        if (forceRefresh || statusChanged || (!hasCompletedInitialLoad && !loadAlreadyActive)) {
            loadVideos(
                force = forceRefresh || statusChanged,
                includeTrashRefresh = forceRefresh || !hasCompletedInitialLoad
            )
        }
    }

    // Backward-compatible alias
    fun updatePermissionState(status: VideoPermissionStatus) =
        onPermissionStatusChanged(status = status, forceRefresh = false)

    fun onSearchQueryChanged(query: String) {
        searchQuery.value = query
    }

    fun onSortOrderChanged(order: SortOrder) {
        sortOrder.value = order
    }

    fun onTabSelected(tab: LibraryTab) {
        currentTab.value = if (tab == LibraryTab.FAVORITES) LibraryTab.PLAYLISTS else tab
    }

    fun saveVideosScrollPosition(index: Int, offset: Int) {
        hasLocalVideosScrollSave = true
        val next = LibraryScrollPosition(
            firstVisibleItemIndex = index.coerceAtLeast(0),
            firstVisibleItemScrollOffset = offset.coerceAtLeast(0)
        )
        if (_videosScrollPosition.value != next) {
            _videosScrollPosition.value = next
        }
        if (scrollStore != null) {
            viewModelScope.launch {
                videosScrollSaveMutex.withLock {
                    scrollStore.saveVideosScrollPosition(_videosScrollPosition.value)
                }
            }
        }
    }

    fun saveFoldersScrollPosition(index: Int, offset: Int) {
        _foldersScrollPosition.value = LibraryScrollPosition(
            firstVisibleItemIndex = index.coerceAtLeast(0),
            firstVisibleItemScrollOffset = offset.coerceAtLeast(0)
        )
    }

    fun onFolderSelected(folder: VideoFolder) {
        selectedFolder.value = folder
    }

    fun clearFolderSelection() {
        selectedFolder.value = null
    }

    fun renameVideo(video: VideoItem, newTitle: String) {
        viewModelScope.launch {
            handleFileOpResult(
                result = videoRepository.renameVideo(video, newTitle),
                successMessage = "تم تغيير اسم الفيديو بنجاح"
            )
        }
    }

    fun moveVideoToFolder(video: VideoItem, targetRelativePath: String, targetFolderName: String) {
        viewModelScope.launch {
            handleFileOpResult(
                result = videoRepository.moveVideoToFolder(video, targetRelativePath, targetFolderName),
                successMessage = "تم نقل الفيديو إلى \"$targetFolderName\""
            )
        }
    }

    fun moveVideosToFolder(
        videos: List<VideoItem>,
        targetRelativePath: String,
        targetFolderName: String
    ) {
        val publicVideos = videos.filterNot {
            it.bucketId == "secure_vault" || it.contentUri.scheme.equals("vault", ignoreCase = true)
        }
        if (publicVideos.isEmpty()) return
        if (publicVideos.size == 1) {
            moveVideoToFolder(publicVideos.first(), targetRelativePath, targetFolderName)
            return
        }
        viewModelScope.launch {
            processBatchMove(
                PendingVideoFileOp.BatchMove(
                    remainingVideos = publicVideos,
                    targetRelativePath = targetRelativePath,
                    targetFolderName = targetFolderName
                )
            )
        }
    }

    private suspend fun processBatchMove(op: PendingVideoFileOp.BatchMove) {
        val remaining = op.remainingVideos.toMutableList()
        var moved = op.movedCount
        var failed = op.failedCount

        while (remaining.isNotEmpty()) {
            val video = remaining.removeAt(0)
            when (val res = videoRepository.moveVideoToFolder(video, op.targetRelativePath, op.targetFolderName)) {
                is VideoFileOperationResult.Success -> moved++
                is VideoFileOperationResult.PartialSuccess -> {
                    moved += res.succeededCount
                    failed += res.failedCount
                }
                is VideoFileOperationResult.RequiresPermission -> {
                    val resumeList = listOf(video) + remaining
                    pendingFileOp = PendingVideoFileOp.BatchMove(
                        remainingVideos = resumeList,
                        targetRelativePath = op.targetRelativePath,
                        targetFolderName = op.targetFolderName,
                        movedCount = moved,
                        failedCount = failed
                    )
                    _events.tryEmit(LibraryUiEvent.LaunchWritePermission(res.intentSender))
                    return
                }
                is VideoFileOperationResult.RequiresLegacyWritePermission -> {
                    val resumeList = listOf(video) + remaining
                    pendingFileOp = PendingVideoFileOp.BatchMove(
                        remainingVideos = resumeList,
                        targetRelativePath = op.targetRelativePath,
                        targetFolderName = op.targetFolderName,
                        movedCount = moved,
                        failedCount = failed
                    )
                    _events.tryEmit(LibraryUiEvent.RequestLegacyWritePermission(res.permission))
                    return
                }
                is VideoFileOperationResult.Error -> failed++
            }
        }

        loadVideos()
        val msg = when {
            moved > 0 && failed == 0 -> "تم نقل $moved فيديو إلى \"${op.targetFolderName}\""
            moved > 0 && failed > 0 -> "تم نقل $moved فيديو إلى \"${op.targetFolderName}\"، وتعذر نقل $failed"
            else -> "تعذر نقل الفيديوهات المحددة"
        }
        _events.tryEmit(LibraryUiEvent.ShowMessage(msg))
    }

    fun deleteMovedVaultOriginals(
        sourceUris: List<Uri>,
        encryptedCount: Int,
        encryptedFailedCount: Int = 0
    ) {
        if (encryptedCount <= 0 && encryptedFailedCount <= 0) return
        viewModelScope.launch {
            if (sourceUris.isEmpty()) {
                loadVideos()
                val msg = when {
                    encryptedFailedCount > 0 ->
                        "تمت إضافة $encryptedCount فيديو إلى الخزنة بنجاح، وتعذر نقل $encryptedFailedCount"
                    encryptedCount == 1 -> "تمت إضافة الفيديو إلى الخزنة بنجاح"
                    else -> "تمت إضافة $encryptedCount فيديو إلى الخزنة بنجاح"
                }
                _events.tryEmit(LibraryUiEvent.ShowMessage(msg))
                return@launch
            }
            when (val res = videoRepository.deleteVaultOriginals(sourceUris, encryptedCount)) {
                is VideoFileOperationResult.Success -> {
                    loadVideos()
                    val msg = when {
                        encryptedFailedCount > 0 ->
                            "تمت إضافة $encryptedCount فيديو إلى الخزنة بنجاح، وتعذر نقل $encryptedFailedCount"
                        encryptedCount == 1 -> "تمت إضافة الفيديو إلى الخزنة بنجاح"
                        else -> "تمت إضافة $encryptedCount فيديو إلى الخزنة بنجاح"
                    }
                    _events.tryEmit(LibraryUiEvent.ShowMessage(msg))
                }
                is VideoFileOperationResult.PartialSuccess -> {
                    loadVideos()
                    val msg = buildVaultPartialCleanupMessage(
                        encryptedCount = encryptedCount,
                        encryptedFailedCount = encryptedFailedCount,
                        removedPublicCount = res.succeededCount,
                        failedPublicCount = res.failedCount
                    )
                    _events.tryEmit(LibraryUiEvent.ShowMessage(msg))
                }
                is VideoFileOperationResult.RequiresPermission -> {
                    val op = res.pendingOp
                    pendingFileOp = if (op is PendingVideoFileOp.DeleteVaultOriginals) {
                        op.copy(encryptedFailedCount = encryptedFailedCount)
                    } else op
                    _events.tryEmit(LibraryUiEvent.LaunchWritePermission(res.intentSender))
                }
                is VideoFileOperationResult.RequiresLegacyWritePermission -> {
                    val op = res.pendingOp
                    pendingFileOp = if (op is PendingVideoFileOp.DeleteVaultOriginals) {
                        op.copy(encryptedFailedCount = encryptedFailedCount)
                    } else op
                    _events.tryEmit(LibraryUiEvent.RequestLegacyWritePermission(res.permission))
                }
                is VideoFileOperationResult.Error -> {
                    loadVideos()
                    val encFailSuffix = if (encryptedFailedCount > 0) "، وتعذر تشفير $encryptedFailedCount" else ""
                    _events.tryEmit(
                        LibraryUiEvent.ShowMessage(
                            "تمت إضافة النسخة المشفرة إلى الخزنة ($encryptedCount) بنجاح$encFailSuffix، لكن ${res.message}"
                        )
                    )
                }
            }
        }
    }

    private fun buildVaultPartialCleanupMessage(
        encryptedCount: Int,
        encryptedFailedCount: Int,
        removedPublicCount: Int,
        failedPublicCount: Int
    ): String {
        val encFailPart = if (encryptedFailedCount > 0) " وتعذر نقل $encryptedFailedCount،" else ""
        return "تمت إضافة $encryptedCount إلى الخزنة بنجاح،$encFailPart وأُزيلت $removedPublicCount نسخة عامة، وبقيت $failedPublicCount نسخة عامة لم تُزل"
    }

    fun moveToTrash(video: VideoItem) {
        viewModelScope.launch {
            if (video.bucketId == "secure_vault" || video.contentUri.scheme.equals("vault", ignoreCase = true)) {
                _events.tryEmit(LibraryUiEvent.ShowMessage("لا يمكن نقل مقاطع الخزنة الخاصة إلى سلة المحذوفات"))
                return@launch
            }
            if (video.contentUri.toString() in trashedUrisFlow.value) {
                _events.tryEmit(LibraryUiEvent.ShowMessage("\"${video.safeTitle}\" موجود بالفعل في سلة المحذوفات"))
                return@launch
            }
            moveVideosToTrashInternal(listOf(video), singleTitle = video.safeTitle)
        }
    }

    fun trashVideos(videos: List<VideoItem>) {
        if (videos.isEmpty()) return
        if (videos.size == 1) {
            moveToTrash(videos.first())
            return
        }
        viewModelScope.launch {
            moveVideosToTrashInternal(videos, singleTitle = null)
        }
    }

    private suspend fun moveVideosToTrashInternal(
        videos: List<VideoItem>,
        singleTitle: String?
    ) {
        val repo = trashRepository
        if (repo == null) {
            _events.tryEmit(LibraryUiEvent.ShowMessage("خدمة سلة المحذوفات غير متاحة حاليًا"))
            return
        }
        val alreadyTrashed = trashedUrisFlow.value
        val validCandidates = videos.filterNot {
            it.bucketId == "secure_vault" ||
                it.contentUri.scheme.equals("vault", ignoreCase = true) ||
                it.contentUri.toString() in alreadyTrashed
        }
        if (validCandidates.isEmpty()) {
            val hasVault = videos.any {
                it.bucketId == "secure_vault" || it.contentUri.scheme.equals("vault", ignoreCase = true)
            }
            val msg = if (hasVault) {
                "لا يمكن نقل مقاطع الخزنة الخاصة إلى سلة المحذوفات"
            } else {
                "الفيديوهات المحددة موجودة بالفعل في سلة المحذوفات"
            }
            _events.tryEmit(LibraryUiEvent.ShowMessage(msg))
            return
        }

        when (val result = repo.moveVideosToTrash(validCandidates)) {
            is TrashMoveResult.Moved -> {
                if (result.savedItems.isNotEmpty()) {
                    _trashExistenceMap.value = _trashExistenceMap.value +
                        result.savedItems.associate { it.id to MediaExistenceResult.Exists }
                    loadVideos(force = true, includeTrashRefresh = false)
                }
                val msg = when {
                    singleTitle != null && result.savedItems.isNotEmpty() ->
                        "تم نقل \"$singleTitle\" إلى سلة المحذوفات"
                    result.savedItems.isNotEmpty() && result.failedCount == 0 ->
                        "تم نقل ${result.savedItems.size} فيديو إلى سلة المحذوفات"
                    result.savedItems.isNotEmpty() && result.failedCount > 0 ->
                        "تم نقل ${result.savedItems.size} فيديو إلى السلة، وتعذر نقل ${result.failedCount}"
                    else -> "تعذر نقل الفيديوهات المحددة إلى سلة المحذوفات"
                }
                _events.tryEmit(LibraryUiEvent.ShowMessage(msg))
            }
            is TrashMoveResult.RequiresUserConsent -> {
                if (result.alreadyMovedItems.isNotEmpty()) {
                    _trashExistenceMap.value = _trashExistenceMap.value +
                        result.alreadyMovedItems.associate { it.id to MediaExistenceResult.Exists }
                    loadVideos(force = true, includeTrashRefresh = false)
                }
                pendingFileOp = PendingVideoFileOp.MoveToTrash(
                    consentVideos = result.consentVideos,
                    unsupportedLocalOnlyVideos = result.localOnlyVideos
                )
                _events.tryEmit(LibraryUiEvent.LaunchWritePermission(result.intentSender))
            }
            is TrashMoveResult.Failed -> {
                _events.tryEmit(LibraryUiEvent.ShowMessage(result.message))
            }
        }
    }

    fun refreshTrashStatus() {
        viewModelScope.launch {
            val previousUris = trashItems.value.mapTo(HashSet()) { it.contentUri }
            trashRepository?.refresh()
            val items = trashItems.value
            val statusMap = LinkedHashMap<Long, MediaExistenceResult>(items.size)
            for (item in items) {
                statusMap[item.id] = videoRepository.checkMediaExistence(item.toVideoItem())
            }
            _trashExistenceMap.value = statusMap
            val currentUris = items.mapTo(HashSet()) { it.contentUri }
            if (previousUris != currentUris && PermissionHelper.hasAnyAccess(_permissionStatus.value)) {
                loadVideos(force = true, includeTrashRefresh = false)
            }
        }
    }

    fun dismissTrashError() {
        trashRepository?.clearError()
    }

    fun restoreFromTrash(trashItem: TrashItem) {
        viewModelScope.launch {
            val label = trashItem.title.ifBlank { trashItem.displayName }
            when (val existence = videoRepository.checkMediaExistence(trashItem.toVideoItem())) {
                MediaExistenceResult.Exists -> {
                    _trashExistenceMap.value = _trashExistenceMap.value + (trashItem.id to MediaExistenceResult.Exists)
                    when (val result = trashRepository?.restoreFromSystemTrash(trashItem.id)) {
                        is TrashRestoreResult.Restored -> {
                            _trashExistenceMap.value = _trashExistenceMap.value - trashItem.id
                            loadVideos(force = true, includeTrashRefresh = false)
                            _events.tryEmit(LibraryUiEvent.ShowMessage("تمت استعادة \"$label\""))
                        }
                        is TrashRestoreResult.RequiresUserConsent -> {
                            pendingFileOp = PendingVideoFileOp.RestoreFromTrash(result.item)
                            _events.tryEmit(LibraryUiEvent.LaunchWritePermission(result.intentSender))
                        }
                        is TrashRestoreResult.MissingOnDevice -> {
                            _trashExistenceMap.value = _trashExistenceMap.value + (trashItem.id to MediaExistenceResult.Missing)
                            _missingTrashItemPendingRemoval.value = trashItem
                        }
                        is TrashRestoreResult.Failed -> {
                            _events.tryEmit(LibraryUiEvent.ShowMessage(result.message))
                        }
                        null -> {
                            _events.tryEmit(LibraryUiEvent.ShowMessage("تعذر استعادة \"$label\" من سلة المحذوفات"))
                        }
                    }
                }
                MediaExistenceResult.Missing -> {
                    _trashExistenceMap.value = _trashExistenceMap.value + (trashItem.id to MediaExistenceResult.Missing)
                    _missingTrashItemPendingRemoval.value = trashItem
                }
                is MediaExistenceResult.Unverifiable -> {
                    _trashExistenceMap.value = _trashExistenceMap.value + (trashItem.id to existence)
                    _events.tryEmit(
                        LibraryUiEvent.ShowMessage(
                            "تعذر التحقق من وجود \"$label\": ${existence.reason} — تم الإبقاء على السجل في السلة"
                        )
                    )
                }
            }
        }
    }

    fun confirmRemoveMissingTrashRecord(trashItem: TrashItem) {
        viewModelScope.launch {
            _missingTrashItemPendingRemoval.value = null
            val removed = trashRepository?.removeRecord(trashItem.id) == true
            val label = trashItem.title.ifBlank { trashItem.displayName }
            if (removed) {
                _trashExistenceMap.value = _trashExistenceMap.value - trashItem.id
                _events.tryEmit(LibraryUiEvent.ShowMessage("تمت إزالة سجل \"$label\" من سلة المحذوفات"))
            } else {
                val err = trashRepository?.trashError?.value ?: "تعذر إزالة السجل من سلة المحذوفات"
                _events.tryEmit(LibraryUiEvent.ShowMessage(err))
            }
        }
    }

    fun dismissMissingTrashRemoval() {
        _missingTrashItemPendingRemoval.value = null
    }

    fun deleteTrashItemPermanently(trashItem: TrashItem) {
        viewModelScope.launch {
            pendingBulkTrashItems.clear()
            pendingBatchDeleteItems = emptyList()
            pendingBulkDeletedCount = 0
            pendingBulkFailedCount = 0
            val label = trashItem.title.ifBlank { trashItem.displayName }
            when (val existence = videoRepository.checkMediaExistence(trashItem.toVideoItem())) {
                is MediaExistenceResult.Unverifiable -> {
                    _trashExistenceMap.value = _trashExistenceMap.value + (trashItem.id to existence)
                    _events.tryEmit(
                        LibraryUiEvent.ShowMessage("تعذر الحذف النهائي لعدم إمكانية التحقق من الملف: ${existence.reason}")
                    )
                    return@launch
                }
                MediaExistenceResult.Missing -> {
                    _trashExistenceMap.value = _trashExistenceMap.value + (trashItem.id to MediaExistenceResult.Missing)
                    val removed = trashRepository?.removeRecord(trashItem.id) == true
                    if (removed) {
                        _trashExistenceMap.value = _trashExistenceMap.value - trashItem.id
                        _events.tryEmit(LibraryUiEvent.ShowMessage("الملف مفقود بالفعل على الجهاز — تمت إزالة السجل من السلة"))
                    } else {
                        val err = trashRepository?.trashError?.value
                            ?: "الملف مفقود على الجهاز، لكن تعذر إزالة سجل \"$label\" من سلة المحذوفات"
                        _events.tryEmit(LibraryUiEvent.ShowMessage(err))
                    }
                    return@launch
                }
                MediaExistenceResult.Exists -> Unit
            }
            val result = videoRepository.deleteVideoPermanently(trashItem.toVideoItem(), trashItem.id)
            if (result is VideoFileOperationResult.Success) {
                val removed = trashRepository?.removeRecord(trashItem.id) == true
                if (removed) {
                    _trashExistenceMap.value = _trashExistenceMap.value - trashItem.id
                    handleFileOpResult(
                        result = result,
                        successMessage = "تم حذف الفيديو نهائيًا"
                    )
                } else {
                    loadVideos()
                    val err = trashRepository?.trashError?.value
                        ?: "تم حذف الملف، لكن تعذر إزالة سجل \"$label\" من سلة المحذوفات"
                    _events.tryEmit(LibraryUiEvent.ShowMessage(err))
                }
            } else {
                handleFileOpResult(
                    result = result,
                    successMessage = "تم حذف الفيديو نهائيًا"
                )
            }
        }
    }

    fun emptyTrashBin() {
        viewModelScope.launch {
            pendingBulkTrashItems.clear()
            val items = trashItems.value
            if (items.isEmpty()) {
                pendingBatchDeleteItems = emptyList()
                pendingBulkDeletedCount = 0
                pendingBulkFailedCount = 0
                _events.tryEmit(LibraryUiEvent.ShowMessage("سلة المحذوفات فارغة"))
                return@launch
            }

            val deletableItems = mutableListOf<TrashItem>()
            var preDeletedCount = 0
            var preFailedCount = 0

            for (item in items) {
                val label = item.title.ifBlank { item.displayName }
                when (val existence = videoRepository.checkMediaExistence(item.toVideoItem())) {
                    is MediaExistenceResult.Unverifiable -> {
                        _trashExistenceMap.value = _trashExistenceMap.value + (item.id to existence)
                        preFailedCount++
                        _events.tryEmit(LibraryUiEvent.ShowMessage("تم تجاوز \"$label\": ${existence.reason}"))
                    }
                    MediaExistenceResult.Missing -> {
                        _trashExistenceMap.value = _trashExistenceMap.value + (item.id to MediaExistenceResult.Missing)
                        val removed = trashRepository?.removeRecord(item.id) == true
                        if (removed) {
                            _trashExistenceMap.value = _trashExistenceMap.value - item.id
                            preDeletedCount++
                        } else {
                            preFailedCount++
                            val err = trashRepository?.trashError?.value
                                ?: "الملف مفقود، وتعذر إزالة سجل \"$label\" من سلة المحذوفات"
                            _events.tryEmit(LibraryUiEvent.ShowMessage(err))
                        }
                    }
                    MediaExistenceResult.Exists -> {
                        deletableItems.add(item)
                    }
                }
            }

            if (deletableItems.isEmpty()) {
                pendingBatchDeleteItems = emptyList()
                pendingBulkDeletedCount = 0
                pendingBulkFailedCount = 0
                loadVideos()
                emitEmptyTrashSummary(preDeletedCount, preFailedCount)
                return@launch
            }

            pendingBatchDeleteItems = deletableItems
            pendingBulkDeletedCount = preDeletedCount
            pendingBulkFailedCount = preFailedCount

            val res = videoRepository.deleteVideosPermanently(
                deletableItems.map { it.toVideoItem() to it.id }
            )
            handleBatchPermanentDeleteResult(res)
        }
    }

    private suspend fun handleBatchPermanentDeleteResult(result: VideoFileOperationResult) {
        when (result) {
            is VideoFileOperationResult.RequiresPermission -> {
                val nextOp = result.pendingOp
                if (nextOp is PendingVideoFileOp.BatchDeletePermanent && nextOp.deletedTrashIds.isNotEmpty()) {
                    val removedIds = pruneTrashRecordsById(nextOp.deletedTrashIds)
                    pendingBatchDeleteItems = pendingBatchDeleteItems.filterNot { it.id in removedIds }
                    pendingBulkDeletedCount += removedIds.size
                    pendingBulkFailedCount += (nextOp.deletedTrashIds.size - removedIds.size).coerceAtLeast(0)
                }
                pendingFileOp = nextOp
                _events.tryEmit(LibraryUiEvent.LaunchWritePermission(result.intentSender))
            }
            is VideoFileOperationResult.RequiresLegacyWritePermission -> {
                pendingFileOp = result.pendingOp
                _events.tryEmit(LibraryUiEvent.RequestLegacyWritePermission(result.permission))
            }
            is VideoFileOperationResult.Success -> {
                val targetItems = pendingBatchDeleteItems
                var removedCount = 0
                var dbFailCount = 0
                for (item in targetItems) {
                    val removed = trashRepository?.removeRecord(item.id) == true
                    if (removed) {
                        _trashExistenceMap.value = _trashExistenceMap.value - item.id
                        removedCount++
                    } else {
                        dbFailCount++
                    }
                }
                val totalDeleted = pendingBulkDeletedCount + removedCount
                val totalFailed = pendingBulkFailedCount + dbFailCount
                pendingBatchDeleteItems = emptyList()
                pendingBulkDeletedCount = 0
                pendingBulkFailedCount = 0
                loadVideos()
                emitEmptyTrashSummary(totalDeleted, totalFailed)
            }
            is VideoFileOperationResult.PartialSuccess,
            is VideoFileOperationResult.Error -> {
                val targetItems = pendingBatchDeleteItems
                var verifiedRemovedCount = 0
                var remainingFailedCount = 0
                for (item in targetItems) {
                    val isGone = videoRepository.checkMediaExistence(item.toVideoItem()) is MediaExistenceResult.Missing
                    if (isGone) {
                        val removed = trashRepository?.removeRecord(item.id) == true
                        if (removed) {
                            _trashExistenceMap.value = _trashExistenceMap.value - item.id
                            verifiedRemovedCount++
                        } else {
                            remainingFailedCount++
                        }
                    } else {
                        remainingFailedCount++
                    }
                }
                val totalDeleted = pendingBulkDeletedCount + verifiedRemovedCount
                val totalFailed = pendingBulkFailedCount + remainingFailedCount
                pendingBatchDeleteItems = emptyList()
                pendingBulkDeletedCount = 0
                pendingBulkFailedCount = 0
                loadVideos()
                if (totalDeleted == 0 && result is VideoFileOperationResult.Error) {
                    _events.tryEmit(LibraryUiEvent.ShowMessage(result.message))
                } else {
                    emitEmptyTrashSummary(totalDeleted, totalFailed)
                }
            }
        }
    }

    private suspend fun pruneTrashRecordsById(ids: List<Long>): Set<Long> {
        if (ids.isEmpty()) return emptySet()
        val removed = HashSet<Long>(ids.size)
        for (id in ids.distinct()) {
            if (trashRepository?.removeRecord(id) == true) {
                _trashExistenceMap.value = _trashExistenceMap.value - id
                removed.add(id)
            }
        }
        return removed
    }

    private fun emitEmptyTrashSummary(count: Int, failed: Int) {
        val summaryMessage = when {
            count > 0 && failed == 0 -> "تم حذف $count فيديو من سلة المحذوفات"
            count > 0 && failed > 0 -> "تم حذف $count فيديو من السلة، وتعذر إكمال $failed عنصر"
            failed > 0 -> "تعذر إفراغ العناصر المتبقية في سلة المحذوفات ($failed عنصر)"
            else -> "سلة المحذوفات فارغة"
        }
        _events.tryEmit(LibraryUiEvent.ShowMessage(summaryMessage))
    }

    fun onWritePermissionGranted(granted: Boolean) {
        val op = pendingFileOp
        pendingFileOp = null
        if (!granted || op == null) {
            val preDeleted = pendingBulkDeletedCount
            pendingBulkTrashItems.clear()
            pendingBatchDeleteItems = emptyList()
            pendingBulkDeletedCount = 0
            pendingBulkFailedCount = 0
            if (!granted) {
                when (op) {
                    is PendingVideoFileOp.DeleteVaultOriginals -> {
                        loadVideos()
                        val remainingCount = op.pendingUris.size + op.failedCount
                        val msg = if (op.deletedSoFar > 0) {
                            "تمت إضافة النسخة المشفرة إلى الخزنة (${op.encryptedCount}) بنجاح، وأُزيلت ${op.deletedSoFar} نسخة عامة، وبقيت $remainingCount نسخة عامة لعدم منح الإذن"
                        } else {
                            "تمت إضافة النسخة المشفرة إلى الخزنة (${op.encryptedCount}) بنجاح، وبقيت النسخة العامة في المعرض لعدم منح إذن إزالتها"
                        }
                        _events.tryEmit(LibraryUiEvent.ShowMessage(msg))
                    }
                    is PendingVideoFileOp.BatchDeletePermanent -> {
                        loadVideos()
                        val msg = if (preDeleted > 0) {
                            "تم حذف $preDeleted فيديو من السلة، وبقيت ${op.items.size} عناصر لعدم منح الإذن"
                        } else {
                            "لم يتم منح صلاحية حذف عناصر سلة المحذوفات نهائيًا"
                        }
                        _events.tryEmit(LibraryUiEvent.ShowMessage(msg))
                    }
                    is PendingVideoFileOp.BatchMove -> {
                        loadVideos()
                        val msg = if (op.movedCount > 0) {
                            "تم نقل ${op.movedCount} فيديو فقط، ولم يتم منح إذن لبقية الملفات"
                        } else {
                            "لم يتم منح صلاحية نقل الملفات المحددة"
                        }
                        _events.tryEmit(LibraryUiEvent.ShowMessage(msg))
                    }
                    is PendingVideoFileOp.MoveToTrash -> {
                        _events.tryEmit(
                            LibraryUiEvent.ShowMessage(
                                "لم يتم منح موافقة النقل إلى سلة مهملات النظام — بقي الفيديو في مكانه الأصلي"
                            )
                        )
                    }
                    is PendingVideoFileOp.RestoreFromTrash -> {
                        _events.tryEmit(
                            LibraryUiEvent.ShowMessage("لم يتم منح موافقة استعادة الفيديو من سلة مهملات النظام")
                        )
                    }
                    else -> {
                        _events.tryEmit(LibraryUiEvent.ShowMessage("لم يتم منح صلاحية تعديل الملف"))
                    }
                }
            }
            return
        }
        viewModelScope.launch {
            when (op) {
                is PendingVideoFileOp.Rename -> handleFileOpResult(
                    result = videoRepository.renameVideo(op.video, op.newTitle),
                    successMessage = "تم تغيير اسم الفيديو بنجاح"
                )
                is PendingVideoFileOp.Move -> handleFileOpResult(
                    result = videoRepository.moveVideoToFolder(op.video, op.targetRelativePath, op.targetFolderName),
                    successMessage = "تم نقل الفيديو إلى \"${op.targetFolderName}\""
                )
                is PendingVideoFileOp.BatchMove -> {
                    processBatchMove(op)
                }
                is PendingVideoFileOp.DeleteVaultOriginals -> {
                    val res = videoRepository.completeVaultOriginalsDeleteAfterPermission(op)
                    when (res) {
                        is VideoFileOperationResult.Success -> {
                            loadVideos()
                            val msg = when {
                                op.encryptedFailedCount > 0 ->
                                    "تمت إضافة ${op.encryptedCount} فيديو إلى الخزنة بنجاح، وتعذر نقل ${op.encryptedFailedCount}"
                                op.encryptedCount == 1 -> "تمت إضافة الفيديو إلى الخزنة بنجاح"
                                else -> "تمت إضافة ${op.encryptedCount} فيديو إلى الخزنة بنجاح"
                            }
                            _events.tryEmit(LibraryUiEvent.ShowMessage(msg))
                        }
                        is VideoFileOperationResult.PartialSuccess -> {
                            loadVideos()
                            _events.tryEmit(
                                LibraryUiEvent.ShowMessage(
                                    buildVaultPartialCleanupMessage(
                                        encryptedCount = op.encryptedCount,
                                        encryptedFailedCount = op.encryptedFailedCount,
                                        removedPublicCount = res.succeededCount,
                                        failedPublicCount = res.failedCount
                                    )
                                )
                            )
                        }
                        is VideoFileOperationResult.RequiresPermission -> {
                            val nextOp = res.pendingOp
                            pendingFileOp = if (nextOp is PendingVideoFileOp.DeleteVaultOriginals) {
                                nextOp.copy(encryptedFailedCount = op.encryptedFailedCount)
                            } else nextOp
                            _events.tryEmit(LibraryUiEvent.LaunchWritePermission(res.intentSender))
                        }
                        is VideoFileOperationResult.RequiresLegacyWritePermission -> {
                            val nextOp = res.pendingOp
                            pendingFileOp = if (nextOp is PendingVideoFileOp.DeleteVaultOriginals) {
                                nextOp.copy(encryptedFailedCount = op.encryptedFailedCount)
                            } else nextOp
                            _events.tryEmit(LibraryUiEvent.RequestLegacyWritePermission(res.permission))
                        }
                        is VideoFileOperationResult.Error -> {
                            loadVideos()
                            val encFailSuffix = if (op.encryptedFailedCount > 0) "، وتعذر تشفير ${op.encryptedFailedCount}" else ""
                            _events.tryEmit(
                                LibraryUiEvent.ShowMessage(
                                    "تمت إضافة النسخة المشفرة (${op.encryptedCount}) إلى الخزنة بنجاح$encFailSuffix، لكن ${res.message}"
                                )
                            )
                        }
                    }
                }
                is PendingVideoFileOp.BatchDeletePermanent -> {
                    val res = videoRepository.completeBatchPermanentDeleteAfterPermission(op)
                    handleBatchPermanentDeleteResult(res)
                }
                is PendingVideoFileOp.DeletePermanent -> {
                    val verifyResult = videoRepository.completePermanentDeleteAfterPermission(op.video, op.trashItemId)
                    if (verifyResult is VideoFileOperationResult.Success) {
                        val trashId = op.trashItemId
                        val removed = if (trashId != null) {
                            trashRepository?.removeRecord(trashId) == true
                        } else {
                            true
                        }
                        if (removed && trashId != null) {
                            _trashExistenceMap.value = _trashExistenceMap.value - trashId
                        }
                        loadVideos()
                        if (removed) {
                            _events.tryEmit(LibraryUiEvent.ShowMessage("تم حذف الفيديو نهائيًا"))
                        } else {
                            val err = trashRepository?.trashError?.value
                                ?: "تم حذف الملف، لكن تعذر إزالة السجل من سلة المحذوفات"
                            _events.tryEmit(LibraryUiEvent.ShowMessage(err))
                        }
                    } else {
                        pendingBulkTrashItems.clear()
                        pendingBatchDeleteItems = emptyList()
                        pendingBulkDeletedCount = 0
                        pendingBulkFailedCount = 0
                        handleFileOpResult(
                            result = verifyResult,
                            successMessage = "تم حذف الفيديو نهائيًا"
                        )
                    }
                }
                is PendingVideoFileOp.MoveToTrash -> {
                    when (
                        val res = trashRepository?.finalizeMoveToTrashAfterConsent(
                            consentVideos = op.consentVideos,
                            localOnlyVideos = op.unsupportedLocalOnlyVideos,
                            granted = true
                        )
                    ) {
                        is TrashMoveResult.Moved -> {
                            if (res.savedItems.isNotEmpty()) {
                                _trashExistenceMap.value = _trashExistenceMap.value +
                                    res.savedItems.associate { it.id to MediaExistenceResult.Exists }
                                loadVideos(force = true, includeTrashRefresh = false)
                            }
                            val msg = when {
                                res.savedItems.size == 1 && res.failedCount == 0 ->
                                    "تم نقل \"${res.savedItems.first().title.ifBlank { res.savedItems.first().displayName }}\" إلى سلة المحذوفات"
                                res.savedItems.isNotEmpty() && res.failedCount == 0 ->
                                    "تم نقل ${res.savedItems.size} فيديو إلى سلة المحذوفات"
                                res.savedItems.isNotEmpty() ->
                                    "تم نقل ${res.savedItems.size} فيديو إلى السلة، وتعذر نقل ${res.failedCount}"
                                else -> "تعذر نقل الفيديو إلى سلة المحذوفات"
                            }
                            _events.tryEmit(LibraryUiEvent.ShowMessage(msg))
                        }
                        is TrashMoveResult.RequiresUserConsent -> {
                            pendingFileOp = PendingVideoFileOp.MoveToTrash(
                                consentVideos = res.consentVideos,
                                unsupportedLocalOnlyVideos = res.localOnlyVideos
                            )
                            _events.tryEmit(LibraryUiEvent.LaunchWritePermission(res.intentSender))
                        }
                        is TrashMoveResult.Failed -> {
                            _events.tryEmit(LibraryUiEvent.ShowMessage(res.message))
                        }
                        null -> {
                            _events.tryEmit(LibraryUiEvent.ShowMessage("تعذر إتمام النقل إلى سلة المحذوفات"))
                        }
                    }
                }
                is PendingVideoFileOp.RestoreFromTrash -> {
                    val label = op.trashItem.title.ifBlank { op.trashItem.displayName }
                    when (
                        val res = trashRepository?.finalizeRestoreFromTrashAfterConsent(
                            trashId = op.trashItem.id,
                            granted = true
                        )
                    ) {
                        is TrashRestoreResult.Restored -> {
                            _trashExistenceMap.value = _trashExistenceMap.value - op.trashItem.id
                            loadVideos(force = true, includeTrashRefresh = false)
                            _events.tryEmit(LibraryUiEvent.ShowMessage("تمت استعادة \"$label\""))
                        }
                        is TrashRestoreResult.MissingOnDevice -> {
                            _trashExistenceMap.value = _trashExistenceMap.value + (op.trashItem.id to MediaExistenceResult.Missing)
                            _missingTrashItemPendingRemoval.value = op.trashItem
                        }
                        is TrashRestoreResult.RequiresUserConsent -> {
                            pendingFileOp = PendingVideoFileOp.RestoreFromTrash(res.item)
                            _events.tryEmit(LibraryUiEvent.LaunchWritePermission(res.intentSender))
                        }
                        is TrashRestoreResult.Failed -> {
                            _events.tryEmit(LibraryUiEvent.ShowMessage(res.message))
                        }
                        null -> {
                            _events.tryEmit(LibraryUiEvent.ShowMessage("تعذر استعادة \"$label\" من سلة المحذوفات"))
                        }
                    }
                }
            }
        }
    }

    private fun handleFileOpResult(result: VideoFileOperationResult, successMessage: String) {
        when (result) {
            is VideoFileOperationResult.Success -> {
                loadVideos()
                _events.tryEmit(LibraryUiEvent.ShowMessage(successMessage))
            }
            is VideoFileOperationResult.PartialSuccess -> {
                loadVideos()
                _events.tryEmit(LibraryUiEvent.ShowMessage(result.message))
            }
            is VideoFileOperationResult.RequiresPermission -> {
                pendingFileOp = result.pendingOp
                _events.tryEmit(LibraryUiEvent.LaunchWritePermission(result.intentSender))
            }
            is VideoFileOperationResult.RequiresLegacyWritePermission -> {
                pendingFileOp = result.pendingOp
                _events.tryEmit(LibraryUiEvent.RequestLegacyWritePermission(result.permission))
            }
            is VideoFileOperationResult.Error -> {
                _events.tryEmit(LibraryUiEvent.ShowMessage(result.message))
            }
        }
    }

    fun refresh() {
        if (PermissionHelper.hasAnyAccess(_permissionStatus.value)) {
            loadVideos(force = true, includeTrashRefresh = true)
        } else if (trashRepository != null) {
            viewModelScope.launch {
                trashRepository.refresh()
            }
        }
    }

    private fun loadVideos(
        force: Boolean = true,
        includeTrashRefresh: Boolean = true
    ) {
        if (!force && loadVideosJob?.isActive == true) {
            return
        }
        loadVideosJob?.cancel()
        val requestGeneration = loadGeneration.incrementAndGet()
        _isLoading.value = true

        loadVideosJob = viewModelScope.launch {
            try {
                if (includeTrashRefresh) {
                    trashRepository?.refresh()
                }
                val videos = videoRepository.getVideos()
                if (requestGeneration != loadGeneration.get()) return@launch

                _rawVideos.value = videos
                hasCompletedInitialLoad = true

                if (requestGeneration == loadGeneration.get()) {
                    _errorMessage.value = null
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (requestGeneration == loadGeneration.get()) {
                    _errorMessage.value = e.localizedMessage ?: "فشل في قراءة الفيديوهات"
                }
            } finally {
                if (requestGeneration == loadGeneration.get()) {
                    _isLoading.value = false
                }
            }
        }
    }

    companion object {
        fun provideFactory(
            videoRepository: VideoRepository,
            trashRepository: TrashRepository? = null,
            scrollStore: LibraryScrollStore? = null,
            vaultHiddenEntries: StateFlow<List<VaultHiddenOriginal>> = MutableStateFlow(emptyList()),
            computeDispatcher: CoroutineDispatcher = Dispatchers.Default
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return LibraryViewModel(
                        videoRepository = videoRepository,
                        trashRepository = trashRepository,
                        scrollStore = scrollStore,
                        vaultHiddenEntries = vaultHiddenEntries,
                        computeDispatcher = computeDispatcher
                    ) as T
                }
            }
    }
}
