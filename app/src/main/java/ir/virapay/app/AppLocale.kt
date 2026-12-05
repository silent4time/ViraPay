package ir.virapay.app

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * The UI is Persian-only. Without forcing fa_IR, an English (LTR) system locale
 * keeps LinearLayouts LTR while Persian labels still end-align, gluing the value
 * to the label («متصلتلگرام») and squeezing long status text against the label.
 */
object AppLocale {
    val FA: Locale = Locale("fa", "IR")

    fun wrap(base: Context): Context {
        Locale.setDefault(FA)
        val config = Configuration(base.resources.configuration)
        config.setLocale(FA)
        config.setLayoutDirection(FA)
        return base.createConfigurationContext(config)
    }
}
