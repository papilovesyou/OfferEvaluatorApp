package com.offerevaluator.app.destination

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

data class AiPropertyClassification(
    val classification: PropertyClassification,
    val confidence: Int,
    val reason: String
)

class GeminiPropertyClient {

    companion object {
        private const val ESRI_TILE_URL =
            "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile"
        private const val GEMINI_BASE_URL =
            "https://generativelanguage.googleapis.com/v1beta/models"
        private val GEMINI_MODELS = listOf(
            "gemini-3.8-flash",
            "gemini-3.6-flash",
            "gemini-3.5-flash-lite"
        )
    }

    /**
     * Fetches a free Esri World Imagery zoom-18 satellite tile centered around (lat, lon)
     * and draws a red marker dot right on the target building rooftop.
     */
    fun fetchMarkedSatelliteJpeg(lat: Double, lon: Double): ByteArray? {
        val zoom = 18
        val n = (1 shl zoom).toDouble()
        val xExact = (lon + 180.0) / 360.0 * n
        val latRad = Math.toRadians(lat)
        val yExact = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / Math.PI) / 2.0 * n

        val xTile = floor(xExact).toInt()
        val yTile = floor(yExact).toInt()
        val px = ((xExact - xTile) * 256.0).toFloat().coerceIn(8f, 248f)
        val py = ((yExact - yTile) * 256.0).toFloat().coerceIn(8f, 248f)

        val tileUrl = "$ESRI_TILE_URL/$zoom/$yTile/$xTile"
        val rawBytes = httpGetBytes(tileUrl) ?: return null
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return rawBytes
        val mutable = if (decoded.isMutable) {
            decoded
        } else {
            decoded.copy(Bitmap.Config.ARGB_8888, true).also { decoded.recycle() }
        }

        val canvas = Canvas(mutable)
        val whiteBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val redDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED
            style = Paint.Style.FILL
        }
        canvas.drawCircle(px, py, 9f, whiteBorder)
        canvas.drawCircle(px, py, 6f, redDot)

        val out = ByteArrayOutputStream()
        mutable.compress(Bitmap.CompressFormat.JPEG, 88, out)
        mutable.recycle()
        return out.toByteArray()
    }

    /**
     * Classifies the delivery address using Gemini Flash with live Google Search grounding
     * plus the marked aerial satellite image (if available).
     */
    fun classifyAddress(
        fullAddress: String,
        satelliteJpeg: ByteArray?,
        geminiApiKey: String
    ): AiPropertyClassification? {
        val key = geminiApiKey.trim()
        if (key.isBlank()) return null

val prompt = """
            Identify the property type for US delivery address: "$fullAddress".
            FIRST check Google Search to see if this address is a hotel/motel/extended-stay (e.g. Marriott, Courtyard, Hilton, Homewood Suites, Holiday Inn, Best Western), an apartment/condo complex, a commercial business/office, or a single-family house. Also inspect the attached aerial photo (red dot marks target roof).
            Classify into EXACTLY ONE category:
            - HOUSE: single-family detached house, duplex, or townhouse
            - APARTMENT: apartment building, apartment complex, multi-unit building, or condo
            - HOTEL: any hotel, motel, inn, or extended-stay lodging (NEVER classify a hotel as COMMERCIAL)
            - COMMERCIAL: office, retail store, shopping plaza, restaurant, or warehouse (non-lodging)
            - OTHER: school, church, hospital, or government building
            - UNKNOWN: cannot determine reliably

            Respond ONLY with valid JSON:
            {"classification":"HOTEL","confidence":94,"reason":"Brief 4-8 word reason"}
        """.trimIndent()

        // Try with Google Search + satellite image first; if 400/unsupported, fall back to Google Search text-only
        val payloads = buildList {
            if (satelliteJpeg != null) {
                add(buildPayload(prompt, satelliteJpeg, useGoogleSearch = true))
            }
            add(buildPayload(prompt, null, useGoogleSearch = true))
            if (satelliteJpeg != null) {
                add(buildPayload(prompt, satelliteJpeg, useGoogleSearch = false))
            }
        }

        for (model in GEMINI_MODELS) {
            for (payload in payloads) {
                val response = postGeminiJson("$GEMINI_BASE_URL/$model:generateContent", key, payload)
                    ?: continue
                parseGeminiResponse(response)?.let { return it }
            }
        }
        return null
    }

    private fun buildPayload(
        prompt: String,
        jpegBytes: ByteArray?,
        useGoogleSearch: Boolean
    ): String {
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (jpegBytes != null) {
            val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", base64)
                )
            )
        }

        return JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            if (useGoogleSearch) {
                put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            } else {
                put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.1)
                        .put("responseMimeType", "application/json")
                )
            }
        }.toString()
    }

    private fun parseGeminiResponse(jsonStr: String): AiPropertyClassification? {
        return try {
            val root = JSONObject(jsonStr)
            val parts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: return null

            val combinedText = buildString {
                for (i in 0 until parts.length()) {
                    parts.optJSONObject(i)?.optString("text")?.let { append(it).append('\n') }
                }
            }.trim()

            val startIdx = combinedText.indexOf('{')
            val endIdx = combinedText.lastIndexOf('}')
            if (startIdx < 0 || endIdx <= startIdx) return null

            val resultObj = JSONObject(combinedText.substring(startIdx, endIdx + 1))
            val rawClass = resultObj.optString("classification").uppercase(Locale.US).trim()
            val classification = runCatching { PropertyClassification.valueOf(rawClass) }
                .getOrDefault(PropertyClassification.UNKNOWN)
            val confidence = resultObj.optInt("confidence", 0).coerceIn(0, 99)
            val reason = resultObj.optString("reason", "Gemini Search + Aerial").take(65)

            AiPropertyClassification(classification, confidence, reason)
        } catch (_: Exception) {
            null
        }
    }

    private fun httpGetBytes(urlStr: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4000
                readTimeout = 4500
                setRequestProperty("User-Agent", "OfferEvaluatorAndroid/1.0")
            }
            if (conn.responseCode in 200..299) {
                val bytes = conn.inputStream.use { it.readBytes() }
                if (bytes.size > 1000) bytes else null
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun postGeminiJson(urlStr: String, apiKey: String, body: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 9000
                setRequestProperty("x-goog-api-key", apiKey)
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode in 200..299) {
                BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
