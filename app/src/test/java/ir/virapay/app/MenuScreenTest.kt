package ir.virapay.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], qualifiers = "fa-rIR-w360dp-h800dp-xhdpi")
class MenuScreenTest {

    @Before
    fun unlock() {
        Session.unlocked = true
    }

    @After
    fun lock() {
        Session.unlocked = false
    }

    @Test
    fun backup_page_titles_match_the_edition() {
        val titles = BackupFilesActivity.titles(BuildConfig.IS_PRO).map { string(it) }
        if (BuildConfig.IS_PRO) {
            assertEquals(listOf("درخواست فایل پشتیبان", "بارگذاری فایل پشتیبان", "رمز فایل پرو"), titles)
        } else {
            assertEquals(listOf("درخواست فایل پشتیبان", "بارگذاری فایل پشتیبان"), titles)
            assertFalse(titles.contains("رمز فایل پرو"))
        }
    }

    @Test
    fun broadcast_label_is_the_send_action() {
        assertEquals("ارسال پیام همگانی", string(R.string.support_broadcasts))
    }

    @Test
    fun settings_opens_one_backup_page_and_does_not_repeat_the_actions() {
        val settings = launch(SettingsActivity::class.java)
        val titles = itemTitles(settings)
        assertEquals(1, titles.count { it == "فایل پشتیبان" })
        assertFalse(titles.contains("درخواست فایل پشتیبان"))
        assertFalse(titles.contains("بارگذاری فایل پشتیبان"))
        assertFalse(titles.contains("رمز فایل پرو"))
        assertEquals(titles.size, titles.toSet().size)
        if (BuildConfig.IS_PRO) {
            assertTrue(titles.any { it.contains("لایسنس") })
            assertTrue(titles.contains("صندوق پیام‌ها"))
        } else {
            assertFalse(titles.any { it.contains("لایسنس") })
            assertFalse(titles.any { it.contains("صندوق") || it.contains("تیکت") || it.contains("پشتیبانی") })
        }
        shot(settings, "settings")

        row(settings, "فایل پشتیبان").performClick()
        val next = shadowOf(settings).nextStartedActivity
        assertEquals(BackupFilesActivity::class.java.name, next.component?.className)
        val page = launch(BackupFilesActivity::class.java)
        assertEquals(
            BackupFilesActivity.titles(BuildConfig.IS_PRO).map { page.getString(it) },
            itemTitles(page)
        )
        shot(page, "backup")
    }

    @Test
    fun about_and_license_keep_a_single_inbox_entry() {
        val about = launch(AboutActivity::class.java)
        val licenseBtn = about.findViewById<View>(R.id.btnLicense)
        val messageBox = about.findViewById<View>(R.id.boxMessage)
        val message = about.findViewById<TextView>(R.id.btnMessage)
        if (BuildConfig.IS_PRO) {
            assertEquals(View.GONE, licenseBtn.visibility)
            assertEquals(View.GONE, messageBox.visibility)
        } else {
            assertEquals(View.VISIBLE, licenseBtn.visibility)
            assertEquals(View.VISIBLE, messageBox.visibility)
            assertEquals("تیکت پشتیبانی", message.text.toString())
            licenseBtn.performClick()
            assertEquals(
                LicenseActivity::class.java.name,
                shadowOf(about).nextStartedActivity.component?.className
            )
            message.performClick()
            assertEquals(
                ChatActivity::class.java.name,
                shadowOf(about).nextStartedActivity.component?.className
            )
        }
        shot(about, "about")

        val license = launch(LicenseActivity::class.java)
        assertFalse(visibleButtonText(license).any { it.contains("صندوق پیام") })
        shot(license, "license")

        val inbox = android.view.LayoutInflater.from(about).inflate(R.layout.activity_inbox, null)
        assertEquals("ارسال پیام همگانی", inbox.findViewById<TextView>(R.id.btnBroadcastChat).text.toString())
    }

    private fun string(id: Int): String = RuntimeEnvironment.getApplication().getString(id)

    private fun <T : AppCompatActivity> launch(type: Class<T>): T =
        Robolectric.buildActivity(type).setup().get()

    private fun itemTitles(activity: Activity): List<String> {
        val out = mutableListOf<String>()
        walk(activity.window.decorView) { v ->
            if (v.id == R.id.tvItemTitle && v is TextView && v.visibility == View.VISIBLE) out.add(v.text.toString())
        }
        return out
    }

    private fun visibleButtonText(activity: Activity): List<String> {
        val out = mutableListOf<String>()
        walk(activity.window.decorView) { v ->
            if (v is TextView && v.visibility == View.VISIBLE && v.text.isNotBlank() && v.id != View.NO_ID) {
                if (v.javaClass.name.contains("MaterialButton") || v.javaClass.name.contains("Button")) out.add(v.text.toString())
            }
        }
        return out
    }

    private fun row(activity: Activity, title: String): View {
        lateinit var found: TextView
        walk(activity.window.decorView) { v ->
            if (v.id == R.id.tvItemTitle && v is TextView && v.text.toString() == title) found = v
        }
        var current: View = found
        while (current.parent is View && (current.parent as View).id != R.id.llItems) current = current.parent as View
        return current
    }

    private fun walk(view: View, visit: (View) -> Unit) {
        visit(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) walk(view.getChildAt(i), visit)
        }
    }

    private fun shot(activity: Activity, name: String) {
        val root = activity.window.decorView
        val width = root.width.takeIf { it > 0 } ?: 1080
        val height = root.height.takeIf { it > 0 } ?: 1920
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        val dir = File("/tmp/virapay-ui/${if (BuildConfig.IS_PRO) "pro" else "regular"}")
        dir.mkdirs()
        FileOutputStream(File(dir, "$name.png")).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, "$name.txt").writeText(buildString {
            appendLine("$width x $height")
            walk(root) { v ->
                if (v is TextView && v.text.isNotBlank()) {
                    appendLine("${v.visibility} ${v.left},${v.top},${v.width}x${v.height} ${v.currentTextColor} ${v.text}")
                }
            }
        })
    }
}
