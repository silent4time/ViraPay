package ir.virapay.app

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "fa-rIR-w360dp-h800dp-xhdpi")
class LicenseIssueLockTest {

    @Before
    fun unlock() {
        Session.unlocked = true
        prefs().edit().clear().commit()
    }

    @After
    fun lock() {
        Session.unlocked = false
        prefs().edit().clear().commit()
    }

    @Test
    fun nothingSavedStartsEditable() {
        assertFalse(LicenseActivity.botsLocked(prefs()))
        val activity = openIssue()
        assertTrue(field(activity, R.id.etIssueTgToken).isEnabled)
        assertTrue(field(activity, R.id.etIssueTgChat).isEnabled)
        assertTrue(field(activity, R.id.etIssueBaleToken).isEnabled)
        assertTrue(field(activity, R.id.etIssueBaleChat).isEnabled)
        assertTrue(activity.findViewById<View>(R.id.btnUploadKey).isEnabled)
    }

    @Test
    fun aStoredSigningKeyAloneDoesNotLockTheBotFields() {
        prefs().edit().putString("key", "stored").commit()
        assertFalse(LicenseActivity.botsLocked(prefs()))
    }

    @Test
    fun settingsSavedBeforeTheLockOpenLocked() {
        prefs().edit().putString("tg_chat", "-1005852736561").commit()
        assertTrue(LicenseActivity.botsLocked(prefs()))
        val activity = openIssue()
        assertFalse(field(activity, R.id.etIssueTgToken).isEnabled)
        assertFalse(field(activity, R.id.etIssueTgChat).isEnabled)
        assertFalse(field(activity, R.id.etIssueBaleToken).isEnabled)
        assertFalse(field(activity, R.id.etIssueBaleChat).isEnabled)
        assertFalse(activity.findViewById<View>(R.id.btnUploadKey).isEnabled)
        assertEquals("-1005852736561", field(activity, R.id.etIssueTgChat).text.toString())
    }

    @Test
    fun blankStoredSettingsStayEditableUntilSave() {
        prefs().edit().putString("tg", "").putString("bale", "  ").commit()
        assertFalse(LicenseActivity.botsLocked(prefs()))
    }

    @Test
    fun saveLocksTheBotFieldsAndEditUnlocksThem() {
        val activity = openIssue()
        field(activity, R.id.etIssueTgToken).setText("tg-token")
        field(activity, R.id.etIssueTgChat).setText("-100")
        field(activity, R.id.etIssueBaleToken).setText("bale-token")
        field(activity, R.id.etIssueBaleChat).setText("bale-chat")
        activity.findViewById<View>(R.id.btnIssueSave).performClick()

        assertTrue(prefs().getBoolean(LicenseActivity.BOTS_LOCKED, false))
        assertEquals("tg-token", prefs().getString("tg", null))
        assertEquals("-100", prefs().getString("tg_chat", null))
        assertEquals("bale-token", prefs().getString("bale", null))
        assertEquals("bale-chat", prefs().getString("bale_chat", null))
        assertBotOptions(activity, enabled = false)
        assertTrue(field(activity, R.id.etIssueDevice).isEnabled)
        assertTrue(activity.findViewById<View>(R.id.btnIssue).isEnabled)
        assertTrue(activity.findViewById<View>(R.id.btnIssueSave).isEnabled)
        assertTrue(activity.findViewById<View>(R.id.btnIssueEdit).isEnabled)
        activity.findViewById<View>(R.id.btnUploadKey).performClick()
        assertNull(shadowOf(activity).nextStartedActivity)

        val again = openIssue()
        assertBotOptions(again, enabled = false)
        assertEquals("tg-token", field(again, R.id.etIssueTgToken).text.toString())

        again.findViewById<View>(R.id.btnIssueEdit).performClick()
        assertFalse(prefs().getBoolean(LicenseActivity.BOTS_LOCKED, true))
        assertBotOptions(again, enabled = true)
        assertEquals("tg-token", field(again, R.id.etIssueTgToken).text.toString())

        val third = openIssue()
        assertBotOptions(third, enabled = true)
        assertEquals("bale-chat", field(third, R.id.etIssueBaleChat).text.toString())
    }

    @Test
    fun saveAndEditSitBesideEachOther() {
        val activity = openIssue()
        val save = activity.findViewById<MaterialButton>(R.id.btnIssueSave)
        val edit = activity.findViewById<MaterialButton>(R.id.btnIssueEdit)
        assertEquals("ذخیره تنظیمات", save.text.toString())
        assertEquals("ویرایش", edit.text.toString())
        val row = save.parent as LinearLayout
        assertTrue(save.parent === edit.parent)
        assertEquals(LinearLayout.HORIZONTAL, row.orientation)
        val panel = activity.findViewById<View>(R.id.panelIssue)
        val width = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val height = View.MeasureSpec.makeMeasureSpec(4000, View.MeasureSpec.AT_MOST)
        panel.measure(width, height)
        panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
        assertTrue(save.width in 1 until panel.width)
        assertTrue(edit.width in 1 until panel.width)
        assertTrue(kotlin.math.abs(save.width - edit.width) <= 2)
        assertTrue(save.top < edit.bottom && edit.top < save.bottom)
        assertFalse(save.left < edit.right && edit.left < save.right)
        assertNotNull(save.layout)
        assertNotNull(edit.layout)
        assertEquals(0, save.layout.getEllipsisCount(0))
        assertEquals(0, edit.layout.getEllipsisCount(0))
    }

    private fun assertBotOptions(activity: AppCompatActivity, enabled: Boolean) {
        for (id in listOf(R.id.etIssueTgToken, R.id.etIssueTgChat, R.id.etIssueBaleToken, R.id.etIssueBaleChat)) {
            val field = field(activity, id)
            assertEquals(enabled, field.isEnabled)
            var parent = field.parent
            while (parent != null && parent !is TextInputLayout) parent = parent.parent
            assertEquals(enabled, (parent as TextInputLayout).isEnabled)
        }
        assertEquals(enabled, activity.findViewById<View>(R.id.btnUploadKey).isEnabled)
    }

    private fun field(activity: AppCompatActivity, id: Int): TextInputEditText =
        activity.findViewById(id)

    private fun openIssue(): LicenseActivity {
        val activity = Robolectric.buildActivity(LicenseActivity::class.java).setup().get()
        if (!BuildConfig.IS_PRO) activity.setupIssue()
        return activity
    }

    private fun prefs() =
        RuntimeEnvironment.getApplication().getSharedPreferences("virapay_issue", Context.MODE_PRIVATE)
}
