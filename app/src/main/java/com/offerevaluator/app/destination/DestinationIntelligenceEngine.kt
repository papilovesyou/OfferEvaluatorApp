package com.offerevaluator.app.destination

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

class DestinationIntelligenceEngine(context: Context) {

    private val osmClient = OsmDestinationClient(context.applicationContext)
    private val geminiClient = GeminiPropertyClient()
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
            """\b(hotel|inn|suites|marriott|courtyard|fairfield|springhill|residence\s*inn|hilton|homewood|home2|embassy|doubletree|hyatt|hampton|westin|sheraton|holiday\s*inn|crowne|motel|resort|lodge|la\s*quinta|best\s*western|extended\s*stay|studio\s*6|wyndham|radisson|days\s*inn|super\s*8)\b""",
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
        geminiApiKey: String = "",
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

        // Fast path (0ms, zero network): wait until user taps a delivery pin on the map
        if (ocrContext.tappedAddresses.isEmpty()) {
            val count = orderCount.coerceIn(1, 4)
            val prompt = (1..count).map { idx ->
                DeliveryDestination(
                    deliveryIndex = idx,
                    classification = PropertyClassification.UNKNOWN,
                    confidence = ConfidenceLevel.LOW,
                    confidenceScore = null,
                    supportingInfo = "Tap delivery pin on map to check House / Apt"
                )
            }
            onResult(
                DestinationIntelligenceState(
                    offerSignature = offerSignature,
                    evidenceKey = evidenceKey,
                    isLoading = false,
                    destinations = prompt
                )
            )
            return
        }

        executor.execute {
            val destinations = try {
                classifyAllTappedDeliveries(orderCount, ocrContext, geminiApiKey)
            } catch (_: Exception) {
                (1..orderCount).map { idx ->
                    DeliveryDestination(
                        deliveryIndex = idx,
                        classification = PropertyClassification.UNKNOWN,
                        confidence = ConfidenceLevel.LOW,
                        confidenceScore = null,
                        supportingInfo = "Lookup failed; check connection"
                    )
                }
            }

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

    private fun classifyAllTappedDeliveries(
        orderCount: Int,
        ocrContext: MapOcrContext,
        geminiApiKey: String
    ): List<DeliveryDestination> {
        val count = orderCount.coerceIn(1, 4)
        val anchor = resolveRegionAnchor(ocrContext)

        val tappedResults = ocrContext.tappedAddresses.mapIndexed { idx, tappedAddr ->
            classifyTappedAddress(idx + 1, tappedAddr, anchor, ocrContext, geminiApiKey)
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
                supportingInfo = "Tap delivery pin $deliveryIdx on map to check House / Apt"
            )
        }
    }

    private fun resolveRegionAnchor(ocrContext: MapOcrContext): Pair<Double, Double>? {
        val anchorQueries = listOfNotNull(
            ocrContext.cityStateAnchor,
            ocrContext.storeAddress,
            ocrContext.mapLabels.firstOrNull { !it.isRoadLabel }?.text
        )
        for (q in anchorQueries) {
            val pt = osmClient.geocodeAreaPoint(q)
            if (pt != null) return pt
        }
        return null
    }

    private fun classifyTappedAddress(
        deliveryIndex: Int,
        tappedAddress: MapLabel,
        regionAnchor: Pair<Double, Double>?,
        ocrContext: MapOcrContext,
        geminiApiKey: String
    ): DeliveryDestination {
        val fullAddrText = tappedAddress.text

        // Instant match if Apt / Unit / # is directly in the tapped address
        if (APT_ADDRESS_INDICATOR_REGEX.containsMatchIn(fullAddrText)) {
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.APARTMENT,
                confidence = ConfidenceLevel.HIGH,
                confidenceScore = 94,
                supportingInfo = "$fullAddrText • Unit/Apt number shown"
            )
        }

        val baseStreetQuery = fullAddrText
            .replace(Regex(""",\s*(?:apt|unit|ste|suite|fl|rm|#).*$""", RegexOption.IGNORE_CASE), "")
            .trim()
        val houseNumber = baseStreetQuery.substringBefore(" ").trim()

        var matches = osmClient.geocodeAddressFast(
            streetQuery = baseStreetQuery,
            anchorLat = regionAnchor?.first,
            anchorLon = regionAnchor?.second
        )

