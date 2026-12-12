package ir.virapay.app

import android.content.Context

/**
 * The creator's Pro build keeps one shop that cannot be deleted.
 * Its address and token are fixed: payment SMS is posted to the license server,
 * which is what turns a paid order into a signed license.
 */
object LicenseShop {
    const val ID = "virapay-license"
    const val NAME = "لایسنس ویراپی"

    fun hookUrl(): String = AppConfig.LICENSE_SERVER_URL.trimEnd('/') + "/license/hook"

    fun isLicenseShop(bot: Bot?): Boolean = bot?.id == ID

    fun ensure(ctx: Context) {
        if (!BuildConfig.IS_PRO) return
        val token = BuildConfig.LICENSE_SHOP_TOKEN.trim()
        if (token.isEmpty() || !AppConfig.licenseServerConfigured()) return
        val existing = Store.bots(ctx).firstOrNull { it.id == ID }
        val base = existing ?: Bot(id = ID, name = NAME, kind = Bot.KIND_BOT)
        val fixed = base.copy(
            name = NAME,
            kind = Bot.KIND_BOT,
            apiUrl = hookUrl(),
            apiToken = token,
            dest = null,
            amountMode = Bot.AMOUNT_FIXED,
        )
        if (existing != fixed) Store.upsertBot(ctx, fixed)
    }
}
