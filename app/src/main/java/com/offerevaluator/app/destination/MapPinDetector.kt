package com.offerevaluator.app.destination

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

object MapPinDetector {

    fun detectPins(
        bitmap: Bitmap,
        overlayBox: NormalizedBox?,
        excludedTextBoxes: List<NormalizedBox>,
        maxPins: Int = 4
    ): List<PinCandidate> {
        val width = bitmap.width
        val height = bitmap.height
        if (width < 200 || height < 400) return emptyList()

        val startY = (height * 0.05f).roundToInt()
        val endY = (height * 0.53f).roundToInt()
        val regionHeight = endY - startY
        if (regionHeight <= 80) return emptyList()

        val pixels = IntArray(width * regionHeight)
        bitmap.getPixels(pixels, 0, width, 0, startY, width, regionHeight)

        // Real DoorDash pin badge is ~9.5-10.5% of screen width (radius ~0.046 * width)
        val radius = (width * 0.046f).roundToInt().coerceIn(26, 72)
        val rInner = (radius * 0.58f).roundToInt()
        val rDiagInner = (rInner * 0.707f).roundToInt()
        val rOuter = (radius * 1.28f).roundToInt()
        val rDiagOuter = (rOuter * 0.707f).roundToInt()
        val iconHalf = (radius * 0.34f).roundToInt()
        val step = 4

        val topRowMin = -(radius * 0.24f).roundToInt()
        val topRowMax = -(radius * 0.05f).roundToInt()
        val headHalfX = (radius * 0.10f).roundToInt()
        val cornerMinX = (radius * 0.14f).roundToInt()
        val cornerMaxX = (radius * 0.26f).roundToInt()

        val rawHits = mutableListOf<PinCandidate>()

        for (y in rOuter until (regionHeight - rOuter) step step) {
            for (x in rOuter until (width - rOuter) step step) {
                val normX = x.toFloat() / width
                val normY = (startY + y).toFloat() / height

                if (normX < 0.08f || normX > 0.90f) continue
                if (normX > 0.68f && normY < 0.14f) continue
                if (overlayBox != null && overlayBox.contains(normX, normY)) continue
                if (excludedTextBoxes.any { it.contains(normX, normY) }) continue

                val innerDarkCount = countDark(pixels, width, x, y, rInner, rDiagInner)
                if (innerDarkCount < 7) continue

                val outerLightCount = countLight(pixels, width, x, y, rOuter, rDiagOuter)
                if (outerLightCount < 6) continue

                var whiteIconPixels = 0
                var darkCenterPixels = 0
                for (dy in -iconHalf..iconHalf step 2) {
                    val rowOffset = (y + dy) * width
                    for (dx in -iconHalf..iconHalf step 2) {
                        val p = pixels[rowOffset + x + dx]
                        if (isIconWhite(p)) {
                            whiteIconPixels++
                        } else if (isVeryDark(p)) {
                            darkCenterPixels++
                        }
                    }
                }
                if (whiteIconPixels < 4 || darkCenterPixels < whiteIconPixels * 2) continue

                // Distinguish Human (narrow centered head, dark upper-outer corners)
                // from Restaurant Storefront (wide flat roof reaching upper-outer corners)
                var centeredHeadPixels = 0
                var upperOuterCornerPixels = 0
                for (dy in topRowMin..topRowMax step 2) {
                    val rowOffset = (y + dy) * width
                    for (dx in -cornerMaxX..cornerMaxX step 2) {
                        if (isIconWhite(pixels[rowOffset + x + dx])) {
                            val absDx = abs(dx)
                            if (absDx <= headHalfX) {
                                centeredHeadPixels++
                            } else if (absDx in cornerMinX..cornerMaxX) {
                                upperOuterCornerPixels++
                            }
                        }
                    }
                }

                val humanShapeBonus = when {
                    centeredHeadPixels >= 2 && upperOuterCornerPixels <= 1 -> 25
                    upperOuterCornerPixels >= 3 -> -12
                    else -> 0
                }

                val dotOffset = (radius * 1.32f).roundToInt()
                val dotBonus = if (y + dotOffset < regionHeight && isIconWhite(pixels[(y + dotOffset) * width + x])) 6 else 0

                rawHits += PinCandidate(
                    normX = normX,
                    normY = normY,
                    score = innerDarkCount + outerLightCount + dotBonus + humanShapeBonus
                )
            }
        }

        if (rawHits.isEmpty()) return emptyList()

        val clustered = mutableListOf<PinCandidate>()
        for (hit in rawHits.sortedByDescending { it.score }) {
            val isDuplicate = clustered.any { existing ->
                hypot(existing.normX - hit.normX, existing.normY - hit.normY) < 0.06f
            }
            if (!isDuplicate) {
                clustered += hit
                if (clustered.size >= maxPins) break
            }
        }

        return clustered
    }

    private fun countDark(pixels: IntArray, width: Int, x: Int, y: Int, r: Int, d: Int): Int {
        var count = 0
        if (isVeryDark(pixels[(y - r) * width + x])) count++
        if (isVeryDark(pixels[(y + r) * width + x])) count++
        if (isVeryDark(pixels[y * width + (x - r)])) count++
        if (isVeryDark(pixels[y * width + (x + r)])) count++
        if (isVeryDark(pixels[(y - d) * width + (x - d)])) count++
        if (isVeryDark(pixels[(y - d) * width + (x + d)])) count++
        if (isVeryDark(pixels[(y + d) * width + (x - d)])) count++
        if (isVeryDark(pixels[(y + d) * width + (x + d)])) count++
        return count
    }

    private fun countLight(pixels: IntArray, width: Int, x: Int, y: Int, r: Int, d: Int): Int {
        var count = 0
        if (isMapBackground(pixels[(y - r) * width + x])) count++
        if (isMapBackground(pixels[(y + r) * width + x])) count++
        if (isMapBackground(pixels[y * width + (x - r)])) count++
        if (isMapBackground(pixels[y * width + (x + r)])) count++
        if (isMapBackground(pixels[(y - d) * width + (x - d)])) count++
        if (isMapBackground(pixels[(y - d) * width + (x + d)])) count++
        if (isMapBackground(pixels[(y + d) * width + (x - d)])) count++
        if (isMapBackground(pixels[(y + d) * width + (x + d)])) count++
        return count
    }

    private fun isIconWhite(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r >= 175 && g >= 175 && b >= 175
    }

    private fun isVeryDark(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r <= 65 && g <= 65 && b <= 65
    }

    private fun isMapBackground(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return (r + g + b) / 3 >= 115
    }
}
