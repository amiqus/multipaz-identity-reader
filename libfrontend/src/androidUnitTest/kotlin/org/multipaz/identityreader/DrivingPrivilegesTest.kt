package org.multipaz.identityreader

import kotlinx.datetime.LocalDate
import org.multipaz.cbor.DataItem
import org.multipaz.cbor.Tagged
import org.multipaz.cbor.Tstr
import org.multipaz.cbor.addCborMap
import org.multipaz.cbor.buildCborArray
import org.multipaz.cbor.buildCborMap
import org.multipaz.cbor.putCborArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DrivingPrivilegesTest {
    private val today = LocalDate(2026, 12, 9)

    private fun fullDate(date: String) = Tagged(1004, Tstr(date))

    private fun privileges(vararg categories: Triple<String, String?, String?>, codes: List<String> = emptyList()): DataItem =
        buildCborArray {
            for ((category, issued, expires) in categories) {
                addCborMap {
                    put("vehicle_category_code", category)
                    issued?.let { put("issue_date", fullDate(it)) }
                    expires?.let { put("expiry_date", fullDate(it)) }
                    if (codes.isNotEmpty()) {
                        putCborArray("codes") {
                            codes.forEach { add(buildCborMap { put("code", it) }) }
                        }
                    }
                }
            }
        }

    @Test
    fun entitledWithValidC() {
        val result = checkHgvEntitlement(privileges(Triple("B", "2010-01-01", null), Triple("C", "2020-01-01", "2030-01-01")), today)
        assertTrue(result.isEntitled)
        assertEquals(listOf("C"), result.validHgvCategories)
    }

    @Test
    fun entitledWithCEAndNoDates() {
        assertEquals(listOf("CE"), checkHgvEntitlement(privileges(Triple("CE", null, null)), today).validHgvCategories)
    }

    @Test
    fun notEntitledWithOnlyCarAndSmallLorryCategories() {
        val result = checkHgvEntitlement(privileges(Triple("B", null, null), Triple("C1", null, null), Triple("C1E", null, null)), today)
        assertFalse(result.isEntitled)
        assertTrue(result.hgvPrivileges.isEmpty())
    }

    @Test
    fun expiredOrNotYetValidHgvCategoriesDontCount() {
        val result = checkHgvEntitlement(privileges(Triple("C", "2015-01-01", "2026-12-08"), Triple("CE", "2026-12-10", null)), today)
        assertFalse(result.isEntitled)
        assertEquals(2, result.hgvPrivileges.size)
    }

    @Test
    fun expiryOnTheDayIsStillValid() {
        assertTrue(checkHgvEntitlement(privileges(Triple("C", null, "2026-12-09")), today).isEntitled)
    }

    @Test
    fun parsesUntaggedDatesAndCodes() {
        val item = buildCborArray {
            addCborMap {
                put("vehicle_category_code", "C")
                put("expiry_date", "2030-01-01")
                putCborArray("codes") { add(buildCborMap { put("code", "01"); put("sign", "="); put("value", "02") }) }
            }
        }
        val privilege = parseDrivingPrivileges(item).single()
        assertEquals(LocalDate(2030, 1, 1), privilege.expiryDate)
        assertEquals(listOf(DrivingCode("01", "=", "02")), privilege.codes)
        assertEquals("01 = 02", privilege.codes.single().display)
    }
}
