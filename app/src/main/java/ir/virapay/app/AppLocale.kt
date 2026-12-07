package ir.virapay.app

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** Force Persian layout and locale so digits and RTL stay stable on every screen. */
object AppLocale {
    val FA: Locale = Locale("fa", "IR")

    fun wrap(base: Context): Context {
        val locale = FA
        Locale.setDefault(locale)
        val configuration = Configuration(base.resources.configuration)
        configuration.setLocale(locale)
        configuration.setLayoutDirection(locale)
        return base.createConfigurationContext(configuration)
    }
}
