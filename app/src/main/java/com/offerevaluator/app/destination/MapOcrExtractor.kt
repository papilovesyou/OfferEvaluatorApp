package com.offerevaluator.app.destination

import com.google.mlkit.vision.text.Text

object MapOcrExtractor {

    private val ROAD_SUFFIX_REGEX = Regex(
        """\b(?:Rd|Road|St|Street|Ave|Avenue|Blvd|Boulevard|Dr|Drive|Ln|Lane|Ct|Court|Way|Pkwy|Parkway|Hwy|Highway|Pike|Turnpike|Cir|Circle|Pl|Place|Ter|Terrace|Sq|Square|Loop|Trl|Trail|Pky)\b""",
        RegexOption.IGNORE_CASE
    )

    // Tapped DoorDash pin popup pill: e.g. "3205 Allen St", "3205 Allen St, Apt 204", "120 Oak Ave #4"
    private val TAPPED_ADDRESS_REGEX = Regex(
        """^\d{1,5}[A-Za-z]?\s+[A-Za-z0-9\s.,#'-]{2,48}$"""
    )

    private val HIGHWAY_SHIELD_REGEX = Regex(
        """^(?:US|I|SR|VA|MD|Route|Rt|Hwy)[\s-]?\d+$""",
        RegexOption.IGNORE_CASE
    )

    private val UI_NOISE_REGEX = Regex(
        """^(?:decline|accept|uber|offer\s*eval|\d+:\d+|this\s*dash|\$\d+.*|\d+\s*stops?.*|\d+\.\d+\s*mi.*|pick\s*up.*|multiple\s*drop.*)$""",
        RegexOption.IGNORE_CASE
    )

    private val STREET_ADDRESS_LINE_REGEX = Regex(
        """^\d{1,5}[A-Za-z]?\s+[A-Za-z0-9\s.'-]+"""
    )

    private val CITY_STATE_REGEX = Regex(
        """([A-Za-z][A-Za-z\s.'-]{2,25}),\s*([A-Z]{2})(?:\s+(\d{5}))?"""
    )

    private val CITY_ZIP_REGEX = Regex(
        """([A-Za-z][A-Za-z\s.'-]{2,25}),\s*(\d{5})"""
    )

    fun extract(
        visionText: Text,
        bitmapWidth: Int,
        bitmapHeight: Int,
        overlayBox: NormalizedBox?
    ): MapOcrContext {
        if (bitmapWidth <= 0 || bitmapHeight <= 0) {
            return MapOcrContext(emptyList(), emptyList(), null, null, emptyList())
        }

        val mapLabels = mutableListOf<MapLabel>()
        val tappedAddresses = mutableListOf<MapLabel>()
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

                if (normBox.centerY in 0.045f..0.52f) {
                    excludedBoxes += normBox
                    if (UI_NOISE_REGEX.matches(text)) continue
                    val letterCount = text.count { it.isLetter() }
                    if (letterCount < 3) continue

                    val cleaned = cleanAddressOrLabel(text)
                    val isRoad = ROAD_SUFFIX_REGEX.containsMatchIn(cleaned)

                    if (TAPPED_ADDRESS_REGEX.matches(cleaned) &&
                        !HIGHWAY_SHIELD_REGEX.matches(cleaned) &&
                        (isRoad || cleaned.split(" ").size >= 2) &&
                        !cleaned.endsWith("mi", ignoreCase = true) &&
                        !cleaned.endsWith("min", ignoreCase = true)
                    ) {
                        tappedAddresses += MapLabel(
                            text = cleaned,
                            normX = normBox.centerX,
                            normY = normBox.centerY,
                            isRoadLabel = true
                        )
                    } else {
                        mapLabels += MapLabel(
                            text = cleaned,
                            normX = normBox.centerX,
                            normY = normBox.centerY,
                            isRoadLabel = isRoad
                        )
                    }
                } else if (normBox.centerY > 0.52f) {
                    if (storeAddress == null &&
                        STREET_ADDRESS_LINE_REGEX.matches(text) &&
                        ROAD_SUFFIX_REGEX.containsMatchIn(text)
                    ) {
                        storeAddress = text.replace("...", "").trim()
                    }
                    if (cityStateAnchor == null) {
                        CITY_STATE_REGEX.find(text)?.let { match ->
                            val city = cleanCitySegment(match.groupValues[1])
                            val state = match.groupValues[2]
                            val zip = match.groupValues[3]
                            cityStateAnchor = if (zip.isNotBlank()) "$city, $state $zip" else "$city, $state"
                        } ?: CITY_ZIP_REGEX.find(text)?.let { match ->
                            val city = cleanCitySegment(match.groupValues[1])
                            val zip = match.groupValues[2]
                            cityStateAnchor = "$city, $zip"
                        }
                    }
                }
            }
        }

        return MapOcrContext(
            mapLabels = mapLabels,
            tappedAddresses = tappedAddresses.distinctBy { it.text.lowercase() },
            storeAddress = storeAddress,
            cityStateAnchor = cityStateAnchor,
            excludedBoxes = excludedBoxes
        )
    }

    private fun cleanCitySegment(raw: String): String {
        val parts = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return parts.lastOrNull() ?: raw.trim()
    }

    private fun cleanAddressOrLabel(raw: String): String =
        raw.replace(Regex("""[^\w\s.,#'&-]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
}
