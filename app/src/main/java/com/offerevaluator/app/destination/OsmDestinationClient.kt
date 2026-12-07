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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.cos

data class OsmGeocodeMatch(
    val lat: Double,
    val lon: Double,
    val displayName: String,
    val osmClass: String?,
    val osmType: String?,
    val houseNumber: String?,
    val road: String?,
    val extratags: Map<String, String>
)

data class OsmElementTags(
    val tags: Map<String, String>,
    val lat: Double?,
    val lon: Double?,
    val approxAreaSqM: Double? = null,
    val maxDimM: Double? = null
)

class OsmDestinationClient(private val context: Context) {

    companion object {
        private const val USER_AGENT = "OfferEvaluatorAndroid/1.0 (DoorDashDestinationIntelligence)"
        private const val NOMINATIM_SEARCH_URL = "https://nominatim.openstreetmap.org/search"
        private const val OVERPASS_URL = "https://overpass-api.de/api/interpreter"
        private const val NOMINATIM_MIN_INTERVAL_MS = 1100L
        private const val OVERPASS_MIN_INTERVAL_MS = 1200L
        private const val CACHE_TTL_MS = 12 * 60 * 60 * 1000L
    }

    private data class CacheEntry<T>(val value: T, val timestampMs: Long)

    private val geocodeCache = ConcurrentHashMap<String, CacheEntry<List<OsmGeocodeMatch>>>()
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

    fun geocodeArea(query: String): OsmGeocodeMatch? =
        geocodeCandidates(query, anchorLat = null, anchorLon = null, bounded = false).firstOrNull()

    @Synchronized
    fun geocodeCandidates(
        query: String,
        anchorLat: Double?,
        anchorLon: Double?,
        bounded: Boolean = true
    ): List<OsmGeocodeMatch> {
        val cacheKey = String.format(
            Locale.US,
            "%s|%.2f|%.2f|%s",
            query.lowercase().trim(),
            anchorLat ?: 0.0,
            anchorLon ?: 0.0,
            bounded
        )
        geocodeCache[cacheKey]?.let { cached ->
            if (System.currentTimeMillis() - cached.timestampMs < CACHE_TTL_MS) {
                return cached.value
            }
        }

        if (!isNetworkAvailable()) return emptyList()

        val elapsed = System.currentTimeMillis() - lastNominatimCallMs
        if (elapsed < NOMINATIM_MIN_INTERVAL_MS) {
            try {
                Thread.sleep(NOMINATIM_MIN_INTERVAL_MS - elapsed)
            } catch (_: InterruptedException) {
            }
        }
        lastNominatimCallMs = System.currentTimeMillis()

        val viewboxParam = if (anchorLat != null && anchorLon != null) {
            val left = anchorLon - 0.40
            val top = anchorLat + 0.40
            val right = anchorLon + 0.40
            val bottom = anchorLat - 0.40
            val boundFlag = if (bounded) "&bounded=1" else ""
            String.format(Locale.US, "&viewbox=%.5f,%.5f,%.5f,%.5f%s", left, top, right, bottom, boundFlag)
        } else {
            ""
        }

        val encoded = URLEncoder.encode(query, "UTF-8")
        val urlStr = "$NOMINATIM_SEARCH_URL?format=jsonv2&addressdetails=1&extratags=1&limit=5&countrycodes=us$viewboxParam&q=$encoded"

        val response = httpGet(urlStr) ?: return emptyList()
        val matches = parseNominatimResponse(response)
        if (matches.isNotEmpty()) {
            geocodeCache[cacheKey] = CacheEntry(matches, System.currentTimeMillis())
        }
        return matches
    }

    @Synchronized
    fun queryNearbyBuildings(lat: Double, lon: Double, radiusMeters: Int = 160): List<OsmElementTags> {
        val cacheKey = String.format(Locale.US, "%.4f,%.4f,%d", lat, lon, radiusMeters)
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
            Locale.US,
            """
            [out:json][timeout:8];
            (
              way["building"](around:%d,%.6f,%.6f);
              relation["building"](around:%d,%.6f,%.6f);
              node["addr:housenumber"](around:85,%.6f,%.6f);
              way["addr:housenumber"](around:85,%.6f,%.6f);
              node["addr:unit"](around:85,%.6f,%.6f);
              node["shop"](around:75,%.6f,%.6f);
              way["shop"](around:75,%.6f,%.6f);
              node["amenity"](around:75,%.6f,%.6f);
              way["amenity"](around:75,%.6f,%.6f);
              way["tourism"](around:100,%.6f,%.6f);
              node["tourism"](around:100,%.6f,%.6f);
              way["landuse"](around:120,%.6f,%.6f);
              way["highway"](around:60,%.6f,%.6f);
            );
            out bb tags center 70;
            """.trimIndent(),
            radiusMeters, lat, lon,
            radiusMeters, lat, lon,
            lat, lon,
            lat, lon,
            lat, lon,
            lat, lon,
            lat, lon,
            lat, lon,
            lat, lon,
            lat, lon,
            lat, lon,
            lat, lon,
            lat, lon
        )

        val response = httpPostForm(OVERPASS_URL, "data=${URLEncoder.encode(ql, "UTF-8")}")
            ?: return emptyList()

        val elements = parseOverpassResponse(response)
        if (elements.isNotEmpty()) {
            overpassCache[cacheKey] = CacheEntry(elements, System.currentTimeMillis())
        }
        return elements
    }

    private fun parseNominatimResponse(jsonStr: String): List<OsmGeocodeMatch> {
        return try {
            val arr = JSONArray(jsonStr)
            val list = mutableListOf<OsmGeocodeMatch>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val lat = obj.optString("lat").toDoubleOrNull() ?: continue
                val lon = obj.optString("lon").toDoubleOrNull() ?: continue
                val addr = obj.optJSONObject("address")
                val extraMap = mutableMapOf<String, String>()
                obj.optJSONObject("extratags")?.let { extras ->
                    val keys = extras.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        extraMap[k] = extras.optString(k)
                    }
                }
                list += OsmGeocodeMatch(
                    lat = lat,
                    lon = lon,
                    displayName = obj.optString("display_name"),
                    osmClass = obj.optString("class").ifBlank { null },
                    osmType = obj.optString("type").ifBlank { null },
                    houseNumber = addr?.optString("house_number")?.ifBlank { null },
                    road = addr?.optString("road")?.ifBlank { null },
                    extratags = extraMap
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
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

                var approxAreaSqM: Double? = null
                var maxDimM: Double? = null
                el.optJSONObject("bounds")?.let { bb ->
                    val minLat = bb.optDouble("minlat")
                    val maxLat = bb.optDouble("maxlat")
                    val minLon = bb.optDouble("minlon")
                    val maxLon = bb.optDouble("maxlon")
                    if (!minLat.isNaN() && !maxLat.isNaN() && !minLon.isNaN() && !maxLon.isNaN()) {
                        val latMid = (minLat + maxLat) / 2.0
                        val widthM = (maxLon - minLon) * 111_320.0 * cos(Math.toRadians(latMid))
                        val heightM = (maxLat - minLat) * 111_320.0
                        approxAreaSqM = widthM * heightM
                        maxDimM = maxOf(widthM, heightM)
                    }
                }

                result += OsmElementTags(
                    tags = tagMap,
                    lat = lat,
                    lon = lon,
                    approxAreaSqM = approxAreaSqM,
                    maxDimM = maxDimM
                )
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
