package com.offerevaluator.app.evaluator

import android.content.Context
import java.util.Locale

data class OfferThresholds(
    val doorDashMinPerMile: Double = OfferEvaluator.DOORDASH_MIN_DOLLARS_PER_MILE,
    val doorDashMinPerHour: Double = OfferEvaluator.DOORDASH_MIN_DOLLARS_PER_HOUR,
    val doorDashMinOfferPayout: Double = OfferEvaluator.DOORDASH_MIN_OFFER_PAYOUT,
    val uberMinPerMile: Double = OfferEvaluator.UBER_MIN_DOLLARS_PER_MILE,
    val uberMinPerHour: Double = OfferEvaluator.UBER_MIN_DOLLARS_PER_HOUR,
    val lyftMinPerMile: Double = OfferEvaluator.LYFT_MIN_DOLLARS_PER_MILE,
    val lyftMinPerHour: Double = OfferEvaluator.LYFT_MIN_DOLLARS_PER_HOUR,
    val geminiApiKey: String = "",
    val autoTapPinEnabled: Boolean = false
) {
    fun summaryText(): String = String.format(
        Locale.US,
        "DD: ≥$%.2f • ≥$%.2f/mi • $%.2f/hr\nUber: ≥$%.2f/mi • $%.2f/hr | Lyft: ≥$%.2f/mi • $%.2f/hr",
        doorDashMinOfferPayout,
        doorDashMinPerMile,
        doorDashMinPerHour,
        uberMinPerMile,
        uberMinPerHour,
        lyftMinPerMile,
        lyftMinPerHour
    )
}

object ThresholdStore {
    private const val PREFS_NAME = "offer_thresholds_prefs"
    private const val KEY_DD_MILE = "dd_min_per_mile"
    private const val KEY_DD_HOUR = "dd_min_per_hour"
    private const val KEY_DD_MIN_PAYOUT = "dd_min_offer_payout"
    private const val KEY_UBER_MILE = "uber_min_per_mile"
    private const val KEY_UBER_HOUR = "uber_min_per_hour"
    private const val KEY_LYFT_MILE = "lyft_min_per_mile"
    private const val KEY_LYFT_HOUR = "lyft_min_per_hour"
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    private const val KEY_AUTO_TAP_PIN = "auto_tap_pin_enabled"

    fun load(context: Context): OfferThresholds {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ddMile = prefs.getString(KEY_DD_MILE, null)?.toDoubleOrNull()
            ?: OfferEvaluator.DOORDASH_MIN_DOLLARS_PER_MILE
        val ddHour = prefs.getString(KEY_DD_HOUR, null)?.toDoubleOrNull()
            ?: OfferEvaluator.DOORDASH_MIN_DOLLARS_PER_HOUR
        val ddMinPayout = prefs.getString(KEY_DD_MIN_PAYOUT, null)?.toDoubleOrNull()
            ?: OfferEvaluator.DOORDASH_MIN_OFFER_PAYOUT
        val uberMile = prefs.getString(KEY_UBER_MILE, null)?.toDoubleOrNull()
            ?: OfferEvaluator.UBER_MIN_DOLLARS_PER_MILE
        val uberHour = prefs.getString(KEY_UBER_HOUR, null)?.toDoubleOrNull()
            ?: OfferEvaluator.UBER_MIN_DOLLARS_PER_HOUR
        val lyftMile = prefs.getString(KEY_LYFT_MILE, null)?.toDoubleOrNull()
            ?: OfferEvaluator.LYFT_MIN_DOLLARS_PER_MILE
        val lyftHour = prefs.getString(KEY_LYFT_HOUR, null)?.toDoubleOrNull()
            ?: OfferEvaluator.LYFT_MIN_DOLLARS_PER_HOUR
        val geminiKey = prefs.getString(KEY_GEMINI_API_KEY, "") ?: ""
        val autoTapPin = prefs.getBoolean(KEY_AUTO_TAP_PIN, false)

        return OfferThresholds(
            doorDashMinPerMile = ddMile,
            doorDashMinPerHour = ddHour,
            doorDashMinOfferPayout = ddMinPayout,
            uberMinPerMile = uberMile,
            uberMinPerHour = uberHour,
            lyftMinPerMile = lyftMile,
            lyftMinPerHour = lyftHour,
            geminiApiKey = geminiKey,
            autoTapPinEnabled = autoTapPin
        )
    }

    fun save(context: Context, thresholds: OfferThresholds) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DD_MILE, thresholds.doorDashMinPerMile.toString())
            .putString(KEY_DD_HOUR, thresholds.doorDashMinPerHour.toString())
            .putString(KEY_DD_MIN_PAYOUT, thresholds.doorDashMinOfferPayout.toString())
            .putString(KEY_UBER_MILE, thresholds.uberMinPerMile.toString())
            .putString(KEY_UBER_HOUR, thresholds.uberMinPerHour.toString())
            .putString(KEY_LYFT_MILE, thresholds.lyftMinPerMile.toString())
            .putString(KEY_LYFT_HOUR, thresholds.lyftMinPerHour.toString())
            .putString(KEY_GEMINI_API_KEY, thresholds.geminiApiKey.trim())
            .putBoolean(KEY_AUTO_TAP_PIN, thresholds.autoTapPinEnabled)
            .apply()
    }

    fun reset(context: Context): OfferThresholds {
        val current = load(context)
        val defaults = OfferThresholds(
            geminiApiKey = current.geminiApiKey,
            autoTapPinEnabled = current.autoTapPinEnabled
        )
        save(context, defaults)
        return defaults
    }
}
