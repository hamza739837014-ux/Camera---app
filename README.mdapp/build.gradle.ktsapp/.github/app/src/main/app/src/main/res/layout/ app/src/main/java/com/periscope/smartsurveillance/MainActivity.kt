package com.periscope.smartsurveillance

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.periscope.smartsurveillance.databinding.ActivityMainBinding
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var isCameraMode = true
    private var visionMode = 0 // 0: عادي, 1: ليلي, 2: حراري برمجي
    private var isServerRunning = false
    private var isFullScreenSlot1 = false

    // مفتاح تشفير الجلسة المشترك (AES-256-GCM)
    private val sharedPassphrase = "PERISCOPE_SECURE_LOCAL_KEY_2026"
    private var latestFrameBytes: ByteArray? = null
    private var motionDetectedFlag = false

    // نظام الإنذار الصوتي
    private var alarmRingtone: Ringtone? = null
    private var lastUserInteractionTime = 0L

    // تحليل الحركة (Frame Differencing)
    private var previousLuma: ByteArray? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        if (perms[Manifest.permission.CAMERA] == true) {
            startCamera()
        } else {
            Toast.makeText(this, "يرجى منح صلاحية الكاميرا لتشغيل المراقبة", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupUiListeners()
        requestRequiredPermissions()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        // تسجيل تفاعل المستخدم مع الشاشة لمعرفة أنه يتابع البث مباشرة
        lastUserInteractionTime = System.currentTimeMillis()
        stopAlarmSound()
        return super.dispatchTouchEvent(ev)
    }

    private fun requestRequiredPermissions() {
        val required = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        if (required.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) {
            startCamera()
        } else {
            permissionLauncher.launch(required)
        }
    }

    private fun setupUiListeners() {
        // التبديل بين وضع الكاميرا (مرسل) ووضع شاشة المتابعة (مستقبل)
        binding.btnSwitchMode.setOnClickListener {
            isCameraMode = !isCameraMode
            if (isCameraMode) {
                binding.containerCameraMode.visibility = View.VISIBLE
                binding.containerMonitorMode.visibility = View.GONE
                binding.btnSwitchMode.text = "تبديل إلى شاشة المتابعة"
                startCamera()
            } else {
                binding.containerCameraMode.visibility = View.GONE
                binding.containerMonitorMode.visibility = View.VISIBLE
                binding.btnSwitchMode.text = "تبديل إلى وضع الكاميرا"
            }
        }

        // تبديل أوضاع الرؤية (عادي -> ليلي -> حراري برمجي)
        binding.btnVisionMode.setOnClickListener {
            visionMode = (visionMode + 1) % 3
            when (visionMode) {
                0 -> {
                    binding.btnVisionMode.setText(R.string.vision_normal)
                    binding.visionOverlay.setBackgroundColor(Color.TRANSPARENT)
                }
                1 -> {
                    binding.btnVisionMode.setText(R.string.vision_night)
                    binding.visionOverlay.setBackgroundColor(Color.argb(95, 0, 255, 65))
                }
                2 -> {
                    binding.btnVisionMode.setText(R.string.vision_thermal)
                    binding.visionOverlay.setBackgroundColor(Color.argb(110, 255, 69, 0))
                }
            }
        }

        // تشغيل خادم البث المحلي المشفر (Wi-Fi / Hotspot)
        binding.btnStartServer.setOnClickListener {
            if (!isServerRunning) {
                isServerRunning = true
                binding.btnStartServer.text = "البث المحلي نشط..."
                startLocalEncryptedStreamServer()
            }
        }

        // الاتصال بهاتف كاميرا من شاشة المتابعة
        binding.btnConnectCam.setOnClickListener {
            val ip = binding.etServerIp.text.toString().trim()
            if (ip.isNotEmpty()) {
                connectToCameraStream(ip)
            } else {
                Toast.makeText(this, "أدخل عنوان IP لهاتف الكاميرا أولاً", Toast.LENGTH_SHORT).show()
            }
        }

        // تكبير أو تصغير شاشة الكاميرا 1 (ملء الشاشة / عرض مقسم)
        binding.camSlot1.setOnClickListener {
            isFullScreenSlot1 = !isFullScreenSlot1
            val visibility = if (isFullScreenSlot1) View.GONE else View.VISIBLE
            binding.camSlot2.visibility = visibility
            binding.camSlot3.visibility = visibility
            binding.camSlot4.visibility = visibility
            binding.tvCam1Label.text = if (isFullScreenSlot1) "كاميرا 1 (ملء الشاشة - انقر للتقسيم)" else "كاميرا 1 (انقر للتكبير)"
        }

        binding.switchAlarm.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked) stopAlarmSound()
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }

            val imageAnalyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor) { imageProxy ->
                        processFrameAndDetectMotion(imageProxy)
                    }
                }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageAnalyzer
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processFrameAndDetectMotion(image: ImageProxy) {
        val buffer: ByteBuffer = image.planes[0].buffer
        val data = ByteArray(buffer.remaining())
        buffer.get(data)

        // حساب الفارق في السطوع لاكتشاف الحركة في المساحات الواسعة
        var diffPixels = 0
        previousLuma?.let { prev ->
            val len = minOf(data.size, prev.size)
            for (i in 0 until len step 16) {
                val delta = abs((data[i].toInt() and 0xFF) - (prev[i].toInt() and 0xFF))
                if (delta > 45) diffPixels++
            }
        }
        previousLuma = data

        val threshold = (data.size / 16) * 0.06
        val detected = diffPixels > threshold
        motionDetectedFlag = detected

        // تحويل الإطار إلى JPEG مضغوط للبث عبر الشبكة المحلية
        image.toBitmap()?.let { bmp ->
            val scaled = Bitmap.createScaledBitmap(bmp, 480, 360, false)
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 60, baos)
            latestFrameBytes = baos.toByteArray()
        }

        runOnUiThread {
            if (detected) {
                binding.tvMotionBanner.setText(R.string.motion_alert)
                binding.tvMotionBanner.setBackgroundColor(Color.argb(220, 220, 38, 38))
            } else {
                binding.tvMotionBanner.setText(R.string.status_safe)
                binding.tvMotionBanner.setBackgroundColor(Color.argb(200, 30, 41, 59))
            }
        }
        image.close()
    }

    // خادم البث المشفر على الشبكة المحلية (منفذ 8989)
    private fun startLocalEncryptedStreamServer() {
        scope.launch {
            try {
                val serverSocket = ServerSocket(8989)
                while (isServerRunning) {
                    val client = serverSocket.accept()
                    launch { handleClientStream(client) }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private suspend fun handleClientStream(socket: Socket) {
        try {
            val out = DataOutputStream(socket.getOutputStream())
            while (isServerRunning && !socket.isClosed) {
                val frame = latestFrameBytes
                if (frame != null) {
                    val encrypted = encryptAesGcm(frame)
                    out.writeBoolean(motionDetectedFlag)
                    out.writeInt(encrypted.size)
                    out.write(encrypted)
                    out.flush()
                }
                delay(100) // ~10 إطارات في الثانية لتوفير النطاق والبطارية
            }
        } catch (e: Exception) {
            socket.close()
        }
    }

    // عميل الاستقبال في شاشة المتابعة
    private fun connectToCameraStream(serverIp: String) {
        scope.launch {
            try {
                val socket = Socket(serverIp, 8989)
                val input = DataInputStream(socket.getInputStream())
                withContext(Dispatchers.Main) {
                    binding.tvNetworkStatus.text = "متصل بالكاميرا ($serverIp) • قناة مشفرة AES-256"
                }
                while (!socket.isClosed) {
                    val isAlert = input.readBoolean()
                    val length = input.readInt()
                    val encryptedBytes = ByteArray(length)
                    input.readFully(encryptedBytes)

                    val decrypted = decryptAesGcm(encryptedBytes)
                    val bitmap = BitmapFactory.decodeByteArray(decrypted, 0, decrypted.size)

                    withContext(Dispatchers.Main) {
                        binding.ivCam1.setImageBitmap(bitmap)
                        if (isAlert) {
                            binding.camSlot1.setBackgroundColor(Color.RED)
                            triggerSmartAlarm()
                        } else {
                            binding.camSlot1.setBackgroundColor(Color.parseColor("#1E293B"))
                        }
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "تعذر الاتصال بالكاميرا: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // منطق الإنذار الذكي مع كتم الصوت أثناء المتابعة المباشرة
    private fun triggerSmartAlarm() {
        if (!binding.switchAlarm.isChecked) return

        val isActivelyWatching = (System.currentTimeMillis() - lastUserInteractionTime) < 15_000L
        if (binding.cbMuteWhileWatching.isChecked && isActivelyWatching) {
            // المستخدم يتابع الشاشة حالياً -> كتم الصوت لتجنب الإزعاج
            return
        }

        if (alarmRingtone?.isPlaying == true) return
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        alarmRingtone = RingtoneManager.getRingtone(this, uri)?.apply {
            audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .build()
            play()
        }
    }

    private fun stopAlarmSound() {
        alarmRingtone?.stop()
    }

    // دوال التشفير AES-256-GCM لحماية البث من الاعتراض
    private fun getSecretKey(): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256")
        val keyBytes = digest.digest(sharedPassphrase.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(keyBytes, "AES")
    }

    private fun encryptAesGcm(plainData: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getSecretKey())
        val iv = cipher.iv
        val cipherText = cipher.doFinal(plainData)
        return ByteArray(iv.size + cipherText.size).apply {
            System.arraycopy(iv, 0, this, 0, iv.size)
            System.arraycopy(cipherText, 0, this, iv.size, cipherText.size)
        }
    }

    private fun decryptAesGcm(encryptedData: ByteArray): ByteArray {
        val iv = encryptedData.copyOfRange(0, 12)
        val cipherText = encryptedData.copyOfRange(12, encryptedData.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getSecretKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(cipherText)
    }

    override fun onDestroy() {
        super.onDestroy()
        isServerRunning = false
        stopAlarmSound()
        scope.cancel()
        cameraExecutor.shutdown()
    }
}
