package com.offerevaluator.app.destination

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.roundToInt

class DestinationIntelligenceEngine(context: Context) {

    private val osmClient = OsmDestinationClient(context.applicationContext)
    private val executor = Executors.newSingleThreadExecutor()
    private val offerCache = ConcurrentHashMap<String, List<DeliveryDestination>>()

    companion object {
        private val HOTEL_LABEL_REGEX = Regex(
            """\b(hotel|inn|suites|marriott|hilton|hyatt|hampton|westin|sheraton|holiday\s*inn|motel|resort|lodge)\b""",
            RegexOption.IGNORE_CASE
        )
        private val APARTMENT_LABEL_REGEX = Regex(
            """\b(apartments?|apts?|condos?|condominiums?|flats|lofts|residences|manor|towers|village\s+at)\b""",
            RegexOption.IGNORE_CASE
        )
        private val COMMERCIAL_LABEL_REGEX = Regex(
            """\b(mall|plaza|center|centre|shopping|office|industrial|hospital|medical|clinic|walmart|target|costco|macys|macy's)\b""",
            RegexOption.IGNORE_CASE
        )
    }

    fun getCached(offerSignature: String): List<DeliveryDestination>? = offerCache[offerSignature]

    fun analyzeAsync(
        offerSignature: String,
        orderCount: Int,
        pins: List<PinCandidate>,
        ocrContext: MapOcrContext,
        onResult: (DestinationIntelligenceState) -> Unit
    ) {
        offerCache[offerSignature]?.let { cached ->
            onResult(
                DestinationIntelligenceState(
                    offerSignature = offerSignature,
                    isLoading = false,
                    destinations = cached
                )
            )
            return
        }

        executor.execute {
            val destinations = try {
                classifyAllDeliveries(orderCount, pins, ocrContext)
            } catch (_: Exception) {
                (1..orderCount).map { idx ->
                    DeliveryDestination(
                        deliveryIndex = idx,
                        classification = PropertyClassification.UNKNOWN,
                        confidence = ConfidenceLevel.LOW,
                        confidenceScore = null,
                        supportingInfo = "Lookup failed; insufficient data"
                    )
                }
            }

            offerCache[offerSignature] = destinations
            onResult(
                DestinationIntelligenceState(
                    offerSignature = offerSignature,
                    isLoading = false,
                    destinations = destinations
                )
            )
        }
    }

    private fun classifyAllDeliveries(
        orderCount: Int,
        pins: List<PinCandidate>,
        ocrContext: MapOcrContext
    ): List<DeliveryDestination> {
        val count = orderCount.coerceIn(1, 4)

        // When 1 delivery is combined with 1 store pin on screen, filter out any pin closest to the store street
        val deliveryPins = selectDeliveryPins(count, pins, ocrContext)

        return (1..count).map { deliveryIdx ->
            val pin = deliveryPins.getOrNull(deliveryIdx - 1)
            classifySingleDelivery(deliveryIdx, pin, ocrContext)
        }
    }

    private fun selectDeliveryPins(
        orderCount: Int,
        pins: List<PinCandidate>,
        ocrContext: MapOcrContext
    ): List<PinCandidate> {
        if (pins.size <= orderCount) return pins
        val storeStreet = ocrContext.storeAddress?.split(",")?.firstOrNull()?.trim()
        if (!storeStreet.isNullOrBlank()) {
            val storeLabel = ocrContext.mapLabels.firstOrNull {
                it.text.contains(storeStreet.take(8), ignoreCase = true)
            }
            if (storeLabel != null) {
                // Drop the pin closest to the store street label
                val storePin = pins.minByOrNull {
                    hypot(it.normX - storeLabel.normX, it.normY - storeLabel.normY)
                }
                val filtered = pins.filter { it != storePin }
                if (filtered.size >= orderCount) {
                    return filtered.take(orderCount)
                }
            }
        }
        return pins.take(orderCount)
    }

    private fun classifySingleDelivery(
        deliveryIndex: Int,
        pin: PinCandidate?,
        ocrContext: MapOcrContext
    ): DeliveryDestination {
        // Find nearest visible map labels relative to this delivery pin
        val nearestLabels = if (pin != null) {
            ocrContext.mapLabels
                .map { label -> label to hypot(label.normX - pin.normX, label.normY - pin.normY) }
                .filter { (_, dist) -> dist <= 0.42f }
                .sortedBy { (_, dist) -> dist }
                .map { (label, _) -> label }
        } else {
            emptyList()
        }

        // Only perform geographic lookups when we have sufficient evidence (a pin + nearby label or anchor)
        if (pin == null || (nearestLabels.isEmpty() && ocrContext.cityStateAnchor == null)) {
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.UNKNOWN,
                confidence = ConfidenceLevel.LOW,
                confidenceScore = null,
                supportingInfo = "Insufficient map labels near delivery pin"
            )
        }

