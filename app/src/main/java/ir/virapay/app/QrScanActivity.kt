package ir.virapay.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.CaptureManager
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.ScanOptions
import kotlin.concurrent.thread

/**
 * The only QR scanner of the app (used by every «اسکن بارکد»): live camera plus «🖼️ انتخاب از گالری».
 *
 * Orientation follows the phone (manifest: screenOrientation="user"): portrait when held upright or when
 * rotation is locked in portrait, landscape when turned with rotation unlocked. It is launched through
 * ZXing's ScanContract with [options], so the caller gets the same result as for the stock scanner.
 * The scanned text is never logged.
 */
class QrScanActivity : BaseActivity() {

    /** Called from the scan results of a shop dialog; the parent screen is already unlocked. */
    override val requiresUnlock: Boolean = false

    private var capture: CaptureManager? = null
    private var barcodeView: DecoratedBarcodeView? = null
    private lateinit var tvNoCamera: TextView
    private lateinit var btnGallery: View
    private var resumed = false
    private var decoding = false
    private var savedState: Bundle? = null

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showNoCamera()
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) decodePicked(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_qr_scan)
        savedState = savedInstanceState
        barcodeView = findViewById(R.id.zxing_barcode_scanner)
        tvNoCamera = findViewById(R.id.tvNoCamera)
        btnGallery = findViewById(R.id.btnGallery)

        findViewById<View>(R.id.btnClose).setOnClickListener { cancel() }
        btnGallery.setOnClickListener { pickImage.launch("image/*") }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        if (capture != null) return
        val view = barcodeView ?: return
        tvNoCamera.visibility = View.GONE
        view.visibility = View.VISIBLE
        val cm = CaptureManager(this, view)
        cm.initializeFromIntent(intent, savedState)
        cm.decode()
        capture = cm
        if (resumed) cm.onResume()
    }

    /** Camera not allowed: the gallery still works. */
    private fun showNoCamera() {
        barcodeView?.visibility = View.GONE
        tvNoCamera.visibility = View.VISIBLE
    }

    private fun decodePicked(uri: Uri) {
        if (decoding) return
        decoding = true
        btnGallery.isEnabled = false
        val app = applicationContext
        thread {
            val text = try {
                QrImageDecoder.decodeUri(app, uri)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                decoding = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnGallery.isEnabled = true
                if (text == null) {
                    toast(R.string.qr_gallery_not_found)
                } else {
                    val data = Intent()
                        .putExtra(Intents.Scan.RESULT, text)
                        .putExtra(Intents.Scan.RESULT_FORMAT, BarcodeFormat.QR_CODE.toString())
                    setResult(RESULT_OK, data)
                    finish()
                }
            }
        }
    }

    private fun cancel() {
        setResult(RESULT_CANCELED, Intent().putExtra(Intents.Scan.MISSING_CAMERA_PERMISSION, false))
        finish()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        capture?.onResume()
    }

    override fun onPause() {
        resumed = false
        capture?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        capture?.onDestroy()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        capture?.onSaveInstanceState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        capture?.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        return barcodeView?.onKeyDown(keyCode, event) == true || super.onKeyDown(keyCode, event)
    }

    companion object {
        /** Options every scan button of the app uses: QR only, no beep, this activity, orientation left to the phone. */
        fun options(prompt: String): ScanOptions = ScanOptions()
            .setCaptureActivity(QrScanActivity::class.java)
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt(prompt)
            .setBeepEnabled(false)
            .setOrientationLocked(false)
    }
}
