package org.multipaz.identityreader

import kotlinx.datetime.LocalDate
import org.multipaz.cbor.DataItem
import org.multipaz.cbor.Tagged

/**
 * A restriction or condition code on a driving privilege, e.g. "01" for eyesight correction.
 * Sub-codes may be given in [code] ("01.01") or as [sign] and [value] ("01", "=", "01").
 */
data class DrivingCode(
    val code: String,
    val sign: String?,
    val value: String?,
) {
    val display: String get() = listOfNotNull(code, sign, value).joinToString(" ")

    /** Whether this is [mainCode] or one of its sub-codes, e.g. "01.06" for "01". */
    fun hasMainCode(mainCode: String): Boolean = code == mainCode || code.startsWith("$mainCode.")
}

/** One entry of the mDL `driving_privileges` element (ISO/IEC 18013-5 7.2.4). */
data class DrivingPrivilege(
    val category: String,
    val issueDate: LocalDate?,
    val expiryDate: LocalDate?,
    val codes: List<DrivingCode>,
) {
    fun isValidOn(date: LocalDate): Boolean =
        (issueDate == null || issueDate <= date) && (expiryDate == null || expiryDate >= date)
}

/** Parses the mDL `driving_privileges` element: an array of maps keyed by `vehicle_category_code`. */
fun parseDrivingPrivileges(drivingPrivileges: DataItem): List<DrivingPrivilege> =
    drivingPrivileges.asArray.map { privilege ->
        DrivingPrivilege(
            category = privilege["vehicle_category_code"].asTstr,
            issueDate = privilege.getOrNull("issue_date")?.asFullDate(),
            expiryDate = privilege.getOrNull("expiry_date")?.asFullDate(),
            codes = privilege.getOrNull("codes")?.asArray?.map { code ->
                DrivingCode(
                    code = code["code"].asTstr,
                    sign = code.getOrNull("sign")?.asTstr,
                    value = code.getOrNull("value")?.asTstr,
                )
            } ?: emptyList(),
        )
    }

// full-date is a tstr, tagged 1004 in ISO/IEC 18013-5 but untagged by some issuers.
private fun DataItem.asFullDate(): LocalDate {
    val item = if (this is Tagged) taggedItem else this
    return LocalDate.parse(item.asTstr.take(10))
}
