
package com.example.humandetectionforheavyvehicles

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.RingtoneManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

class MainActivity : ComponentActivity() {

    private lateinit var objectDetector: ObjectDetector
    private val ESP32_AP_IP = "192.168.4.1"
    private val ESP32_CRED_PORT = 12346
    private val ESP32_UDP_PORT = 12345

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
            AppNavigation(objectDetector, this)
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

    fun sendCredentialsToESP32(ssid: String, password: String, callback: (Boolean, String) -> Unit) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val message = "ssid:${ssid}pass:${password}"
                val socket = DatagramSocket()
                socket.soTimeout = 5000
                
                val address = InetAddress.getByName(ESP32_AP_IP)
                val buffer = message.toByteArray()
                val packet = DatagramPacket(buffer, buffer.size, address, ESP32_CRED_PORT)
                
                socket.send(packet)
                socket.close()
                
                Log.d("MainActivity", "Credentials sent to ESP32-CAM")
                withContext(Dispatchers.Main) {
                    callback(true, "Credentials sent successfully! ESP32-CAM will restart and connect to your WiFi.")
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "Failed to send credentials", e)
                withContext(Dispatchers.Main) {
                    callback(false, "Failed to send credentials: ${e.message}")
                }
            }
        }
    }

    fun listenForESP32IP(onIPDiscovered: (String) -> Unit, onError: (String) -> Unit) {
        CoroutineScope(Dispatchers.IO).launch {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(ESP32_UDP_PORT)
                socket.soTimeout = 30000
                
                val buffer = ByteArray(256)
                val packet = DatagramPacket(buffer, buffer.size)
                
                Log.d("MainActivity", "Listening for ESP32-CAM IP on port $ESP32_UDP_PORT")
                
                while (isActive) {
                    try {
                        socket.receive(packet)
                        val message = String(packet.data, 0, packet.length)
                        Log.d("MainActivity", "Received UDP: $message")
                        
                        val json = JSONObject(message)
                        if (json.has("ip")) {
                            val ip = json.getString("ip")
                            Log.d("MainActivity", "Discovered ESP32-CAM IP: $ip")
                            withContext(Dispatchers.Main) {
                                onIPDiscovered(ip)
                            }
                            break
                        }
                    } catch (e: Exception) {
                        if (e is java.net.SocketTimeoutException) {
                            Log.d("MainActivity", "Timeout waiting for ESP32-CAM broadcast")
                            withContext(Dispatchers.Main) {
                                onError("Timeout: ESP32-CAM not found. Make sure it's connected to your hotspot.")
                            }
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "Error listening for ESP32-CAM", e)
                withContext(Dispatchers.Main) {
                    onError("Error: ${e.message}")
                }
            } finally {
                socket?.close()
            }
        }
    }
}

