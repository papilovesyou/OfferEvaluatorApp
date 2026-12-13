package com.offerevaluator.app.evaluator

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.abs

class OfferEvaluator {

    companion object {
        // DoorDash thresholds
        const val DOORDASH_MIN_DOLLARS_PER_MILE = 1.50
        const val DOORDASH_MIN_DOLLARS_PER_HOUR = 22.00
        const val DOORDASH_MIN_OFFER_PAYOUT = 8.00
        const val DOORDASH_EST_MINUTES_PER_MILE = 3.0

        // Uber Black thresholds
        const val UBER_MIN_DOLLARS_PER_MILE = 2.50
        const val UBER_MIN_DOLLARS_PER_HOUR = 45.00

        // Lyft SUV thresholds
        const val LYFT_MIN_DOLLARS_PER_MILE = 2.50
        const val LYFT_MIN_DOLLARS_PER_HOUR = 45.00

        private val DOORDASH_SPECIFIC_INDICATORS = listOf(
            "DoorDash",
            "Dasher",
            "Dash",
            "Decline",
            "Guaranteed",
            "Items",
            "Item"
        )

        private val UBER_BRAND_REGEX = Regex(
            """\b(?:Uber\w*|Black)\b""",
            RegexOption.IGNORE_CASE
        )

        private val UBER_BRAND_INDICATORS = listOf(
            "Uber",
            "Black",
            "UberBlack"
        )

        private val LYFT_STRONG_CUES = listOf(
            Regex("""\blyft\b""", RegexOption.IGNORE_CASE),
            Regex("""est\.?\s*rate\s*(?:for\s*this\s*ride)?""", RegexOption.IGNORE_CASE),
            Regex("""you'?ve\s+got\s+a\s+match""", RegexOption.IGNORE_CASE),
            Regex("""multiple\s+drivers\s+can\s+request\s+match""", RegexOption.IGNORE_CASE),
            Regex("""get\s+paid\s+for\s+any\s+wait\s+time""", RegexOption.IGNORE_CASE),
            Regex("""\blet'?s\s+go\b""", RegexOption.IGNORE_CASE),
            Regex("""in[cl]{2}\.?\s*\$\s*\d+(?:\.\d{1,2})?\s*bonus""", RegexOption.IGNORE_CASE),
            Regex("""\bscheduled\s+ride\b""", RegexOption.IGNORE_CASE)
        )

        private val INLINE_BONUS_REGEX = Regex(
            """in[cl]{2}\.?\s*\$\s*\d[\d,]*(?:\.\d{1,2})?\s*(?:bonus|surge|tip)?""",
            RegexOption.IGNORE_CASE
        )

        private val UBER_MIN_MI_PAIR_REGEX = Regex(
            """(?:(\d+(?:\.\d+)?)\s*(?:hrs?\.?|hours?)\s*(?:(\d+(?:\.\d+)?)\s*(?:mins?\.?|minutes?)\s*)?|(\d+(?:\.\d+)?)\s*(?:mins?\.?|minutes?)\s*)\(\s*(\d+(?:\.\d+)?)\s*mi(?:les?)?\s*\)""",
            RegexOption.IGNORE_CASE
        )

        private val UBER_SUMMARY_BULLET_REGEX = Regex("""[•·]""")

        private val MULTIPLE_DROPOFFS_REGEX = Regex(
            """multiple\s*drop[\s-]*offs?\s*\(\s*(\d+)\s*stops?\s*\)""",
            RegexOption.IGNORE_CASE
        )
        private val ORDER_COUNT_REGEX = Regex(
            """\b(\d+)\s*(?:orders?|deliveries)\b""",
            RegexOption.IGNORE_CASE
        )
        private val STOPS_COUNT_REGEX = Regex(
            """\b(\d+)\s*stops?\b""",
            RegexOption.IGNORE_CASE
        )

        private val DOLLAR_REGEX = Regex("""\$\s*(\d[\d,]*(?:\.\d{1,2})?)""")
        private val OCR_S_DOLLAR_REGEX = Regex("""(?:^|\s)[S$]\s*(\d+(?:\.\d{2})?)\b""")
        private val DOORDASH_CONTEXT_AMOUNT_REGEX = Regex(
            """\b(\d+\.\d{2})\s*(?:guaranteed|incl|incI|total)""",
            RegexOption.IGNORE_CASE
        )

        private val DISTANCE_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(?:mi|miles?)\b""", RegexOption.IGNORE_CASE)
        private val STATUS_BAR_CLOCK_PREFIX = Regex("""^\d{1,2}:\d{2}\b""")
        private val DOORDASH_DISTANCE_LINE_HINT = Regex(
            """(stops?\b|\(\s*\d+(?:\.\d+)?\s*mi|\bmins?\b|\bhrs?\b|[•·])""",
            RegexOption.IGNORE_CASE
        )

        private val HOURS_MINUTES_REGEX = Regex(
            """(\d+(?:\.\d+)?)\s*(?:hrs?\.?|hours?)(?:\s*(\d+(?:\.\d+)?)\s*(?:mins?\.?|minutes?))?""",
            RegexOption.IGNORE_CASE
        )
        private val TIME_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(?:mins?\.?|minutes?)\b""", RegexOption.IGNORE_CASE)

        private val SUPPLEMENTAL_DOLLAR_CONTEXT = Regex(
            """(\+\s*\$|peak\s*pay|bonus|promo|extra\s*pay|base\s*pay|/mi\b|/hr\b|per\s*mile|surge|in[cl]{2}\.?\s*\$)""",
            RegexOption.IGNORE_CASE
        )

        private val RATE_DOLLAR_CONTEXT = Regex(
            """(/?mi\b|/?hr\b|per\s*mile|per\s*hour|est\.?\s*rate|for\s+this\s+ride|this\s*dash)""",
            RegexOption.IGNORE_CASE
        )

        private val NEXT_LINE_RATE_HINT = Regex(
            """^(?:/?hr\b|/?mi\b|est\.?\s*rate|for\s+this\s+ride)""",
            RegexOption.IGNORE_CASE
        )

        private val UNRELATED_METRIC_CONTEXT = Regex(
            """(hot\s*zone|hotspot|wait\s*time|busy|schedule|earning)""",
            RegexOption.IGNORE_CASE
        )

        private val PICKUP_CONTEXT = Regex("""\b(pickup|pick\s*up|away)\b""", RegexOption.IGNORE_CASE)
        private val TRIP_CONTEXT = Regex("""\b(trip|dropoff|drop-off|drop\s*off)\b""", RegexOption.IGNORE_CASE)
    }

