package org.multipaz.identityreader

import kotlinx.datetime.LocalDate
import org.multipaz.cbor.DataItem

/** The driving licence categories that entitle the holder to drive a heavy goods vehicle. */
val HGV_CATEGORIES = listOf("C", "CE")

/**
 * The result of checking `driving_privileges` for the [HGV_CATEGORIES].
 *
 * @param hgvPrivileges the privileges for an HGV category, whether or not valid today.
 * @param validHgvCategories the HGV categories valid on the date checked.
 */
data class HgvEntitlement(
    val hgvPrivileges: List<DrivingPrivilege>,
    val validHgvCategories: List<String>,
) {
    val isEntitled: Boolean get() = validHgvCategories.isNotEmpty()
}

/**
 * Checks whether [drivingPrivileges] includes an [HGV_CATEGORIES] category that is valid on [date],
 * i.e. issued on or before it and not expired.
 */
fun checkHgvEntitlement(drivingPrivileges: DataItem, date: LocalDate): HgvEntitlement {
    val hgvPrivileges = parseDrivingPrivileges(drivingPrivileges).filter { it.category.uppercase() in HGV_CATEGORIES }
    return HgvEntitlement(
        hgvPrivileges = hgvPrivileges,
        validHgvCategories = hgvPrivileges.filter { it.isValidOn(date) }.map { it.category.uppercase() }.distinct(),
    )
}
