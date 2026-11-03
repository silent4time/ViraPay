package ir.virapay.app

/** Central place for values you may want to edit before publishing. */
object AppConfig {
    /**
     * Built-in Telegram API credentials (official Telegram client)
     * so user does not need to enter api_id & api_hash manually.
     */
    const val DEFAULT_API_ID = 2040
    const val DEFAULT_API_HASH = "b18441a1ff607e10a989891a5462e627"

    /**
     * Licensing is fully implemented but switched OFF.
     * While false: no limits, no activation screen. Flip to true when you are ready.
     */
    const val LICENSE_ENABLED = false

    /** Unlicensed limits (used only when LICENSE_ENABLED = true). */
    const val FREE_MAX_BOTS = 1
    const val FREE_MAX_CARDS = 1

    /** Your license server (see /license-server) and its public key (X.509, Base64). */
    const val LICENSE_SERVER_URL = "https://license.example.com"
    const val LICENSE_PUBLIC_KEY = "REPLACE_WITH_BASE64_X509_PUBLIC_KEY"

    /** About screen. */
    const val BUILDER_NAME = "Nasrollah Valizadeh (silent4time)"
    const val GITHUB_URL = "https://github.com/silent4time/ViraPay"
    const val ISSUES_URL = "https://github.com/silent4time/ViraPay/issues"
    const val CONTACT_TELEGRAM = "silent4time"

    /**
     * In-app updates: GitHub repo whose *public* Releases API is read
     * (GET https://api.github.com/repos/<UPDATE_REPO>/releases/latest).
     * No token is embedded. A private repo answers 404 to anonymous calls, so for updates to
     * work this must point at a public repo (or a public releases mirror).
     */
    const val UPDATE_REPO = "silent4time/ViraPay"
}
