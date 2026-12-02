package org.multipaz.identityreader

import org.multipaz.cbor.DataItem
import org.multipaz.cbor.addCborMap
import org.multipaz.cbor.buildCborArray
import org.multipaz.cbor.putCborArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MedicalMarkersTest {
    // Each category maps to its codes, given as (code, value) with an optional sub-code value.
    private fun privileges(vararg categories: Pair<String, List<Pair<String, String?>>>): DataItem =
        buildCborArray {
            for ((category, codes) in categories) {
                addCborMap {
                    put("vehicle_category_code", category)
                    if (codes.isNotEmpty()) {
                        putCborArray("codes") {
                            for ((code, value) in codes) {
                                addCborMap {
                                    put("code", code)
                                    value?.let { put("sign", "="); put("value", it) }
                                }
                            }
                        }
                    }
                }
            }
        }

    @Test
    fun noMarkers() {
        assertTrue(findMedicalMarkers(privileges("B" to emptyList(), "C" to listOf("79" to null))).isEmpty())
    }

    @Test
    fun findsEyesightAcrossCategories() {
        val findings = findMedicalMarkers(privileges("B" to listOf("01" to null), "C" to listOf("01" to "01")))
        val eyesight = findings.single()
        assertEquals(MedicalMarker.EYESIGHT, eyesight.marker)
        assertEquals(listOf("B", "C"), eyesight.categories)
        assertEquals(listOf("01", "01 = 01"), eyesight.codes)
    }

    @Test
    fun findsBothMarkersIncludingDottedSubCodes() {
        val findings = findMedicalMarkers(privileges("B" to listOf("01.06" to null, "02" to null)))
        assertEquals(listOf(MedicalMarker.EYESIGHT, MedicalMarker.HEARING), findings.map { it.marker })
        assertEquals(listOf("01.06"), findings[0].codes)
    }

    @Test
    fun otherCodesStartingWithTheSameDigitsDontMatch() {
        assertTrue(findMedicalMarkers(privileges("B" to listOf("010" to null, "20" to null, "102" to null))).isEmpty())
    }
}
