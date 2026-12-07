package com.offerevaluator.app.destination

import com.google.mlkit.vision.text.Text

object MapOcrExtractor {

    private val ROAD_SUFFIX_REGEX = Regex(
        """\b(?:Rd|Road|St|Street|Ave|Avenue|Blvd|Boulevard|Dr|Drive|Ln|Lane|Ct|Court|Way|Pkwy|Parkway|Hwy|Highway|Pike|Turnpike|Cir|Circle|Pl|Place|Ter|Terrace|US-\d+|I-\d+|Route\s+\d+)\b""",
        RegexOption.IGNORE_CASE
    )

    private val UI_NOISE_REGEX = Regex(
        """^(?:decline|accept|uber|offer\s*eval|\d+:\d+|this\s*dash|\$\d+.*|\d+\s*stops?.*|\d+\.\d+\s*mi.*)$""",
        RegexOption.IGNORE_CASE
    )

    private val STREET_ADDRESS_LINE_REGEX = Regex(
        """^\d{1,5}[A-Za-z]?\s+[A-Za-z0-9\s.'-]+"""
    )

    private val CITY_STATE_REGEX = Regex(
        """([A-Za-z][A-Za-z\s.'-]{2,25}),\s*([A-Z]{2})(?:\s+\d{5})?"""
    )

    private val CITY_ZIP_PREFIX_REGEX = Regex(
        """([A-Za-z][A-Za-z\s.'-]{2,25}),\s*\d{4,5}"""
    )

    fun extract(
        visionText: Text,
        bitmapWidth: Int,
        bitmapHeight: Int,
        overlayBox: NormalizedBox?
    ): MapOcrContext {
        if (bitmapWidth <= 0 || bitmapHeight <= 0) {
            return MapOcrContext(emptyList(), null, null, emptyList())
        }

        val mapLabels = mutableListOf<MapLabel>()
        val excludedBoxes = mutableListOf<NormalizedBox>()
        var storeAddress: String? = null
        var cityStateAnchor: String? = null

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val normBox = NormalizedBox(
                    left = box.left.toFloat() / bitmapWidth,
                    top = box.top.toFloat() / bitmapHeight,
                    right = box.right.toFloat() / bitmapWidth,
                    bottom = box.bottom.toFloat() / bitmapHeight
                )

                val text = line.text.trim()
                if (text.length < 3) continue
                if (overlayBox != null && overlayBox.contains(normBox.centerX, normBox.centerY)) continue

                // Upper half of screen = DoorDash map area (below status bar)
                if (normBox.centerY in 0.045f..0.52f) {
                    excludedBoxes += normBox
                    if (UI_NOISE_REGEX.matches(text)) continue
                    val letterCount = text.count { it.isLetter() }
                    if (letterCount < 3) continue

                    mapLabels += MapLabel(
                        text = cleanMapLabel(text),
                        normX = normBox.centerX,
                        normY = normBox.centerY,
                        isRoadLabel = ROAD_SUFFIX_REGEX.containsMatchIn(text)
                    )
                } else if (normBox.centerY > 0.52f) {
                    // Bottom offer card: capture street address & city/state anchor for geographic scoping
                    if (storeAddress == null &&
                        STREET_ADDRESS_LINE_REGEX.matches(text) &&
                        ROAD_SUFFIX_REGEX.containsMatchIn(text)
                    ) {
                        storeAddress = text
                    }
                    if (cityStateAnchor == null) {
                        CITY_STATE_REGEX.find(text)?.let { match ->
                            cityStateAnchor = "${match.groupValues[1].trim()}, ${match.groupValues[2]}"
                        } ?: CITY_ZIP_PREFIX_REGEX.find(text)?.let { match ->
                            cityStateAnchor = match.groupValues[1].trim()
                        }
                    }
                }
            }
        }

        return MapOcrContext(
            mapLabels = mapLabels,
            storeAddress = storeAddress,
            cityStateAnchor = cityStateAnchor,
            excludedBoxes = excludedBoxes
        )
    }

    private fun cleanMapLabel(raw: String): String =
        raw.replace(Regex("""[^\w\s&'-]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
}
