package com.infinity.couriertracker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Scans a courier barcode / QR and sends the tracking number to the Courier Desk program on the PC.
 * Nothing else is done on the phone - all entry happens on the desktop.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var resultText: TextView

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val netExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val scanner = BarcodeScanning.getClient()
    private val ui = Handler(Looper.getMainLooper())

    private var lastCode = ""
    private var lastTime = 0L
    @Volatile private var sending = false

    private val prefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }

    private val statusPoller = object : Runnable {
        override fun run() {
            refreshStatus()
            ui.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.previewView)
        statusText = findViewById(R.id.statusText)
        resultText = findViewById(R.id.resultText)
        findViewById<Button>(R.id.settingsBtn).setOnClickListener { showSettings() }

        if (prefs.getString("url", "").isNullOrBlank()) {
            showSettings()
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 10)
        }
    }

    override fun onResume() {
        super.onResume()
        ui.post(statusPoller)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(statusPoller)
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        netExecutor.shutdown()
        scanner.close()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 10 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            showResult("Camera permission is needed to scan", false)
        }
    }

    // ------------------------------------------------------------------ camera
    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(cameraExecutor) { proxy -> analyze(proxy) }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                showResult("Could not start camera: ${e.message}", false)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        if (media == null) {
            proxy.close()
            return
        }
        val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        scanner.process(image)
            .addOnSuccessListener { codes ->
                val value = codes.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue
                if (value != null) onCode(value.trim())
            }
            .addOnCompleteListener { proxy.close() }
    }

    private fun onCode(code: String) {
        val nowMs = System.currentTimeMillis()
        // ignore the same code seen again within 4 seconds, and don't overlap requests
        if (sending || (code == lastCode && nowMs - lastTime < 4000)) return
        lastCode = code
        lastTime = nowMs
        sending = true
        runOnUiThread { resultText.text = "Sending $code ..."; resultText.setBackgroundColor(Color.parseColor("#1B222B")) }
        netExecutor.execute {
            try {
                val body = JSONObject().put("code", code).put("device", Build.MODEL ?: "phone")
                val (status, text) = request("/api/scan", "POST", body.toString())
                val j = JSONObject(text)
                val ok = j.optBoolean("ok", false)
                showResult(j.optString("message", "HTTP $status"), ok)
            } catch (e: Exception) {
                showResult("Cannot reach PC. Same Wi-Fi? Check Settings.\n${e.message}", false)
            } finally {
                sending = false
            }
        }
    }

    // ------------------------------------------------------------------ network
    private fun request(path: String, method: String, json: String?): Pair<Int, String> {
        val base = prefs.getString("url", "")!!.trim().trimEnd('/')
        val token = prefs.getString("token", "")!!.trim()
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 4000
        conn.readTimeout = 6000
        conn.setRequestProperty("X-Token", token)
        if (json != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(json.toByteArray()) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: "{}"
        conn.disconnect()
        return Pair(code, text)
    }

    private fun refreshStatus() {
        if (prefs.getString("url", "").isNullOrBlank()) {
            statusText.text = "Open Settings and enter the PC address"
            return
        }
        netExecutor.execute {
            try {
                val (code, text) = request("/api/status", "GET", null)
                val j = JSONObject(text)
                runOnUiThread {
                    if (code == 401) {
                        statusText.text = "Wrong token - open Settings"
                    } else if (j.optBoolean("waiting")) {
                        val firm = j.optString("company")
                        statusText.text = "Waiting: ${j.optString("customer")}" + if (firm.isNotEmpty()) "  ($firm)" else ""
                    } else {
                        statusText.text = "Connected. No courier is waiting on the PC"
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { statusText.text = "PC not reachable (same Wi-Fi?)" }
            }
        }
    }

    // ------------------------------------------------------------------ ui helpers
    private fun showResult(message: String, ok: Boolean) {
        runOnUiThread {
            resultText.text = message
            resultText.setBackgroundColor(Color.parseColor(if (ok) "#14804A" else "#B3261E"))
            beep(ok)
            if (ok) refreshStatus()
        }
    }

    private fun beep(ok: Boolean) {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            tone.startTone(if (ok) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_NACK, 200)
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= 26) {
                vib?.vibrate(VibrationEffect.createOneShot(if (ok) 120 else 400, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(if (ok) 120 else 400)
            }
        } catch (_: Exception) {
        }
    }

    private fun showSettings() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, 0) }
        val url = EditText(this).apply {
            hint = "http://192.168.1.10:5000"
            setText(prefs.getString("url", ""))
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        val token = EditText(this).apply {
            hint = "Token shown on the PC (Phone setup)"
            setText(prefs.getString("token", ""))
        }
        box.addView(url)
        box.addView(token)
        AlertDialog.Builder(this)
            .setTitle("Courier Desk on PC")
            .setMessage("Both are shown on the PC under \"Phone setup\".")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                var u = url.text.toString().trim()
                if (u.isNotEmpty() && !u.startsWith("http")) u = "http://$u"
                prefs.edit().putString("url", u).putString("token", token.text.toString().trim()).apply()
                refreshStatus()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
