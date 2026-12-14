package ir.virapay.app

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

/** Retries the outbox when the process is gone, including after a reboot. */
class ChatSyncWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val who = ChatEngine.who(applicationContext) ?: return Result.success()
        return try {
            ChatEngine.sync(applicationContext, who, force = false)
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
