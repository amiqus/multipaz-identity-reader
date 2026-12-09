package org.multipaz.identityreader

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.multipaz.crypto.EcPublicKey
import org.multipaz.revocation.RevocationStatus
import org.multipaz.revocation.StatusList
import org.multipaz.util.adler32
import org.multipaz.util.fromBase64Url
import org.multipaz.util.inflate
import org.multipaz.webtoken.WebTokenCheck
import org.multipaz.webtoken.validateJwt
import kotlin.time.Duration
import kotlin.time.Instant

/** Thrown when a credential's status list entry says it's no longer valid. */
class CredentialRevokedException(message: String) : Exception(message)

/** Fetches [url] with the given `Accept` header and returns the body, or throws. */
typealias StatusListFetcher = suspend (url: String, accept: String) -> String

/** The outcome of looking up a credential in its issuer's status list. */
sealed class StatusListCheckResult {
    abstract val summary: String
    abstract val details: List<String>

    /** The status list JWT, which is public, so it can be inspected after the event. */
    abstract val statusListJwt: String?

    class Valid(
        override val details: List<String>,
        override val statusListJwt: String,
    ) : StatusListCheckResult() {
        override val summary = "Status list: credential is valid"
    }

    /** The list holds a non-zero status, e.g. 1 (INVALID, revoked) or 2 (SUSPENDED). */
    class NotValid(
        val status: Int,
        val label: String,
        override val details: List<String>,
        override val statusListJwt: String,
    ) : StatusListCheckResult() {
        override val summary = "Status list: credential is $label"
    }

    /** The status couldn't be established, so the credential mustn't be trusted. */
    class Failed(
        val reason: String,
        override val details: List<String>,
        override val statusListJwt: String? = null,
    ) : StatusListCheckResult() {
        override val summary = "Status list check failed: $reason"
    }
}

/**
 * Looks up [status] in the issuer's token status list (IETF OAuth Status List, as used by the
 * GOV.UK Wallet Status List Service).
 *
 * The list is a `statuslist+jwt` fetched from the URI in the MSO, signed by a key published at
 * `/.well-known/jwks.json` on the same host. The URI is trusted because it's in the MSO, which
 * the issuer signed. The list is fetched fresh every time rather than cached for its `ttl`
 * (up to 12 hours), so a revocation shows up as soon as the service publishes it.
 *
 * Never throws except for cancellation: any problem is returned as [StatusListCheckResult.Failed].
 */
suspend fun checkStatusList(
    status: RevocationStatus.StatusList,
    fetch: StatusListFetcher,
): StatusListCheckResult {
    val details = mutableListOf("List URI: ${status.uri}")
    status.certificate?.let {
        details.add("MSO also names a list signer, not used: ${it.describe()}")
    }
    val origin = httpsOrigin(status.uri)
        ?: return StatusListCheckResult.Failed("the list URI isn't an https URL", details)
    val jwksUrl = "$origin/.well-known/jwks.json"
    details.add("Signing keys: $jwksUrl")

    val jwt = try {
        fetch(status.uri, "application/statuslist+jwt").trim()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        return StatusListCheckResult.Failed("couldn't fetch the status list (${e.describeError()})", details)
    }
    return try {
        verifyStatusList(jwt, status, fetch(jwksUrl, "application/json"), details)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        StatusListCheckResult.Failed(e.describeError(), details, jwt)
    }
}

/** Verifies [jwt] against [jwks] and reads [status]'s entry. Throws if anything is wrong. */
internal suspend fun verifyStatusList(
    jwt: String,
    status: RevocationStatus.StatusList,
    jwks: String,
    details: MutableList<String>,
): StatusListCheckResult {
    val parts = jwt.split('.')
    require(parts.size == 3) { "the status list isn't a JWT" }
    val header = Json.parseToJsonElement(parts[0].fromBase64Url().decodeToString()).jsonObject
    val kid = header["kid"]?.jsonPrimitive?.contentOrNull
    val publicKey = selectJwk(Json.parseToJsonElement(jwks).jsonObject, kid)
    details.add("Signed by key ${kid ?: "(no kid, only key in set)"}")

    // GOV.UK lists can carry a far-off exp, so only reject lists that have already expired.
    val body = validateJwt(
        jwt = jwt,
        jwtName = "Status list",
        publicKey = publicKey,
        checks = mapOf(WebTokenCheck.TYP to "statuslist+jwt"),
        maxValidity = Duration.INFINITE,
    )
    details.add("Signature valid")
    body["iat"]?.jsonPrimitive?.longOrNull?.let { details.add("Issued ${Instant.fromEpochSeconds(it)}") }
    body["exp"]?.jsonPrimitive?.longOrNull?.let { details.add("Expires ${Instant.fromEpochSeconds(it)}") }
    body["ttl"]?.jsonPrimitive?.longOrNull?.let { details.add("Cache lifetime (ttl) ${it}s, not used") }

    // The list must be the one the MSO points at, not some other list from the same service.
    val sub = body["sub"]?.jsonPrimitive?.contentOrNull
    require(sub == status.uri) { "the list's sub ($sub) doesn't match the URI in the MSO" }

    val statusList = body["status_list"]?.jsonObject ?: throw IllegalArgumentException("no status_list claim")
    val bits = statusList["bits"]?.jsonPrimitive?.intOrNull
    require(bits == 1 || bits == 2 || bits == 4 || bits == 8) { "invalid bits value $bits" }
    val encoded = statusList["lst"]?.jsonPrimitive?.contentOrNull
        ?: throw IllegalArgumentException("no lst in status_list")
    val bytes = encoded.fromBase64Url().zlibInflateAnyLevel()
    val size = bytes.size * (8 / bits)
    details.add("List holds $size entries, $bits bits each")
    // StatusList treats indices past the end as valid; the spec says to reject them.
    require(status.idx in 0 until size) { "the credential's index is outside the list" }

    val value = StatusList(bits, bytes)[status.idx]
    val label = statusLabel(value)
    details.add("Status: 0x${value.toString(16).padStart(2, '0')} ($label)")
    return if (value == 0) {
        StatusListCheckResult.Valid(details, jwt)
    } else {
        StatusListCheckResult.NotValid(value, label, details, jwt)
    }
}

