package com.videohatak.player.core.vault.thumbnail

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import com.videohatak.player.core.thumbnail.retriever.ThumbnailRetriever
import com.videohatak.player.core.vault.crypto.EncryptedFileHeader
import com.videohatak.player.core.vault.crypto.VaultBase64
import com.videohatak.player.core.vault.crypto.VaultCryptoManager
import com.videohatak.player.core.vault.model.VaultVideo
import com.videohatak.player.core.vault.repository.VaultRepositoryImpl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Isolated in-memory thumbnail loader for Secure Vault encrypted videos.
 *
 * Security invariants:
 * - Keyed strictly by VaultVideo.id; kept completely separate from VideoThumbnailLoader.
 * - Never writes thumbnails to public gallery directories or MediaStore.
 * - Decrypts envelope-encrypted (VHTKVLT1) chunks on-demand directly in memory via MediaDataSource
 *   without decrypting the entire video or writing plaintext video frames to disk.
 * - Immediately wipes in-memory cache and any private temporary scratch files on lock/restart/delete.
 */
object VaultThumbnailLoader {

    private const val THUMB_WIDTH = 320
    private const val THUMB_HEIGHT = 180
    private const val PRIVATE_TMP_DIR = "vault_thumb_tmp"

    private val loaderSemaphore = Semaphore(2)
    private val cacheGeneration = AtomicLong(0L)

    private val memoryCache: LruCache<Long, Bitmap> by lazy {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        val cacheKb = (maxKb / 16).coerceIn(2 * 1024, 12 * 1024)
        object : LruCache<Long, Bitmap>(cacheKb) {
            override fun sizeOf(key: Long, value: Bitmap): Int {
                return (value.byteCount / 1024).coerceAtLeast(1)
            }
        }
    }

    fun getCached(videoId: Long, isUnlocked: Boolean = true): Bitmap? {
        if (!isUnlocked) return null
        return runCatching { memoryCache.get(videoId)?.takeIf { !it.isRecycled } }.getOrNull()
    }

    fun evictVideo(videoId: Long) {
        runCatching { memoryCache.remove(videoId) }
    }

    fun clearAll(context: Context? = null) {
        cacheGeneration.incrementAndGet()
        runCatching { memoryCache.evictAll() }
        context?.let { appCtx ->
            runCatching {
                val tmpDir = File(appCtx.cacheDir, PRIVATE_TMP_DIR)
                if (tmpDir.exists() && tmpDir.isDirectory) {
                    tmpDir.listFiles()?.forEach { child ->
                        runCatching { child.deleteRecursively() }
                    }
                }
            }
        }
    }

    suspend fun loadThumbnail(
        context: Context,
        video: VaultVideo,
        isUnlockedProvider: () -> Boolean = { VaultRepositoryImpl.getInstance(context).isUnlocked.value },
        resolveEncryptedFile: (VaultVideo) -> File = { VaultRepositoryImpl.getInstance(context).resolveEncryptedFile(it) },
        cryptoManager: VaultCryptoManager = VaultCryptoManager(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): Bitmap? {
        return loadThumbnailInternal(
            video = video,
            isUnlockedProvider = isUnlockedProvider,
            ioDispatcher = ioDispatcher,
            decoder = { genAtStart ->
                val encryptedFile = runCatching { resolveEncryptedFile(video) }.getOrNull()
                    ?: return@loadThumbnailInternal null
                if (!encryptedFile.exists() || !encryptedFile.isFile || encryptedFile.length() <= 0L) {
                    return@loadThumbnailInternal null
                }
                if (isEnvelopeFile(encryptedFile)) {
                    extractEnvelopeThumbnail(
                        encryptedFile = encryptedFile,
                        cryptoManager = cryptoManager,
                        isUnlockedProvider = {
                            isUnlockedProvider() && cacheGeneration.get() == genAtStart
                        }
                    )
                } else if (video.ivBase64.isNotBlank()) {
                    extractLegacyThumbnail(
                        context = context,
                        encryptedFile = encryptedFile,
                        ivBase64 = video.ivBase64,
                        cryptoManager = cryptoManager,
                        isUnlockedProvider = {
                            isUnlockedProvider() && cacheGeneration.get() == genAtStart
                        }
                    )
                } else {
                    null
                }
            }
        )
    }

    internal suspend fun loadThumbnailInternal(
        video: VaultVideo,
        isUnlockedProvider: () -> Boolean,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        decoder: (generationAtStart: Long) -> Bitmap?
    ): Bitmap? {
        if (!isUnlockedProvider()) return null
        currentCoroutineContext().ensureActive()
        getCached(video.id, isUnlockedProvider())?.let { return it }

        val generationAtStart = cacheGeneration.get()
        return loaderSemaphore.withPermit {
            currentCoroutineContext().ensureActive()
            if (!isUnlockedProvider() || cacheGeneration.get() != generationAtStart) {
                return@withPermit null
            }
            withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                if (!isUnlockedProvider() || cacheGeneration.get() != generationAtStart) {
                    return@withContext null
                }
                getCached(video.id, isUnlockedProvider())?.let { return@withContext it }

                val decoded = try {
                    decoder(generationAtStart)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }?.takeIf { !it.isRecycled }

                currentCoroutineContext().ensureActive()
                if (decoded != null && isUnlockedProvider() && cacheGeneration.get() == generationAtStart) {
                    runCatching { memoryCache.put(video.id, decoded) }
                    decoded
                } else {
                    null
                }
            }
        }
    }

