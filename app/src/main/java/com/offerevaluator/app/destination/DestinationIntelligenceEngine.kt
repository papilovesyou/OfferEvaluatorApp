package com.offerevaluator.app.destination

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

class DestinationIntelligenceEngine(context: Context) {

    private val osmClient = OsmDestinationClient(context.applicationContext)
    private val executor = Executors.newSingleThreadExecutor()
    private val offerCache = ConcurrentHashMap<String, List<DeliveryDestination>>()

    companion object {
        private val APT_ADDRESS_INDICATOR_REGEX = Regex(
            """\b(?:apt|apartment|unit|bldg|building|fl|floor|rm|room|#\s*\d+)\b""",
            RegexOption.IGNORE_CASE
        )
        private val SUITE_INDICATOR_REGEX = Regex(
            """\b(?:ste|suite)\b""",
            RegexOption.IGNORE_CASE
        )
        private val HOTEL_LABEL_REGEX = Regex(
            """\b(hotel|inn|suites|marriott|hilton|hyatt|hampton|westin|sheraton|holiday\s*inn|motel|resort|lodge)\b""",
            RegexOption.IGNORE_CASE
        )
        private val APARTMENT_LABEL_REGEX = Regex(
            """\b(apartments?|apts?|condos?|condominiums?|flats|lofts|residences|manor|towers|garden\s+apartments)\b""",
            RegexOption.IGNORE_CASE
        )
        private val COMMERCIAL_LABEL_REGEX = Regex(
            """\b(mall|plaza|center|centre|shopping|office|industrial|hospital|medical|clinic|walmart|target|costco|macys|macy's)\b""",
            RegexOption.IGNORE_CASE
        )
    }

    fun getCached(evidenceKey: String): List<DeliveryDestination>? = offerCache[evidenceKey]

