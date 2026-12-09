package org.multipaz.identityreader

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.multipaz.crypto.AsymmetricKey
import org.multipaz.crypto.Crypto
import org.multipaz.crypto.EcCurve
import org.multipaz.crypto.EcPrivateKey
import org.multipaz.revocation.RevocationStatus
import org.multipaz.revocation.StatusList
import org.multipaz.util.adler32
import org.multipaz.util.deflate
import org.multipaz.util.zlibDeflate
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class StatusListCheckTest {
    private val listUri = "https://status.example/t/ABC123"
    private val jwksUrl = "https://status.example/.well-known/jwks.json"
    private val signingKey = Crypto.createEcPrivateKey(EcCurve.P256)

    // Index 1 is revoked (INVALID), index 2 suspended; indices 0 and 3 are valid. 2 bits per
    // entry packs into one byte, so the list holds 4 entries.
    private fun statusList(): StatusList = StatusList.Builder(bitsPerItem = 2).apply {
        addStatus(1, 1)
        addStatus(2, 2)
    }.build()

    private fun jwt(
        key: EcPrivateKey = signingKey,
        subject: String = listUri,
        expiresIn: Duration = 12.hours,
    ): String = runBlocking {
        statusList().compress().serializeAsJwt(
            key = AsymmetricKey.NamedExplicit("key-1", key),
            subject = subject,
            expiresIn = expiresIn,
        )
    }

    private fun jwks(key: EcPrivateKey = signingKey, kid: String = "key-1"): String = buildJsonObject {
        put("keys", buildJsonArray {
            add(key.publicKey.toJwk(buildJsonObject {
                put("kid", kid)
                put("use", "sig")
                put("alg", "ES256")
            }))
        })
    }.toString()

    private class Fetches(private val responses: Map<String, String>) {
        val requested = mutableListOf<Pair<String, String>>()
        val fetch: StatusListFetcher = { url, accept ->
            requested.add(url to accept)
            responses[url] ?: throw IllegalStateException("HTTP 404 from $url")
        }
    }

    private fun check(
        idx: Int,
        jwt: String = jwt(),
        jwks: String = jwks(),
        uri: String = listUri,
    ): StatusListCheckResult = runBlocking {
        checkStatusList(
            RevocationStatus.StatusList(idx = idx, uri = uri, certificate = null),
            Fetches(mapOf(listUri to jwt, jwksUrl to jwks)).fetch,
        )
    }

    @Test
    fun validEntry() {
        val result = check(idx = 3)
        assertIs<StatusListCheckResult.Valid>(result)
        assertContains(result.details, "Status: 0x00 (VALID)")
        assertContains(result.details, "List holds 4 entries, 2 bits each")
    }

    @Test
    fun revokedEntry() {
        val result = check(idx = 1)
        assertIs<StatusListCheckResult.NotValid>(result)
        assertEquals(1, result.status)
        assertEquals("Status list: credential is INVALID", result.summary)
    }

    @Test
    fun suspendedEntryIsNotValid() {
        val result = check(idx = 2)
        assertIs<StatusListCheckResult.NotValid>(result)
        assertEquals("SUSPENDED", result.label)
    }

    @Test
    fun fetchesListThenKeysFromTheListHost() = runBlocking {
        val fetches = Fetches(mapOf(listUri to jwt(), jwksUrl to jwks()))
        checkStatusList(RevocationStatus.StatusList(idx = 0, uri = listUri, certificate = null), fetches.fetch)
        assertEquals(
            listOf(listUri to "application/statuslist+jwt", jwksUrl to "application/json"),
            fetches.requested
        )
    }

    @Test
    fun rejectsListSignedByAnotherKey() {
        val result = check(idx = 3, jwt = jwt(key = Crypto.createEcPrivateKey(EcCurve.P256)))
        assertIs<StatusListCheckResult.Failed>(result)
        assertTrue("signature" in result.reason, result.reason)
    }

    @Test
    fun rejectsUnknownKid() {
        val result = check(idx = 3, jwks = jwks(kid = "some-other-key"))
        assertIs<StatusListCheckResult.Failed>(result)
        assertEquals("no P-256 key with kid key-1 in the JWKS", result.reason)
    }

    @Test
    fun rejectsListForAnotherUri() {
        val result = check(idx = 3, jwt = jwt(subject = "https://status.example/t/OTHER"))
        assertIs<StatusListCheckResult.Failed>(result)
        assertTrue("doesn't match the URI in the MSO" in result.reason, result.reason)
    }

    @Test
    fun rejectsExpiredList() {
        val result = check(idx = 3, jwt = jwt(expiresIn = (-60).seconds))
        assertIs<StatusListCheckResult.Failed>(result)
        assertTrue("expired" in result.reason, result.reason)
    }

    @Test
    fun rejectsIndexPastTheEndOfTheList() {
        val result = check(idx = 4)
        assertIs<StatusListCheckResult.Failed>(result)
        assertEquals("the credential's index is outside the list", result.reason)
    }

    @Test
    fun failsWhenTheListCantBeFetched() {
        val result = check(idx = 3, uri = "https://status.example/t/MISSING")
        assertIs<StatusListCheckResult.Failed>(result)
        assertTrue(result.reason.startsWith("couldn't fetch the status list"), result.reason)
        assertNull(result.statusListJwt)
    }

    @Test
    fun failsForNonHttpsUri() {
        val result = check(idx = 3, uri = "http://status.example/t/ABC123")
        assertIs<StatusListCheckResult.Failed>(result)
        assertEquals("the list URI isn't an https URL", result.reason)
    }

    @Test
    fun originOfUri() {
        assertEquals("https://status.example", httpsOrigin("https://status.example/t/ABC123"))
        assertEquals("https://status.example:8443", httpsOrigin("https://status.example:8443/t/A?x=1"))
        assertEquals("https://status.example", httpsOrigin("https://status.example"))
        assertNull(httpsOrigin("https://"))
        assertNull(httpsOrigin("http://status.example/t/A"))
    }

    @Test
    fun selectsOnlyKeyWhenListHasNoKid() {
        assertEquals(signingKey.publicKey, selectJwk(Json.parseToJsonElement(jwks()).jsonObject, kid = null))
    }

    @Test
    fun inflatesZlibAtAnyCompressionLevel() = runBlocking {
        val data = "status list bytes".encodeToByteArray()
        // 78 9C is the default level's header; multipaz's own zlibInflate only takes 78 DA.
        for (header in listOf(byteArrayOf(0x78, 0x01), byteArrayOf(0x78, 0x5E), byteArrayOf(0x78, 0x9C.toByte()))) {
            assertContentEquals(data, (header + data.deflate() + data.adler32()).zlibInflateAnyLevel())
        }
        assertContentEquals(data, data.zlibDeflate().zlibInflateAnyLevel())
    }

    @Test
    fun rejectsBadZlibHeader() = runBlocking {
        val data = "status list bytes".encodeToByteArray()
        val e = assertFailsWith<IllegalArgumentException> {
            (byteArrayOf(0x78, 0x9D.toByte()) + data.deflate() + data.adler32()).zlibInflateAnyLevel()
        }
        assertEquals("invalid compression (wrong header 0x789d)", e.message)
    }
}