    private fun isEnvelopeFile(file: File): Boolean {
        if (!file.exists() || file.length() < 8L) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val magic = ByteArray(8)
                raf.readFully(magic)
                String(magic, Charsets.UTF_8) == VaultCryptoManager.MAGIC_HEADER
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun extractEnvelopeThumbnail(
        encryptedFile: File,
        cryptoManager: VaultCryptoManager,
        isUnlockedProvider: () -> Boolean
    ): Bitmap? {
        if (!isUnlockedProvider()) return null
        val header = cryptoManager.parseEncryptedFileHeader(encryptedFile)
        if (header.plaintextSizeBytes <= 0L) return null

        val headerAad = cryptoManager.buildHeaderAad(
            magic = VaultCryptoManager.MAGIC_HEADER,
            fileSalt = header.fileSalt,
            chunkSize = header.chunkSize,
            plaintextSize = header.plaintextSizeBytes
        )
        val dek = cryptoManager.unwrapDataKeyWithFallback(header.encryptedDek, headerAad)
        val dataSource = VaultEncryptedMediaDataSource(
            encryptedFile = encryptedFile,
            header = header,
            dek = dek,
            cryptoManager = cryptoManager,
            isUnlockedProvider = isUnlockedProvider
        )
        val retriever = MediaMetadataRetriever()
        return try {
            if (!isUnlockedProvider()) return null
            retriever.setDataSource(dataSource)
            extractScaledFrame(retriever)
        } finally {
            runCatching { retriever.release() }
            runCatching { dataSource.close() }
        }
    }

    private fun extractLegacyThumbnail(
        context: Context,
        encryptedFile: File,
        ivBase64: String,
        cryptoManager: VaultCryptoManager,
        isUnlockedProvider: () -> Boolean
    ): Bitmap? {
        if (!isUnlockedProvider()) return null
        val tmpDir = File(context.cacheDir, PRIVATE_TMP_DIR).apply {
            if (!exists()) mkdirs()
        }
        val tmpFile = File(tmpDir, "legacy_${UUID.randomUUID()}.tmp")
        val retriever = MediaMetadataRetriever()
        return try {
            val iv = VaultBase64.decode(ivBase64)
            FileInputStream(encryptedFile).use { rawIn ->
                cryptoManager.decryptStream(rawIn, iv).use { cipherIn ->
                    FileOutputStream(tmpFile).use { out ->
                        val buffer = ByteArray(16 * 1024)
                        try {
                            while (true) {
                                if (!isUnlockedProvider()) {
                                    throw SecurityException("Vault locked during legacy thumbnail read")
                                }
                                val read = cipherIn.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                            }
                            out.flush()
                        } finally {
                            cryptoManager.zeroByteArray(buffer)
                        }
                    }
                }
            }
            if (!isUnlockedProvider() || !tmpFile.exists() || tmpFile.length() <= 0L) {
                return null
            }
            retriever.setDataSource(tmpFile.absolutePath)
            extractScaledFrame(retriever)
        } finally {
            runCatching { retriever.release() }
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
        }
    }

    private fun extractScaledFrame(retriever: MediaMetadataRetriever): Bitmap? {
        val candidateTimesUs = longArrayOf(1_000_000L, 0L)
        for (timeUs in candidateTimesUs) {
            val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                runCatching {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        THUMB_WIDTH,
                        THUMB_HEIGHT
                    )
                }.getOrNull()
            } else {
                runCatching {
                    retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?.let { raw -> ThumbnailRetriever.downscaleIfNeeded(raw, THUMB_WIDTH, THUMB_HEIGHT) }
                }.getOrNull()
            }
            if (frame != null && !frame.isRecycled) {
                return frame
            }
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    THUMB_WIDTH,
                    THUMB_HEIGHT
                )
            } else {
                retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?.let { raw -> ThumbnailRetriever.downscaleIfNeeded(raw, THUMB_WIDTH, THUMB_HEIGHT) }
            }
        }.getOrNull()?.takeIf { !it.isRecycled }
    }

    internal class VaultEncryptedMediaDataSource(
        encryptedFile: File,
        private val header: EncryptedFileHeader,
        private val dek: SecretKey,
        private val cryptoManager: VaultCryptoManager,
        private val isUnlockedProvider: () -> Boolean
    ) : MediaDataSource() {

        private val ioLock = Any()
        private var randomAccessFile: RandomAccessFile? = RandomAccessFile(encryptedFile, "r")
        private var cachedChunk: ByteArray? = null
        private var cachedChunkIndex: Int = -1
        private var closed: Boolean = false

        override fun getSize(): Long = header.plaintextSizeBytes

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (position < 0L || offset < 0 || size < 0 || offset + size > buffer.size) {
                return -1
            }
            if (position >= header.plaintextSizeBytes || header.plaintextSizeBytes <= 0L) {
                return -1
            }
            synchronized(ioLock) {
                if (closed || !isUnlockedProvider()) {
                    return -1
                }
                val raf = randomAccessFile ?: return -1
                val maxToRead = minOf(size.toLong(), header.plaintextSizeBytes - position).toInt()
                var totalRead = 0
                var cursor = position

                return try {
                    while (totalRead < maxToRead) {
                        if (closed || !isUnlockedProvider()) {
                            return -1
                        }
                        val rawChunkIndex = cursor / header.chunkSize
                        if (rawChunkIndex < 0L || rawChunkIndex > Int.MAX_VALUE.toLong()) {
                            return if (totalRead > 0) totalRead else -1
                        }
                        val chunkIndex = rawChunkIndex.toInt()
                        val offsetInChunk = (cursor % header.chunkSize).toInt()

                        val plainChunk = if (chunkIndex == cachedChunkIndex && cachedChunk != null) {
                            cachedChunk!!
                        } else {
                            cachedChunk?.let { cryptoManager.zeroByteArray(it) }
                            val decrypted = loadAndDecryptChunk(raf, chunkIndex)
                            cachedChunk = decrypted
                            cachedChunkIndex = chunkIndex
                            decrypted
                        }

                        if (offsetInChunk !in plainChunk.indices) {
                            break
                        }
                        val available = plainChunk.size - offsetInChunk
                        val copyCount = minOf(available, maxToRead - totalRead)
                        if (copyCount <= 0) break

                        System.arraycopy(plainChunk, offsetInChunk, buffer, offset + totalRead, copyCount)
                        totalRead += copyCount
                        cursor += copyCount
                    }
                    if (totalRead > 0) totalRead else -1
                } catch (_: Throwable) {
                    if (totalRead > 0) totalRead else -1
                }
            }
        }

        private fun loadAndDecryptChunk(raf: RandomAccessFile, targetChunk: Int): ByteArray {
            val maxValidEncSize = header.chunkSize + 1024
            val fullChunkTotalBytes = 4L + header.chunkSize + 16L
            val estimatedOffset = header.headerSize.toLong() + targetChunk.toLong() * fullChunkTotalBytes

            var encBytes: ByteArray? = null
            if (estimatedOffset >= header.headerSize.toLong() && estimatedOffset + 4 <= raf.length()) {
                raf.seek(estimatedOffset)
                val probeSize = raf.readInt()
                if (probeSize in 1..maxValidEncSize && raf.filePointer + probeSize <= raf.length()) {
                    val bytes = ByteArray(probeSize)
                    raf.readFully(bytes)
                    encBytes = bytes
                }
            }

            if (encBytes == null) {
                raf.seek(header.headerSize.toLong())
                var currentIdx = 0
                while (currentIdx < targetChunk) {
                    val encSize = raf.readInt()
                    if (encSize !in 1..maxValidEncSize) {
                        throw IOException("Corrupted encrypted chunk size: $encSize")
                    }
                    val skipped = raf.skipBytes(encSize)
                    if (skipped != encSize) {
                        throw IOException("Unexpected EOF seeking encrypted chunk $targetChunk")
                    }
                    currentIdx++
                }
                val encSize = raf.readInt()
                if (encSize !in 1..maxValidEncSize) {
                    throw IOException("Corrupted encrypted chunk size: $encSize")
                }
                val bytes = ByteArray(encSize)
                raf.readFully(bytes)
                encBytes = bytes
            }

            val nonce = cryptoManager.deriveChunkNonce(header.fileSalt, targetChunk)
            val chunkAad = cryptoManager.buildChunkAad(header.fileSalt, targetChunk)
            val cipher = Cipher.getInstance(VaultCryptoManager.TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, dek, GCMParameterSpec(VaultCryptoManager.GCM_TAG_LENGTH_BITS, nonce))
            cipher.updateAAD(chunkAad)

            return try {
                cipher.doFinal(encBytes)
            } catch (e: AEADBadTagException) {
                try {
                    val fallbackCipher = Cipher.getInstance(VaultCryptoManager.TRANSFORMATION)
                    fallbackCipher.init(Cipher.DECRYPT_MODE, dek, GCMParameterSpec(VaultCryptoManager.GCM_TAG_LENGTH_BITS, nonce))
                    fallbackCipher.doFinal(encBytes)
                } catch (_: Exception) {
                    throw e
                }
            }
        }

        override fun close() {
            synchronized(ioLock) {
                if (closed) return
                closed = true
                runCatching { randomAccessFile?.close() }
                randomAccessFile = null
                cachedChunk?.let { cryptoManager.zeroByteArray(it) }
                cachedChunk = null
                cachedChunkIndex = -1
                runCatching { dek.encoded?.let { cryptoManager.zeroByteArray(it) } }
                runCatching { dek.destroy() }
            }
        }
    }
}