    fun evaluate(
        rawOcrText: String?,
        thresholds: OfferThresholds = OfferThresholds()
    ): OfferResult {
        if (rawOcrText.isNullOrBlank()) {
            return unableToEvaluate(
                app = RideshareApp.UNKNOWN,
                reason = "Empty OCR text."
            )
        }

        val normalizedText = normalizeOcrText(rawOcrText)
        val preview = normalizedText.replace('\n', ' ').take(120)
        val detectedApp = detectApplication(normalizedText)

        if (detectedApp == RideshareApp.UNKNOWN) {
            return unableToEvaluate(
                app = RideshareApp.UNKNOWN,
                reason = "No active DoorDash, Uber, or Lyft offer detected.",
                ocrPreview = preview
            )
        }

        return when (detectedApp) {
            RideshareApp.DOORDASH -> evaluateDoorDash(normalizedText, preview, thresholds)
            RideshareApp.UBER -> evaluateUberBlack(normalizedText, preview, thresholds)
            RideshareApp.LYFT -> evaluateLyft(normalizedText, preview, thresholds)
            RideshareApp.UNKNOWN -> unableToEvaluate(RideshareApp.UNKNOWN, "Unknown application.", ocrPreview = preview)
        }
    }

    fun detectApplication(text: String): RideshareApp {
        val hasDoorDashBrand = containsWord(text, "DoorDash") || containsWord(text, "Dasher")
        val hasUberExclusive = containsWord(text, "Exclusive") ||
            Regex("""\btrip\s+radar\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val uberPairCount = UBER_MIN_MI_PAIR_REGEX.findAll(text).count()

        val lyftCueCount = LYFT_STRONG_CUES.count { it.containsMatchIn(text) }
        val hasBlackSuv = Regex("""\bblack\s*suv\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val lyftSegmentLines = countUnparenthesizedTimeDistLines(text)

        if (!hasDoorDashBrand && !hasUberExclusive && uberPairCount == 0) {
            if (lyftCueCount >= 1 || hasBlackSuv || lyftSegmentLines >= 2) {
                return RideshareApp.LYFT
            }
        }

        val hasInclTips = Regex("""in[cl]{2}\.?\s*tips?""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasCustomerDropoff = Regex("""customer\s*drop[\s-]*off""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasMultipleDropoffs = Regex("""multiple\s*drop[\s-]*offs?""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasStops = STOPS_COUNT_REGEX.containsMatchIn(text)
        val hasDeliverBy = Regex("""\bdeliver\s+by\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasAccept = containsWord(text, "Accept")
        val hasDelivery = containsWord(text, "Delivery") || containsWord(text, "Deliver")

        val doorDashSpecificScore = countIndicatorMatches(text, DOORDASH_SPECIFIC_INDICATORS) +
            (if (hasInclTips) 1 else 0) +
            (if (hasCustomerDropoff || hasMultipleDropoffs) 1 else 0) +
            (if (hasStops) 1 else 0) +
            (if (hasDeliverBy) 1 else 0)

        if (doorDashSpecificScore >= 2 && !hasUberExclusive && uberPairCount == 0) {
            return RideshareApp.DOORDASH
        }

        val hasUberBrand = UBER_BRAND_REGEX.containsMatchIn(text)
        val hasAway = containsWord(text, "away")
        val hasTrip = containsWord(text, "Trip")
        val hasPickup = containsWord(text, "Pickup")
        val hasDropoff = containsWord(text, "Dropoff") ||
            Regex("""\bdrop-off\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)

        val uberScore = countIndicatorMatches(text, UBER_BRAND_INDICATORS) +
            (if (hasUberBrand && countIndicatorMatches(text, UBER_BRAND_INDICATORS) == 0) 1 else 0) +
            (if (hasTrip) 1 else 0) +
            (if (hasAway) 1 else 0) +
            (if (hasUberExclusive) 1 else 0) +
            (if (uberPairCount >= 2) 2 else if (uberPairCount == 1) 1 else 0) +
            (if (hasPickup) 1 else 0) +
            (if (hasDropoff) 1 else 0)

        if (hasUberBrand && !hasDoorDashBrand && doorDashSpecificScore == 0) {
            return RideshareApp.UBER
        }
        if (hasDoorDashBrand && !hasUberBrand) {
            return RideshareApp.DOORDASH
        }

        if (doorDashSpecificScore == 0 && (uberPairCount >= 2 || (hasTrip && hasAway) || (hasUberExclusive && uberScore >= 2))) {
            return RideshareApp.UBER
        }

        val totalDoorDashScore = doorDashSpecificScore +
            (if (hasAccept) 1 else 0) +
            (if (hasDelivery) 1 else 0)

        if (!hasUberBrand && uberPairCount < 2 && doorDashSpecificScore >= 1 && totalDoorDashScore >= 2) {
            return RideshareApp.DOORDASH
        }

        if (!hasUberBrand && uberPairCount == 0 && doorDashSpecificScore >= 1) {
            val lines = nonEmptyLines(text)
            val hasPayout = extractMainPayout(lines, allowOcrFallback = true) != null
            val hasDist = extractPrimaryDistance(lines) != null
            if (hasPayout && hasDist) {
                return RideshareApp.DOORDASH
            }
        }

        return when {
            uberScore >= 2 && hasUberBrand && uberScore > totalDoorDashScore -> RideshareApp.UBER
            totalDoorDashScore >= 2 && doorDashSpecificScore >= 1 && totalDoorDashScore > uberScore -> RideshareApp.DOORDASH
            else -> RideshareApp.UNKNOWN
        }
    }

    private fun countUnparenthesizedTimeDistLines(text: String): Int {
        return nonEmptyLines(text).count { line ->
            !line.contains("(") &&
                !RATE_DOLLAR_CONTEXT.containsMatchIn(line) &&
                !STATUS_BAR_CLOCK_PREFIX.containsMatchIn(line) &&
                extractMinutesFromLine(line) != null &&
                DISTANCE_REGEX.containsMatchIn(line)
        }
    }

    fun extractDoorDashOrderCount(text: String): Int {
        MULTIPLE_DROPOFFS_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { dropoffs ->
            if (dropoffs >= 1) return dropoffs
        }
        ORDER_COUNT_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { orders ->
            if (orders >= 1) return orders
        }
        STOPS_COUNT_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { stops ->
            if (stops >= 1) return (stops + 1) / 2
        }
        return 1
    }

    private fun containsWord(text: String, word: String): Boolean =
        Regex("""\b${Regex.escape(word)}\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)

    private fun countIndicatorMatches(text: String, keywords: List<String>): Int =
        keywords.count { keyword -> containsWord(text, keyword) }

    private fun evaluateDoorDash(
        text: String,
        preview: String,
        thresholds: OfferThresholds
    ): OfferResult {
        val lines = nonEmptyLines(text)
        val payout = extractMainPayout(lines, allowOcrFallback = true)
            ?: return unableToEvaluate(
                RideshareApp.DOORDASH,
                "Missing DoorDash offer payout.",
                ocrPreview = preview
            )

        val rawDistance = extractPrimaryDistanceInfo(lines)
            ?: return unableToEvaluate(
                app = RideshareApp.DOORDASH,
                reason = "Missing DoorDash delivery distance.",
                payout = payout,
                ocrPreview = preview
            )

        val extractedMinutes = extractPrimaryMinutes(lines)
        val timeWasEstimated = extractedMinutes == null
        val totalMiles = fixDroppedDistanceDecimal(rawDistance.first, rawDistance.second, extractedMinutes)

        if (totalMiles <= 0.0) {
            return unableToEvaluate(
                app = RideshareApp.DOORDASH,
                reason = "Invalid distance (0 mi).",
                payout = payout,
                ocrPreview = preview
            )
        }

        val totalMinutes = extractedMinutes ?: (totalMiles * DOORDASH_EST_MINUTES_PER_MILE)
        if (totalMinutes <= 0.0) {
            return unableToEvaluate(
                app = RideshareApp.DOORDASH,
                reason = "Invalid estimated delivery time.",
                payout = payout,
                totalMiles = totalMiles,
                ocrPreview = preview
            )
        }

        val orderCount = extractDoorDashOrderCount(text)
        val requiredMinPayout = roundTwoDecimals(thresholds.doorDashMinOfferPayout * orderCount)
        val roundedPayout = roundTwoDecimals(payout)

        val dollarsPerMile = roundTwoDecimals(payout / totalMiles)
        val dollarsPerHour = roundTwoDecimals((payout / totalMinutes) * 60.0)

        val failedThresholds = mutableListOf<String>()
        if (requiredMinPayout > 0.0 && roundedPayout < requiredMinPayout) {
            failedThresholds += if (orderCount > 1) {
                String.format(
                    Locale.US,
                    "Below $%.2f minimum for %d orders ($%.2f)",
                    requiredMinPayout,
                    orderCount,
                    roundedPayout
                )
            } else {
                String.format(
                    Locale.US,
                    "Below $%.2f minimum payout ($%.2f)",
                    requiredMinPayout,
                    roundedPayout
                )
            }
        }
        if (dollarsPerMile < thresholds.doorDashMinPerMile) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/mi minimum ($%.2f/mi)",
                thresholds.doorDashMinPerMile,
                dollarsPerMile
            )
        }
        if (dollarsPerHour < thresholds.doorDashMinPerHour) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/hr minimum ($%.2f/hr)",
                thresholds.doorDashMinPerHour,
                dollarsPerHour
            )
        }

        val isWorthIt = failedThresholds.isEmpty()
        return OfferResult(
            app = RideshareApp.DOORDASH,
            payout = roundedPayout,
            totalMiles = roundTwoDecimals(totalMiles),
            totalMinutes = roundTwoDecimals(totalMinutes),
            dollarsPerMile = dollarsPerMile,
            dollarsPerHour = dollarsPerHour,
            isWorthIt = isWorthIt,
            status = if (isWorthIt) EvaluationStatus.WORTH_IT else EvaluationStatus.NOT_WORTH_IT,
            failedThresholds = failedThresholds,
            timeWasEstimated = timeWasEstimated,
            offerSignature = buildSignature(RideshareApp.DOORDASH, payout, totalMiles, totalMinutes, orderCount),
            orderCount = orderCount,
            requiredMinPayout = requiredMinPayout
        )
    }

