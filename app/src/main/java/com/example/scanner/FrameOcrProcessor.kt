package com.example.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal data class OcrExtractionOutput(
    val lines: List<Pair<String, Rect?>>,
    val lineConfidences: Map<String, Float>,
    val answerTokens: List<OcrBoxedText>,
    val bitmapWidth: Int,
    val bitmapHeight: Int,
    val skippedDuplicate: Boolean
)

/**
 * Memory-conscious OCR helper optimized for 2 GB RAM devices:
 * - Uses a 16x24 luma fingerprint on the raw Image buffer so even small digit changes
 *   (e.g. 5x12 -> 5x13) trigger recognition while static screens skip ML Kit.
 * - Filters out MathPilot's own floating overlay bounds and the top status bar.
 * - Merges same-row horizontal OCR tiles (including small operators like ×, -, =) into expressions.
 * - Preserves ML Kit recognition confidences and reconstructs split negative answer tokens.
 * - Recycles Bitmaps immediately after OCR.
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

    suspend fun processImage(
        image: Image,
        forceScan: Boolean,
        overlayRectInBitmap: Rect? = null,
        overlayRectsInBitmap: List<Rect> = emptyList()
    ): OcrExtractionOutput {
        val plane = image.planes.firstOrNull()
            ?: return OcrExtractionOutput(emptyList(), emptyMap(), emptyList(), 0, 0, skippedDuplicate = false)
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) {
            return OcrExtractionOutput(emptyList(), emptyMap(), emptyList(), 0, 0, skippedDuplicate = false)
        }

        val excludedRects = buildList {
            if (overlayRectInBitmap != null) add(overlayRectInBitmap)
            addAll(overlayRectsInBitmap)
        }

        val fingerprint = computeFingerprint(buffer, width, height, pixelStride, rowStride)
        if (!forceScan && lastFrameFingerprint != null && lastFrameFingerprint == fingerprint) {
            return OcrExtractionOutput(emptyList(), emptyMap(), emptyList(), width, height, skippedDuplicate = true)
        }
        lastFrameFingerprint = fingerprint

        val baseBitmap = copyImageToBoundedBitmap(buffer, width, height, pixelStride, rowStride)
        val bitmap = maskOverlayRegionsOnBitmap(baseBitmap, excludedRects)
        val bmpW = bitmap.width
        val bmpH = bitmap.height
        return try {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val visionText = recognizeAwait(getOrCreateRecognizer(), inputImage)
            extractStructuredOcr(visionText, bmpW, bmpH, excludedRects)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    internal fun maskOverlayRegionsOnBitmap(source: Bitmap, overlayRects: List<Rect>): Bitmap {
        if (overlayRects.isEmpty()) return source
        val mutable = if (source.isMutable) {
            source
        } else {
            val copied = source.copy(Bitmap.Config.ARGB_8888, true)
            if (!source.isRecycled) source.recycle()
            copied
        }
        val canvas = Canvas(mutable)
        val maskPaint = Paint().apply {
            color = Color.rgb(15, 23, 42)
            style = Paint.Style.FILL
        }
        for (rect in overlayRects) {
            val clamped = Rect(
                rect.left.coerceIn(0, mutable.width),
                rect.top.coerceIn(0, mutable.height),
                rect.right.coerceIn(0, mutable.width),
                rect.bottom.coerceIn(0, mutable.height)
            )
            if (clamped.width() > 0 && clamped.height() > 0) {
                canvas.drawRect(clamped, maskPaint)
            }
        }
        return mutable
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

        val cropped = if (paddedWidth != width) {
            val c = Bitmap.createBitmap(fullBitmap, 0, 0, width, height)
            fullBitmap.recycle()
            c
        } else {
            fullBitmap
        }

        // Keep up to 1600px edge so 720p phones run at native 1:1 resolution and 1080p symbols stay crisp
        val maxEdge = maxOf(cropped.width, cropped.height)
        return if (maxEdge > MAX_CAPTURE_EDGE_PX) {
            val scale = MAX_CAPTURE_EDGE_PX.toFloat() / maxEdge.toFloat()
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
        val stepX = (width / 16).coerceAtLeast(1)
        val stepY = (height / 24).coerceAtLeast(1)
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
                    val bucket = ((r * 30 + g * 59 + b * 11) / 100) shr 2
                    hash = (hash xor bucket.toLong()) * 0x100000001b3L
                }
                x += stepX
            }
            y += stepY
        }
        return hash
    }

    private fun extractStructuredOcr(
        visionText: Text,
        bitmapWidth: Int,
        bitmapHeight: Int,
        overlayRectsInBitmap: List<Rect>
    ): OcrExtractionOutput {
        val statusBarBottom = (bitmapHeight * 0.036f).toInt()
        val rawLines = ArrayList<Pair<String, Rect?>>(visionText.textBlocks.size * 2)
        val confidences = HashMap<String, Float>()
        val answerTokens = ArrayList<OcrBoxedText>(visionText.textBlocks.size * 4)

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val text = line.text.trim()
                val lineBox = line.boundingBox
                if (text.isEmpty()) continue
                if (isOverlayChromeText(text)) continue
                if (isExcludedBox(lineBox, statusBarBottom, overlayRectsInBitmap)) continue

                rawLines.add(text to lineBox)
                if (line.confidence > 0f) {
                    confidences[text] = max(confidences[text] ?: 0f, line.confidence)
                }
                answerTokens.add(
                    OcrBoxedText(
                        text = text,
                        boundingBox = lineBox,
                        isStandaloneElement = false,
                        parentLineText = text
                    )
                )

                val lineElements = ArrayList<Pair<String, Rect>>()
                for (element in line.elements) {
                    val elText = element.text.trim()
                    val elBox = element.boundingBox
                    if (elText.isNotEmpty() && !isExcludedBox(elBox, statusBarBottom, overlayRectsInBitmap)) {
                        answerTokens.add(
                            OcrBoxedText(
                                text = elText,
                                boundingBox = elBox,
                                isStandaloneElement = true,
                                parentLineText = text
                            )
                        )
                        if (elBox != null) {
                            lineElements.add(elText to elBox)
                        }
                    }
                }

                // Reconstruct split negative signs (e.g. "-" followed closely by "7" -> "-7")
                for (idx in 0 until lineElements.size - 1) {
                    val (currTxt, currBox) = lineElements[idx]
                    val (nextTxt, nextBox) = lineElements[idx + 1]
                    if ((currTxt == "-" || currTxt == "−") && nextTxt.firstOrNull()?.isDigit() == true) {
                        val gap = nextBox.left - currBox.right
                        if (gap <= max(currBox.height(), nextBox.height()) * 1.2f) {
                            val combinedRect = Rect(currBox).apply { union(nextBox) }
                            answerTokens.add(
                                OcrBoxedText(
                                    text = "-$nextTxt",
                                    boundingBox = combinedRect,
                                    isStandaloneElement = true,
                                    parentLineText = text
                                )
                            )
                        }
                    }
                }
            }
        }

        val stackedFractions = extractStackedFractions(rawLines)
        val mergedRows = mergeSameRowLines(rawLines + stackedFractions)
        for ((mergedText, _) in mergedRows) {
            if (!confidences.containsKey(mergedText)) {
                val parts = rawLines.filter { mergedText.contains(it.first) }
                val avgConf = parts.mapNotNull { confidences[it.first] }.takeIf { it.isNotEmpty() }?.average()?.toFloat()
                if (avgConf != null) confidences[mergedText] = avgConf
            }
        }
        val combinedLines = (mergedRows + stackedFractions + rawLines).distinctBy { "${it.first}@${it.second?.toShortString()}" }

        return OcrExtractionOutput(
            lines = combinedLines,
            lineConfidences = confidences,
            answerTokens = answerTokens,
            bitmapWidth = bitmapWidth,
            bitmapHeight = bitmapHeight,
            skippedDuplicate = false
        )
    }

    private fun isOverlayChromeText(text: String): Boolean {
        return OVERLAY_UI_NOISE.matches(text.trim())
    }

    private fun isExcludedBox(
        box: Rect?,
        statusBarBottom: Int,
        overlayRectsInBitmap: List<Rect>
    ): Boolean {
        if (box == null) return false
        if (box.bottom <= statusBarBottom) return true
        for (overlayRect in overlayRectsInBitmap) {
            if (overlayRect.contains(box.centerX(), box.centerY())) return true
            val interLeft = max(overlayRect.left, box.left)
            val interTop = max(overlayRect.top, box.top)
            val interRight = min(overlayRect.right, box.right)
            val interBottom = min(overlayRect.bottom, box.bottom)
            if (interLeft < interRight && interTop < interBottom) {
                val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
                val boxArea = (box.width().toLong() * box.height().toLong()).coerceAtLeast(1L)
                if (interArea.toFloat() / boxArea.toFloat() > 0.15f) return true
            }
        }
        return false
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

    companion object {
        const val MAX_CAPTURE_EDGE_PX = 1600

        private val OVERLAY_UI_NOISE = Regex(
            """^(?:Tap:\s*.+|QuizPilot(?:\s+Auto-Select)?|Offline\s*•\s*Math\s*Only|Online\s*•\s*(?:Connected|No\s*Internet)|Offline|Online|No\s*Net|Online\s*req|Select\s*Q|No\s*Q|Scan\s*Now|Solving\.{0,3}|Recognizing\.{0,3}|Scanning\.{0,3}|Paused|Ready|Copy)$""",
            RegexOption.IGNORE_CASE
        )
        private val MCQ_OPTION_START = Regex("""^\(?[A-Da-d1-4]\s*[.):\]]\s+.+$""")
        private val BARE_NUMBER_ONLY = Regex("""^\(?[+\-−]?\s*\d+(?:\.\d+)?\)?$""")

        /**
         * Merges horizontally adjacent OCR lines that sit on the same visual row
         * (common when quiz UIs render numbers and operators in separate tiles),
         * while keeping distinct side-by-side MCQ options separated.
         */
        internal fun mergeSameRowLines(lines: List<Pair<String, Rect?>>): List<Pair<String, Rect?>> {
            val boxed = lines.mapNotNull { (txt, box) ->
                if (box == null || box.height() <= 0) null else txt to box
            }
            if (boxed.size < 2) return emptyList()

            val sortedByY = boxed.sortedBy { it.second.centerY() }
            val rows = mutableListOf<MutableList<Pair<String, Rect>>>()
            for (item in sortedByY) {
                val targetRow = rows.firstOrNull { row ->
                    row.any { (_, refBox) ->
                        val maxH = max(refBox.height(), item.second.height()).toFloat()
                        val verticalOverlap = min(refBox.bottom, item.second.bottom) > max(refBox.top, item.second.top)
                        verticalOverlap || abs(refBox.centerY() - item.second.centerY()) <= maxH * 0.70f
                    }
                }
                if (targetRow != null) {
                    targetRow.add(item)
                } else {
                    rows.add(mutableListOf(item))
                }
            }

            val merged = mutableListOf<Pair<String, Rect?>>()
            for (row in rows) {
                if (row.size < 2) continue
                val ordered = row.sortedBy { it.second.left }
                val maxH = ordered.maxOf { it.second.height() }.toFloat()
                val clusters = mutableListOf<MutableList<Pair<String, Rect>>>()
                var current = mutableListOf(ordered.first())
                for (i in 1 until ordered.size) {
                    val prev = current.last()
                    val next = ordered[i]
                    val gap = next.second.left - prev.second.right
                    val prevTrim = prev.first.trim()
                    val nextTrim = next.first.trim()
                    val eitherIsOption = MCQ_OPTION_START.matches(prevTrim) || MCQ_OPTION_START.matches(nextTrim)
                    val bothBareNumbers = BARE_NUMBER_ONLY.matches(prevTrim) && BARE_NUMBER_ONLY.matches(nextTrim)
                    val shouldMerge = !eitherIsOption &&
                        (!bothBareNumbers || gap <= maxH * 0.85f) &&
                        gap <= maxH * 2.2f
                    if (shouldMerge) {
                        current.add(next)
                    } else {
                        clusters.add(current)
                        current = mutableListOf(next)
                    }
                }
                clusters.add(current)

                for (cluster in clusters) {
                    if (cluster.size >= 2) {
                        val combinedText = cluster.joinToString(" ") { it.first }
                        val unionRect = Rect(cluster.first().second)
                        for (j in 1 until cluster.size) {
                            unionRect.union(cluster[j].second)
                        }
                        merged.add(combinedText to unionRect)
                    }
                }
            }
            return merged
        }

        private val FRACTION_BAR_REGEX = Regex("""^[\-_—–=]{1,20}$""")
        private val FRACTION_TERM_REGEX = Regex("""^[+\-−]?\s*(?:[a-zA-Z0-9().^√π+\-−*\s]{1,18})$""")

        /**
         * Reconstructs stacked fractions where numerator sits vertically above denominator
         * (either separated by an OCR horizontal bar like "—" / "___" or tightly aligned).
         */
        internal fun extractStackedFractions(lines: List<Pair<String, Rect?>>): List<Pair<String, Rect?>> {
            val boxed = lines.mapNotNull { (txt, box) ->
                if (box == null || (box.bottom - box.top) <= 0 || (box.right - box.left) <= 0) null
                else txt.trim() to box
            }
            if (boxed.size < 2) return emptyList()

            val results = mutableListOf<Pair<String, Rect?>>()
            for (i in boxed.indices) {
                val (numText, numBox) = boxed[i]
                if (FRACTION_BAR_REGEX.matches(numText) || numText.length > 18) continue
                if (!FRACTION_TERM_REGEX.matches(numText) || numText.none { it.isDigit() || it.isLetter() }) continue

                val numH = numBox.bottom - numBox.top
                val numW = numBox.right - numBox.left
                val numCx = (numBox.left + numBox.right) / 2
                val numCy = (numBox.top + numBox.bottom) / 2

                for (j in boxed.indices) {
                    if (i == j) continue
                    val (denText, denBox) = boxed[j]
                    if (FRACTION_BAR_REGEX.matches(denText) || denText.length > 18) continue
                    if (!FRACTION_TERM_REGEX.matches(denText) || denText.none { it.isDigit() || it.isLetter() }) continue
                    if (denBox.top <= numCy) continue

                    val denH = denBox.bottom - denBox.top
                    val denW = denBox.right - denBox.left
                    val denCx = (denBox.left + denBox.right) / 2

                    val avgH = (numH + denH) / 2.0f
                    val gap = denBox.top - numBox.bottom
                    if (gap < -avgH * 0.2f || gap > avgH * 2.2f) continue

                    val maxW = max(numW, denW).toFloat()
                    if (abs(numCx - denCx) > maxW * 0.7f + avgH * 0.6f) continue

                    val hasBarBetween = boxed.any { (midText, midBox) ->
                        val midCy = (midBox.top + midBox.bottom) / 2
                        val midCx = (midBox.left + midBox.right) / 2
                        FRACTION_BAR_REGEX.matches(midText) &&
                            midCy in numBox.top..denBox.bottom &&
                            abs(midCx - (numCx + denCx) / 2) <= maxW + avgH
                    }
                    // Require either explicit bar OR tight spacing with pure numbers/single-var tokens
                    val tightEnoughWithoutBar = gap <= avgH * 1.15f &&
                        numText.count { it == ' ' } <= 1 && denText.count { it == ' ' } <= 1
                    if (hasBarBetween || tightEnoughWithoutBar) {
                        val union = Rect(
                            min(numBox.left, denBox.left),
                            min(numBox.top, denBox.top),
                            max(numBox.right, denBox.right),
                            max(numBox.bottom, denBox.bottom)
                        )
                        results.add("(($numText)/($denText))" to union)
                    }
                }
            }
            return results
        }
    }
}