    fun analyzeAsync(
        offerSignature: String,
        evidenceKey: String,
        orderCount: Int,
        pins: List<PinCandidate>,
        ocrContext: MapOcrContext,
        forceRefresh: Boolean = false,
        onResult: (DestinationIntelligenceState) -> Unit
    ) {
        if (!forceRefresh) {
            offerCache[evidenceKey]?.let { cached ->
                onResult(
                    DestinationIntelligenceState(
                        offerSignature = offerSignature,
                        evidenceKey = evidenceKey,
                        isLoading = false,
                        destinations = cached
                    )
                )
                return
            }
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

            // Never permanently cache UNKNOWN so tapping a pin or retrying refreshes cleanly
            if (destinations.any { it.classification != PropertyClassification.UNKNOWN }) {
                offerCache[evidenceKey] = destinations
            }

            onResult(
                DestinationIntelligenceState(
                    offerSignature = offerSignature,
                    evidenceKey = evidenceKey,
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

        if (ocrContext.tappedAddresses.isNotEmpty()) {
            val anchor = resolveRegionAnchor(ocrContext)
            val tappedResults = ocrContext.tappedAddresses.mapIndexed { idx, tappedAddr ->
                classifyTappedAddress(idx + 1, tappedAddr, anchor, ocrContext)
            }
            if (count == 1) {
                return listOf(tappedResults.first())
            }
            return (1..count).map { deliveryIdx ->
                tappedResults.getOrNull(deliveryIdx - 1) ?: DeliveryDestination(
                    deliveryIndex = deliveryIdx,
                    classification = PropertyClassification.UNKNOWN,
                    confidence = ConfidenceLevel.LOW,
                    confidenceScore = null,
                    supportingInfo = "Tap delivery pin $deliveryIdx on map to inspect address"
                )
            }
        }

        // Before user taps a pin, estimate from visible pin + map labels
        val deliveryPins = selectDeliveryPins(count, pins, ocrContext)
        return (1..count).map { deliveryIdx ->
            val pin = deliveryPins.getOrNull(deliveryIdx - 1)
            classifyFromPinAndLabels(deliveryIdx, pin, ocrContext)
        }
    }

    private fun resolveRegionAnchor(ocrContext: MapOcrContext): Pair<Double, Double>? {
        val anchorQueries = listOfNotNull(
            ocrContext.cityStateAnchor,
            ocrContext.storeAddress,
            ocrContext.mapLabels.firstOrNull { !it.isRoadLabel }?.text
        )
        for (q in anchorQueries) {
            val match = osmClient.geocodeArea(q)
            if (match != null) {
                return match.lat to match.lon
            }
        }
        return null
    }

    private fun classifyTappedAddress(
        deliveryIndex: Int,
        tappedAddress: MapLabel,
        regionAnchor: Pair<Double, Double>?,
        ocrContext: MapOcrContext
    ): DeliveryDestination {
        val fullAddrText = tappedAddress.text

        // Direct unit clue inside the tapped address pill itself (e.g. "3205 Allen St Apt 204")
        if (APT_ADDRESS_INDICATOR_REGEX.containsMatchIn(fullAddrText)) {
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.APARTMENT,
                confidence = ConfidenceLevel.HIGH,
                confidenceScore = 92,
                supportingInfo = "$fullAddrText • Unit/Apt indicator"
            )
        }

        // Strip trailing Apt/Suite for clean street geocoding if present
        val baseStreetQuery = fullAddrText
            .replace(Regex(""",\s*(?:apt|unit|ste|suite|fl|rm|#).*$""", RegexOption.IGNORE_CASE), "")
            .trim()
        val houseNumber = baseStreetQuery.substringBefore(" ").trim()

        // 1) Bounded search within 28 miles of the restaurant's delivery zone
        var matches = if (regionAnchor != null) {
            osmClient.geocodeCandidates(baseStreetQuery, regionAnchor.first, regionAnchor.second, bounded = true)
        } else {
            emptyList()
        }

        // 2) Fallback: pair with nearest visible map locality label (e.g. "Merrifield", "Falls Church")
        if (matches.isEmpty()) {
            val nearbyLocalities = ocrContext.mapLabels
                .filter { !it.isRoadLabel }
                .sortedBy { hypot(it.normX - tappedAddress.normX, it.normY - tappedAddress.normY) }
                .take(2)
            for (loc in nearbyLocalities) {
                matches = osmClient.geocodeCandidates(
                    "$baseStreetQuery, ${loc.text}",
                    regionAnchor?.first,
                    regionAnchor?.second,
                    bounded = regionAnchor != null
                )
                if (matches.isNotEmpty()) break
            }
        }

        // 3) Unbounded retry with region preference if bounded missed
        if (matches.isEmpty() && regionAnchor != null) {
            matches = osmClient.geocodeCandidates(baseStreetQuery, regionAnchor.first, regionAnchor.second, bounded = false)
        }

        val bestMatch = matches.firstOrNull()
        if (bestMatch == null) {
            if (SUITE_INDICATOR_REGEX.containsMatchIn(fullAddrText)) {
                return DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.COMMERCIAL,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 72,
                    supportingInfo = "$fullAddrText • Suite indicator"
                )
            }
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.UNKNOWN,
                confidence = ConfidenceLevel.LOW,
                confidenceScore = null,
                supportingInfo = "Could not locate $baseStreetQuery on OpenStreetMap"
            )
        }

        val nearbyElements = osmClient.queryNearbyBuildings(bestMatch.lat, bestMatch.lon, 160)
        return evaluateExactAddressAndOsm(
            deliveryIndex = deliveryIndex,
            addressText = fullAddrText,
            houseNumber = houseNumber,
            geocodeMatches = matches,
            elements = nearbyElements
        )
    }

    private fun evaluateExactAddressAndOsm(
        deliveryIndex: Int,
        addressText: String,
        houseNumber: String,
        geocodeMatches: List<OsmGeocodeMatch>,
        elements: List<OsmElementTags>
    ): DeliveryDestination {
        val primary = geocodeMatches.first()
        val shortDisplay = primary.displayName.split(",").take(2).joinToString(",").trim()

        // 1. Check multi-unit address nodes matching house number
        val exactAddressElements = elements.filter { el ->
            el.tags["addr:housenumber"]?.equals(houseNumber, ignoreCase = true) == true
        }
        val unitNodesCount = exactAddressElements.count { el ->
            el.tags.containsKey("addr:unit") || el.tags.containsKey("addr:flats")
        }
        if (unitNodesCount >= 2 || (geocodeMatches.size >= 3 && geocodeMatches.count { it.houseNumber == houseNumber } >= 2)) {
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.APARTMENT,
                confidence = ConfidenceLevel.HIGH,
                confidenceScore = 92,
                supportingInfo = "$shortDisplay • Multi-unit ($unitNodesCount units in OSM)",
                usedOpenStreetMap = true
            )
        }

        // Elements within 45 meters of the geocoded coordinate
        val closeElements = elements.filter { el ->
            val dLat = el.lat?.let { (it - primary.lat) * 111_000.0 }
            val dLon = el.lon?.let { (it - primary.lon) * 111_000.0 * cos(Math.toRadians(primary.lat)) }
            dLat != null && dLon != null && hypot(dLat, dLon) <= 45.0
        }