@Composable
fun AppNavigation(objectDetector: ObjectDetector, mainActivity: MainActivity) {
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("ESP32Config", Context.MODE_PRIVATE)
    
    var isConfigured by remember { mutableStateOf(prefs.getBoolean("configured", false)) }
    var esp32IpAddress by remember { mutableStateOf(prefs.getString("esp32_ip", "") ?: "") }
    
    if (!isConfigured || esp32IpAddress.isEmpty()) {
        ConfigurationScreen(
            onConfigured = { ip ->
                prefs.edit()
                    .putBoolean("configured", true)
                    .putString("esp32_ip", ip)
                    .apply()
                isConfigured = true
                esp32IpAddress = ip
            },
            mainActivity = mainActivity
        )
    } else {
        DetectionScreen(objectDetector, esp32IpAddress) {
            prefs.edit()
                .putBoolean("configured", false)
                .putString("esp32_ip", "")
                .apply()
            isConfigured = false
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfigurationScreen(
    onConfigured: (String) -> Unit,
    mainActivity: MainActivity
) {
    var hotspotSSID by remember { mutableStateOf("") }
    var hotspotPassword by remember { mutableStateOf("") }
    var discoveredIP by remember { mutableStateOf<String?>(null) }
    var statusMessage by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }
    var showSuccess by remember { mutableStateOf(false) }
    var isDiscovering by remember { mutableStateOf(false) }
    
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF1E1E1E))
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "ESP32-CAM Setup",
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
            
            Text(
                text = "Configure your ESP32-CAM WiFi credentials",
                fontSize = 14.sp,
                color = Color.Gray,
                textAlign = TextAlign.Center
            )
            
            Spacer(modifier = Modifier.height(16.dp))
            
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF2D2D2D))
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Step 1: Connect to ESP32-CAM",
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        fontSize = 16.sp
                    )
                    Text(
                        text = "• Connect to WiFi: ESP32CAM-Setup\n• Password: 12345678",
                        color = Color.LightGray,
                        fontSize = 14.sp
                    )
                }
            }
            
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF2D2D2D))
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(
                        text = "Step 2: Enter Your Hotspot Credentials",
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        fontSize = 16.sp
                    )
                    
                    OutlinedTextField(
                        value = hotspotSSID,
                        onValueChange = { hotspotSSID = it },
                        label = { Text("Hotspot SSID", color = Color.Gray) },
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF4CAF50),
                            unfocusedBorderColor = Color.Gray
                        ),
                        singleLine = true
                    )
                    
                    OutlinedTextField(
                        value = hotspotPassword,
                        onValueChange = { hotspotPassword = it },
                        label = { Text("Hotspot Password", color = Color.Gray) },
                        modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF4CAF50),
                            unfocusedBorderColor = Color.Gray
                        ),
                        singleLine = true
                    )
                    
                    Button(
                        onClick = {
                            if (hotspotSSID.isNotEmpty()) {
                                isLoading = true
                                statusMessage = "Sending credentials to ESP32-CAM..."
                                mainActivity.sendCredentialsToESP32(hotspotSSID, hotspotPassword) { success, message ->
                                    isLoading = false
                                    statusMessage = message
                                    showSuccess = success
                                    
                                    if (success) {
                                        isDiscovering = true
                                        statusMessage = "Waiting for ESP32-CAM to connect and broadcast IP..."
                                        
                                        mainActivity.listenForESP32IP(
                                            onIPDiscovered = { ip ->
                                                discoveredIP = ip
                                                isDiscovering = false
                                                statusMessage = "ESP32-CAM discovered at $ip"
                                            },
                                            onError = { error ->
                                                isDiscovering = false
                                                statusMessage = error
                                                showSuccess = false
                                            }
                                        )
                                    }
                                }
                            } else {
                                statusMessage = "Please enter a hotspot SSID"
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF4CAF50)
                        ),
                        enabled = !isLoading && !isDiscovering && hotspotSSID.isNotEmpty()
                    ) {
                        Text(
                            text = if (isLoading) "Sending..." else if (isDiscovering) "Discovering..." else "Send to ESP32-CAM",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
            
            if (isDiscovering) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2D2D2D))
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(
                            color = Color(0xFF4CAF50),
                            modifier = Modifier.size(48.dp)
                        )
                        Text(
                            text = "Discovering ESP32-CAM...",
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            fontSize = 16.sp
                        )
                        Text(
                            text = "Listening for IP broadcast on UDP port 12345",
                            color = Color.LightGray,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
            
            if (discoveredIP != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2D2D2D))
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text(
                            text = "✓ ESP32-CAM Discovered!",
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF4CAF50),
                            fontSize = 18.sp
                        )
                        
                        Text(
                            text = "IP Address: $discoveredIP",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium
                        )
                        
                        Button(
                            onClick = {
                                discoveredIP?.let { onConfigured(it) }
                            },
                            modifier = Modifier.fillMaxWidth().height(50.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2196F3)
                            )
                        ) {
                            Text(
                                text = "Start Detection",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
            
            if (statusMessage.isNotEmpty() && !isDiscovering) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = if (discoveredIP != null) Color(0xFF1B5E20) else if (showSuccess) Color(0xFF1B5E20) else Color(0xFFB71C1C)
                    )
                ) {
                    Text(
                        text = statusMessage,
                        color = Color.White,
                        modifier = Modifier.padding(16.dp),
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

private fun fetchRd03eStatus(urlString: String): Rd03eStatus {
    var connection: HttpURLConnection? = null
    return try {
        val url = URL(urlString)
        connection = url.openConnection() as HttpURLConnection
        connection.apply {
            requestMethod = "GET"
            connectTimeout = 2000
            readTimeout = 2000
            setRequestProperty("Accept", "application/json")
            doInput = true
        }

        connection.connect()

        if (connection.responseCode == HttpURLConnection.HTTP_OK) {
            val payload = connection.inputStream.bufferedReader().use { it.readText() }
            val status = parseRd03ePayload(payload)
            status.copy(rawPayload = payload)
        } else {
            val message = "HTTP ${connection.responseCode}"
            Rd03eStatus(detected = null, error = message, rawPayload = null)
        }
    } catch (e: Exception) {
        Log.e("FetchRd03E", "Failed to fetch sensor status", e)
        Rd03eStatus(detected = null, error = e.message ?: "Unknown error", rawPayload = null)
    } finally {
        connection?.disconnect()
    }
}

private fun parseRd03ePayload(payload: String): Rd03eStatus {
    return try {
        val json = JSONObject(payload)

        val detectedKeys = listOf("human_detected", "humanDetected", "detected")
        val detectedValue = detectedKeys.firstNotNullOfOrNull { key ->
            if (json.has(key)) json.optBoolean(key, false) else null
        }

        val errorKeys = listOf("error", "message")
        val errorValue = errorKeys.firstNotNullOfOrNull { key ->
            if (json.has(key)) json.optString(key, null) else null
        }

        Rd03eStatus(
            detected = detectedValue,
            error = errorValue,
            rawPayload = null
        )
    } catch (e: Exception) {
        Log.e("ParseRd03E", "Failed to parse payload: $payload", e)
        Rd03eStatus(detected = null, error = "Parse error", rawPayload = payload)
    }
}

private data class Rd03eStatus(
    val detected: Boolean?,
    val error: String?,
    val rawPayload: String?
)

@Composable
fun DetectionScreen(objectDetector: ObjectDetector, esp32IpAddress: String, onReconfigure: () -> Unit) {
    val STATUS_CONNECTING = "CONNECTING"
    val STATUS_ALERT = "ALERT"
    val STATUS_POTENTIAL = "POTENTIAL"
    val STATUS_CLEAR = "CLEAR"

    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var detectionStatus by remember { mutableStateOf(STATUS_CONNECTING) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isPlayingSound by remember { mutableStateOf(false) }
    var connectionAttempts by remember { mutableStateOf(0) }
    var visionDetected by remember { mutableStateOf(false) }
    var rd03eDetected by remember { mutableStateOf<Boolean?>(null) }
    var rd03eErrorMessage by remember { mutableStateOf<String?>(null) }
    var rd03eRawPayload by remember { mutableStateOf<String?>(null) }

    val context = LocalContext.current
    val esp32CamUrl = "http://$esp32IpAddress/capture"
    val rd03eUrl = "http://$esp32IpAddress/rd03e" // TODO: adjust path to match ESP32 endpoint

    var isConnected by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (isActive) {
            try {
                val (loadedBitmap, sensorStatus) = withContext(Dispatchers.IO) {
                    coroutineScope {
                        val imageDeferred = async { fetchImageOptimized(esp32CamUrl) }
                        val sensorDeferred = async { fetchRd03eStatus(rd03eUrl) }
                        imageDeferred.await() to sensorDeferred.await()
                    }
                }

                if (loadedBitmap != null) {
                    if (!isConnected) {
                        isConnected = true
                        connectionAttempts = 0
                        Log.d("MainActivity", "Connected to ESP32-CAM")
                    }

                    bitmap = loadedBitmap
                    errorMessage = null

                    rd03eDetected = sensorStatus.detected
                    rd03eErrorMessage = sensorStatus.error
                    rd03eRawPayload = sensorStatus.rawPayload

                    val isDetected = withContext(Dispatchers.Default) {
                        try {
                            // Correctly calling the 'detect' method which returns a Boolean
                            objectDetector.detect(loadedBitmap)
                        } catch (e: Exception) {
                            Log.e("MainActivity", "Detection error", e)
                            false
                        }
                    }

                    visionDetected = isDetected

                    val sensorPositive = rd03eDetected == true
                    detectionStatus = when {
                        isDetected && sensorPositive -> STATUS_ALERT
                        isDetected || sensorPositive -> STATUS_POTENTIAL
                        else -> STATUS_CLEAR
                    }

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
                detectionStatus = STATUS_CONNECTING
                visionDetected = false
                rd03eDetected = null

                val retryDelay = minOf(1000L * connectionAttempts, 5000L)
                delay(retryDelay)
            }
        }
    }

    LaunchedEffect(detectionStatus) {
        if (detectionStatus == STATUS_ALERT && !isPlayingSound) {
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
        } else if (detectionStatus != STATUS_ALERT) {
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
            val (bannerText, bannerColor) = when (detectionStatus) {
                STATUS_ALERT -> "🚨 HUMAN DETECTED - STOP 🚨" to Color.Red
                STATUS_POTENTIAL -> "⚠️ POTENTIAL HUMAN DETECTED" to Color(0xFFFFA000)
                STATUS_CLEAR -> "✓ Area Clear" to Color(0xFF1B5E20)
                else -> "Initializing..." to Color.Gray
            }

            Text(text = bannerText, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 22.sp, textAlign = TextAlign.Center, modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().background(bannerColor).padding(vertical = 14.dp))

            // Confidence score display is removed as the new detector doesn't provide it
        }

        if (isConnected) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.65f))
                    .padding(vertical = 12.dp, horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                val visionText = if (visionDetected) "Vision (YOLO): HUMAN" else "Vision (YOLO): Clear"
                Text(visionText, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)

                val rd03eText = when (rd03eDetected) {
                    true -> "RD03E sensor: HUMAN"
                    false -> "RD03E sensor: Clear"
                    null -> "RD03E sensor: Waiting for data"
                }
                Text(rd03eText, color = Color.White, fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))

                rd03eErrorMessage?.let { sensorIssue ->
                    Text(
                        text = "Sensor issue: $sensorIssue",
                        color = Color(0xFFFFCDD2),
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    rd03eRawPayload?.let { payload ->
                        Text(
                            text = "Payload: $payload",
                            color = Color.LightGray,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }
            }
        }
        
        Button(
            onClick = onReconfigure,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF424242)
            )
        ) {
            Text("⚙️", fontSize = 20.sp)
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
