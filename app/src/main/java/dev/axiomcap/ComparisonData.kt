package dev.axiomcap

internal enum class ComparePart { PARAMETERS, HEADERS, BODY, BYTES }

internal data class FieldDiff(
    val name: String,
    val a: String?,
    val b: String?,
    val isByteBlock: Boolean = false,
    val changed: Boolean = a != b,
    val truncated: Boolean = false,
)

internal data class Differences(
    val fields: List<FieldDiff>,
    val notices: List<String> = emptyList(),
    val byteChanges: Int? = null,
    val summary: List<FieldDiff> = emptyList(),
    val durationDeltaMs: Long? = null,
)

internal fun Json.comparisonMessage(response: Boolean, edited: Boolean): Json? =
    if (response) {
        val delivered = optJSONObject("Delivered")
        if (edited && delivered != null) delivered else optJSONObject("Response") ?: delivered
    } else {
        val sent = optJSONObject("Sent")
        if (edited && sent != null) sent else optJSONObject("Request")
    }
