package com.example.scanner

import android.graphics.Bitmap
import android.graphics.Rect
import android.media.Image
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class OcrExtractionOutput(
    val lines: List<Pair<String, Rect?>>,
    val skippedDuplicate: Boolean
)

/**
 * Memory-conscious OCR helper optimized for 2 GB RAM devices:
 * - Computes a fast 64-point luma fingerprint on the raw Image buffer before allocating a Bitmap.
 * - Skips identical frames without waking ML Kit.
 * - Handles Image rowStride padding cleanly and recycles Bitmaps immediately after OCR.
 * - Closes [TextRecognizer] when scanning stops or pauses.
 */
internal class FrameOcrProcessor {

    private var recognizer: TextRecognizer? = null
    private var lastFrameFingerprint: Long? = null

    fun resetDeduplication() {
        lastFrameFingerprint = null
    }

    fun release() {
        lastFrameFingerprint = null
        try {
            recognizer?.close()
        } catch (_: Exception) {
        } finally {
            recognizer = null
        }
    }

    private fun getOrCreateRecognizer(): TextRecognizer {
        return recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
            recognizer = it
        }
    }

    suspend fun processImage(image: Image, forceScan: Boolean): OcrExtractionOutput {
        val plane = image.planes.firstOrNull()
            ?: return OcrExtractionOutput(emptyList(), skippedDuplicate = false)
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) {
            return OcrExtractionOutput(emptyList(), skippedDuplicate = false)
        }

        val fingerprint = computeFingerprint(buffer, width, height, pixelStride, rowStride)
        if (!forceScan && lastFrameFingerprint != null && lastFrameFingerprint == fingerprint) {
            return OcrExtractionOutput(emptyList(), skippedDuplicate = true)
        }
        lastFrameFingerprint = fingerprint

        val bitmap = copyImageToBoundedBitmap(buffer, width, height, pixelStride, rowStride)
        return try {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val visionText = recognizeAwait(getOrCreateRecognizer(), inputImage)
            val lines = extractLines(visionText)
            OcrExtractionOutput(lines = lines, skippedDuplicate = false)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private fun copyImageToBoundedBitmap(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int
    ): Bitmap {
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + (rowPadding / pixelStride.coerceAtLeast(1))
        buffer.rewind()
        val fullBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        fullBitmap.copyPixelsFromBuffer(buffer)

        // Crop away row padding if present
        val cropped = if (paddedWidth != width) {
            val c = Bitmap.createBitmap(fullBitmap, 0, 0, width, height)
            fullBitmap.recycle()
            c
        } else {
            fullBitmap
        }

        // Downscale oversized 1440p/4K captures to max 1280px edge to stay lean on 2 GB RAM
        val maxEdge = maxOf(cropped.width, cropped.height)
        return if (maxEdge > 1280) {
            val scale = 1280f / maxEdge.toFloat()
            val targetW = (cropped.width * scale).toInt().coerceAtLeast(1)
            val targetH = (cropped.height * scale).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(cropped, targetW, targetH, true)
            if (scaled !== cropped) cropped.recycle()
            scaled
        } else {
            cropped
        }
    }

    private fun computeFingerprint(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int
    ): Long {
        var hash = -0x340d631b7bdddcdbL
        val stepX = (width / 8).coerceAtLeast(1)
        val stepY = (height / 8).coerceAtLeast(1)
        val limit = buffer.limit()
        var y = stepY / 2
        while (y < height) {
            var x = stepX / 2
            while (x < width) {
                val offset = y * rowStride + x * pixelStride
                if (offset + 2 < limit) {
                    val r = buffer.get(offset).toInt() and 0xFF
                    val g = buffer.get(offset + 1).toInt() and 0xFF
                    val b = buffer.get(offset + 2).toInt() and 0xFF
                    val bucket = ((r * 30 + g * 59 + b * 11) / 100) shr 4
                    hash = (hash xor bucket.toLong()) * 0x100000001b3L
                }
                x += stepX
            }
            y += stepY
        }
        return hash
    }

    private fun extractLines(visionText: Text): List<Pair<String, Rect?>> {
        val result = ArrayList<Pair<String, Rect?>>(visionText.textBlocks.size * 2)
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val text = line.text.trim()
                if (text.isNotEmpty()) {
                    result.add(text to line.boundingBox)
                }
            }
        }
        return result
    }

    private suspend fun recognizeAwait(
        recognizer: TextRecognizer,
        image: InputImage
    ): Text = suspendCancellableCoroutine { cont ->
        recognizer.process(image)
            .addOnSuccessListener { result ->
                if (cont.isActive) cont.resume(result)
            }
            .addOnFailureListener { exc ->
                if (cont.isActive) cont.resumeWithException(exc)
            }
    }
}
