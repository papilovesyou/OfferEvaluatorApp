package com.offerevaluator.app.evaluator

import java.util.Locale

enum class RideshareApp(val displayName: String) {
    DOORDASH("DoorDash"),
    UBER("Uber Black"),
    UNKNOWN("Unknown")
}

enum class EvaluationStatus {
    WORTH_IT,
    NOT_WORTH_IT,
    UNABLE_TO_EVALUATE
}

data class OfferResult(
    val app: RideshareApp,
    val payout: Double?,
    val totalMiles: Double?,
    val totalMinutes: Double?,
    val dollarsPerMile: Double?,
    val dollarsPerHour: Double?,
    val isWorthIt: Boolean,
    val status: EvaluationStatus,
    val failedThresholds: List<String> = emptyList(),
    val errorMessage: String? = null,
    val timeWasEstimated: Boolean = false,
    val offerSignature: String? = null,
    val ocrPreview: String? = null,
    val orderCount: Int = 1,
    val requiredMinPayout: Double? = null,
    val exceedsMaxDistance: Boolean = false,
    val distanceWarningMessage: String? = null
) {
    fun formattedPayout(): String = payout?.let { String.format(Locale.US, "$%.2f", it) } ?: "--"
    fun formattedMiles(): String = totalMiles?.let { String.format(Locale.US, "%.2f mi", it) } ?: "--"
    fun formattedMinutes(): String = totalMinutes?.let {
        val rounded = String.format(Locale.US, "%.0f min", it)
        if (timeWasEstimated) "$rounded (est.)" else rounded
    } ?: "--"
    fun formattedDollarsPerMile(): String =
        dollarsPerMile?.let { String.format(Locale.US, "$%.2f/mi", it) } ?: "--"
    fun formattedDollarsPerHour(): String =
        dollarsPerHour?.let { String.format(Locale.US, "$%.2f/hr", it) } ?: "--"
}
