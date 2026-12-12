package ir.virapay.app

/** Central place for values you may want to edit before publishing. */
object AppConfig {
    /**
     * Free tier is one shop and one card. A signed license removes the cap.
     * The Pro build (VIRAPAY_EDITION=pro) is never capped.
     */
    const val LICENSE_ENABLED = true

    /** Unlicensed limits (used only when LICENSE_ENABLED = true). */
    const val FREE_MAX_BOTS = 1
    const val FREE_MAX_CARDS = 1

    /**
     * License + update server origin. Comes from BuildConfig (gradle.properties
     * VIRAPAY_LICENSE_SERVER_URL, overridable with -P at build time).
     * Default is the placeholder https://license.example.com — do not guess a real host.
     */
    val LICENSE_SERVER_URL: String get() = BuildConfig.LICENSE_SERVER_URL

    /**
     * X.509 SubjectPublicKeyInfo, Base64 (printed by license-server/gen_keys.py).
     * Comes from BuildConfig (VIRAPAY_LICENSE_PUBLIC_KEY). Default is a placeholder;
     * do not generate or commit a real production key in the repo.
     */
    val LICENSE_PUBLIC_KEY: String get() = BuildConfig.LICENSE_PUBLIC_KEY

    /** About screen. */
    const val BUILDER_NAME = "Nasrollah Valizadeh (silent4time)"
    const val GITHUB_URL = "https://github.com/silent4time/ViraPay"
    const val ISSUES_URL = "https://github.com/silent4time/ViraPay/issues"
    const val CONTACT_TELEGRAM = "silent4time"

    /** True only when a real HTTPS origin has been provided (not the example.com placeholder). */
    fun licenseServerConfigured(): Boolean = isUsableServerUrl(LICENSE_SERVER_URL)

    /** True only when a real Base64 public key has been provided (not the REPLACE_ placeholder). */
    fun licensePublicKeyConfigured(): Boolean = isUsablePublicKey(LICENSE_PUBLIC_KEY)

    fun isUsableServerUrl(url: String): Boolean {
        val u = url.trim()
        return u.startsWith("https://") &&
            !u.contains("example.com", ignoreCase = true) &&
            !u.contains("example.ir", ignoreCase = true) &&
            !u.contains("UPDATE-HOST", ignoreCase = true) // TODO(owner): placeholder until a domain is chosen
    }

    fun isUsablePublicKey(key: String): Boolean {
        val k = key.filterNot(Char::isWhitespace)
        return k.isNotEmpty() &&
            !k.startsWith("REPLACE_", ignoreCase = true) &&
            k.length >= 80 &&
            k.matches(Regex("^[A-Za-z0-9+/=]+$"))
    }
}
