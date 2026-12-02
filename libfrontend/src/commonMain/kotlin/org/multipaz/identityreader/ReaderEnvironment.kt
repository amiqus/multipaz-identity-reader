package org.multipaz.identityreader

/**
 * The GOV.UK Wallet environment the verifier works with. Each one has its own device reader key
 * and certificate chain (wallets in each environment trust a different Verifier CA) and its own
 * bundled trusted issuers.
 */
enum class ReaderEnvironment(val displayName: String) {
    SANDBOX("Sandbox"),
    PRODUCTION("Production"),
}
