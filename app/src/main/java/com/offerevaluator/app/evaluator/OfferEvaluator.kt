package com.offerevaluator.app.evaluator

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

class OfferEvaluator {

    companion object {
        // DoorDash thresholds
        const val DOORDASH_MIN_DOLLARS_PER_MILE = 1.50
        const val DOORDASH_MIN_DOLLARS_PER_HOUR = 22.00
        const val DOORDASH_EST_MINUTES_PER_MILE = 3.0

        // Uber Black thresholds
        const val UBER_MIN_DOLLARS_PER_MILE = 2.50
        const val UBER_MIN_DOLLARS_PER_HOUR = 45.00

        // DoorDash-exclusive / strong signals (shared "Accept" is NOT treated as DoorDash-exclusive)
        private val DOORDASH_SPECIFIC_INDICATORS = listOf(
            "DoorDash",
            "Dasher",
            "Dash",
            "Decline",
            "Guaranteed",
            "Items",
            "Item"
        )

        private val UBER_BRAND_INDICATORS = listOf(
            "Uber",
            "Black",
            "UberBlack"
        )

        // Uber's distinctive segment format: "6 min (2.1 mi)"
        private val UBER_MIN_MI_PAIR_REGEX = Regex(
            """\d+(?:\.\d+)?\s*mins?\s*\(\s*\d+(?:\.\d+)?\s*mi(?:les?)?\s*\)""",
            RegexOption.IGNORE_CASE
        )

        // Matches $X.XX, $X, $ 14.50, or $1,200.50
        private val DOLLAR_REGEX = Regex("""\$\s*(\d[\d,]*(?:\.\d{1,2})?)""")

        // Fallback if ML Kit misreads DoorDash's bold "$" as "S" (e.g. S12.50)
        private val OCR_S_DOLLAR_REGEX = Regex("""(?:^|\s)[S$]\s*(\d+(?:\.\d{2}))\b""")

        // Fallback for DoorDash "12.50 Guaranteed" / "12.50 incl. tips" if $ was dropped
        private val DOORDASH_CONTEXT_AMOUNT_REGEX = Regex(
            """\b(\d+\.\d{2})\s*(?:guaranteed|incl|incI|total)""",
            RegexOption.IGNORE_CASE
        )

        // Matches X.X mi, X mi, X.X miles
        private val DISTANCE_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(?:mi|miles?)\b""", RegexOption.IGNORE_CASE)

        // Matches X min, X mins, X minutes
        private val TIME_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(?:mins?|minutes?)\b""", RegexOption.IGNORE_CASE)

        // Only treat explicit add-ons or per-unit rates as supplemental (never exclude "incl. tips")
        private val SUPPLEMENTAL_DOLLAR_CONTEXT = Regex(
            """(\+\s*\$|peak\s*pay|bonus|promo|extra\s*pay|base\s*pay|/mi\b|/hr\b|per\s*mile|surge)""",
            RegexOption.IGNORE_CASE
        )

        private val RATE_DOLLAR_CONTEXT = Regex(
            """(/mi\b|/hr\b|per\s*mile|per\s*hour)""",
            RegexOption.IGNORE_CASE
        )

        private val UNRELATED_METRIC_CONTEXT = Regex(
            """(hot\s*zone|hotspot|wait\s*time|busy|schedule|earning)""",
            RegexOption.IGNORE_CASE
        )

