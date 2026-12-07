package com.offerevaluator.app.destination

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.cos

data class OsmGeocodeMatch(
    val lat: Double,
    val lon: Double,
    val displayName: String,
    val osmClass: String?,
    val osmType: String?,
    val houseNumber: String?,
    val road: String?,
    val approxAreaSqM: Double? = null,
    val extratags: Map<String, String> = emptyMap()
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
        private const val USER_AGENT = "OfferEvaluatorAndroid/1.0"
        private const val PHOTON_URL = "https://photon.komoot.io/api"
        private const val OVERPASS_PRIMARY = "https://overpass-api.de/api/interpreter"
        private const val OVERPASS_MIRROR = "https://overpass.kumi.systems/api/interpreter"
        private const val CACHE_TTL_MS = 12 * 60 * 60 * 1000L
    }

    private data class CacheEntry<T>(val value: T, val timestampMs: Long)

    private val anchorCache = ConcurrentHashMap<String, CacheEntry<Pair<Double, Double>>>()
    private val geocodeCache = ConcurrentHashMap<String, CacheEntry<List<OsmGeocodeMatch>>>()
    private val overpassCache = ConcurrentHashMap<String, CacheEntry<List<OsmElementTags>>>()

    fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Fast regional anchor via Android's built-in Google Geocoder (~150-300ms).
     */
    fun geocodeAreaPoint(query: String): Pair<Double, Double>? {
        val key = query.lowercase().trim()
        anchorCache[key]?.let { cached ->
            if (System.currentTimeMillis() - cached.timestampMs < CACHE_TTL_MS) {
                return cached.value
            }
        }
        if (!isNetworkAvailable()) return null

        val androidMatches = androidGeocode(query, anchorLat = null, anchorLon = null, maxResults = 1)
        val first = androidMatches.firstOrNull()
        if (first != null) {
            val pt = first.lat to first.lon
            anchorCache[key] = CacheEntry(pt, System.currentTimeMillis())
            return pt
        }
        return null
    }

    /**
     * Uses Android's Google Geocoder first for exact US rooftop coordinates & standardized
     * City/State/ZIP, then queries Photon (~200ms) for OSM building/POI tags.
     */
    fun geocodeAddressFast(
        streetQuery: String,
        anchorLat: Double?,
        anchorLon: Double?
    ): List<OsmGeocodeMatch> {
        val cacheKey = String.format(
            Locale.US,
            "%s|%.2f|%.2f",
            streetQuery.lowercase().trim(),
            anchorLat ?: 0.0,
            anchorLon ?: 0.0
        )
        geocodeCache[cacheKey]?.let { cached ->
            if (System.currentTimeMillis() - cached.timestampMs < CACHE_TTL_MS) {
                return cached.value
            }
        }
        if (!isNetworkAvailable()) return emptyList()

        // 1. Android native Google Geocoder gives accurate rooftop coordinates & full city/state/ZIP
        val googleResults = androidGeocode(streetQuery, anchorLat, anchorLon, maxResults = 3)
        val bestGoogle = googleResults.firstOrNull()

        // 2. Query Photon with exact standardized address + coordinate bias for OSM tags
        val photonQuery = bestGoogle?.displayName ?: streetQuery
        val biasLat = bestGoogle?.lat ?: anchorLat
        val biasLon = bestGoogle?.lon ?: anchorLon
        val photonResults = queryPhoton(photonQuery, biasLat, biasLon)

        val merged = if (photonResults.isNotEmpty()) {
            // Keep Google's rooftop coordinates on top if Photon gave street-level centroid
            if (bestGoogle != null) {
                val topPhoton = photonResults.first()
                listOf(
                    bestGoogle.copy(
                        osmClass = topPhoton.osmClass ?: bestGoogle.osmClass,
                        osmType = topPhoton.osmType ?: bestGoogle.osmType,
                        approxAreaSqM = topPhoton.approxAreaSqM,
                        extratags = topPhoton.extratags
                    )
                ) + photonResults.drop(1)
            } else {
                photonResults
            }
        } else {
            googleResults
        }

        if (merged.isNotEmpty()) {
            geocodeCache[cacheKey] = CacheEntry(merged, System.currentTimeMillis())
        }
        return merged
    }

    private fun androidGeocode(
        query: String,
        anchorLat: Double?,
        anchorLon: Double?,
        maxResults: Int
    ): List<OsmGeocodeMatch> {
        if (!Geocoder.isPresent()) return emptyList()
        val geocoder = Geocoder(context, Locale.US)

        val addresses: List<Address> = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val latch = CountDownLatch(1)
                var resultList: List<Address> = emptyList()
                val listener = object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) {
                        resultList = addresses
                        latch.countDown()
                    }

                    override fun onError(errorMessage: String?) {
                        latch.countDown()
                    }
                }
                if (anchorLat != null && anchorLon != null) {
                    geocoder.getFromLocationName(
                        query,
                        maxResults,
                        (anchorLat - 0.40).coerceAtLeast(-90.0),
                        (anchorLon - 0.40).coerceAtLeast(-180.0),
                        (anchorLat + 0.40).coerceAtMost(90.0),
                        (anchorLon + 0.40).coerceAtMost(180.0),
                        listener
                    )
                } else {
                    geocoder.getFromLocationName(query, maxResults, listener)
                }
                latch.await(2500, TimeUnit.MILLISECONDS)
                resultList
            } else {
                @Suppress("DEPRECATION")
                if (anchorLat != null && anchorLon != null) {
                    geocoder.getFromLocationName(
                        query,
                        maxResults,
                        (anchorLat - 0.40).coerceAtLeast(-90.0),
                        (anchorLon - 0.40).coerceAtLeast(-180.0),
                        (anchorLat + 0.40).coerceAtMost(90.0),
                        (anchorLon + 0.40).coerceAtMost(180.0)
                    ) ?: emptyList()
                } else {
                    geocoder.getFromLocationName(query, maxResults) ?: emptyList()
                }
            }
        } catch (_: Exception) {
            emptyList()
        }

        return addresses.mapNotNull { addr ->
            if (!addr.hasLatitude() || !addr.hasLongitude()) return@mapNotNull null
            val line = (0..addr.maxAddressLineIndex).joinToString(", ") {
                addr.getAddressLine(it) ?: ""
            }.trim()
            val feature = addr.featureName?.takeIf { it != addr.subThoroughfare }
            val extra = mutableMapOf<String, String>()
            if (!feature.isNullOrBlank()) extra["name"] = feature
            OsmGeocodeMatch(
                lat = addr.latitude,
                lon = addr.longitude,
                displayName = line.ifBlank { query },
                osmClass = null,
                osmType = null,
                houseNumber = addr.subThoroughfare,
                road = addr.thoroughfare,
                extratags = extra
            )
        }
    }

    private fun queryPhoton(query: String, biasLat: Double?, biasLon: Double?): List<OsmGeocodeMatch> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val bias = if (biasLat != null && biasLon != null) {
            String.format(Locale.US, "&lat=%.5f&lon=%.5f", biasLat, biasLon)
        } else {
            ""
        }
        val urlStr = "$PHOTON_URL?q=$encoded&limit=6$bias"
        val jsonStr = httpGet(urlStr, timeoutMs = 3500) ?: return emptyList()

        return try {
            val root = JSONObject(jsonStr)
            val features = root.optJSONArray("features") ?: return emptyList()
            val list = mutableListOf<OsmGeocodeMatch>()
            for (i in 0 until features.length()) {
                val feat = features.optJSONObject(i) ?: continue
                val coords = feat.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
                if (coords.length() < 2) continue
                val lon = coords.optDouble(0)
                val lat = coords.optDouble(1)
                val props = feat.optJSONObject("properties") ?: continue

                var areaSqM: Double? = null
                props.optJSONArray("extent")?.let { ext ->
                    if (ext.length() == 4) {
                        val minLon = ext.optDouble(0)
                        val maxLat = ext.optDouble(1)
                        val maxLon = ext.optDouble(2)
                        val minLat = ext.optDouble(3)
                        val w = (maxLon - minLon) * 111_320.0 * cos(Math.toRadians((minLat + maxLat) / 2.0))
                        val h = (maxLat - minLat) * 111_320.0
                        if (w > 0 && h > 0 && w < 500 && h < 500) {
                            areaSqM = w * h
                        }
                    }
                }

                val name = props.optString("name").ifBlank { null }
                val osmKey = props.optString("osm_key").ifBlank { null }
                val osmValue = props.optString("osm_value").ifBlank { null }
                val house = props.optString("housenumber").ifBlank { null }
                val street = props.optString("street").ifBlank { null }
                val city = props.optString("city").ifBlank { null }
                val state = props.optString("state").ifBlank { null }

                val displayParts = listOfNotNull(
                    listOfNotNull(house, street).joinToString(" ").ifBlank { name },
                    city,
                    state
                )

                val extras = mutableMapOf<String, String>()
                if (name != null) extras["name"] = name
                if (osmKey != null && osmValue != null) extras[osmKey] = osmValue

                list += OsmGeocodeMatch(
                    lat = lat,
                    lon = lon,
                    displayName = displayParts.joinToString(", "),
                    osmClass = osmKey,
                    osmType = osmValue,
                    houseNumber = house,
                    road = street,
                    approxAreaSqM = areaSqM,
                    extratags = extras
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Fast Overpass query with automatic mirror fallback if primary server is busy.
     */
    fun queryNearbyBuildings(lat: Double, lon: Double, radiusMeters: Int = 140): List<OsmElementTags> {
        val cacheKey = String.format(Locale.US, "%.4f,%.4f,%d", lat, lon, radiusMeters)
        overpassCache[cacheKey]?.let { cached ->
            if (System.currentTimeMillis() - cached.timestampMs < CACHE_TTL_MS) {
                return cached.value
            }
        }
        if (!isNetworkAvailable()) return emptyList()

        val ql = String.format(
            Locale.US,
            """
            [out:json][timeout:5];
            (
              way["building"](around:%d,%.6f,%.6f);
              node["addr:housenumber"](around:75,%.6f,%.6f);
              node["addr:unit"](around:75,%.6f,%.6f);
              node["shop"](around:65,%.6f,%.6f);
              way["shop"](around:65,%.6f,%.6f);
              node["amenity"](around:65,%.6f,%.6f);
              way["amenity"](around:65,%.6f,%.6f);
              way["tourism"](around:80,%.6f,%.6f);
              node["tourism"](around:80,%.6f,%.6f);
              way["landuse"](around:100,%.6f,%.6f);
              way["highway"](around:55,%.6f,%.6f);
            );
            out bb tags center 65;
            """.trimIndent(),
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
            lat, lon
        )

        val body = "data=${URLEncoder.encode(ql, "UTF-8")}"
        val response = httpPostForm(OVERPASS_PRIMARY, body, timeoutMs = 5500)
            ?: httpPostForm(OVERPASS_MIRROR, body, timeoutMs = 5500)
            ?: return emptyList()

        val elements = parseOverpassResponse(response)
        if (elements.isNotEmpty()) {
            overpassCache[cacheKey] = CacheEntry(elements, System.currentTimeMillis())
        }
        return elements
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

    private fun httpGet(urlStr: String, timeoutMs: Int = 4000): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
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

    private fun httpPostForm(urlStr: String, body: String, timeoutMs: Int = 5500): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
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