/**
 * Inflates zlib (RFC 1950) data compressed at any level.
 *
 * multipaz 0.96.0's `zlibInflate` only accepts the `78 DA` header that level 9 writes, so it
 * rejects GOV.UK lists, which use another level. FLEVEL is informational, so check the header the
 * way RFC 1950 says to instead. Newer multipaz releases fix this upstream.
 */
internal suspend fun ByteArray.zlibInflateAnyLevel(): ByteArray {
    require(size >= 6) { "invalid compression (truncated)" }
    val cmf = this[0].toInt() and 0xFF
    val flg = this[1].toInt() and 0xFF
    require((cmf and 0x0F) == 8 && (cmf shr 4) <= 7 && (cmf * 256 + flg) % 31 == 0) {
        "invalid compression (wrong header 0x${(cmf * 256 + flg).toString(16).padStart(4, '0')})"
    }
    require((flg and 0x20) == 0) { "invalid compression (preset dictionary is not supported)" }
    val data = sliceArray(2 until size - 4).inflate()
    require(data.adler32() contentEquals sliceArray(size - 4 until size)) {
        "invalid compression (checksum mismatch)"
    }
    return data
}

/** Status values from the IETF Token Status List registry; GOV.UK uses 0 and 1. */
internal fun statusLabel(value: Int): String = when (value) {
    0 -> "VALID"
    1 -> "INVALID"
    2 -> "SUSPENDED"
    else -> "status $value"
}

/** Picks the P-256 signing key with [kid] from a JWKS, or the only one if [kid] is null. */
internal fun selectJwk(jwks: JsonObject, kid: String?): EcPublicKey {
    val keys = jwks["keys"]?.jsonArray?.map { it.jsonObject }
        ?: throw IllegalArgumentException("the JWKS has no keys")
    val candidates = keys.filter {
        it["kty"]?.jsonPrimitive?.contentOrNull == "EC" &&
                it["crv"]?.jsonPrimitive?.contentOrNull == "P-256" &&
                (it["use"]?.jsonPrimitive?.contentOrNull ?: "sig") == "sig"
    }
    val jwk = if (kid != null) {
        candidates.firstOrNull { it["kid"]?.jsonPrimitive?.contentOrNull == kid }
            ?: throw IllegalArgumentException("no P-256 key with kid $kid in the JWKS")
    } else {
        candidates.singleOrNull()
            ?: throw IllegalArgumentException("the status list has no kid and the JWKS has ${candidates.size} keys")
    }
    return EcPublicKey.fromJwk(jwk)
}

/** `https://host[:port]` for an https [uri], or `null` if it isn't one. */
internal fun httpsOrigin(uri: String): String? {
    if (!uri.startsWith("https://")) return null
    val end = uri.indexOfAny(charArrayOf('/', '?', '#'), startIndex = "https://".length)
    val origin = if (end < 0) uri else uri.substring(0, end)
    return origin.takeIf { it.length > "https://".length }
}

/** A [StatusListFetcher] that makes plain GET requests, failing on anything but 200. */
fun httpStatusListFetcher(engineFactory: HttpClientEngineFactory<*>): StatusListFetcher {
    val httpClient = HttpClient(engineFactory) {
        install(HttpTimeout) {
            requestTimeoutMillis = 10_000
        }
    }
    return { url, accept ->
        val response = httpClient.get(url) { header(HttpHeaders.Accept, accept) }
        if (response.status != HttpStatusCode.OK) {
            throw IllegalStateException("HTTP ${response.status.value} from $url")
        }
        response.bodyAsText()
    }
}

private fun Throwable.describeError(): String = message ?: this::class.simpleName ?: "unknown error"
