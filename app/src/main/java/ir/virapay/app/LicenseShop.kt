package ir.virapay.app

import android.content.Context

/**
 * The creator's Pro build keeps one shop that cannot be deleted.
 * A paid SMS is signed here, on this phone, and the license is sent back to the buyer.
 */
object LicenseShop {
    const val ID = "virapay-license"
    const val NAME = "لایسنس ویراپی"

    fun hookUrl(): String = "https://license.virapay.local/hook"

    fun isLicenseShop(bot: Bot?): Boolean = bot?.id == ID

    fun ensure(ctx: Context) {
        if (!BuildConfig.IS_PRO) return
        val existing = Store.bots(ctx).firstOrNull { it.id == ID }
        val base = existing ?: Bot(id = ID, name = NAME, kind = Bot.KIND_BOT, amountMode = Bot.AMOUNT_FIXED)
        val fixed = base.copy(
            name = NAME,
            kind = Bot.KIND_BOT,
            apiUrl = hookUrl(),
            apiToken = "local-license",
            dest = null,
        )
        if (existing != fixed) Store.upsertBot(ctx, fixed)
        LicenseWire.publishCard(ctx)
    }
}
