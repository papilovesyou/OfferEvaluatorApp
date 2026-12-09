package com.offerevaluator.app.evaluator

import android.content.Context
import java.util.Locale

data class OfferThresholds(
    val doorDashMinPerMile: Double = OfferEvaluator.DOORDASH_MIN_DOLLARS_PER_MILE,
    val doorDashMinPerHour: Double = OfferEvaluator.DOORDASH_MIN_DOLLARS_PER_HOUR,
    val doorDashMinOfferPayout: Double = OfferEvaluator.DOORDASH_MIN_OFFER_PAYOUT,
    val doorDashMaxDistanceEnabled: Boolean = true,
    val doorDashMaxDistanceMiles: Int = OfferEvaluator.DOORDASH_DEFAULT_MAX_DISTANCE_MILES,
    val uberMinPerMile: Double = OfferEvaluator.UBER_MIN_DOLLARS_PER_MILE,
    val uberMinPerHour: Double = OfferEvaluator.UBER_MIN_DOLLARS_PER_HOUR,
    val geminiApiKey: String = ""
) {
    fun summaryText(): String {
        val distText = if (doorDashMaxDistanceEnabled) " • Max $doorDashMaxDistanceMiles mi" else ""
        return String.format(
            Locale.US,
            "DoorDash: ≥ $%.2f/order • ≥ $%.2f/mi, $%.2f/hr%s\nUber Black: ≥ $%.2f/mi, $%.2f/hr",
            doorDashMinOfferPayout,
            doorDashMinPerMile,
            doorDashMinPerHour,
            distText,
            uberMinPerMile,
            uberMinPerHour
        )
    }
}

object ThresholdStore {
    private const val PREFS_NAME = "offer_thresholds_prefs"
    private const val KEY_DD_MILE = "dd_min_per_mile"
    private const val KEY_DD_HOUR = "dd_min_per_hour"
    private const val KEY_DD_MIN_PAYOUT = "dd_min_offer_payout"
    private const val KEY_DD_MAX_DIST_ENABLED = "dd_max_dist_enabled"
    private const val KEY_DD_MAX_DIST_MILES = "dd_max_dist_miles"
    private const val KEY_UBER_MILE = "uber_min_per_mile"
    private const val KEY_UBER_HOUR = "uber_min_per_hour"
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"

    fun load(context: Context): OfferThresholds {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ddMile = prefs.getString(KEY_DD_MILE, null)?.toDoubleOrNull()
            ?: OfferEvaluator.DOORDASH_MIN_DOLLARS_PER_MILE
        val ddHour = prefs.getString(KEY_DD_HOUR, null)?.toDoubleOrNull()
            ?: OfferEvaluator.DOORDASH_MIN_DOLLARS_PER_HOUR
        val ddMinPayout = prefs.getString(KEY_DD_MIN_PAYOUT, null)?.toDoubleOrNull()
            ?: OfferEvaluator.DOORDASH_MIN_OFFER_PAYOUT
        val ddMaxDistEnabled = prefs.getBoolean(KEY_DD_MAX_DIST_ENABLED, true)
        val ddMaxDistMiles = prefs.getInt(
            KEY_DD_MAX_DIST_MILES,
            OfferEvaluator.DOORDASH_DEFAULT_MAX_DISTANCE_MILES
        ).coerceIn(
            OfferEvaluator.DOORDASH_MIN_DISTANCE_LIMIT_MILES,
            OfferEvaluator.DOORDASH_MAX_DISTANCE_LIMIT_MILES
        )
        val uberMile = prefs.getString(KEY_UBER_MILE, null)?.toDoubleOrNull()
            ?: OfferEvaluator.UBER_MIN_DOLLARS_PER_MILE
        val uberHour = prefs.getString(KEY_UBER_HOUR, null)?.toDoubleOrNull()
            ?: OfferEvaluator.UBER_MIN_DOLLARS_PER_HOUR
        val geminiKey = prefs.getString(KEY_GEMINI_API_KEY, "") ?: ""

        return OfferThresholds(
            doorDashMinPerMile = ddMile,
            doorDashMinPerHour = ddHour,
            doorDashMinOfferPayout = ddMinPayout,
            doorDashMaxDistanceEnabled = ddMaxDistEnabled,
            doorDashMaxDistanceMiles = ddMaxDistMiles,
            uberMinPerMile = uberMile,
            uberMinPerHour = uberHour,
            geminiApiKey = geminiKey
        )
    }

    fun save(context: Context, thresholds: OfferThresholds) {
        val clampedMiles = thresholds.doorDashMaxDistanceMiles.coerceIn(
            OfferEvaluator.DOORDASH_MIN_DISTANCE_LIMIT_MILES,
            OfferEvaluator.DOORDASH_MAX_DISTANCE_LIMIT_MILES
        )
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DD_MILE, thresholds.doorDashMinPerMile.toString())
            .putString(KEY_DD_HOUR, thresholds.doorDashMinPerHour.toString())
            .putString(KEY_DD_MIN_PAYOUT, thresholds.doorDashMinOfferPayout.toString())
            .putBoolean(KEY_DD_MAX_DIST_ENABLED, thresholds.doorDashMaxDistanceEnabled)
            .putInt(KEY_DD_MAX_DIST_MILES, clampedMiles)
            .putString(KEY_UBER_MILE, thresholds.uberMinPerMile.toString())
            .putString(KEY_UBER_HOUR, thresholds.uberMinPerHour.toString())
            .putString(KEY_GEMINI_API_KEY, thresholds.geminiApiKey.trim())
            .apply()
    }

    fun reset(context: Context): OfferThresholds {
        val current = load(context)
        val defaults = OfferThresholds(geminiApiKey = current.geminiApiKey)
        save(context, defaults)
        return defaults
    }
}