        // 2. Check explicit building / tourism / shop / amenity tags at the address
        val exactOrClose = (exactAddressElements + closeElements).distinct()
        for (el in exactOrClose) {
            val directClass = classifyExactBuildingTags(el.tags)
            if (directClass != PropertyClassification.UNKNOWN) {
                val tagLabel = el.tags["building"] ?: el.tags["tourism"] ?: el.tags["shop"] ?: el.tags["amenity"] ?: "matched"
                return DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = directClass,
                    confidence = ConfidenceLevel.HIGH,
                    confidenceScore = 91,
                    supportingInfo = "$shortDisplay • OSM $tagLabel",
                    usedOpenStreetMap = true
                )
            }
        }

        // 3. Check Nominatim's own classification/extratags
        val nomClass = classifySingleTagMap(
            mapOfNotNull("class" to primary.osmClass, "type" to primary.osmType) + primary.extratags
        )
        if (nomClass != PropertyClassification.UNKNOWN) {
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = nomClass,
                confidence = ConfidenceLevel.HIGH,
                confidenceScore = 88,
                supportingInfo = "$shortDisplay • OpenStreetMap (${primary.osmType ?: primary.osmClass})",
                usedOpenStreetMap = true
            )
        }

        // 4. Physical footprint + surrounding street/landuse/address-cluster analysis
        //    Handles the ~70% of US suburbs where OSM only tags building=yes or building=residential.
        val footprintResult = inferFromBuildingFootprintAndContext(
            deliveryIndex = deliveryIndex,
            shortDisplay = shortDisplay.ifBlank { addressText },
            primary = primary,
            closeElements = closeElements,
            allElements = elements
        )
        if (footprintResult != null) {
            return footprintResult
        }

        // 5. Fallback to broader 160m building tag consensus
        return evaluateOsmConsensus(
            deliveryIndex = deliveryIndex,
            areaLabel = shortDisplay.ifBlank { addressText },
            directGeocodeClass = PropertyClassification.UNKNOWN,
            elements = elements,
            labelHint = null
        )
    }

    private fun inferFromBuildingFootprintAndContext(
        deliveryIndex: Int,
        shortDisplay: String,
        primary: OsmGeocodeMatch,
        closeElements: List<OsmElementTags>,
        allElements: List<OsmElementTags>
    ): DeliveryDestination? {
        val landuseTags = allElements.mapNotNull { it.tags["landuse"]?.lowercase() }
        val highwayTags = allElements.mapNotNull { it.tags["highway"]?.lowercase() }

        val hasCommercialLanduse = landuseTags.any { it == "commercial" || it == "retail" || it == "industrial" }
        val hasResidentialLanduse = landuseTags.any { it == "residential" }
        val isResidentialStreet = highwayTags.any { it == "residential" || it == "living_street" }

        // Check if businesses/shops sit right on or within 55m of the matched coordinate
        val nearbyBusinessCount = allElements.count { el ->
            val isBiz = !el.tags["shop"].isNullOrBlank() ||
                el.tags["amenity"]?.lowercase() in setOf(
                    "restaurant", "fast_food", "cafe", "bank", "pharmacy", "clinic",
                    "doctors", "dentist", "fuel", "car_wash", "marketplace"
                ) ||
                !el.tags["office"].isNullOrBlank()
            if (!isBiz) return@count false
            val dLat = el.lat?.let { (it - primary.lat) * 111_000.0 } ?: return@count false
            val dLon = el.lon?.let { (it - primary.lon) * 111_000.0 * cos(Math.toRadians(primary.lat)) } ?: return@count false
            hypot(dLat, dLon) <= 55.0
        }

        // Count distinct street house numbers clustered within 45m (multi-unit garden apartments often have 3+ numbers per building)
        val distinctCloseHouseNumbers = closeElements
            .mapNotNull { it.tags["addr:housenumber"] }
            .distinct()
            .size

        // Find the building footprint closest to the matched point
        val closeBuildings = closeElements
            .filter { it.tags.containsKey("building") && it.approxAreaSqM != null }
            .sortedBy { el ->
                val dLat = (el.lat!! - primary.lat) * 111_000.0
                val dLon = (el.lon!! - primary.lon) * 111_000.0 * cos(Math.toRadians(primary.lat))
                hypot(dLat, dLon)
            }

        val nearestBuilding = closeBuildings.firstOrNull()
        val area = nearestBuilding?.approxAreaSqM
        val maxDim = nearestBuilding?.maxDimM

        // Check surrounding building footprint sizes within 160m
        val nearbyBuildingAreas = allElements.mapNotNull {
            if (it.tags.containsKey("building")) it.approxAreaSqM else null
        }
        val smallDetachedCount = nearbyBuildingAreas.count { it in 60.0..480.0 }
        val largeMultiUnitCount = nearbyBuildingAreas.count { it >= 750.0 }

        return when {
            nearbyBusinessCount >= 2 || (hasCommercialLanduse && nearbyBusinessCount >= 1) ||
                (hasCommercialLanduse && !hasResidentialLanduse && (area == null || area >= 350.0)) -> {
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.COMMERCIAL,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 75,
                    supportingInfo = "$shortDisplay • Commercial/retail area in OSM",
                    usedOpenStreetMap = true
                )
            }

            // Large multi-unit residential footprint or 3+ house numbers clustered in one spot
            (distinctCloseHouseNumbers >= 3 && !hasCommercialLanduse) ||
                (area != null && area >= 750.0 && !hasCommercialLanduse && (hasResidentialLanduse || isResidentialStreet || largeMultiUnitCount >= 2)) -> {
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.APARTMENT,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 76,
                    supportingInfo = "$shortDisplay • Multi-unit residential footprint (${area?.roundToInt() ?: 0} m²)",
                    usedOpenStreetMap = true
                )
            }

            // Small detached residential building footprint on a residential street/neighborhood
            area != null && area in 60.0..480.0 && (maxDim == null || maxDim < 30.0) &&
                distinctCloseHouseNumbers <= 1 && nearbyBusinessCount == 0 &&
                (isResidentialStreet || hasResidentialLanduse || smallDetachedCount >= 3) -> {
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.HOUSE,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 74,
                    supportingInfo = "$shortDisplay • Detached footprint (${area.roundToInt()} m²) on residential block",
                    usedOpenStreetMap = true
                )
            }

            // Even if the exact building polygon wasn't traced, if street is residential + surrounded by detached houses
            area == null && (isResidentialStreet || hasResidentialLanduse) &&
                smallDetachedCount >= 4 && largeMultiUnitCount == 0 && nearbyBusinessCount == 0 -> {
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.HOUSE,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 68,
                    supportingInfo = "$shortDisplay • Detached residential street in OSM",
                    usedOpenStreetMap = true
                )
            }

            else -> null
        }
    }

    private fun classifyExactBuildingTags(tags: Map<String, String>): PropertyClassification {
        val building = tags["building"]?.lowercase()
        val tourism = tags["tourism"]?.lowercase()
        val shop = tags["shop"]
        val amenity = tags["amenity"]?.lowercase()
        val office = tags["office"]
        val name = tags["name"] ?: ""
        val flats = tags["building:flats"]?.toIntOrNull()
        val levels = tags["building:levels"]?.toIntOrNull()
        val residential = tags["residential"]?.lowercase()

        return when {
            tourism == "hotel" || tourism == "motel" || building == "hotel" ||
                HOTEL_LABEL_REGEX.containsMatchIn(name) -> PropertyClassification.HOTEL
            building == "apartments" || building == "condominium" || building == "dormitory" ||
                residential == "apartments" || (flats != null && flats >= 2) ||
                (building == "residential" && levels != null && levels >= 3) ||
                APARTMENT_LABEL_REGEX.containsMatchIn(name) -> PropertyClassification.APARTMENT
            building == "house" || building == "detached" || building == "semidetached_house" ||
                building == "bungalow" || building == "terrace" -> PropertyClassification.HOUSE
            building == "commercial" || building == "office" || building == "retail" ||
                building == "warehouse" || building == "industrial" ||
                !shop.isNullOrBlank() || !office.isNullOrBlank() ||
                amenity in setOf("restaurant", "fast_food", "cafe", "bank", "pharmacy", "fuel", "clinic") ||
                COMMERCIAL_LABEL_REGEX.containsMatchIn(name) -> PropertyClassification.COMMERCIAL
            else -> PropertyClassification.UNKNOWN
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

    private fun classifyFromPinAndLabels(
        deliveryIndex: Int,
        pin: PinCandidate?,
        ocrContext: MapOcrContext
    ): DeliveryDestination {
        val nearestLabels = if (pin != null) {
            ocrContext.mapLabels
                .map { label -> label to hypot(label.normX - pin.normX, label.normY - pin.normY) }
                .filter { (_, dist) -> dist <= 0.42f }
                .sortedBy { (_, dist) -> dist }
                .map { (label, _) -> label }
        } else {
            emptyList()
        }

        if (pin == null || (nearestLabels.isEmpty() && ocrContext.cityStateAnchor == null)) {
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.UNKNOWN,
                confidence = ConfidenceLevel.LOW,
                confidenceScore = null,
                supportingInfo = "Tap delivery pin on map to reveal street address"
            )
        }

        val labelHint = detectLabelHint(nearestLabels.take(2))
        val primaryLabel = nearestLabels.firstOrNull { it.isRoadLabel } ?: nearestLabels.firstOrNull()
        val regionAnchor = resolveRegionAnchor(ocrContext)
        val query = primaryLabel?.text ?: return labelHint ?: DeliveryDestination(
            deliveryIndex = deliveryIndex,
            classification = PropertyClassification.UNKNOWN,
            confidence = ConfidenceLevel.LOW,
            confidenceScore = null,
            supportingInfo = "Tap delivery pin on map to reveal street address"
        )

        val matches = osmClient.geocodeCandidates(
            query = query,
            anchorLat = regionAnchor?.first,
            anchorLon = regionAnchor?.second,
            bounded = regionAnchor != null
        )
        val geocodeMatch = matches.firstOrNull() ?: return labelHint ?: DeliveryDestination(
            deliveryIndex = deliveryIndex,
            classification = PropertyClassification.UNKNOWN,
            confidence = ConfidenceLevel.LOW,
            confidenceScore = null,
            supportingInfo = "Tap delivery pin for exact address ($query)"
        )

        val directGeocodeClass = classifySingleTagMap(
            mapOfNotNull("class" to geocodeMatch.osmClass, "type" to geocodeMatch.osmType) + geocodeMatch.extratags
        )
        val nearbyElements = osmClient.queryNearbyBuildings(geocodeMatch.lat, geocodeMatch.lon, 160)
        return evaluateOsmConsensus(
            deliveryIndex = deliveryIndex,
            areaLabel = primaryLabel.text,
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
        var hasLanduseCommercial = false

        for (el in elements) {
            val tags = el.tags
            val building = tags["building"]?.lowercase()
            val tourism = tags["tourism"]?.lowercase()
            val shop = tags["shop"]
            val amenity = tags["amenity"]?.lowercase()
            val landuse = tags["landuse"]?.lowercase()
            val residential = tags["residential"]?.lowercase()
            val levels = tags["building:levels"]?.toIntOrNull()
            val flats = tags["building:flats"]?.toIntOrNull()
            val name = tags["name"] ?: ""

            if (landuse == "commercial" || landuse == "retail") {
                hasLanduseCommercial = true
            }

            when {
                tourism == "hotel" || tourism == "motel" || building == "hotel" ||
                    HOTEL_LABEL_REGEX.containsMatchIn(name) -> hotelCount++
                building == "apartments" || building == "condominium" || building == "dormitory" ||
                    residential == "apartments" || APARTMENT_LABEL_REGEX.containsMatchIn(name) -> apartmentCount++
                building == "house" || building == "detached" || building == "semidetached_house" ||
                    building == "bungalow" || building == "terrace" -> houseCount++
                building == "commercial" || building == "office" || building == "retail" ||
                    building == "warehouse" || building == "industrial" || !shop.isNullOrBlank() -> commercialCount++
                building == "residential" -> {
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
            if (hasLanduseCommercial) {
                return DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.COMMERCIAL,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 68,
                    supportingInfo = "OSM commercial/retail zone at $areaLabel",
                    usedOpenStreetMap = true
                )
            }
            if (labelHint != null) {
                return labelHint.copy(deliveryIndex = deliveryIndex, usedOpenStreetMap = true)
            }
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.UNKNOWN,
                confidence = ConfidenceLevel.LOW,
                confidenceScore = null,
                supportingInfo = if (genericResidentialCount > 0) {
                    "Generic residential tags at $areaLabel; tap pin for exact address"
                } else {
                    "Tap delivery pin on map to inspect exact address"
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

        return when {
            topCount >= 3 && ratio >= 0.78f && genericResidentialCount <= topCount -> {
                val score = (80 + (ratio * 14)).roundToInt().coerceAtMost(95)
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = topClass,
                    confidence = ConfidenceLevel.HIGH,
                    confidenceScore = score,
                    supportingInfo = "$areaLabel • OSM ($topCount/$totalSpecific buildings)",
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
                    supportingInfo = "$areaLabel • Likely ${topClass.name.lowercase()}",
                    usedOpenStreetMap = true
                )
            }
            topCount == 1 && secondCount == 0 && genericResidentialCount == 0 -> {
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = topClass,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 66,
                    supportingInfo = "$areaLabel • OSM ${topClass.name.lowercase()} tag",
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
                    supportingInfo = "Mixed property types at $areaLabel",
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

    private fun mapOfNotNull(vararg pairs: Pair<String, String?>): Map<String, String> =
        pairs.mapNotNull { (k, v) -> if (v != null) k to v else null }.toMap()
}
