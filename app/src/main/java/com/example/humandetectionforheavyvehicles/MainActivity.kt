
package com.example.humandetectionforheavyvehicles

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.RingtoneManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : ComponentActivity() {

    private lateinit var objectDetector: ObjectDetector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            objectDetector = ObjectDetector(this, "yolo11n_float32.tflite")
            Log.d("MainActivity", "ObjectDetector initialized successfully")
        } catch (e: Exception) {
            Log.e("MainActivity", "Error initializing ObjectDetector", e)
            setContent {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Error: Could not load model. Check logs.\n${e.message}")
                }
            }
            return
        }

        setContent {
            DetectionScreen(objectDetector)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            objectDetector.close()
        } catch (e: Exception) {
            Log.e("MainActivity", "Error closing detector", e)
        }
    }
}

@Composable
fun DetectionScreen(objectDetector: ObjectDetector) {
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var detectionStatus by remember { mutableStateOf("CONNECTING") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isPlayingSound by remember { mutableStateOf(false) }
    var connectionAttempts by remember { mutableStateOf(0) }

    var detectionHistory by remember { mutableStateOf(listOf<Boolean>()) }
    val HISTORY_SIZE = 1 // Set to 1 to react to every frame

    val context = LocalContext.current
    val esp32CamUrl = "http://10.131.75.190/capture"

    var isConnected by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (isActive) {
            try {
                val loadedBitmap = withContext(Dispatchers.IO) {
                    fetchImageOptimized(esp32CamUrl)
                }

                if (loadedBitmap != null) {
                    if (!isConnected) {
                        isConnected = true
                        connectionAttempts = 0
                        Log.d("MainActivity", "Connected to ESP32-CAM")
                    }

                    bitmap = loadedBitmap
                    errorMessage = null

                    val isDetected = withContext(Dispatchers.Default) {
                        try {
                            // Correctly calling the 'detect' method which returns a Boolean
                            objectDetector.detect(loadedBitmap)
                        } catch (e: Exception) {
                            Log.e("MainActivity", "Detection error", e)
                            false
                        }
                    }

                    // Simplified logic to update on every frame
                    detectionStatus = if (isDetected) "DETECTED" else "NOT_DETECTED"

                    delay(if (isConnected) 400 else 800)

                } else {
                    throw Exception("Empty frame received")
                }

            } catch (e: Exception) {
                isConnected = false
                connectionAttempts++

                val errorDetail = when {
                    e.message?.contains("timeout") == true -> "Connection timeout"
                    e.message?.contains("refused") == true -> "Connection refused"
                    e.message?.contains("host") == true -> "Cannot reach camera"
                    else -> "Connection error"
                }

                Log.e("MainActivity", "$errorDetail (Attempt $connectionAttempts)", e)
                errorMessage = "$errorDetail\nAttempt: $connectionAttempts\nCheck: WiFi connected?\nIP: $esp32CamUrl"
                detectionStatus = "CONNECTING"

                val retryDelay = minOf(1000L * connectionAttempts, 5000L)
                delay(retryDelay)
            }
        }
    }

    LaunchedEffect(detectionStatus) {
        if (detectionStatus == "DETECTED" && !isPlayingSound) {
            isPlayingSound = true
            withContext(Dispatchers.IO) {
                try {
                    Log.d("MainActivity", "Playing alert sound")
                    val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                    val ringtone = RingtoneManager.getRingtone(context, alarmUri)

                    if (!ringtone.isPlaying) {
                        ringtone.play()
                        delay(2500)
                        ringtone.stop()
                    }
                } catch (e: Exception) {
                    Log.e("MainActivity", "Sound error", e)
                } finally {
                    isPlayingSound = false
                }
            }
        } else if (detectionStatus != "DETECTED") {
            isPlayingSound = false
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        bitmap?.let {
            Image(bitmap = it.asImageBitmap(), contentDescription = "Live stream", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } ?: Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (errorMessage == null) Text("Connecting to ESP32-CAM...", color = Color.White, fontSize = 18.sp)
        }

        errorMessage?.let { error ->
            Text(text = error, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp, textAlign = TextAlign.Center, modifier = Modifier.align(Alignment.Center).background(Color.Red.copy(alpha = 0.9f)).padding(20.dp).fillMaxWidth(0.9f))
        }

        if (errorMessage == null && isConnected) {
            val (bannerText, bannerColor) = when(detectionStatus) {
                "DETECTED" -> "⚠️ HUMAN DETECTED ⚠️" to Color.Red
                "NOT_DETECTED" -> "✓ Area Clear" to Color(0xFF1B5E20)
                else -> "Initializing..." to Color.Gray
            }

            Text(text = bannerText, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 22.sp, textAlign = TextAlign.Center, modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().background(bannerColor).padding(vertical = 14.dp))

            // Confidence score display is removed as the new detector doesn't provide it
        }
    }
}

private fun fetchImageOptimized(urlString: String): Bitmap? {
    var connection: HttpURLConnection? = null
    try {
        val url = URL(urlString)
        connection = url.openConnection() as HttpURLConnection
        connection.apply {
            requestMethod = "GET"
            connectTimeout = 3000
            readTimeout = 3000
            setRequestProperty("Connection", "keep-alive")
            doInput = true
        }
        connection.connect()
        if (connection.responseCode == HttpURLConnection.HTTP_OK) {
            BufferedInputStream(connection.inputStream).use { inputStream -> return BitmapFactory.decodeStream(inputStream) }
        } else {
            Log.e("FetchImage", "HTTP ${connection.responseCode}")
            return null
        }
    } catch (e: Exception) {
        Log.e("FetchImage", "Fetch failed: ${e.message}")
        throw e
    } finally {
        connection?.disconnect()
    }
}
