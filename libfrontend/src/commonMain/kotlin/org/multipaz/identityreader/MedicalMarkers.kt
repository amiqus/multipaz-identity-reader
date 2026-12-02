package org.multipaz.identityreader

import org.multipaz.cbor.DataItem

/** The medical restriction codes the [ReaderQuery.MEDICAL_MARKER] query checks for. */
enum class MedicalMarker(val code: String, val description: String) {
    EYESIGHT("01", "Eyesight correction required"),
    HEARING("02", "Hearing/communication aid required"),
}

/**
 * A [MedicalMarker] found in `driving_privileges`.
 *
 * @param categories the vehicle categories the code is given on.
 * @param codes the codes as given, which may include a sub-code, e.g. "01.01" for glasses.
 */
data class MedicalMarkerFinding(
    val marker: MedicalMarker,
    val categories: List<String>,
    val codes: List<String>,
)

/**
 * Finds the [MedicalMarker]s on any category in [drivingPrivileges]. Codes apply per category, so
 * each finding lists the categories it's on.
 */
fun findMedicalMarkers(drivingPrivileges: DataItem): List<MedicalMarkerFinding> {
    val privileges = parseDrivingPrivileges(drivingPrivileges)
    return MedicalMarker.entries.mapNotNull { marker ->
        val matches = privileges.flatMap { privilege ->
            privilege.codes.filter { it.hasMainCode(marker.code) }.map { privilege.category to it.display }
        }
        if (matches.isEmpty()) {
            null
        } else {
            MedicalMarkerFinding(
                marker = marker,
                categories = matches.map { it.first }.distinct(),
                codes = matches.map { it.second }.distinct(),
            )
        }
    }
}