        private val PICKUP_CONTEXT = Regex("""\b(pickup|pick\s*up|away)\b""", RegexOption.IGNORE_CASE)
        private val TRIP_CONTEXT = Regex("""\b(trip|dropoff|drop-off|drop\s*off)\b""", RegexOption.IGNORE_CASE)
    }

    /**
     * Evaluates raw OCR text obtained from Google ML Kit's `Text.text`.
     */
    fun evaluate(rawOcrText: String?): OfferResult {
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
                reason = "No active DoorDash or Uber Black offer detected.",
                ocrPreview = preview
            )
        }

        return when (detectedApp) {
            RideshareApp.DOORDASH -> evaluateDoorDash(normalizedText, preview)
            RideshareApp.UBER -> evaluateUberBlack(normalizedText, preview)
            RideshareApp.UNKNOWN -> unableToEvaluate(RideshareApp.UNKNOWN, "Unknown application.", ocrPreview = preview)
        }
    }

    /**
     * Strictly separates DoorDash from Uber Black so shared words like "Accept",
     * "Pickup", or "Dropoff" never cause Uber rides to be evaluated with DoorDash rules.
     */
    fun detectApplication(text: String): RideshareApp {
        val hasDoorDashBrand = containsWord(text, "DoorDash") || containsWord(text, "Dasher")
        val hasUberBrand = UBER_BRAND_INDICATORS.any { containsWord(text, it) }

        val hasInclTips = Regex("""in[cl]{2}\.?\s*tips?""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasCustomerDropoff = Regex("""customer\s*drop[\s-]*off""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasStops = Regex("""\b\d+\s*stops?\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasDeliverBy = Regex("""\bdeliver\s+by\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasAccept = containsWord(text, "Accept")
        val hasDelivery = containsWord(text, "Delivery") || containsWord(text, "Deliver")

        // Count DoorDash-exclusive cues (does NOT count "Accept" by itself)
        val doorDashSpecificScore = countIndicatorMatches(text, DOORDASH_SPECIFIC_INDICATORS) +
            (if (hasInclTips) 1 else 0) +
            (if (hasCustomerDropoff) 1 else 0) +
            (if (hasStops) 1 else 0) +
            (if (hasDeliverBy) 1 else 0)

        val uberPairCount = UBER_MIN_MI_PAIR_REGEX.findAll(text).count()
        val hasUberExclusive = containsWord(text, "Exclusive") ||
            Regex("""\btrip\s+radar\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasAway = containsWord(text, "away")
        val hasTrip = containsWord(text, "Trip")
        val hasPickup = containsWord(text, "Pickup")
        val hasDropoff = containsWord(text, "Dropoff") ||
            Regex("""\bdrop-off\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)

        val uberScore = countIndicatorMatches(text, UBER_BRAND_INDICATORS) +
            (if (hasTrip) 1 else 0) +
            (if (hasAway) 1 else 0) +
            (if (hasUberExclusive) 1 else 0) +
            (if (uberPairCount >= 2) 2 else if (uberPairCount == 1) 1 else 0) +
            (if (hasPickup) 1 else 0) +
            (if (hasDropoff) 1 else 0)

        // 1. Explicit brand checks
        if (hasUberBrand && !hasDoorDashBrand && doorDashSpecificScore == 0) {
            return RideshareApp.UBER
        }
        if (hasDoorDashBrand && !hasUberBrand) {
            return RideshareApp.DOORDASH
        }

        // 2. Uber layout detected even if "Black" badge text was missed by OCR
        //    (e.g., two "X min (Y mi)" segments, or "Trip" + "away" / "Exclusive")
        if (doorDashSpecificScore == 0 && (uberPairCount >= 2 || (hasTrip && hasAway) || (hasUberExclusive && uberScore >= 2))) {
            return RideshareApp.UBER
        }

        // 3. DoorDash layout detected via DoorDash-specific cues (NOT "Accept" alone)
        val totalDoorDashScore = doorDashSpecificScore +
            (if (hasAccept) 1 else 0) +
            (if (hasDelivery) 1 else 0)

        if (!hasUberBrand && uberPairCount < 2 && doorDashSpecificScore >= 1 && totalDoorDashScore >= 2) {
            return RideshareApp.DOORDASH
        }

        // Fallback for minimal DoorDash OCR (e.g., 1 DoorDash-specific cue + payout + distance)
        if (!hasUberBrand && uberPairCount == 0 && doorDashSpecificScore >= 1) {
            val lines = nonEmptyLines(text)
            val hasPayout = extractMainPayout(lines, allowOcrFallback = true) != null
            val hasDist = extractPrimaryDistance(lines) != null
            if (hasPayout && hasDist) {
                return RideshareApp.DOORDASH
            }
        }

        // 4. Tie-breaker if both sets of keywords somehow appear
        return when {
            uberScore >= 2 && hasUberBrand && uberScore > totalDoorDashScore -> RideshareApp.UBER
            totalDoorDashScore >= 2 && doorDashSpecificScore >= 1 && totalDoorDashScore > uberScore -> RideshareApp.DOORDASH
            else -> RideshareApp.UNKNOWN
        }
    }

    private fun containsWord(text: String, word: String): Boolean =
        Regex("""\b${Regex.escape(word)}\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)

    private fun countIndicatorMatches(text: String, keywords: List<String>): Int {
        return keywords.count { keyword -> containsWord(text, keyword) }
    }

    private fun evaluateDoorDash(text: String, preview: String): OfferResult {
        val lines = nonEmptyLines(text)
        val payout = extractMainPayout(lines, allowOcrFallback = true)
            ?: return unableToEvaluate(
                RideshareApp.DOORDASH,
                "Missing DoorDash offer payout.",
                ocrPreview = preview
            )

        val totalMiles = extractPrimaryDistance(lines)
            ?: return unableToEvaluate(
                app = RideshareApp.DOORDASH,
                reason = "Missing DoorDash delivery distance.",
                payout = payout,
                ocrPreview = preview
            )

        if (totalMiles <= 0.0) {
            return unableToEvaluate(
                app = RideshareApp.DOORDASH,
                reason = "Invalid distance (0 mi).",
                payout = payout,
                ocrPreview = preview
            )
        }

        val extractedMinutes = extractPrimaryMinutes(lines)
        val timeWasEstimated = extractedMinutes == null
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

        val dollarsPerMile = roundTwoDecimals(payout / totalMiles)
        val dollarsPerHour = roundTwoDecimals((payout / totalMinutes) * 60.0)

        val failedThresholds = mutableListOf<String>()
        if (dollarsPerMile < DOORDASH_MIN_DOLLARS_PER_MILE) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/mi minimum ($%.2f/mi)",
                DOORDASH_MIN_DOLLARS_PER_MILE,
                dollarsPerMile
            )
        }
        if (dollarsPerHour < DOORDASH_MIN_DOLLARS_PER_HOUR) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/hr minimum ($%.2f/hr)",
                DOORDASH_MIN_DOLLARS_PER_HOUR,
                dollarsPerHour
            )
        }

        val isWorthIt = failedThresholds.isEmpty()
        return OfferResult(
            app = RideshareApp.DOORDASH,
            payout = roundTwoDecimals(payout),
            totalMiles = roundTwoDecimals(totalMiles),
            totalMinutes = roundTwoDecimals(totalMinutes),
            dollarsPerMile = dollarsPerMile,
            dollarsPerHour = dollarsPerHour,
            isWorthIt = isWorthIt,
            status = if (isWorthIt) EvaluationStatus.WORTH_IT else EvaluationStatus.NOT_WORTH_IT,
            failedThresholds = failedThresholds,
            timeWasEstimated = timeWasEstimated,
            offerSignature = buildSignature(RideshareApp.DOORDASH, payout, totalMiles, totalMinutes)
        )
    }

    private fun evaluateUberBlack(text: String, preview: String): OfferResult {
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
        val totalMinutes = tripSegments.pickupMinutes + tripSegments.tripMinutes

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
        if (dollarsPerMile < UBER_MIN_DOLLARS_PER_MILE) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/mi minimum ($%.2f/mi)",
                UBER_MIN_DOLLARS_PER_MILE,
                dollarsPerMile
            )
        }
        if (dollarsPerHour < UBER_MIN_DOLLARS_PER_HOUR) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/hr minimum ($%.2f/hr)",
                UBER_MIN_DOLLARS_PER_HOUR,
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
            offerSignature = buildSignature(RideshareApp.UBER, payout, totalMiles, totalMinutes)
        )
    }

    private fun extractMainPayout(lines: List<String>, allowOcrFallback: Boolean): Double? {
        val primary = mutableListOf<Double>()
        val fallback = mutableListOf<Double>()

        for (line in lines) {
            if (RATE_DOLLAR_CONTEXT.containsMatchIn(line)) continue
            val isSupplementalLine = SUPPLEMENTAL_DOLLAR_CONTEXT.containsMatchIn(line)
            DOLLAR_REGEX.findAll(line).forEach { match ->
                val cleaned = match.groupValues[1].replace(",", "")
                val value = cleaned.toDoubleOrNull()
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
            OCR_S_DOLLAR_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.let {
                if (it >= 2.0) return it
            }
            DOORDASH_CONTEXT_AMOUNT_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.let {
                if (it >= 2.0) return it
            }
        }
        return null
    }

    private fun extractPrimaryDistance(lines: List<String>): Double? {
        for (line in lines) {
            if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue
            val match = DISTANCE_REGEX.find(line) ?: continue
            val value = match.groupValues[1].toDoubleOrNull()
            if (value != null && value > 0.0) return value
        }
        return null
    }

    private fun extractPrimaryMinutes(lines: List<String>): Double? {
        for (line in lines) {
            if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue
            val match = TIME_REGEX.find(line) ?: continue
            val value = match.groupValues[1].toDoubleOrNull()
            if (value != null && value > 0.0) return value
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

        val pairedLines = mutableListOf<Pair<Double, Double>>()

        for (line in lines) {
            if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue

            val dist = DISTANCE_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
            val time = TIME_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull()

            if (PICKUP_CONTEXT.containsMatchIn(line)) {
                if (dist != null && pickupMi == null) pickupMi = dist
                if (time != null && pickupMin == null) pickupMin = time
            } else if (TRIP_CONTEXT.containsMatchIn(line)) {
                if (dist != null && tripMi == null) tripMi = dist
                if (time != null && tripMin == null) tripMin = time
            }

            if (dist != null && time != null) {
                pairedLines += time to dist
            }
        }

        if (pickupMi != null && pickupMin != null && tripMi != null && tripMin != null) {
            return UberSegments(pickupMi, pickupMin, tripMi, tripMin)
        }

        if (pairedLines.size >= 2) {
            val (pMin, pMi) = pairedLines[0]
            val (tMin, tMi) = pairedLines[1]
            return UberSegments(
                pickupMiles = pickupMi ?: pMi,
                pickupMinutes = pickupMin ?: pMin,
                tripMiles = tripMi ?: tMi,
                tripMinutes = tripMin ?: tMin
            )
        }

        return null
    }

    private fun normalizeOcrText(raw: String): String {
        return raw
            .replace("\r\n", "\n")
            .replace('\u00A0', ' ')
            .replace(Regex("""\$\s+"""), "$")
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
        minutes: Double
    ): String = String.format(Locale.US, "%s|%.2f|%.2f|%.1f", app.name, payout, miles, minutes)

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
}package com.offerevaluator.app.evaluator

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

class OfferEvaluator {

    companion object {
        // DoorDash thresholds
        const val DOORDASH_MIN_DOLLARS_PER_MILE = 1.50
        const val DOORDASH_MIN_DOLLARS_PER_HOUR = 22.00
        const val DOORDASH_EST_MINUTES_PER_MILE = 3.0

        // Uber Black thresholds
        const val UBER_MIN_DOLLARS_PER_MILE = 2.50
        const val UBER_MIN_DOLLARS_PER_HOUR = 45.00

        // DoorDash-exclusive / strong signals (shared "Accept" is NOT treated as DoorDash-exclusive)
        private val DOORDASH_SPECIFIC_INDICATORS = listOf(
            "DoorDash",
            "Dasher",
            "Dash",
            "Decline",
            "Guaranteed",
            "Items",
            "Item"
        )

        private val UBER_BRAND_INDICATORS = listOf(
            "Uber",
            "Black",
            "UberBlack"
        )

        // Uber's distinctive segment format: "6 min (2.1 mi)"
        private val UBER_MIN_MI_PAIR_REGEX = Regex(
            """\d+(?:\.\d+)?\s*mins?\s*\(\s*\d+(?:\.\d+)?\s*mi(?:les?)?\s*\)""",
            RegexOption.IGNORE_CASE
        )

        // Matches $X.XX, $X, $ 14.50, or $1,200.50
        private val DOLLAR_REGEX = Regex("""\$\s*(\d[\d,]*(?:\.\d{1,2})?)""")

        // Fallback if ML Kit misreads DoorDash's bold "$" as "S" (e.g. S12.50)
        private val OCR_S_DOLLAR_REGEX = Regex("""(?:^|\s)[S$]\s*(\d+(?:\.\d{2}))\b""")

        // Fallback for DoorDash "12.50 Guaranteed" / "12.50 incl. tips" if $ was dropped
        private val DOORDASH_CONTEXT_AMOUNT_REGEX = Regex(
            """\b(\d+\.\d{2})\s*(?:guaranteed|incl|incI|total)""",
            RegexOption.IGNORE_CASE
        )

        // Matches X.X mi, X mi, X.X miles
        private val DISTANCE_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(?:mi|miles?)\b""", RegexOption.IGNORE_CASE)

        // Matches X min, X mins, X minutes
        private val TIME_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(?:mins?|minutes?)\b""", RegexOption.IGNORE_CASE)

        // Only treat explicit add-ons or per-unit rates as supplemental (never exclude "incl. tips")
        private val SUPPLEMENTAL_DOLLAR_CONTEXT = Regex(
            """(\+\s*\$|peak\s*pay|bonus|promo|extra\s*pay|base\s*pay|/mi\b|/hr\b|per\s*mile|surge)""",
            RegexOption.IGNORE_CASE
        )

        private val RATE_DOLLAR_CONTEXT = Regex(
            """(/mi\b|/hr\b|per\s*mile|per\s*hour)""",
            RegexOption.IGNORE_CASE
        )

        private val UNRELATED_METRIC_CONTEXT = Regex(
            """(hot\s*zone|hotspot|wait\s*time|busy|schedule|earning)""",
            RegexOption.IGNORE_CASE
        )

        private val PICKUP_CONTEXT = Regex("""\b(pickup|pick\s*up|away)\b""", RegexOption.IGNORE_CASE)
        private val TRIP_CONTEXT = Regex("""\b(trip|dropoff|drop-off|drop\s*off)\b""", RegexOption.IGNORE_CASE)
    }

    /**
     * Evaluates raw OCR text obtained from Google ML Kit's `Text.text`.
     */
    fun evaluate(rawOcrText: String?): OfferResult {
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
                reason = "No active DoorDash or Uber Black offer detected.",
                ocrPreview = preview
            )
        }

        return when (detectedApp) {
            RideshareApp.DOORDASH -> evaluateDoorDash(normalizedText, preview)
            RideshareApp.UBER -> evaluateUberBlack(normalizedText, preview)
            RideshareApp.UNKNOWN -> unableToEvaluate(RideshareApp.UNKNOWN, "Unknown application.", ocrPreview = preview)
        }
    }

    /**
     * Strictly separates DoorDash from Uber Black so shared words like "Accept",
     * "Pickup", or "Dropoff" never cause Uber rides to be evaluated with DoorDash rules.
     */
    fun detectApplication(text: String): RideshareApp {
        val hasDoorDashBrand = containsWord(text, "DoorDash") || containsWord(text, "Dasher")
        val hasUberBrand = UBER_BRAND_INDICATORS.any { containsWord(text, it) }

        val hasInclTips = Regex("""in[cl]{2}\.?\s*tips?""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasCustomerDropoff = Regex("""customer\s*drop[\s-]*off""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasStops = Regex("""\b\d+\s*stops?\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasDeliverBy = Regex("""\bdeliver\s+by\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasAccept = containsWord(text, "Accept")
        val hasDelivery = containsWord(text, "Delivery") || containsWord(text, "Deliver")

        // Count DoorDash-exclusive cues (does NOT count "Accept" by itself)
        val doorDashSpecificScore = countIndicatorMatches(text, DOORDASH_SPECIFIC_INDICATORS) +
            (if (hasInclTips) 1 else 0) +
            (if (hasCustomerDropoff) 1 else 0) +
            (if (hasStops) 1 else 0) +
            (if (hasDeliverBy) 1 else 0)

        val uberPairCount = UBER_MIN_MI_PAIR_REGEX.findAll(text).count()
        val hasUberExclusive = containsWord(text, "Exclusive") ||
            Regex("""\btrip\s+radar\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val hasAway = containsWord(text, "away")
        val hasTrip = containsWord(text, "Trip")
        val hasPickup = containsWord(text, "Pickup")
        val hasDropoff = containsWord(text, "Dropoff") ||
            Regex("""\bdrop-off\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)

        val uberScore = countIndicatorMatches(text, UBER_BRAND_INDICATORS) +
            (if (hasTrip) 1 else 0) +
            (if (hasAway) 1 else 0) +
            (if (hasUberExclusive) 1 else 0) +
            (if (uberPairCount >= 2) 2 else if (uberPairCount == 1) 1 else 0) +
            (if (hasPickup) 1 else 0) +
            (if (hasDropoff) 1 else 0)

        // 1. Explicit brand checks
        if (hasUberBrand && !hasDoorDashBrand && doorDashSpecificScore == 0) {
            return RideshareApp.UBER
        }
        if (hasDoorDashBrand && !hasUberBrand) {
            return RideshareApp.DOORDASH
        }

        // 2. Uber layout detected even if "Black" badge text was missed by OCR
        //    (e.g., two "X min (Y mi)" segments, or "Trip" + "away" / "Exclusive")
        if (doorDashSpecificScore == 0 && (uberPairCount >= 2 || (hasTrip && hasAway) || (hasUberExclusive && uberScore >= 2))) {
            return RideshareApp.UBER
        }

        // 3. DoorDash layout detected via DoorDash-specific cues (NOT "Accept" alone)
        val totalDoorDashScore = doorDashSpecificScore +
            (if (hasAccept) 1 else 0) +
            (if (hasDelivery) 1 else 0)

        if (!hasUberBrand && uberPairCount < 2 && doorDashSpecificScore >= 1 && totalDoorDashScore >= 2) {
            return RideshareApp.DOORDASH
        }

        // Fallback for minimal DoorDash OCR (e.g., 1 DoorDash-specific cue + payout + distance)
        if (!hasUberBrand && uberPairCount == 0 && doorDashSpecificScore >= 1) {
            val lines = nonEmptyLines(text)
            val hasPayout = extractMainPayout(lines, allowOcrFallback = true) != null
            val hasDist = extractPrimaryDistance(lines) != null
            if (hasPayout && hasDist) {
                return RideshareApp.DOORDASH
            }
        }

        // 4. Tie-breaker if both sets of keywords somehow appear
        return when {
            uberScore >= 2 && hasUberBrand && uberScore > totalDoorDashScore -> RideshareApp.UBER
            totalDoorDashScore >= 2 && doorDashSpecificScore >= 1 && totalDoorDashScore > uberScore -> RideshareApp.DOORDASH
            else -> RideshareApp.UNKNOWN
        }
    }

    private fun containsWord(text: String, word: String): Boolean =
        Regex("""\b${Regex.escape(word)}\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)

    private fun countIndicatorMatches(text: String, keywords: List<String>): Int {
        return keywords.count { keyword -> containsWord(text, keyword) }
    }

    private fun evaluateDoorDash(text: String, preview: String): OfferResult {
        val lines = nonEmptyLines(text)
        val payout = extractMainPayout(lines, allowOcrFallback = true)
            ?: return unableToEvaluate(
                RideshareApp.DOORDASH,
                "Missing DoorDash offer payout.",
                ocrPreview = preview
            )

        val totalMiles = extractPrimaryDistance(lines)
            ?: return unableToEvaluate(
                app = RideshareApp.DOORDASH,
                reason = "Missing DoorDash delivery distance.",
                payout = payout,
                ocrPreview = preview
            )

        if (totalMiles <= 0.0) {
            return unableToEvaluate(
                app = RideshareApp.DOORDASH,
                reason = "Invalid distance (0 mi).",
                payout = payout,
                ocrPreview = preview
            )
        }

        val extractedMinutes = extractPrimaryMinutes(lines)
        val timeWasEstimated = extractedMinutes == null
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

        val dollarsPerMile = roundTwoDecimals(payout / totalMiles)
        val dollarsPerHour = roundTwoDecimals((payout / totalMinutes) * 60.0)

        val failedThresholds = mutableListOf<String>()
        if (dollarsPerMile < DOORDASH_MIN_DOLLARS_PER_MILE) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/mi minimum ($%.2f/mi)",
                DOORDASH_MIN_DOLLARS_PER_MILE,
                dollarsPerMile
            )
        }
        if (dollarsPerHour < DOORDASH_MIN_DOLLARS_PER_HOUR) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/hr minimum ($%.2f/hr)",
                DOORDASH_MIN_DOLLARS_PER_HOUR,
                dollarsPerHour
            )
        }

        val isWorthIt = failedThresholds.isEmpty()
        return OfferResult(
            app = RideshareApp.DOORDASH,
            payout = roundTwoDecimals(payout),
            totalMiles = roundTwoDecimals(totalMiles),
            totalMinutes = roundTwoDecimals(totalMinutes),
            dollarsPerMile = dollarsPerMile,
            dollarsPerHour = dollarsPerHour,
            isWorthIt = isWorthIt,
            status = if (isWorthIt) EvaluationStatus.WORTH_IT else EvaluationStatus.NOT_WORTH_IT,
            failedThresholds = failedThresholds,
            timeWasEstimated = timeWasEstimated,
            offerSignature = buildSignature(RideshareApp.DOORDASH, payout, totalMiles, totalMinutes)
        )
    }

    private fun evaluateUberBlack(text: String, preview: String): OfferResult {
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
        val totalMinutes = tripSegments.pickupMinutes + tripSegments.tripMinutes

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
        if (dollarsPerMile < UBER_MIN_DOLLARS_PER_MILE) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/mi minimum ($%.2f/mi)",
                UBER_MIN_DOLLARS_PER_MILE,
                dollarsPerMile
            )
        }
        if (dollarsPerHour < UBER_MIN_DOLLARS_PER_HOUR) {
            failedThresholds += String.format(
                Locale.US,
                "Below $%.2f/hr minimum ($%.2f/hr)",
                UBER_MIN_DOLLARS_PER_HOUR,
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
            offerSignature = buildSignature(RideshareApp.UBER, payout, totalMiles, totalMinutes)
        )
    }

    private fun extractMainPayout(lines: List<String>, allowOcrFallback: Boolean): Double? {
        val primary = mutableListOf<Double>()
        val fallback = mutableListOf<Double>()

        for (line in lines) {
            if (RATE_DOLLAR_CONTEXT.containsMatchIn(line)) continue
            val isSupplementalLine = SUPPLEMENTAL_DOLLAR_CONTEXT.containsMatchIn(line)
            DOLLAR_REGEX.findAll(line).forEach { match ->
                val cleaned = match.groupValues[1].replace(",", "")
                val value = cleaned.toDoubleOrNull()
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
            OCR_S_DOLLAR_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.let {
                if (it >= 2.0) return it
            }
            DOORDASH_CONTEXT_AMOUNT_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.let {
                if (it >= 2.0) return it
            }
        }
        return null
    }

    private fun extractPrimaryDistance(lines: List<String>): Double? {
        for (line in lines) {
            if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue
            val match = DISTANCE_REGEX.find(line) ?: continue
            val value = match.groupValues[1].toDoubleOrNull()
            if (value != null && value > 0.0) return value
        }
        return null
    }

    private fun extractPrimaryMinutes(lines: List<String>): Double? {
        for (line in lines) {
            if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue
            val match = TIME_REGEX.find(line) ?: continue
            val value = match.groupValues[1].toDoubleOrNull()
            if (value != null && value > 0.0) return value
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

        val pairedLines = mutableListOf<Pair<Double, Double>>()

        for (line in lines) {
            if (UNRELATED_METRIC_CONTEXT.containsMatchIn(line)) continue

            val dist = DISTANCE_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
            val time = TIME_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull()

            if (PICKUP_CONTEXT.containsMatchIn(line)) {
                if (dist != null && pickupMi == null) pickupMi = dist
                if (time != null && pickupMin == null) pickupMin = time
            } else if (TRIP_CONTEXT.containsMatchIn(line)) {
                if (dist != null && tripMi == null) tripMi = dist
                if (time != null && tripMin == null) tripMin = time
            }

            if (dist != null && time != null) {
                pairedLines += time to dist
            }
        }

        if (pickupMi != null && pickupMin != null && tripMi != null && tripMin != null) {
            return UberSegments(pickupMi, pickupMin, tripMi, tripMin)
        }

        if (pairedLines.size >= 2) {
            val (pMin, pMi) = pairedLines[0]
            val (tMin, tMi) = pairedLines[1]
            return UberSegments(
                pickupMiles = pickupMi ?: pMi,
                pickupMinutes = pickupMin ?: pMin,
                tripMiles = tripMi ?: tMi,
                tripMinutes = tripMin ?: tMin
            )
        }

        return null
    }

    private fun normalizeOcrText(raw: String): String {
        return raw
            .replace("\r\n", "\n")
            .replace('\u00A0', ' ')
            .replace(Regex("""\$\s+"""), "$")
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
        minutes: Double
    ): String = String.format(Locale.US, "%s|%.2f|%.2f|%.1f", app.name, payout, miles, minutes)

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
