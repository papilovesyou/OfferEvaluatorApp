package com.offerevaluator.app.destination

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

data class OsmGeocodeMatch(
    val lat: Double,
    val lon: Double,
    val displayName: String,
    val osmClass: String?,
    val osmType: String?,
    val extratags: Map<String, String>
)

data class OsmElementTags(
    val tags: Map<String, String>,
    val lat: Double?,
    val lon: Double?
)

class OsmDestinationClient(private val context: Context) {

    companion object {
        private const val USER_AGENT = "OfferEvaluatorAndroid/1.0 (DoorDashDestinationIntelligence)"
        private const val NOMINATIM_SEARCH_URL = "https://nominatim.openstreetmap.org/search"
        private const val OVERPASS_URL = "https://overpass-api.de/api/interpreter"
        private const val NOMINATIM_MIN_INTERVAL_MS = 1100L
        private const val OVERPASS_MIN_INTERVAL_MS = 1200L
        private const val CACHE_TTL_MS = 12 * 60 * 60 * 1000L // 12 hours
    }

    private data class CacheEntry<T>(val value: T, val timestampMs: Long)

    private val geocodeCache = ConcurrentHashMap<String, CacheEntry<OsmGeocodeMatch?>>()
    private val overpassCache = ConcurrentHashMap<String, CacheEntry<List<OsmElementTags>>>()

    @Volatile
    private var lastNominatimCallMs = 0L

    @Volatile
    private var lastOverpassCallMs = 0L

    fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    @Synchronized
    fun geocodeArea(query: String): OsmGeocodeMatch? {
        val cacheKey = query.lowercase().trim()
        geocodeCache[cacheKey]?.let { cached ->
            if (System.currentTimeMillis() - cached.timestampMs < CACHE_TTL_MS) {
                return cached.value
            }
        }

        if (!isNetworkAvailable()) return null

        val elapsed = System.currentTimeMillis() - lastNominatimCallMs
        if (elapsed < NOMINATIM_MIN_INTERVAL_MS) {
            try {
                Thread.sleep(NOMINATIM_MIN_INTERVAL_MS - elapsed)
            } catch (_: InterruptedException) {
            }
        }
        lastNominatimCallMs = System.currentTimeMillis()

        val encoded = URLEncoder.encode(query, "UTF-8")
        val urlStr = "$NOMINATIM_SEARCH_URL?format=jsonv2&addressdetails=1&extratags=1&limit=3&countrycodes=us&q=$encoded"

        val response = httpGet(urlStr) ?: return null
        val match = parseNominatimResponse(response)
        geocodeCache[cacheKey] = CacheEntry(match, System.currentTimeMillis())
        return match
    }

    @Synchronized
    fun queryNearbyBuildings(lat: Double, lon: Double, radiusMeters: Int = 180): List<OsmElementTags> {
        val cacheKey = String.format(java.util.Locale.US, "%.3f,%.3f,%d", lat, lon, radiusMeters)
        overpassCache[cacheKey]?.let { cached ->
            if (System.currentTimeMillis() - cached.timestampMs < CACHE_TTL_MS) {
                return cached.value
            }
        }

        if (!isNetworkAvailable()) return emptyList()

        val elapsed = System.currentTimeMillis() - lastOverpassCallMs
        if (elapsed < OVERPASS_MIN_INTERVAL_MS) {
            try {
                Thread.sleep(OVERPASS_MIN_INTERVAL_MS - elapsed)
            } catch (_: InterruptedException) {
            }
        }
        lastOverpassCallMs = System.currentTimeMillis()

        val ql = String.format(
            java.util.Locale.US,
            """
            [out:json][timeout:7];
            (
              way["building"](around:%d,%.6f,%.6f);
              way["tourism"="hotel"](around:%d,%.6f,%.6f);
              node["tourism"="hotel"](around:%d,%.6f,%.6f);
              way["landuse"](around:%d,%.6f,%.6f);
            );
            out tags center 45;
            """.trimIndent(),
            radiusMeters, lat, lon,
            radiusMeters, lat, lon,
            radiusMeters, lat, lon,
            radiusMeters, lat, lon
        )

        val response = httpPostForm(OVERPASS_URL, "data=${URLEncoder.encode(ql, "UTF-8")}")
            ?: return emptyList()

        val elements = parseOverpassResponse(response)
        if (elements.isNotEmpty()) {
            overpassCache[cacheKey] = CacheEntry(elements, System.currentTimeMillis())
        }
        return elements
    }

    private fun parseNominatimResponse(jsonStr: String): OsmGeocodeMatch? {
        return try {
            val arr = JSONArray(jsonStr)
            if (arr.length() == 0) return null
            val obj = arr.getJSONObject(0)
            val lat = obj.optString("lat").toDoubleOrNull() ?: return null
            val lon = obj.optString("lon").toDoubleOrNull() ?: return null
            val extraMap = mutableMapOf<String, String>()
            obj.optJSONObject("extratags")?.let { extras ->
                val keys = extras.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    extraMap[k] = extras.optString(k)
                }
            }
            OsmGeocodeMatch(
                lat = lat,
                lon = lon,
                displayName = obj.optString("display_name"),
                osmClass = obj.optString("class").ifBlank { null },
                osmType = obj.optString("type").ifBlank { null },
                extratags = extraMap
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun parseOverpassResponse(jsonStr: String): List<OsmElementTags> {
        return try {
            val root = JSONObject(jsonStr)
            val elements = root.optJSONArray("elements") ?: return emptyList()
            val result = mutableListOf<OsmElementTags>()
            for (i in 0 until elements.length()) {
                val el = elements.optJSONObject(i) ?: continue
                val tagsJson = el.optJSONObject("tags") ?: continue
                val tagMap = mutableMapOf<String, String>()
                val keys = tagsJson.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    tagMap[k] = tagsJson.optString(k)
                }
                val center = el.optJSONObject("center")
                val lat = center?.optDouble("lat") ?: if (el.has("lat")) el.optDouble("lat") else null
                val lon = center?.optDouble("lon") ?: if (el.has("lon")) el.optDouble("lon") else null
                result += OsmElementTags(tagMap, lat, lon)
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun httpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 7000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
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

    private fun httpPostForm(urlStr: String, body: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            }
            conn.outputStream.use { os ->
                os.write(body.toByteArray(Charsets.UTF_8))
            }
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
