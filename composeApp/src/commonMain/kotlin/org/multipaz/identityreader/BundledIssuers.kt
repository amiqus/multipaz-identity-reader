package org.multipaz.identityreader

import multipazidentityreader.composeapp.generated.resources.Res
import org.multipaz.crypto.X509Cert
import org.multipaz.trustmanagement.TrustManagerLocal
import org.multipaz.trustmanagement.TrustMetadata
import kotlin.time.Clock

// Bump this whenever bundledIssuers changes, so existing installs replace their built-in list.
private const val BUNDLED_ISSUERS_VERSION = 3L

// Public issuer certificates shipped with the app, used instead of the backend's trust list
// when no reader backend is configured. Only the selected environment's issuers are trusted, so
// a sandbox licence fails in production mode and vice versa. Files live in
// composeResources/files/trusted-issuers/.
private val bundledIssuers = mapOf(
    ReaderEnvironment.SANDBOX to listOf(
        // Stopgap until GDS sends "mDL Example IACA Root - INT environment": trusts only licences
        // signed by this one document signer in the GOV.UK Wallet sandbox.
        "files/trusted-issuers/gds-sandbox-example-issuer-dsc-int.pem" to TrustMetadata(
            displayName = "GOV.UK Wallet sandbox (Example Issuer DSC, INT)",
            testOnly = true,
        ),
        // DVLA integration (non-prod) IACA, from mdoc_iacas_uri in DVLA's issuer metadata
        // (https://credential-issuer-nonprod.dvla.gov.uk/gov-uk/iacas). Valid to 2030-11-17.
        // SHA-256 of the DER certificate (DVLA's certificateFingerprint)
        // 3885aa9cc0f98bab416ce8164f009eb3e2dccee75543168848348d7ea5ce62a9
        "files/trusted-issuers/dvla-mdl-iaca-root-nonprod.pem" to TrustMetadata(
            displayName = "DVLA mDL IACA Root (non-prod)",
            testOnly = true,
        ),
    ),
    ReaderEnvironment.PRODUCTION to listOf(
        // DVLA production IACA, from https://credential-issuer.dvla.gov.uk/gov-uk/iacas (the
        // production counterpart of the non-prod URL above). Valid to 2030-11-18.
        // SHA-256 of the DER certificate (DVLA's certificateFingerprint)
        // efc5aacd8e38075ddd021b7a1a079d5a2d4878eabb75eecb612869be40f47495
        "files/trusted-issuers/dvla-mdl-iaca-root-prod.pem" to TrustMetadata(
            displayName = "DVLA mDL IACA Root",
        ),
    ),
)

/**
 * Loads the bundled issuers for [environment] into [trustManager], replacing whatever it held,
 * unless this version for this environment has already been loaded.
 */
suspend fun loadBundledIssuers(
    trustManager: TrustManagerLocal,
    settingsModel: SettingsModel,
    environment: ReaderEnvironment
) {
    if (settingsModel.builtInIssuersVersion.value == BUNDLED_ISSUERS_VERSION &&
        settingsModel.builtInIssuersEnvironment.value == environment) {
        return
    }
    trustManager.deleteAll()
    for ((path, metadata) in bundledIssuers.getValue(environment)) {
        val cert = X509Cert.fromPem(Res.readBytes(path).decodeToString())
        trustManager.addX509Cert(certificate = cert, metadata = metadata)
    }
    settingsModel.builtInIssuersVersion.value = BUNDLED_ISSUERS_VERSION
    settingsModel.builtInIssuersEnvironment.value = environment
    settingsModel.builtInIssuersUpdatedAt.value = Clock.System.now()
}
