package com.example.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.util.LruCache
import com.example.data.model.PendingAttachment
import com.example.security.EncryptedVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream

class AttachmentProcessor(
    private val context: Context,
    private val encryptedVault: EncryptedVault
) {
    private val contentResolver = context.applicationContext.contentResolver

    // In-memory LRU bitmap cache (up to 16 MB) to prevent scroll flicker and repeated decryption
    private val bitmapCache = object : LruCache<String, Bitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    suspend fun processDocument(uri: Uri, onProgress: (Float) -> Unit): Result<PendingAttachment> =
        withContext(Dispatchers.IO) {
            try {
                onProgress(0.15f)
                val meta = queryFileMeta(uri, defaultName = "document")
                val mime = resolveDocumentMime(uri, meta.name)
                    ?: return@withContext Result.failure(
                        IllegalArgumentException("Unsupported document type. Please upload PDF, DOC, DOCX, or TXT files.")
                    )

                if (meta.sizeBytes > MAX_UPLOAD_BYTES) {
                    return@withContext Result.failure(
                        IllegalArgumentException("File exceeds 50 MB limit (${formatSize(meta.sizeBytes)}).")
                    )
                }

                onProgress(0.35f)
                val rawBytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@withContext Result.failure(IllegalStateException("Unable to read selected document."))

                if (rawBytes.isEmpty()) {
                    return@withContext Result.failure(IllegalArgumentException("Selected file is empty."))
                }
                if (rawBytes.size > MAX_UPLOAD_BYTES) {
                    return@withContext Result.failure(IllegalArgumentException("Document exceeds 50 MB limit."))
                }

                onProgress(0.60f)
                var previewBitmap: Bitmap? = null
                var extractedText: String? = null
                var summary = "${mime.substringAfterLast('/').uppercase()} • ${formatSize(rawBytes.size.toLong())}"

                when (mime) {
                    "application/pdf" -> {
                        val pdfInfo = renderPdfPreview(rawBytes)
                        previewBitmap = pdfInfo.first
                        summary = "PDF • ${pdfInfo.second} page${if (pdfInfo.second == 1) "" else "s"} • ${formatSize(rawBytes.size.toLong())}"
                        if (rawBytes.size > MAX_INLINE_BYTES) {
                            return@withContext Result.failure(
                                IllegalArgumentException("PDF exceeds 18 MB inline analysis limit. Please upload a smaller PDF.")
                            )
                        }
                    }
                    "text/plain" -> {
                        val txt = rawBytes.toString(Charsets.UTF_8)
                        extractedText = txt.take(32_000)
                        summary = txt.trim().replace(Regex("\\s+"), " ").take(240)
                            .ifBlank { "Text file • ${formatSize(rawBytes.size.toLong())}" }
                    }
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> {
                        val docxText = extractDocxText(rawBytes)
                        extractedText = docxText.take(32_000)
                        summary = docxText.trim().replace(Regex("\\s+"), " ").take(240)
                            .ifBlank { "DOCX Document • ${formatSize(rawBytes.size.toLong())}" }
                    }
                    "application/msword" -> {
                        val docText = extractPrintableText(rawBytes)
                        extractedText = docText.take(24_000)
                        summary = docText.trim().replace(Regex("\\s+"), " ").take(240)
                            .ifBlank { "DOC Document • ${formatSize(rawBytes.size.toLong())}" }
                    }
                }

                onProgress(0.85f)
                val vaultKey = encryptedVault.saveEncrypted(rawBytes, prefix = "doc")
                onProgress(1.0f)

                Result.success(
                    PendingAttachment(
                        localId = UUID.randomUUID().toString(),
                        fileName = meta.name,
                        mimeType = mime,
                        category = "document",
                        sizeBytes = rawBytes.size.toLong(),
                        previewBitmap = previewBitmap,
                        extractedText = extractedText,
                        inlineBytes = if (mime == "application/pdf") rawBytes else null,
                        localVaultKey = vaultKey,
                        summary = summary
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "Document processing failed", e)
                Result.failure(e)
            }
        }

    suspend fun processImage(uri: Uri, onProgress: (Float) -> Unit): Result<PendingAttachment> =
        withContext(Dispatchers.IO) {
            try {
                onProgress(0.2f)
                val meta = queryFileMeta(uri, defaultName = "photo_${System.currentTimeMillis()}.jpg")
                val rawBytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@withContext Result.failure(IllegalStateException("Unable to read selected image."))

                if (rawBytes.isEmpty()) {
                    return@withContext Result.failure(IllegalArgumentException("Image file is empty."))
                }

                onProgress(0.55f)
                val decodedRaw = decodeScaledBitmap(rawBytes, maxDimension = 1024)
                    ?: return@withContext Result.failure(IllegalArgumentException("Unsupported or corrupted image format."))
                val decoded = applyExifOrientation(decodedRaw, rawBytes)

                val compressedOut = ByteArrayOutputStream()
                decoded.compress(Bitmap.CompressFormat.JPEG, 82, compressedOut)
                val jpegBytes = compressedOut.toByteArray()

                onProgress(0.85f)
                val vaultKey = encryptedVault.saveEncrypted(jpegBytes, prefix = "img")
                bitmapCache.put(vaultKey, decoded)
                onProgress(1.0f)

                Result.success(
                    PendingAttachment(
                        localId = UUID.randomUUID().toString(),
                        fileName = meta.name,
                        mimeType = "image/jpeg",
                        category = "image",
                        sizeBytes = jpegBytes.size.toLong(),
                        previewBitmap = decoded,
                        localVaultKey = vaultKey,
                        summary = "${decoded.width}×${decoded.height} • ${formatSize(jpegBytes.size.toLong())}"
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "Image processing failed", e)
                Result.failure(e)
            }
        }

    suspend fun processVideo(uri: Uri, onProgress: (Float) -> Unit): Result<PendingAttachment> =
        withContext(Dispatchers.IO) {
            try {
                onProgress(0.15f)
                val meta = queryFileMeta(uri, defaultName = "reel_${System.currentTimeMillis()}.mp4")
                val mime = contentResolver.getType(uri)?.takeIf { it.startsWith("video/") } ?: "video/mp4"

                if (meta.sizeBytes > MAX_UPLOAD_BYTES) {
                    return@withContext Result.failure(
                        IllegalArgumentException("Video exceeds 50 MB limit (${formatSize(meta.sizeBytes)}).")
                    )
                }

                onProgress(0.35f)
                val retriever = MediaMetadataRetriever()
                var durationMs = 0L
                var thumbnail: Bitmap? = null
                val frames = mutableListOf<Bitmap>()
                try {
                    retriever.setDataSource(context.applicationContext, uri)
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
                    thumbnail = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?.let { scaleBitmap(it, 640) }
                } catch (e: Exception) {
                    Log.w(TAG, "Video metadata extraction partial failure", e)
                }

                onProgress(0.55f)
                val rawBytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@withContext Result.failure(IllegalStateException("Unable to read selected video."))

                val inlineBytes = if (rawBytes.size <= MAX_INLINE_BYTES) rawBytes else null
                if (inlineBytes == null) {
                    // Video larger than 18MB inline limit: sample 6 keyframes for multimodal visual analysis
                    val frameCount = 6
                    val step = if (durationMs > 0L) (durationMs * 1000L) / frameCount else 1_000_000L
                    for (i in 0 until frameCount) {
                        val frame = try {
                            retriever.getFrameAtTime(i * step, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        } catch (_: Exception) {
                            null
                        }
                        if (frame != null) {
                            frames.add(scaleBitmap(frame, 800))
                        }
                    }
                }
                try {
                    retriever.release()
                } catch (_: Exception) {
                }

                onProgress(0.85f)
                // Save encrypted thumbnail/video preview in vault to keep local storage lean & encrypted
                val vaultBytes = if (rawBytes.size <= 12 * 1024 * 1024) {
                    rawBytes
                } else {
                    val out = ByteArrayOutputStream()
                    thumbnail?.compress(Bitmap.CompressFormat.JPEG, 82, out)
                    out.toByteArray()
                }
                val vaultKey = if (vaultBytes.isNotEmpty()) {
                    encryptedVault.saveEncrypted(vaultBytes, prefix = "reel")
                } else null

                onProgress(1.0f)
                val durationSec = (durationMs / 1000L).coerceAtLeast(1L)
                val summary = "Reel • ${durationSec}s • ${formatSize(rawBytes.size.toLong())}"

                Result.success(
                    PendingAttachment(
                        localId = UUID.randomUUID().toString(),
                        fileName = meta.name,
                        mimeType = mime,
                        category = "video",
                        sizeBytes = rawBytes.size.toLong(),
                        previewBitmap = thumbnail,
                        inlineBytes = inlineBytes,
                        videoFrames = frames,
                        localVaultKey = vaultKey,
                        summary = summary
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "Video processing failed", e)
                Result.failure(e)
            }
        }

    fun getCachedBitmap(cacheKey: String): Bitmap? = bitmapCache.get(cacheKey)

    fun putCachedBitmap(cacheKey: String, bitmap: Bitmap) {
        bitmapCache.put(cacheKey, bitmap)
    }

    suspend fun loadEncryptedBitmap(vaultKey: String): Bitmap? = withContext(Dispatchers.IO) {
        bitmapCache.get(vaultKey)?.let { return@withContext it }
        val bytes = encryptedVault.readDecrypted(vaultKey) ?: return@withContext null
        decodeScaledBitmap(bytes, maxDimension = 1280)?.also { bmp ->
            bitmapCache.put(vaultKey, bmp)
        }
    }

    suspend fun decodeBytesAndCache(cacheKey: String, bytes: ByteArray): Bitmap? = withContext(Dispatchers.IO) {
        bitmapCache.get(cacheKey)?.let { return@withContext it }
        decodeScaledBitmap(bytes, maxDimension = 1280)?.also { bmp ->
            bitmapCache.put(cacheKey, bmp)
        }
    }

    /**
     * Encrypts and stores a freshly generated AI image into the local AES-256-GCM vault
     * and returns (vaultKey, jpegBytes) for optional private Supabase Storage backup.
     */
    suspend fun saveGeneratedImageToVault(bitmap: Bitmap): Pair<String, ByteArray> = withContext(Dispatchers.IO) {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        val jpegBytes = out.toByteArray()
        val vaultKey = encryptedVault.saveEncrypted(jpegBytes, prefix = "gen_img")
        bitmapCache.put(vaultKey, bitmap)
        vaultKey to jpegBytes
    }

    /**
     * Saves a generated image directly to the device gallery via Android MediaStore
     * without requiring broad legacy storage permissions.
     */
    suspend fun saveImageToDeviceGallery(bitmap: Bitmap, titleHint: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val safeBase = titleHint.lowercase()
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .take(32)
                .ifBlank { "voller_ai_image" }
            val fileName = "${safeBase}_${System.currentTimeMillis()}.png"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/VollerAI")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
            val uri = contentResolver.insert(collection, values)
                ?: return@withContext Result.failure(IllegalStateException("Unable to create image entry in gallery."))
            contentResolver.openOutputStream(uri)?.use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    throw IllegalStateException("Failed to write image bytes.")
                }
            } ?: return@withContext Result.failure(IllegalStateException("Unable to open gallery output stream."))

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                contentResolver.update(uri, done, null, null)
            }
            Result.success("Saved to Pictures/VollerAI/$fileName")
        } catch (e: Exception) {
            Log.e(TAG, "Failed saving image to gallery", e)
            Result.failure(IllegalStateException(e.localizedMessage ?: "Failed to save image to device."))
        }
    }

    private fun resolveDocumentMime(uri: Uri, fileName: String): String? {
        val declared = contentResolver.getType(uri)?.lowercase()
        val lower = fileName.lowercase()
        return when {
            declared == "application/pdf" || lower.endsWith(".pdf") -> "application/pdf"
            declared == "text/plain" || lower.endsWith(".txt") -> "text/plain"
            declared == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ||
                lower.endsWith(".docx") -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            declared == "application/msword" || lower.endsWith(".doc") -> "application/msword"
            else -> null
        }
    }

    private fun renderPdfPreview(pdfBytes: ByteArray): Pair<Bitmap?, Int> {
        val tempFile = File.createTempFile("voller_pdf_", ".pdf", context.cacheDir)
        return try {
            tempFile.writeBytes(pdfBytes)
            android.os.ParcelFileDescriptor.open(
                tempFile,
                android.os.ParcelFileDescriptor.MODE_READ_ONLY
            ).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val pages = renderer.pageCount
                    val bmp = if (pages > 0) {
                        renderer.openPage(0).use { page ->
                            val targetW = 420
                            val targetH = ((page.height.toFloat() / page.width.coerceAtLeast(1)) * targetW).toInt()
                                .coerceIn(200, 640)
                            val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                            Canvas(bitmap).drawColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            bitmap
                        }
                    } else null
                    bmp to pages
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "PDF preview render skipped", e)
            null to 1
        } finally {
            tempFile.delete()
        }
    }

    private fun extractDocxText(bytes: ByteArray): String {
        val sb = StringBuilder()
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (entry.name == "word/document.xml") {
                        val factory = XmlPullParserFactory.newInstance()
                        val parser = factory.newPullParser()
                        parser.setInput(zis, "UTF-8")
                        var eventType = parser.eventType
                        while (eventType != XmlPullParser.END_DOCUMENT) {
                            when (eventType) {
                                XmlPullParser.START_TAG -> {
                                    if (parser.name == "t" || parser.name.endsWith(":t")) {
                                        sb.append(parser.nextText())
                                    } else if (parser.name == "br" || parser.name == "p" || parser.name.endsWith(":p")) {
                                        if (sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
                                    }
                                }
                            }
                            eventType = parser.next()
                        }
                        break
                    }
                    entry = zis.nextEntry
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "DOCX XML extraction fallback", e)
        }
        return sb.toString().trim()
    }

    private fun extractPrintableText(bytes: ByteArray): String {
        val raw = bytes.toString(Charsets.ISO_8859_1)
        val regex = Regex("[\\x20-\\x7E\\n\\r\\t]{5,}")
        return regex.findAll(raw).map { it.value.trim() }.filter { it.length >= 5 }.joinToString("\n")
    }

    private fun decodeScaledBitmap(bytes: ByteArray, maxDimension: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxDimension * 2 || bounds.outHeight / sampleSize > maxDimension * 2) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        return scaleBitmap(decoded, maxDimension)
    }

    private fun applyExifOrientation(bitmap: Bitmap, rawBytes: ByteArray): Bitmap {
        return try {
            val exif = ExifInterface(ByteArrayInputStream(rawBytes))
            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
                else -> return bitmap
            }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun scaleBitmap(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= maxDimension && h <= maxDimension) return bitmap
        val scale = maxDimension.toFloat() / maxOf(w, h).toFloat()
        return Bitmap.createScaledBitmap(
            bitmap,
            (w * scale).toInt().coerceAtLeast(1),
            (h * scale).toInt().coerceAtLeast(1),
            true
        )
    }

    private data class FileMeta(val name: String, val sizeBytes: Long)

    private fun queryFileMeta(uri: Uri, defaultName: String): FileMeta {
        var name = defaultName
        var size = 0L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIdx >= 0) cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) {
        }
        return FileMeta(name, size)
    }

    companion object {
        private const val TAG = "AttachmentProcessor"
        private const val MAX_INLINE_BYTES = 18 * 1024 * 1024
        private const val MAX_UPLOAD_BYTES = 50 * 1024 * 1024

        fun formatSize(bytes: Long): String {
            return when {
                bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
                bytes >= 1024L -> String.format("%.0f KB", bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