        if (matches.isEmpty()) {
            val nearestLocality = ocrContext.mapLabels
                .filter { !it.isRoadLabel }
                .minByOrNull { hypot(it.normX - tappedAddress.normX, it.normY - tappedAddress.normY) }
            if (nearestLocality != null) {
                matches = osmClient.geocodeAddressFast(
                    streetQuery = "$baseStreetQuery, ${nearestLocality.text}",
                    anchorLat = regionAnchor?.first,
                    anchorLon = regionAnchor?.second
                )
            }
        }

        val primary = matches.firstOrNull()
        if (primary == null) {
            if (SUITE_INDICATOR_REGEX.containsMatchIn(fullAddrText)) {
                return DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.COMMERCIAL,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 74,
                    supportingInfo = "$fullAddrText • Suite indicator"
                )
            }
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.UNKNOWN,
                confidence = ConfidenceLevel.LOW,
                confidenceScore = null,
                supportingInfo = "Could not locate $baseStreetQuery"
            )
        }

        val shortDisplay = primary.displayName.split(",").take(2).joinToString(",").trim()

        // 1. Fetch free zoom-18 Esri aerial satellite tile with red marker dot on target roof
        val satelliteJpeg = geminiClient.fetchMarkedSatelliteJpeg(primary.lat, primary.lon)

        // 2. If user entered their Google AI Studio key, run Gemini Search + Satellite Vision
        if (geminiApiKey.isNotBlank()) {
            val aiResult = geminiClient.classifyAddress(
                fullAddress = primary.displayName.ifBlank { fullAddrText },
                satelliteJpeg = satelliteJpeg,
                geminiApiKey = geminiApiKey
            )
            if (aiResult != null && aiResult.classification != PropertyClassification.UNKNOWN) {
                val confLevel = when {
                    aiResult.confidence >= 80 -> ConfidenceLevel.HIGH
                    aiResult.confidence >= 55 -> ConfidenceLevel.MEDIUM
                    else -> ConfidenceLevel.LOW
                }
                return DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = aiResult.classification,
                    confidence = confLevel,
                    confidenceScore = if (confLevel != ConfidenceLevel.LOW) aiResult.confidence else null,
                    supportingInfo = "$shortDisplay • ${aiResult.reason}",
                    usedOpenStreetMap = false,
                    propertyImageJpeg = satelliteJpeg
                )
            }
        }

        // 3. Fallback to Photon direct tags
        val photonDirect = classifyExactBuildingTags(primary.extratags)
        if (photonDirect != PropertyClassification.UNKNOWN) {
            val tagDetail = primary.extratags["name"] ?: primary.osmType ?: primary.osmClass ?: "matched"
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = photonDirect,
                confidence = ConfidenceLevel.HIGH,
                confidenceScore = 90,
                supportingInfo = "$shortDisplay • $tagDetail",
                usedOpenStreetMap = true,
                propertyImageJpeg = satelliteJpeg
            )
        }

        // 4. Fallback to fast Overpass building + footprint + parking analysis
        val nearbyElements = osmClient.queryNearbyBuildings(primary.lat, primary.lon, 140)
        return evaluateExactAddressAndOsm(
            deliveryIndex = deliveryIndex,
            addressText = fullAddrText,
            houseNumber = houseNumber,
            geocodeMatches = matches,
            elements = nearbyElements
        ).copy(propertyImageJpeg = satelliteJpeg)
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
// Always prioritize hotel POIs/buildings within 90m so hotels in commercial zones aren't labeled COMMERCIAL
        val hotelElement = elements.firstOrNull { el ->
            val isHotelTag = el.tags["tourism"]?.lowercase() in setOf("hotel", "motel") ||
                el.tags["building"]?.lowercase() == "hotel" ||
                HOTEL_LABEL_REGEX.containsMatchIn(el.tags["name"] ?: "")
            if (!isHotelTag) return@firstOrNull false
            val dLat = el.lat?.let { (it - primary.lat) * 111_000.0 } ?: return@firstOrNull true
            val dLon = el.lon?.let { (it - primary.lon) * 111_000.0 * cos(Math.toRadians(primary.lat)) } ?: return@firstOrNull true
            hypot(dLat, dLon) <= 90.0
        }
        if (hotelElement != null || HOTEL_LABEL_REGEX.containsMatchIn(primary.displayName)) {
            val hotelName = hotelElement?.tags?.get("name") ?: "Hotel"
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.HOTEL,
                confidence = ConfidenceLevel.HIGH,
                confidenceScore = 92,
                supportingInfo = "$shortDisplay • $hotelName",
                usedOpenStreetMap = true
            )
        }
        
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
                supportingInfo = "$shortDisplay • Multi-unit ($unitNodesCount units)",
                usedOpenStreetMap = true
            )
        }

        val closeElements = elements.filter { el ->
            val dLat = el.lat?.let { (it - primary.lat) * 111_000.0 }
            val dLon = el.lon?.let { (it - primary.lon) * 111_000.0 * cos(Math.toRadians(primary.lat)) }
            dLat != null && dLon != null && hypot(dLat, dLon) <= 45.0
        }

        val exactOrClose = (exactAddressElements + closeElements).distinct()
        for (el in exactOrClose) {
            val directClass = classifyExactBuildingTags(el.tags)
            if (directClass != PropertyClassification.UNKNOWN) {
                val tagLabel = el.tags["name"] ?: el.tags["building"] ?: el.tags["tourism"] ?: el.tags["shop"] ?: "matched"
                return DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = directClass,
                    confidence = ConfidenceLevel.HIGH,
                    confidenceScore = 91,
                    supportingInfo = "$shortDisplay • $tagLabel",
                    usedOpenStreetMap = true
                )
            }
        }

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

        return evaluateOsmConsensus(
            deliveryIndex = deliveryIndex,
            areaLabel = shortDisplay.ifBlank { addressText },
            elements = elements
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

        val hasNearbyParkingLot = allElements.any { el ->
            val isParking = el.tags["amenity"]?.lowercase() == "parking" ||
                el.tags["service"]?.lowercase() == "parking_aisle"
            if (!isParking) return@any false
            val dLat = el.lat?.let { (it - primary.lat) * 111_000.0 } ?: return@any true
            val dLon = el.lon?.let { (it - primary.lon) * 111_000.0 * cos(Math.toRadians(primary.lat)) } ?: return@any true
            hypot(dLat, dLon) <= 75.0
        }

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
            hypot(dLat, dLon) <= 60.0
        }

        val distinctCloseHouseNumbers = closeElements
            .mapNotNull { it.tags["addr:housenumber"] }
            .distinct()
            .size

        val closeBuildings = closeElements
            .filter { it.tags.containsKey("building") && it.approxAreaSqM != null }
            .sortedBy { el ->
                val dLat = (el.lat!! - primary.lat) * 111_000.0
                val dLon = (el.lon!! - primary.lon) * 111_000.0 * cos(Math.toRadians(primary.lat))
                hypot(dLat, dLon)
            }

        val nearestBuilding = closeBuildings.firstOrNull()
        val area = nearestBuilding?.approxAreaSqM ?: primary.approxAreaSqM
        val maxDim = nearestBuilding?.maxDimM

        val nearbyBuildingAreas = allElements.mapNotNull {
            if (it.tags.containsKey("building")) it.approxAreaSqM else null
        }
        val smallDetachedCount = nearbyBuildingAreas.count { it in 60.0..480.0 }
        val largeMultiUnitCount = nearbyBuildingAreas.count { it >= 650.0 }

        return when {
            nearbyBusinessCount >= 2 || (hasCommercialLanduse && nearbyBusinessCount >= 1) ||
                (hasCommercialLanduse && !hasResidentialLanduse && (area == null || area >= 350.0)) -> {
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.COMMERCIAL,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 76,
                    supportingInfo = "$shortDisplay • Commercial/retail zone",
                    usedOpenStreetMap = true
                )
            }

            (distinctCloseHouseNumbers >= 3 && !hasCommercialLanduse) ||
                (area != null && area >= 650.0 && !hasCommercialLanduse) ||
                (hasNearbyParkingLot && !hasCommercialLanduse && nearbyBusinessCount == 0 && (hasResidentialLanduse || largeMultiUnitCount >= 1)) -> {
                val detail = when {
                    distinctCloseHouseNumbers >= 3 -> "$distinctCloseHouseNumbers clustered addresses"
                    hasNearbyParkingLot -> "Residential complex with parking lot"
                    else -> "Multi-unit footprint (${area?.roundToInt() ?: 0} m²)"
                }
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.APARTMENT,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 76,
                    supportingInfo = "$shortDisplay • $detail",
                    usedOpenStreetMap = true
                )
            }

            area != null && area in 60.0..480.0 && (maxDim == null || maxDim < 30.0) &&
                distinctCloseHouseNumbers <= 1 && nearbyBusinessCount == 0 && !hasNearbyParkingLot &&
                (isResidentialStreet || hasResidentialLanduse || smallDetachedCount >= 2) -> {
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.HOUSE,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 75,
                    supportingInfo = "$shortDisplay • Detached house footprint (${area.roundToInt()} m²)",
                    usedOpenStreetMap = true
                )
            }

            area == null && (isResidentialStreet || hasResidentialLanduse) &&
                smallDetachedCount >= 3 && largeMultiUnitCount == 0 && !hasNearbyParkingLot && nearbyBusinessCount == 0 -> {
                DeliveryDestination(
                    deliveryIndex = deliveryIndex,
                    classification = PropertyClassification.HOUSE,
                    confidence = ConfidenceLevel.MEDIUM,
                    confidenceScore = 68,
                    supportingInfo = "$shortDisplay • Detached residential street",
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

    private fun evaluateOsmConsensus(
        deliveryIndex: Int,
        areaLabel: String,
        elements: List<OsmElementTags>
    ): DeliveryDestination {
        var houseCount = 0
        var apartmentCount = 0
        var hotelCount = 0
        var commercialCount = 0
        var otherCount = 0

        for (el in elements) {
            val tags = el.tags
            val building = tags["building"]?.lowercase()
            val tourism = tags["tourism"]?.lowercase()
            val shop = tags["shop"]
            val amenity = tags["amenity"]?.lowercase()
            val residential = tags["residential"]?.lowercase()
            val levels = tags["building:levels"]?.toIntOrNull()
            val flats = tags["building:flats"]?.toIntOrNull()
            val name = tags["name"] ?: ""

            when {
                tourism == "hotel" || tourism == "motel" || building == "hotel" ||
                    HOTEL_LABEL_REGEX.containsMatchIn(name) -> hotelCount++
                building == "apartments" || building == "condominium" || building == "dormitory" ||
                    residential == "apartments" || APARTMENT_LABEL_REGEX.containsMatchIn(name) -> apartmentCount++
                building == "house" || building == "detached" || building == "semidetached_house" ||
                    building == "bungalow" || building == "terrace" -> houseCount++
                building == "commercial" || building == "office" || building == "retail" ||
                    building == "warehouse" || building == "industrial" || !shop.isNullOrBlank() -> commercialCount++
                building == "residential" && ((flats != null && flats >= 3) || (levels != null && levels >= 3)) -> apartmentCount++
                building == "school" || building == "hospital" || building == "church" ||
                    amenity in setOf("school", "university", "hospital", "place_of_worship") -> otherCount++
            }
        }

        val totalSpecific = houseCount + apartmentCount + hotelCount + commercialCount + otherCount
        if (totalSpecific == 0) {
            return DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = PropertyClassification.UNKNOWN,
                confidence = ConfidenceLevel.LOW,
                confidenceScore = null,
                supportingInfo = "No building type details found at $areaLabel",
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
            topCount >= 3 && ratio >= 0.75f -> DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = topClass,
                confidence = ConfidenceLevel.HIGH,
                confidenceScore = (80 + (ratio * 14)).roundToInt().coerceAtMost(95),
                supportingInfo = "$areaLabel • ($topCount/$totalSpecific buildings)",
                usedOpenStreetMap = true
            )
            topCount >= 1 && ratio >= 0.60f && topCount > secondCount -> DeliveryDestination(
                deliveryIndex = deliveryIndex,
                classification = topClass,
                confidence = ConfidenceLevel.MEDIUM,
                confidenceScore = (64 + (ratio * 14)).roundToInt().coerceAtMost(79),
                supportingInfo = "$areaLabel • Likely ${topClass.name.lowercase()}",
                usedOpenStreetMap = true
            )
            else -> DeliveryDestination(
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
