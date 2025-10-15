package com.example.myapplication

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {
    private var server: SimpleServer? = null

    private lateinit var reportLauncher: ActivityResultLauncher<Intent>


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // --- BUG REPORT FEATURE START ---
        // Google Form link for bug reporting
        val formUrl = "https://docs.google.com/forms/d/e/1FAIpQLScCeDSpzGq_YHHYQAXltvINxlaZKuIYlqBLhM5bh1KEN1iu-A/viewform?usp=header"
        val entryId = "1093938144" // replace with your actual Google Form field ID

        // Register the voice report launcher
        reportLauncher = IssueReporter.register(this, formUrl, entryId)

        // Bind the "Report Issue" button
        findViewById<Button>(R.id.btnReport).setOnClickListener {
            IssueReporter.startVoiceReport(this, reportLauncher)
        }
        // --- BUG REPORT FEATURE END ---


        val ip = getLocalIpAddress()
        val url = "http://$ip:53398"

        val ipTextView = findViewById<TextView>(R.id.ipTextView)
        ipTextView.text = "Web Server Running at:\n$url"

        val qrImageView = findViewById<ImageView>(R.id.qrImageView)
        qrImageView.setImageBitmap(generateQrCode(url))

        // ⬇️ Buttons
        findViewById<Button>(R.id.btnOpenBrowser).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                Toast.makeText(this, "No browser found", Toast.LENGTH_SHORT).show()
            }
        }

        // 🎤 Bind Report button to voice reporter
        findViewById<Button>(R.id.btnReport).setOnClickListener {
            IssueReporter.startVoiceReport(this, reportLauncher)
        }

        findViewById<Button>(R.id.btnExit).setOnClickListener {
            try { server?.stop() } catch (_: Exception) {}
            finishAndRemoveTask()
        }

        server = SimpleServer(this)
        server?.start()
    }

    override fun onStart() {
        super.onStart()
        if (!UnlockManager.isUnlockedForToday(this)) {
            startActivity(Intent(this, UnlockActivity::class.java))
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        server?.stop()
    }

    private fun getLocalIpAddress(): String {
        val interfaces = NetworkInterface.getNetworkInterfaces()
        for (intf in interfaces) {
            val addrs = intf.inetAddresses
            for (addr in addrs) {
                if (!addr.isLoopbackAddress && addr is Inet4Address) {
                    return addr.hostAddress ?: ""
                }
            }
        }
        return "127.0.0.1"
    }

    private fun generateQrCode(text: String): Bitmap {
        val size = 512
        val bits = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bmp.setPixel(x, y, if (bits.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            }
        }
        return bmp
    }
}
