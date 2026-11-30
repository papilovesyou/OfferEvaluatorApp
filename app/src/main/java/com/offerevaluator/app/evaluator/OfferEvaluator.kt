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

        private val DOORDASH_INDICATORS = listOf(
            "Dash",
            "Items",
            "Accept",
            "Delivery",
            "DoorDash"
        )

        private val UBER_INDICATORS = listOf(
            "Black",
            "Pickup",
            "Dropoff",
            "Uber",
            "Trip"
        )

        // Matches $X.XX or $X with optional OCR spacing
        private val DOLLAR_REGEX = Regex("""\$\s*(\d+(?:\.\d{1,2})?)""")

        // Matches X.X mi, X mi, X.X miles (case-insensitive)
        private val DISTANCE_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(?:mi|miles?)\b""", RegexOption.IGNORE_CASE)

        // Matches X min, X mins, X minutes (case-insensitive)
        private val TIME_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(?:mins?|minutes?)\b""", RegexOption.IGNORE_CASE)

        // Supplemental dollar lines to avoid picking promos/tips/rate snippets as main payout
        private val SUPPLEMENTAL_DOLLAR_CONTEXT = Regex(
            """(peak\s*pay|bonus|promo|incl\.?\s*tip|tip\b|extra|base\s*pay|/mi|/hr|per\s*mile|surge)""",
            RegexOption.IGNORE_CASE
        )

        // Unrelated distance/time context (e.g., store radius or wait alerts)
        private val UNRELATED_METRIC_CONTEXT = Regex(
            """(hot\s*zone|hotspot|wait\s*time|busy|schedule|earning)""",
            RegexOption.IGNORE_CASE
        )

        private val PICKUP_CONTEXT = Regex("""\b(pickup|pick\s*up|away)\b""", RegexOption.IGNORE_CASE)
        private val TRIP_CONTEXT = Regex("""\b(trip|dropoff|drop\s*off)\b""", RegexOption.IGNORE_CASE)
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
        val detectedApp = detectApplication(normalizedText)

        if (detectedApp == RideshareApp.UNKNOWN) {
            return unableToEvaluate(
                app = RideshareApp.UNKNOWN,
                reason = "Could not confidently identify DoorDash or Uber Black."
            )
        }

        return when (detectedApp) {
            RideshareApp.DOORDASH -> evaluateDoorDash(normalizedText)
            RideshareApp.UBER -> evaluateUberBlack(normalizedText)
            RideshareApp.UNKNOWN -> unableToEvaluate(RideshareApp.UNKNOWN, "Unknown application.")
        }
    }

    /**
     * Detects which application generated the screenshot using case-insensitive
     * word-boundary matching. Requires at least 2 distinct indicator matches
     * and a strict lead over the competing app to avoid false positives.
     */
    fun detectApplication(text: String): RideshareApp {
        val doorDashScore = countIndicatorMatches(text, DOORDASH_INDICATORS)
        val uberScore = countIndicatorMatches(text, UBER_INDICATORS)

        return when {
            doorDashScore >= 2 && doorDashScore > uberScore -> RideshareApp.DOORDASH
            uberScore >= 2 && uberScore > doorDashScore -> RideshareApp.UBER
            else -> RideshareApp.UNKNOWN
        }
    }

    private fun countIndicatorMatches(text: String, keywords: List<String>): Int {
        return keywords.count { keyword ->
            Regex("""\b${Regex.escape(keyword)}\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(text)
        }
    }

    private fun evaluateDoorDash(text: String): OfferResult {
        val lines = nonEmptyLines(text)
        val payout = extractMainPayout(lines)
            ?: return unableToEvaluate(RideshareApp.DOORDASH, "Missing DoorDash offer payout.")

        val totalMiles = extractPrimaryDistance(lines)
            ?: return unableToEvaluate(
                app = RideshareApp.DOORDASH,
                reason = "Missing DoorDash delivery distance.",
                payout = payout
            )

        if (totalMiles <= 0.0) {
            return unableToEvaluate(
                app = RideshareApp.DOORDASH,
                reason = "Invalid distance (0 mi).",
                payout = payout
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
                totalMiles = totalMiles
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

    private fun evaluateUberBlack(text: String): OfferResult {
        val lines = nonEmptyLines(text)
        val payout = extractMainPayout(lines)
            ?: return unableToEvaluate(RideshareApp.UBER, "Missing Uber Black offer payout.")

        val tripSegments = extractUberPickupAndTrip(lines)
            ?: return unableToEvaluate(
                app = RideshareApp.UBER,
                reason = "Incomplete Uber Black pickup/trip distance or time.",
                payout = payout
            )

        val totalMiles = tripSegments.pickupMiles + tripSegments.tripMiles
        val totalMinutes = tripSegments.pickupMinutes + tripSegments.tripMinutes

        if (totalMiles <= 0.0 || totalMinutes <= 0.0) {
            return unableToEvaluate(
                app = RideshareApp.UBER,
                reason = "Invalid total Uber Black distance or time.",
                payout = payout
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

    /**
     * Selects the primary offer payout while ignoring supplemental values such as
     * Peak Pay, bonuses, tips, or per-mile rates.
     */
    private fun extractMainPayout(lines: List<String>): Double? {
        val candidates = mutableListOf<Pair<Double, Boolean>>()
        for (line in lines) {
            val isSupplementalLine = SUPPLEMENTAL_DOLLAR_CONTEXT.containsMatchIn(line)
            DOLLAR_REGEX.findAll(line).forEach { match ->
                val value = match.groupValues[1].toDoubleOrNull()
                if (value != null && value > 0.0) {
                    candidates += value to isSupplementalLine
                }
            }
        }
        // Prefer primary (non-supplemental) dollar amounts; choose the largest plausible offer payout
        val primary = candidates.filter { !it.second }.map { it.first }
        if (primary.isNotEmpty()) {
            return primary.maxOrNull()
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

    /**
     * Extracts pickup and trip segments for Uber Black.
     * Priority 1: Lines explicitly labeled with Pickup/Away and Trip/Dropoff.
     * Priority 2: Ordered pairs where line contains both X min and Y mi (first = pickup, second = trip).
     */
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

        // Fallback if labels were separated from the time/distance lines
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
        totalMiles: Double? = null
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
            errorMessage = reason
        )
    }
}

/**
 * Prevents duplicate banner updates or repeated processing when OCR scans the same
 * active offer screen multiple times per second.
 */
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
