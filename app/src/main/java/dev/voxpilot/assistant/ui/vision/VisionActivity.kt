package dev.voxpilot.assistant.ui.vision

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.voxpilot.assistant.R
import dev.voxpilot.assistant.live.LiveSession
import dev.voxpilot.assistant.services.ForegroundVoiceService
import dev.voxpilot.assistant.utils.Constants
import dev.voxpilot.assistant.utils.prefs
import dev.voxpilot.assistant.utils.toast
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Vision Mode: VoxPilot's own camera. About once a second a small JPEG of the camera view goes to
 * the live Gemini session (same channel as the screen feed), so she can see what is in front of the
 * phone and name / describe every object. The user talks normally ("samne kya hai?") or taps Scan.
 */
class VisionActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "VisionActivity"
        private const val CAM_PERM = 301
        private const val FRAME_INTERVAL_MS = 1000L
        private const val MAX_EDGE = 768
        const val ACTION_CLOSE = "VoxPilot_CLOSE_VISION"

        /** True while the camera screen is open (the screen feed pauses itself meanwhile). */
        @Volatile var isOpen = false
            private set

        private const val INTRO =
            "[VISION MODE ON] Ab tumhe phone ke camera ki live video mil rahi hai. Camera mein jo dikh raha hai " +
            "uske main objects pehchano aur 1-2 chhoti lines mein batao. Sirf wahi bolo jo sach mein dikh raha hai, guess mat karo. " +
            "Iske baad user jo puche (kya hai, kaun sa brand, kitne hain, text padho, rang...) camera dekh kar jawab do."

        private const val SCAN =
            "Abhi camera mein jo dikh raha hai use dhyan se scan karo: har object ka naam batao, aur agar koi text, brand, " +
            "ya label dikhe to wo bhi padho. Chhota aur saaf jawab do."
    }

    private lateinit var previewView: PreviewView
    private lateinit var caption: TextView
    private lateinit var status: TextView

    private var cameraProvider: ProcessCameraProvider? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private lateinit var analysisExecutor: ExecutorService
    @Volatile private var lastFrameAt = 0L
    private var introSent = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_CLOSE -> finish()
                "VoxPilot_RESPONSE" -> intent.getStringExtra("text")?.let { caption.text = it }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_vision)
        analysisExecutor = Executors.newSingleThreadExecutor()

        previewView = findViewById(R.id.previewView)
        caption = findViewById(R.id.captionText)
        status = findViewById(R.id.visionStatus)

        findViewById<ImageButton>(R.id.closeBtn).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.flipBtn).setOnClickListener {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT
            else CameraSelector.LENS_FACING_BACK
            bindCamera()
        }
        findViewById<Button>(R.id.scanBtn).setOnClickListener {
            if (LiveSession.isActive) {
                LiveSession.sendText(SCAN)
                caption.text = "Scan kar rahi hoon..."
            } else {
                toast("VoxPilot abhi connect ho rahi hai...")
            }
        }

        val filter = IntentFilter().apply { addAction(ACTION_CLOSE); addAction("VoxPilot_RESPONSE") }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }

        ensureSession()
        if (hasCameraPermission()) startCamera()
        else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), CAM_PERM)
    }

    override fun onResume() {
        super.onResume()
        isOpen = true
    }

    override fun onPause() {
        super.onPause()
        isOpen = false
    }

    override fun onDestroy() {
        super.onDestroy()
        isOpen = false
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
        cameraProvider?.unbindAll()
        analysisExecutor.shutdown()
        if (introSent && LiveSession.isActive) {
            LiveSession.sendText("[VISION MODE OFF] Camera band ho gaya. Ab camera ki video nahi aayegi.")
        }
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != CAM_PERM) return
        if (hasCameraPermission()) startCamera()
        else {
            toast("Vision Mode ke liye camera permission chahiye")
            finish()
        }
    }

    /** Starts VoxPilot's live session if needed, then tells her vision mode is on. */
    private fun ensureSession() {
        if (!ForegroundVoiceService.isRunning || !LiveSession.isActive) {
            val apiKey = prefs().getString(Constants.KEY_API_KEY, "") ?: ""
            if (apiKey.isEmpty()) {
                caption.text = "Pehle Settings mein Gemini API key daalo."
                return
            }
            ContextCompat.startForegroundService(this, Intent(this, ForegroundVoiceService::class.java))
        }
        lifecycleScope.launch {
            status.text = "Connecting..."
            repeat(60) {
                if (LiveSession.isActive) {
                    delay(600) // let the setup handshake finish before the first message
                    status.text = "Vision Mode • Live"
                    if (!introSent) {
                        introSent = true
                        LiveSession.sendText(INTRO)
                    }
                    return@launch
                }
                delay(250)
            }
            status.text = "Vision Mode • offline"
            caption.text = "VoxPilot connect nahi ho payi. Internet / API key check karo."
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        if (!provider.hasCamera(selector)) {
            toast("Ye camera available nahi hai")
            return
        }
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
        analysis.setAnalyzer(analysisExecutor) { image -> onFrame(image) }
        try {
            provider.unbindAll()
            provider.bindToLifecycle(this, selector, preview, analysis)
        } catch (e: Exception) {
            Log.e(TAG, "Camera bind failed", e)
            toast("Camera start nahi ho paya")
        }
    }

    /** Throttled: one compressed frame per [FRAME_INTERVAL_MS] goes to the live session. */
    private fun onFrame(image: ImageProxy) {
        try {
            val now = SystemClock.uptimeMillis()
            if (now - lastFrameAt < FRAME_INTERVAL_MS || !LiveSession.isActive || !isOpen) return
            lastFrameAt = now
            val jpeg = toJpeg(image) ?: return
            LiveSession.sendFrame(jpeg)
        } catch (e: Exception) {
            Log.w(TAG, "frame failed: ${e.message}")
        } finally {
            image.close()
        }
    }

    private fun toJpeg(image: ImageProxy): ByteArray? {
        val src = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        val scale = MAX_EDGE.toFloat() / maxOf(src.width, src.height)
        val m = Matrix().apply {
            if (scale < 1f) postScale(scale, scale)
            if (rotation != 0) postRotate(rotation.toFloat())
            if (lensFacing == CameraSelector.LENS_FACING_FRONT) postScale(-1f, 1f)
        }
        val bmp = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 60, out)
        if (bmp !== src) bmp.recycle()
        src.recycle()
        return out.toByteArray()
    }
}