        // Check immediate strong map label clues next to the pin
        val labelHint = detectLabelHint(nearestLabels.take(2))

        // Build geographically scoped Nominatim query from pin's nearest label + city/state anchor
        val primaryLabel = nearestLabels.firstOrNull { it.isRoadLabel } ?: nearestLabels.firstOrNull()
        val query = buildScopedQuery(primaryLabel?.text, ocrContext.cityStateAnchor)

        if (query.isNullOrBlank()) {
            return labelHint ?: DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.UNKNOWN,
                confidence = ConfidenceLevel.LOW,
                confidenceScore = null,
                supportingInfo = "Insufficient geographic anchor for lookup"
            )
        }

        val geocodeMatch = osmClient.geocodeArea(query)
        if (geocodeMatch == null) {
            return labelHint ?: DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.UNKNOWN,
                confidence = ConfidenceLevel.LOW,
                confidenceScore = null,
                supportingInfo = "Location lookup unavailable for ${primaryLabel?.text ?: query}"
            )
        }

        // Check if Nominatim directly identified a specific building/POI (e.g. hotel, apartments)
        val directGeocodeClass = classifySingleTagMap(
            mapOfNotNull(
                "class" to geocodeMatch.osmClass,
                "type" to geocodeMatch.osmType
            ) + geocodeMatch.extratags
        )

        val nearbyElements = osmClient.queryNearbyBuildings(geocodeMatch.lat, geocodeMatch.lon, 180)
        return evaluateOsmConsensus(
            deliveryIndex = deliveryIndex,
            areaLabel = primaryLabel?.text ?: query,
            directGeocodeClass = directGeocodeClass,
            elements = nearbyElements,
            labelHint = labelHint
        )
    }

    private fun detectLabelHint(nearbyLabels: List<MapLabel>): DeliveryDestination? {
        for (label in nearbyLabels) {
            val txt = label.text
            when {
                HOTEL_LABEL_REGEX.containsMatchIn(txt) -> return DeliveryDestination(
                    deliveryIndex = 1,
                    classification = PropertyClassification.HOTEL,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 72,
                    supportingInfo = "Map label near pin: $txt"
                )
                APARTMENT_LABEL_REGEX.containsMatchIn(txt) -> return DeliveryDestination(
                    deliveryIndex = 1,
                    classification = PropertyClassification.APARTMENT,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 70,
                    supportingInfo = "Map label near pin: $txt"
                )
                COMMERCIAL_LABEL_REGEX.containsMatchIn(txt) -> return DeliveryDestination(
                    deliveryIndex = 1,
                    classification = PropertyClassification.COMMERCIAL,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 68,
                    supportingInfo = "Map label near pin: $txt"
                )
            }
        }
        return null
    }

    private fun evaluateOsmConsensus(
        deliveryIndex: Int,
        areaLabel: String,
        directGeocodeClass: PropertyClassification,
        elements: List<OsmElementTags>,
        labelHint: DeliveryDestination?
    ): DeliveryDestination {
        var houseCount = 0
        var apartmentCount = 0
        var hotelCount = 0
        var commercialCount = 0
        var otherCount = 0
        var genericResidentialCount = 0

        for (el in elements) {
            val tags = el.tags
            val building = tags["building"]?.lowercase()
            val tourism = tags["tourism"]?.lowercase()
            val shop = tags["shop"]
            val amenity = tags["amenity"]?.lowercase()
            val levels = tags["building:levels"]?.toIntOrNull()
            val flats = tags["building:flats"]?.toIntOrNull()

            when {
                tourism == "hotel" || tourism == "motel" || building == "hotel" -> hotelCount++
                building == "apartments" || building == "condominium" || building == "dormitory" -> apartmentCount++
                building == "house" || building == "detached" || building == "semidetached_house" ||
                    building == "bungalow" || building == "terrace" -> houseCount++
                building == "commercial" || building == "office" || building == "retail" ||
                    building == "warehouse" || building == "industrial" || !shop.isNullOrBlank() -> commercialCount++
                building == "residential" -> {
                    // Explicit Section 4 rule: building=residential requires additional evidence
                    when {
                        (flats != null && flats >= 3) || (levels != null && levels >= 3) ||
                            tags.containsKey("addr:flats") -> apartmentCount++
                        else -> genericResidentialCount++
                    }
                }
                building == "school" || building == "hospital" || building == "church" ||
                    amenity in setOf("school", "university", "hospital", "place_of_worship") -> otherCount++
            }
        }

        // Exact direct hotel/apartment/commercial match reinforced by OSM surroundings
        if (directGeocodeClass == PropertyClassification.HOTEL && (hotelCount >= 1 || labelHint?.classification == PropertyClassification.HOTEL)) {
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.HOTEL,
                confidence = ConfidenceLevel.HIGH,
                confidenceScore = 90,
                supportingInfo = "OSM hotel match near $areaLabel",
                usedOpenStreetMap = true
            )
        }

        val totalSpecific = houseCount + apartmentCount + hotelCount + commercialCount + otherCount
        if (totalSpecific == 0) {
            // Only generic building=residential / building=yes found -> use labelHint if medium, else UNKNOWN
            if (labelHint != null) {
                return labelHint.copy(deliveryIndex = deliveryIndex, usedOpenStreetMap = true)
            }
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.UNKNOWN,
                confidence = ConfidenceLevel.LOW,
                confidenceScore = null,
                supportingInfo = if (genericResidentialCount > 0) {
                    "Generic residential tags near $areaLabel; house vs apt unclear"
                } else {
                    "No detailed building tags in OSM near $areaLabel"
                },
                usedOpenStreetMap = true
            )
        }

        val counts = listOf(
            PropertyClassification.HOUSE to houseCount,
            PropertyClassification.APARTMENT to apartmentCount,
            PropertyClassification.HOTEL to hotelCount,
            PropertyClassification.COMMERCIAL to commercialCount,
            PropertyClassification.OTHER to otherCount
        ).sortedByDescending { it.second }

        val (topClass, topCount) = counts[0]
        val (_, secondCount) = counts[1]
        val ratio = topCount.toFloat() / totalSpecific.toFloat()

        // Require clear area consensus (not just assuming 1 nearest building in a mixed block)
        return when {
            topCount >= 3 && ratio >= 0.78f && genericResidentialCount <= topCount -> {
                val score = (80 + (ratio * 14)).roundToInt().coerceAtMost(95)
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = topClass,
                    confidence = ConfidenceLevel.HIGH,
                    confidenceScore = score,
                    supportingInfo = "OSM consensus near $areaLabel ($topCount/$totalSpecific buildings)",
                    usedOpenStreetMap = true
                )
            }
            topCount >= 2 && ratio >= 0.60f && topCount > secondCount -> {
                val score = (62 + (ratio * 16)).roundToInt().coerceAtMost(79)
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = topClass,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = score,
                    supportingInfo = "Likely ${topClass.name.lowercase()} area near $areaLabel",
                    usedOpenStreetMap = true
                )
            }
            labelHint != null && labelHint.classification == topClass -> {
                labelHint.copy(
                    deliveryIndex = deliveryIndex,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 72,
                    usedOpenStreetMap = true
                )
            }
            else -> {
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.UNKNOWN,
                    confidence = ConfidenceLevel.LOW,
                    confidenceScore = null,
                    supportingInfo = "Mixed property types near $areaLabel",
                    usedOpenStreetMap = true
                )
            }
        }
    }

    private fun classifySingleTagMap(tags: Map<String, String>): PropertyClassification {
        val type = tags["type"]?.lowercase()
        val cls = tags["class"]?.lowercase()
        val building = tags["building"]?.lowercase()
        val tourism = tags["tourism"]?.lowercase()

        return when {
            tourism == "hotel" || type == "hotel" || building == "hotel" -> PropertyClassification.HOTEL
            building == "apartments" || type == "apartments" -> PropertyClassification.APARTMENT
            building == "house" || building == "detached" -> PropertyClassification.HOUSE
            building == "commercial" || building == "office" || cls == "shop" || cls == "commercial" ->
                PropertyClassification.COMMERCIAL
            else -> PropertyClassification.UNKNOWN
        }
    }

    private fun buildScopedQuery(mapLabel: String?, cityStateAnchor: String?): String? {
        return when {
            !mapLabel.isNullOrBlank() && !cityStateAnchor.isNullOrBlank() -> "$mapLabel, $cityStateAnchor"
            !mapLabel.isNullOrBlank() -> mapLabel
            else -> null
        }
    }

    private fun mapOfNotNull(vararg pairs: Pair<String, String?>): Map<String, String> =
        pairs.mapNotNull { (k, v) -> if (v != null) k to v else null }.toMap()
}
