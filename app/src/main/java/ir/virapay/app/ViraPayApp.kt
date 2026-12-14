package ir.virapay.app

import android.app.Application
import android.content.Context

class ViraPayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        LicenseShop.ensure(this)
        MailWatch.start(this)
        ChatEngine.wake(this)
        BackupWorker.schedule(this)
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(AppLocale.wrap(base))
    }
}
