package com.offerevaluator.app.destination

enum class PropertyClassification {
    HOUSE,
    APARTMENT,
    HOTEL,
    COMMERCIAL,
    OTHER,
    UNKNOWN
}

enum class ConfidenceLevel(val label: String) {
    HIGH("HIGH"),
    MEDIUM("MEDIUM"),
    LOW("LOW")
}

data class NormalizedBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f

    fun contains(x: Float, y: Float): Boolean =
        x in left..right && y in top..bottom
}

data class MapLabel(
    val text: String,
    val normX: Float,
    val normY: Float,
    val isRoadLabel: Boolean
)

data class PinCandidate(
    val normX: Float,
    val normY: Float,
    val score: Int
)

data class MapOcrContext(
    val mapLabels: List<MapLabel>,
    val tappedAddresses: List<MapLabel>,
    val storeAddress: String?,
    val cityStateAnchor: String?,
    val excludedBoxes: List<NormalizedBox>
            val sawStorePopup: Boolean = false
)

data class DeliveryDestination(
    val deliveryIndex: Int,
    val classification: PropertyClassification,
    val confidence: ConfidenceLevel,
    val confidenceScore: Int? = null,
    val supportingInfo: String? = null,
    val usedOpenStreetMap: Boolean = false,
    val propertyImageJpeg: ByteArray? = null
)

data class DestinationIntelligenceState(
    val offerSignature: String,
    val evidenceKey: String = offerSignature,
    val isLoading: Boolean,
    val destinations: List<DeliveryDestination> = emptyList()
)
