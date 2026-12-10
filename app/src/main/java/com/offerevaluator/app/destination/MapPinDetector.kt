package com.offerevaluator.app.destination

import android.graphics.Bitmap
import android.graphics.Color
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

        val startY = (height * 0.06f).roundToInt()
        val endY = (height * 0.48f).roundToInt()
        val regionHeight = endY - startY
        if (regionHeight <= 40) return emptyList()

        val pixels = IntArray(width * regionHeight)
        bitmap.getPixels(pixels, 0, width, 0, startY, width, regionHeight)

        val radius = (width * 0.016f).roundToInt().coerceIn(10, 26)
        val outerOffset = (radius * 1.35f).roundToInt()
        val step = 3

        val rawHits = mutableListOf<PinCandidate>()

        for (y in outerOffset until (regionHeight - outerOffset * 2) step step) {
            for (x in outerOffset until (width - outerOffset) step step) {
                val normX = x.toFloat() / width
                val normY = (startY + y).toFloat() / height

                if (normX < 0.08f || normX > 0.90f) continue
                // Never detect inside top-right Decline button area
                if (normX > 0.68f && normY < 0.14f) continue
                if (overlayBox != null && overlayBox.contains(normX, normY)) continue
                if (excludedTextBoxes.any { it.contains(normX, normY) }) continue

                val centerPixel = pixels[y * width + x]
                if (!isBrightWhite(centerPixel)) continue

                val ringDarkCount = listOf(
                    pixels[(y - radius / 2) * width + x],
                    pixels[(y + radius / 2) * width + x],
                    pixels[y * width + (x - radius / 2)],
                    pixels[y * width + (x + radius / 2)],
                    pixels[(y - radius) * width + x],
                    pixels[y * width + (x - radius)],
                    pixels[y * width + (x + radius)]
                ).count { isVeryDark(it) }

                if (ringDarkCount < 5) continue

                val outerLightCount = listOf(
                    pixels[(y - outerOffset) * width + x],
                    pixels[(y + outerOffset) * width + x],
                    pixels[y * width + (x - outerOffset)],
                    pixels[y * width + (x + outerOffset)]
                ).count { isMapBackground(it) }

                if (outerLightCount < 3) continue

                // Bonus score if DoorDash's small white-center/dark-ring "o" dropoff dot sits right below the pin
                val dotY = (y + (radius * 1.65f).roundToInt()).coerceAtMost(regionHeight - 2)
                val dotCenter = pixels[dotY * width + x]
                val dotBonus = if (isBrightWhite(dotCenter)) 8 else 0

                rawHits += PinCandidate(normX, normY, ringDarkCount + outerLightCount + dotBonus)
            }
        }

        if (rawHits.isEmpty()) return emptyList()

        val clustered = mutableListOf<PinCandidate>()
        for (hit in rawHits.sortedByDescending { it.score }) {
            val isDuplicate = clustered.any { existing ->
                hypot(existing.normX - hit.normX, existing.normY - hit.normY) < 0.045f
            }
            if (!isDuplicate) {
                clustered += hit
                if (clustered.size >= maxPins) break
            }
        }

        return clustered
    }

    private fun isBrightWhite(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r >= 205 && g >= 205 && b >= 205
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
        return (r + g + b) / 3 >= 120
    }
}