    private fun evaluateUberBlack(
        text: String,
        preview: String,
        thresholds: OfferThresholds
    ): OfferResult {
        val lines = nonEmptyLines(text)
        val payout = extractMainPayout(lines, allowOcrFallback = false)
            ?: return unableToEvaluate(
                RideshareApp.UBER,
                "Missing Uber Black offer payout.",
                ocrPreview = preview
            )

        val tripSegments = extractUberPickupAndTrip(lines)
            ?: return unableToEvaluate(
                app = RideshareApp.UBER,
                reason = "Incomplete ride segment distances or times.",
                payout = payout,
                ocrPreview = preview
            )

        val totalMiles = tripSegments.pickupMiles + tripSegments.tripMiles
        var totalMinutes = tripSegments.pickupMinutes + tripSegments.tripMinutes

        extractUberSummaryLine(lines)?.let { (summaryMin, summaryMi) ->
            if (abs(summaryMi - totalMiles) <= 1.5 && summaryMin > totalMinutes + 5.0) {
                totalMinutes = summaryMin
            }
        }

        if (totalMiles <= 0.0 || totalMinutes <= 0.0) {
            return unableToEvaluate(
                app = RideshareApp.UBER,
                reason = "Invalid total Uber Black distance or time.",
                payout = payout,
                ocrPreview = preview
            )
        }

        val dollarsPerMile = roundTwoDecimals(payout / totalMiles)
        val dollarsPerHour = roundTwoDecimals((payout / totalMinutes) * 60.0)

        val failedThresholds = mutableListOf<String>()
        if (dollarsPerMile < thresholds.uberMinPerMile) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/mi minimum ($%.2f/mi)",
                thresholds.uberMinPerMile,
                dollarsPerMile
            )
        }
        if (dollarsPerHour < thresholds.uberMinPerHour) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/hr minimum ($%.2f/hr)",
                thresholds.uberMinPerHour,
                dollarsPerHour
            )
        }

        val isWorthIt = failedThresholds.isEmpty()
        return OfferResult(
            app = RideshareApp.UBER,
            payout = roundTwoDecimals(payout),
            totalMiles = roundTwoDecimals(totalMiles),
            totalMinutes = roundTwoDecimals(totalMinutes),
            dollarsPerMile = dollarsPerMile,
            dollarsPerHour = dollarsPerHour,
            isWorthIt = isWorthIt,
            status = if (isWorthIt) EvaluationStatus.WORTH_IT else EvaluationStatus.NOT_WORTH_IT,
            failedThresholds = failedThresholds,
            timeWasEstimated = false,
            offerSignature = buildSignature(RideshareApp.UBER, payout, totalMiles, totalMinutes, 1)
        )
    }

    private fun evaluateLyft(
        text: String,
        preview: String,
        thresholds: OfferThresholds
    ): OfferResult {
        val lines = nonEmptyLines(text)
        val fareResult = extractLyftTotalFareWithIndex(lines)
            ?: return unableToEvaluate(
                RideshareApp.LYFT,
                "Missing Lyft total fare.",
                ocrPreview = preview
            )

        val payout = fareResult.first
        val fareLineIndex = fareResult.second

        val segments = extractLyftSegments(lines, fareLineIndex)
            ?: return unableToEvaluate(
                app = RideshareApp.LYFT,
                reason = "Incomplete Lyft pickup & dropoff segments.",
                payout = payout,
                ocrPreview = preview
            )

        val totalMiles = segments.first
        val totalMinutes = segments.second

        if (totalMiles <= 0.0 || totalMinutes <= 0.0) {
            return unableToEvaluate(
                app = RideshareApp.LYFT,
                reason = "Invalid total Lyft distance or time.",
                payout = payout,
                ocrPreview = preview
            )
        }

        val dollarsPerMile = roundTwoDecimals(payout / totalMiles)
        val dollarsPerHour = roundTwoDecimals((payout / totalMinutes) * 60.0)

        val failedThresholds = mutableListOf<String>()
        if (dollarsPerMile < thresholds.lyftMinPerMile) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/mi minimum ($%.2f/mi)",
                thresholds.lyftMinPerMile,
                dollarsPerMile
            )
        }
        if (dollarsPerHour < thresholds.lyftMinPerHour) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/hr minimum ($%.2f/hr)",
                thresholds.lyftMinPerHour,
                dollarsPerHour
            )
        }

        val isWorthIt = failedThresholds.isEmpty()
        return OfferResult(
            app = RideshareApp.LYFT,
            payout = roundTwoDecimals(payout),
            totalMiles = roundTwoDecimals(totalMiles),
            totalMinutes = roundTwoDecimals(totalMinutes),
            dollarsPerMile = dollarsPerMile,
            dollarsPerHour = dollarsPerHour,
            isWorthIt = isWorthIt,
            status = if (isWorthIt) EvaluationStatus.WORTH_IT else EvaluationStatus.NOT_WORTH_IT,
            failedThresholds = failedThresholds,
            timeWasEstimated = false,
            offerSignature = buildSignature(RideshareApp.LYFT, payout, totalMiles, totalMinutes, 1)
        )
    }

    private fun extractLyftTotalFareWithIndex(lines: List<String>): Pair<Double, Int>? {
        for (i in lines.indices) {
            val line = lines[i]
            val nextLine = lines.getOrNull(i + 1) ?: ""
            if (RATE_DOLLAR_CONTEXT.containsMatchIn(line)) continue
            if (NEXT_LINE_RATE_HINT.containsMatchIn(nextLine)) continue

            val cleanedLine = INLINE_BONUS_REGEX.replace(line, "")
            if (SUPPLEMENTAL_DOLLAR_CONTEXT.containsMatchIn(cleanedLine)) continue

            DOLLAR_REGEX.find(cleanedLine)?.let { match ->
                val value = parseDollarToken(match.groupValues[1])
                if (value != null && value >= 2.0) {
                    return value to i
                }
            }
        }
        val fallback = extractMainPayout(lines, allowOcrFallback = false) ?: return null
        return fallback to 0
    }

    /**
     * Collects ALL time & distance values below the fare line (using findAll so merged lines
     * like "0.9 mi O 10 min 3.7 mi" and split lines like "3 min -" / "0.9 mi" both work).
     */
    private fun extractLyftSegments(lines: List<String>, fareLineIndex: Int): Pair<Double, Double>? {
        fun collectTimesAndDists(targetLines: List<String>): Pair<List<Double>, List<Pair<Double, Boolean>>> {
            val times = mutableListOf<Double>()
            val dists = mutableListOf<Pair<Double, Boolean>>()
            for (line in targetLines) {
                if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue
                if (RATE_DOLLAR_CONTEXT.containsMatchIn(line)) continue
                if (STATUS_BAR_CLOCK_PREFIX.containsMatchIn(line)) continue

                times += extractAllMinutesFromLine(line)
                DISTANCE_REGEX.findAll(line).forEach { m ->
                    val token = m.groupValues[1]
                    val d = token.toDoubleOrNull()
                    if (d != null && d > 0.0) {
                        dists += d to token.contains(".")
                    }
                }
            }
            return times to dists
        }

        val belowFare = if (fareLineIndex in lines.indices && fareLineIndex < lines.lastIndex) {
            lines.drop(fareLineIndex + 1)
        } else {
            lines
        }

        var (allTimes, allDists) = collectTimesAndDists(belowFare)
        if (allTimes.size < 2 || allDists.size < 2) {
            val fullScan = collectTimesAndDists(lines)
            if (fullScan.first.size >= 2 && fullScan.second.size >= 2) {
                allTimes = fullScan.first
                allDists = fullScan.second
            }
        }

        if (allTimes.size >= 2 && allDists.size >= 2) {
            val t1 = allTimes[0]
            val t2 = allTimes[1]
            val d1 = fixDroppedDistanceDecimal(allDists[0].first, allDists[0].second, t1)
            val d2 = fixDroppedDistanceDecimal(allDists[1].first, allDists[1].second, t2)
            return (d1 + d2) to (t1 + t2)
        }

        return null
    }

    private fun extractAllMinutesFromLine(line: String): List<Double> {
        val results = mutableListOf<Double>()
        HOURS_MINUTES_REGEX.findAll(line).forEach { hrMatch ->
            val hours = hrMatch.groupValues[1].toDoubleOrNull() ?: 0.0
            val mins = hrMatch.groupValues[2].toDoubleOrNull() ?: 0.0
            val total = (hours * 60.0) + mins
            if (total > 0.0) results += total
        }
        val remaining = HOURS_MINUTES_REGEX.replace(line, " ")
        TIME_REGEX.findAll(remaining).forEach { minMatch ->
            val mins = minMatch.groupValues[1].toDoubleOrNull()
            if (mins != null && mins > 0.0) results += mins
        }
        return results
    }

    private fun parseDollarToken(rawDigits: String): Double? {
        val cleaned = rawDigits.replace(",", "")
        val parsed = cleaned.toDoubleOrNull() ?: return null
        if (!cleaned.contains(".") && cleaned.length in 3..4 && parsed >= 100.0) {
            return parsed / 100.0
        }
        return parsed
    }

    private fun extractMainPayout(lines: List<String>, allowOcrFallback: Boolean): Double? {
        val primary = mutableListOf<Double>()
        val fallback = mutableListOf<Double>()

        for (i in lines.indices) {
            val line = lines[i]
            val nextLine = lines.getOrNull(i + 1) ?: ""
            if (RATE_DOLLAR_CONTEXT.containsMatchIn(line)) continue
            if (NEXT_LINE_RATE_HINT.containsMatchIn(nextLine)) continue
            val isSupplementalLine = SUPPLEMENTAL_DOLLAR_CONTEXT.containsMatchIn(line)
            DOLLAR_REGEX.findAll(line).forEach { match ->
                val value = parseDollarToken(match.groupValues[1])
                if (value != null && value >= 2.0) {
                    if (isSupplementalLine) {
                        fallback += value
                    } else {
                        primary += value
                    }
                }
            }
        }
        val direct = primary.maxOrNull() ?: fallback.maxOrNull()
        if (direct != null || !allowOcrFallback) return direct

        for (line in lines) {
            if (RATE_DOLLAR_CONTEXT.containsMatchIn(line)) continue
            OCR_S_DOLLAR_REGEX.find(line)?.groupValues?.get(1)?.let { token ->
                val v = parseDollarToken(token)
                if (v != null && v >= 2.0) return v
            }
            DOORDASH_CONTEXT_AMOUNT_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.let {
                if (it >= 2.0) return it
            }
        }
        return null
    }

    private fun extractPrimaryDistance(lines: List<String>): Double? =
        extractPrimaryDistanceInfo(lines)?.first

    private fun extractPrimaryDistanceInfo(lines: List<String>): Pair<Double, Boolean>? {
        for (line in lines) {
            if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue
            if (STATUS_BAR_CLOCK_PREFIX.containsMatchIn(line)) continue
            if (!DOORDASH_DISTANCE_LINE_HINT.containsMatchIn(line)) continue

            val match = DISTANCE_REGEX.find(line) ?: continue
            val token = match.groupValues[1]
            val value = token.toDoubleOrNull()
            if (value != null && value > 0.0) {
                return value to token.contains(".")
            }
        }

        for (line in lines) {
            if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue
            if (STATUS_BAR_CLOCK_PREFIX.containsMatchIn(line)) continue

            val match = DISTANCE_REGEX.find(line) ?: continue
            val token = match.groupValues[1]
            val value = token.toDoubleOrNull()
            if (value != null && value > 0.0) {
                return value to token.contains(".")
            }
        }
        return null
    }

    private fun fixDroppedDistanceDecimal(
        miles: Double,
        hadDecimal: Boolean,
        minutes: Double?
    ): Double {
        if (hadDecimal || miles < 20.0 || minutes == null || minutes <= 0.0) return miles
        val impliedMph = miles / (minutes / 60.0)
        return if (impliedMph > 85.0) miles / 10.0 else miles
    }

    private fun extractMinutesFromLine(line: String): Double? {
        HOURS_MINUTES_REGEX.find(line)?.let { hrMatch ->
            val hours = hrMatch.groupValues[1].toDoubleOrNull() ?: 0.0
            val mins = hrMatch.groupValues[2].toDoubleOrNull() ?: 0.0
            val total = (hours * 60.0) + mins
            if (total > 0.0) return total
        }
        val minMatch = TIME_REGEX.find(line) ?: return null
        val mins = minMatch.groupValues[1].toDoubleOrNull()
        return if (mins != null && mins > 0.0) mins else null
    }

    private fun extractPrimaryMinutes(lines: List<String>): Double? {
        for (line in lines) {
            if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue
            extractMinutesFromLine(line)?.let { return it }
        }
        return null
    }

    private fun extractUberSummaryLine(lines: List<String>): Pair<Double, Double>? {
        for (line in lines) {
            if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue
            val looksLikeSummary = UBER_SUMMARY_BULLET_REGEX.containsMatchIn(line) ||
                (!line.contains("(") && !PICKUP_CONTEXT.containsMatchIn(line) && !TRIP_CONTEXT.containsMatchIn(line))
            if (!looksLikeSummary) continue

            val time = extractMinutesFromLine(line) ?: continue
            val distMatch = DISTANCE_REGEX.find(line) ?: continue
            val distToken = distMatch.groupValues[1]
            val rawDist = distToken.toDoubleOrNull() ?: continue
            val dist = fixDroppedDistanceDecimal(rawDist, distToken.contains("."), time)
            if (time > 0.0 && dist > 0.0) {
                return time to dist
            }
        }
        return null
    }

    private data class UberSegments(
        val pickupMiles: Double,
        val pickupMinutes: Double,
        val tripMiles: Double,
        val tripMinutes: Double
    )

    private fun extractUberPickupAndTrip(lines: List<String>): UberSegments? {
        var pickupMi: Double? = null
        var pickupMin: Double? = null
        var tripMi: Double? = null
        var tripMin: Double? = null

        val parenthesizedSegments = mutableListOf<Pair<Double, Double>>()

        for (line in lines) {
            if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue

            UBER_MIN_MI_PAIR_REGEX.find(line)?.let { segMatch ->
                val hrs = segMatch.groupValues[1].toDoubleOrNull() ?: 0.0
                val hrMins = segMatch.groupValues[2].toDoubleOrNull() ?: 0.0
                val onlyMins = segMatch.groupValues[3].toDoubleOrNull() ?: 0.0
                val segMin = (hrs * 60.0) + hrMins + onlyMins
                val segMiToken = segMatch.groupValues[4]
                val rawMi = segMiToken.toDoubleOrNull()
                if (segMin > 0.0 && rawMi != null) {
                    val segMi = fixDroppedDistanceDecimal(rawMi, segMiToken.contains("."), segMin)
                    parenthesizedSegments += segMin to segMi
                }
            }

            val distMatch = DISTANCE_REGEX.find(line)
            val distToken = distMatch?.groupValues?.get(1)
            val rawDist = distToken?.toDoubleOrNull()
            val time = extractMinutesFromLine(line)
            val dist = if (rawDist != null && distToken != null) {
                fixDroppedDistanceDecimal(rawDist, distToken.contains("."), time)
            } else null

            if (PICKUP_CONTEXT.containsMatchIn(line)) {
                if (dist != null && pickupMi == null) pickupMi = dist
                if (time != null && pickupMin == null) pickupMin = time
            } else if (TRIP_CONTEXT.containsMatchIn(line)) {
                if (dist != null && tripMi == null) tripMi = dist
                if (time != null && tripMin == null) tripMin = time
            }
        }

        if (pickupMi != null && pickupMin != null && tripMi != null && tripMin != null) {
            return UberSegments(pickupMi, pickupMin, tripMi, tripMin)
        }

        if (parenthesizedSegments.size >= 2) {
            val (pMin, pMi) = parenthesizedSegments[0]
            val (tMin, tMi) = parenthesizedSegments[1]
            return UberSegments(
                pickupMiles = pickupMi ?: pMi,
                pickupMinutes = pickupMin ?: pMin,
                tripMiles = tripMi ?: tMi,
                tripMinutes = tripMin ?: tMin
            )
        }

        extractUberSummaryLine(lines)?.let { (summaryMin, summaryMi) ->
            return UberSegments(
                pickupMiles = summaryMi,
                pickupMinutes = summaryMin,
                tripMiles = 0.0,
                tripMinutes = 0.0
            )
        }

        return null
    }

    private fun normalizeOcrText(raw: String): String {
        return raw
            .replace("\r\n", "\n")
            .replace('\u00A0', ' ')
            .replace(Regex("""\$\s+"""), "$")
            .replace(
                Regex("""(?<![A-Za-z])([0-9]*[lI|][0-9lI|]*)\s*(?=(?:hrs?\.?|hours?|mins?\.?|minutes?)\b)""", RegexOption.IGNORE_CASE)
            ) { m ->
                m.groupValues[1].replace('l', '1').replace('I', '1').replace('|', '1') + " "
            }
            .replace(
                Regex("""(\d+\s*(?:hrs?\.?|hours?))\s*\n\s*(\d+\s*(?:mins?\.?|minutes?))""", RegexOption.IGNORE_CASE),
                "$1 $2"
            )
            .replace(Regex("""[ \t]+"""), " ")
            .trim()
    }

    private fun nonEmptyLines(text: String): List<String> =
        text.lines().map { it.trim() }.filter { it.isNotEmpty() }

    private fun roundTwoDecimals(value: Double): Double =
        BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).toDouble()

    private fun buildSignature(
        app: RideshareApp,
        payout: Double,
        miles: Double,
        minutes: Double,
        orderCount: Int
    ): String = String.format(Locale.US, "%s|%.2f|%.2f|%.1f|%d", app.name, payout, miles, minutes, orderCount)

    private fun unableToEvaluate(
        app: RideshareApp,
        reason: String,
        payout: Double? = null,
        totalMiles: Double? = null,
        ocrPreview: String? = null
    ): OfferResult {
        return OfferResult(
            app = app,
            payout = payout?.let { roundTwoDecimals(it) },
            totalMiles = totalMiles?.let { roundTwoDecimals(it) },
            totalMinutes = null,
            dollarsPerMile = null,
            dollarsPerHour = null,
            isWorthIt = false,
            status = EvaluationStatus.UNABLE_TO_EVALUATE,
            errorMessage = reason,
            ocrPreview = ocrPreview
        )
    }
}

class OfferDeduplicator(private val cooldownMs: Long = 12_000L) {
    private var lastSignature: String? = null
    private var lastTimestampMs: Long = 0L

    fun shouldEmit(result: OfferResult, nowMs: Long = System.currentTimeMillis()): Boolean {
        val signature = result.offerSignature ?: return true
        val isSameOffer = signature == lastSignature
        val withinCooldown = (nowMs - lastTimestampMs) < cooldownMs
        if (isSameOffer && withinCooldown) {
            return false
        }
        lastSignature = signature
        lastTimestampMs = nowMs
        return true
    }

    fun reset() {
        lastSignature = null
        lastTimestampMs = 0L
    }
}
