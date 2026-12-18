package dev.supernova.mobile

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.FormatException
import com.google.zxing.LuminanceSource
import com.google.zxing.NotFoundException
import com.google.zxing.ChecksumException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.common.HybridBinarizer
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val PREFS_NAME = "supernova_preferences"
private const val PREF_NICKNAME = "nickname"
private const val DEFAULT_PORT = 9099

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SuperNovaTheme {
                SuperNovaApp(context = applicationContext)
            }
        }
    }
}

private enum class AppScreen { HOME, HOST, JOIN, SCAN, VERIFY, CHAT }

private data class NativeSessionInfo(
    val sessionId: Long,
    val peerName: String,
    val fingerprint: String,
) {
    companion object {
        fun fromJson(json: String): NativeSessionInfo {
            val value = JSONObject(json)
            return NativeSessionInfo(
                sessionId = value.getLong("sessionId"),
                peerName = value.getString("peerName"),
                fingerprint = value.getString("fingerprint"),
            )
        }
    }
}

private data class PendingPeer(
    val requestId: Long,
    val nickname: String,
    val address: String,
)

private data class ChatLine(val author: String, val text: String, val mine: Boolean)

@Composable
private fun SuperNovaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = androidx.compose.material3.darkColorScheme(
            primary = Color(0xFF9ADBB0),
            onPrimary = Color(0xFF102017),
            primaryContainer = Color(0xFF285238),
            onPrimaryContainer = Color(0xFFD8F3DE),
            secondary = Color(0xFFB5E5C4),
            onSecondary = Color(0xFF14251A),
            background = Color(0xFF0B130E),
            onBackground = Color(0xFFE7F1E9),
            surface = Color(0xFF131F17),
            onSurface = Color(0xFFE7F1E9),
            surfaceVariant = Color(0xFF1E2C23),
            onSurfaceVariant = Color(0xFFB5C8B9),
            outline = Color(0xFF637B69),
        ),
        content = content,
    )
}

@Composable
private fun SuperNovaApp(context: Context) {
    val preferences = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    val executor: ExecutorService = remember { Executors.newCachedThreadPool() }
    val handler = remember { Handler(Looper.getMainLooper()) }
    val alive = remember { AtomicBoolean(true) }
    val activeHostId = remember { AtomicLong(-1L) }
    val activeSessionId = remember { AtomicLong(-1L) }
    val hostWanted = remember { AtomicBoolean(false) }
    val discoveryHost = remember { AtomicReference<LanDiscoveryHost?>(null) }

    var nickname by remember { mutableStateOf(preferences.getString(PREF_NICKNAME, "") ?: "") }
    var screen by remember { mutableStateOf(AppScreen.HOME) }
    var status by remember { mutableStateOf("") }
    val notificationPermissionRequested = remember { AtomicBoolean(false) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* The foreground service still works if drawer notifications are denied. */ }

    fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            notificationPermissionRequested.compareAndSet(false, true)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    var hostAddress by remember { mutableStateOf("Определяем адрес Wi-Fi…") }
    var hostRemoteAddress by remember { mutableStateOf<String?>(null) }
    var joinAddress by remember { mutableStateOf("") }
    var pendingPeer by remember { mutableStateOf<PendingPeer?>(null) }
    var session by remember { mutableStateOf<NativeSessionInfo?>(null) }
    var fingerprintInput by remember { mutableStateOf("") }
    var messageInput by remember { mutableStateOf("") }
    var chatLines by remember { mutableStateOf(listOf<ChatLine>()) }
    var discoveredRooms by remember { mutableStateOf(emptyList<DiscoveredRoom>()) }
    var isSearchingRooms by remember { mutableStateOf(false) }

    fun saveNickname(): String? {
        val clean = nickname.trim()
        if (clean.isBlank() || clean.length > 32 || clean.any { it.isISOControl() }) {
            status = "Ник должен содержать от 1 до 32 видимых символов."
            return null
        }
        preferences.edit().putString(PREF_NICKNAME, clean).apply()
        nickname = clean
        return clean
    }

    fun background(task: () -> Unit) {
        executor.execute {
            if (alive.get()) {
                try {
                    task()
                } catch (error: UnsatisfiedLinkError) {
                    handler.post { status = "Не найдена native-библиотека. Сначала выполните android/scripts/build-rust.ps1." }
                } catch (error: Exception) {
                    handler.post { status = error.message ?: "Неизвестная ошибка" }
                }
            }
        }
    }

    fun beginReceiving(sessionInfo: NativeSessionInfo) {
        if (!alive.get()) {
            runCatching { NativeBridge.nativeCloseSession(sessionInfo.sessionId) }
            return
        }
        activeSessionId.set(sessionInfo.sessionId)
        if (!alive.get()) {
            activeSessionId.compareAndSet(sessionInfo.sessionId, -1L)
            runCatching { NativeBridge.nativeCloseSession(sessionInfo.sessionId) }
            return
        }
        background {
            while (alive.get() && activeSessionId.get() == sessionInfo.sessionId) {
                val incoming = try {
                    NativeBridge.nativeReceiveMessage(sessionInfo.sessionId, 700)
                } catch (error: Exception) {
                    activeSessionId.compareAndSet(sessionInfo.sessionId, -1L)
                    handler.post {
                        status = error.message ?: "Соединение потеряно"
                        ConnectionForegroundService.stop(context)
                    }
                    break
                }
                if (incoming == null) {
                    activeSessionId.compareAndSet(sessionInfo.sessionId, -1L)
                    handler.post {
                        status = "Собеседник отключился."
                        ConnectionForegroundService.stop(context)
                    }
                    break
                }
                if (incoming.isNotEmpty()) {
                    handler.post {
                        if (activeSessionId.get() == sessionInfo.sessionId) {
                            chatLines = chatLines + ChatLine(sessionInfo.peerName, incoming, false)
                        }
                    }
                }
            }
        }
    }

    fun enterSession(info: NativeSessionInfo) {
        if (!alive.get()) {
            runCatching { NativeBridge.nativeCloseSession(info.sessionId) }
            return
        }
        handler.post {
            ConnectionForegroundService.update(context, "Защищённое соединение с @${info.peerName}")
            session = info
            fingerprintInput = ""
            chatLines = emptyList()
            screen = AppScreen.VERIFY
            status = "Сверьте отпечаток с собеседником лично."
        }
        beginReceiving(info)
    }

    fun createRoom() {
        val cleanNick = saveNickname() ?: return
        ConnectionForegroundService.start(context, "Создаём комнату")
        requestNotificationPermissionIfNeeded()
        status = "Запускаем локальный сервер…"
        hostRemoteAddress = null
        screen = AppScreen.HOST
        hostWanted.set(true)

        background {
            try {
                val response = JSONObject(
                    NativeBridge.nativeStartHost(cleanNick, "0.0.0.0:$DEFAULT_PORT"),
                )
                val id = response.getLong("hostId")
                activeHostId.set(id)
                if (!alive.get() || !hostWanted.get()) {
                    activeHostId.compareAndSet(id, -1L)
                    runCatching { NativeBridge.nativeStopHost(id) }
                    return@background
                }

                discoveryHost.getAndSet(
                    LanDiscoveryHost(cleanNick) { message -> handler.post { status = message } },
                )?.close()
                val localIp = findHotspotIpv4()
                val meshIp = findMeshIpv4()
                handler.post {
                    ConnectionForegroundService.update(context, "Комната ожидает собеседника")
                    hostAddress = localIp?.let { "$it:$DEFAULT_PORT" }
                        ?: "IP не найден · порт $DEFAULT_PORT"
                    hostRemoteAddress = meshIp?.let { "$it:$DEFAULT_PORT" }
                    status = if (meshIp != null) {
                        "Виртуальная сеть обнаружена. Удалённый участник должен быть в той же mesh-сети."
                    } else {
                        "Для подключения из другой сети установите и включите Tailscale, ZeroTier или NetBird."
                    }
                }

                while (alive.get() && activeHostId.get() == id) {
                    val eventText = try {
                        NativeBridge.nativePollHostEvent(id, 700)
                    } catch (_: Exception) {
                        break
                    }
                    if (eventText.isNotBlank()) {
                        val event = JSONObject(eventText)
                        when (event.optString("type")) {
                            "peer_request" -> {
                                val request = PendingPeer(
                                    requestId = event.getLong("requestId"),
                                    nickname = event.getString("peerName"),
                                    address = event.getString("peerAddress"),
                                )
                                handler.post { pendingPeer = request }
                            }
                            "error" -> handler.post {
                                status = event.optString("message", "Ошибка сетевого подключения")
                            }
                        }
                    }
                }

                if (activeHostId.compareAndSet(id, -1L)) {
                    hostWanted.set(false)
                    discoveryHost.getAndSet(null)?.close()
                    ConnectionForegroundService.stop(context)
                    handler.post { status = "Комната остановлена." }
                }
            } catch (error: Throwable) {
                ConnectionForegroundService.stop(context)
                throw error
            }
        }
    }

    fun approvePeer(peer: PendingPeer) {
        val hostId = activeHostId.get()
        val cleanNick = saveNickname() ?: return
        discoveryHost.getAndSet(null)?.close()
        pendingPeer = null
        status = "Принимаем подключение…"
        background {
            val info = NativeSessionInfo.fromJson(
                NativeBridge.nativeHostApprove(hostId, peer.requestId),
            )
            activeHostId.compareAndSet(hostId, -1L)
            hostWanted.set(false)
            enterSession(info)
        }
    }

    fun searchNearbyRooms() {
        isSearchingRooms = true
        discoveredRooms = emptyList()
        status = "Ищем комнаты в этой Wi-Fi сети…"
        background {
            try {
                val rooms = LanRoomDiscovery.findRooms()
                handler.post {
                    discoveredRooms = rooms
                    isSearchingRooms = false
                    status = if (rooms.isEmpty()) {
                        "Комнаты не найдены. Можно подключиться по QR или IP."
                    } else {
                        "Найдено комнат: ${rooms.size}. Выберите нужную."
                    }
                }
            } catch (error: Exception) {
                handler.post {
                    isSearchingRooms = false
                    status = error.localizedMessage ?: "Не удалось выполнить поиск в локальной сети."
                }
            }
        }
    }

    fun connectToRoom() {
        val cleanNick = saveNickname() ?: return
        val address = normalizeConnectionAddress(joinAddress)
        if (address == null) {
            status = "Введите IP или имя устройства, например 100.80.0.10:9099 или phone.example.ts.net:9099."
            return
        }
        joinAddress = address
        screen = AppScreen.JOIN
        ConnectionForegroundService.start(context, "Подключаемся к собеседнику")
        requestNotificationPermissionIfNeeded()
        status = "Подключаемся и ждём подтверждения хоста…"
        background {
            try {
                val info = NativeSessionInfo.fromJson(NativeBridge.nativeConnect(cleanNick, address))
                enterSession(info)
            } catch (error: Throwable) {
                ConnectionForegroundService.stop(context)
                throw error
            }
        }
    }

    fun confirmFingerprint() {
        val current = session ?: return
        val supplied = fingerprintInput.trim()
        background {
            NativeBridge.nativeConfirmFingerprint(current.sessionId, supplied)
            handler.post {
                screen = AppScreen.CHAT
                status = "Защищённое соединение с @${current.peerName}"
            }
        }
    }

    fun sendMessage() {
        val current = session ?: return
        val text = messageInput.trim()
        if (text.isEmpty()) return
        messageInput = ""
        background {
            NativeBridge.nativeSendMessage(current.sessionId, text)
            handler.post {
                chatLines = chatLines + ChatLine("Вы", text, true)
            }
        }
    }

    fun stopAndReturnHome() {
        hostWanted.set(false)
        discoveryHost.getAndSet(null)?.close()
        ConnectionForegroundService.stop(context)
        val hostId = activeHostId.getAndSet(-1L)
        val sessionId = activeSessionId.getAndSet(-1L)
        background {
            if (sessionId > 0) runCatching { NativeBridge.nativeCloseSession(sessionId) }
            if (hostId > 0) runCatching { NativeBridge.nativeStopHost(hostId) }
        }
        session = null
        pendingPeer = null
        screen = AppScreen.HOME
        status = ""
    }

    DisposableEffect(Unit) {
        onDispose {
            alive.set(false)
            hostWanted.set(false)
            ConnectionForegroundService.stop(context)
            discoveryHost.getAndSet(null)?.close()
            val sessionId = activeSessionId.getAndSet(-1L)
            val hostId = activeHostId.getAndSet(-1L)
            if (sessionId > 0) runCatching { NativeBridge.nativeCloseSession(sessionId) }
            if (hostId > 0) runCatching { NativeBridge.nativeStopHost(hostId) }
            executor.shutdownNow()
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when (screen) {
            AppScreen.HOME -> HomeScreen(
                nickname = nickname,
                onNicknameChange = { value ->
                    val cleanValue = value.take(32)
                    nickname = cleanValue
                    preferences.edit().putString(PREF_NICKNAME, cleanValue).apply()
                },
                status = status,
                onCreateRoom = { createRoom() },
                onJoinRoom = {
                    saveNickname()
                    screen = AppScreen.JOIN
                    status = "Введите адрес телефона-хоста."
                },
            )
            AppScreen.HOST -> HostScreen(
                address = hostAddress,
                remoteAddress = hostRemoteAddress,
                status = status,
                onBack = { stopAndReturnHome() },
            )
            AppScreen.JOIN -> JoinScreen(
                address = joinAddress,
                onAddressChange = { joinAddress = it },
                status = status,
                onBack = {
                    screen = AppScreen.HOME
                    status = ""
                },
                onConnect = { connectToRoom() },
                onScanQr = {
                    screen = AppScreen.SCAN
                    status = ""
                },
                discoveredRooms = discoveredRooms,
                isSearching = isSearchingRooms,
                onSearchNearby = { searchNearbyRooms() },
                onSelectDiscovered = { room ->
                    joinAddress = room.address
                    status = "Адрес найден. Проверьте его и нажмите «Подключиться»."
                },
            )
            AppScreen.SCAN -> QrScannerScreen(
                onQrScanned = { rawValue ->
                    val parsedAddress = parseJoinQr(rawValue)
                    screen = AppScreen.JOIN
                    if (parsedAddress != null) {
                        joinAddress = parsedAddress
                        status = "QR распознан. Проверьте адрес и нажмите «Подключиться»."
                    } else {
                        status = "Это не QR-код подключения SuperNova."
                    }
                },
                onBack = {
                    screen = AppScreen.JOIN
                    status = ""
                },
            )
            AppScreen.VERIFY -> VerifyScreen(
                peerName = session?.peerName.orEmpty(),
                fingerprint = session?.fingerprint.orEmpty(),
                fingerprintInput = fingerprintInput,
                onFingerprintInput = { fingerprintInput = it },
                status = status,
                onConfirm = { confirmFingerprint() },
                onBack = { stopAndReturnHome() },
            )
            AppScreen.CHAT -> ChatScreen(
                peerName = session?.peerName.orEmpty(),
                messages = chatLines,
                message = messageInput,
                onMessageChange = { messageInput = it },
                status = status,
                onSend = { sendMessage() },
                onBack = { stopAndReturnHome() },
            )
        }
    }

    pendingPeer?.let { peer ->
        AlertDialog(
            onDismissRequest = { /* Require an explicit accept or reject choice. */ },
            title = { Text("Запрос на подключение") },
            text = { Text("@${peer.nickname} хочет подключиться.\n${peer.address}") },
            confirmButton = {
                TextButton(onClick = { approvePeer(peer) }) { Text("Принять") }
            },
            dismissButton = {
                TextButton(onClick = {
                    val hostId = activeHostId.get()
                    pendingPeer = null
                    background { NativeBridge.nativeHostReject(hostId, peer.requestId) }
                }) { Text("Отклонить") }
            },
        )
    }
}

@Composable
private fun HomeScreen(
    nickname: String,
    onNicknameChange: (String) -> Unit,
    status: String,
    onCreateRoom: () -> Unit,
    onJoinRoom: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.weight(1f))
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "SuperNova",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(28.dp))
            OutlinedTextField(
                value = nickname,
                onValueChange = onNicknameChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Ваш ник") },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
            )
            Spacer(Modifier.height(16.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(20.dp),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = onCreateRoom, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.WifiTethering, contentDescription = null)
                        Text("  Создать комнату")
                    }
                    OutlinedButton(onClick = onJoinRoom, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Search, contentDescription = null)
                        Text("  Подключиться")
                    }
                }
            }
            if (status.isNotBlank()) {
                Spacer(Modifier.height(12.dp))
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.weight(1f))
        Text(
            "Сделано на основе ядра SuperNova by Parnich",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun HostScreen(
    address: String,
    remoteAddress: String?,
    status: String,
    onBack: () -> Unit,
) {
    val qrAddress = remoteAddress ?: address
    val qrPayload = remember(qrAddress) { buildJoinQr(qrAddress) }
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TextButton(onClick = onBack) {
            Icon(Icons.Default.ArrowBack, contentDescription = null)
            Text("  Назад")
        }
        Text(
            "Комната создана",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            "Подключитесь к той же Wi-Fi или к той же виртуальной сети, например Tailscale, ZeroTier или NetBird.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(20.dp))
        if (qrPayload != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(20.dp),
            ) {
                QrCodeImage(qrPayload, Modifier.padding(12.dp).size(220.dp))
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "Отсканируйте QR-код вторым телефоном",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            Text(
                "QR-код пока недоступен. Проверьте подключение к точке доступа Wi-Fi.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(20.dp))
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    if (remoteAddress != null) "Адрес виртуальной сети" else "Адрес локальной сети",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Text(qrAddress, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("TCP · Порт $DEFAULT_PORT", color = MaterialTheme.colorScheme.primary)
                if (remoteAddress != null && address != "IP не найден · порт $DEFAULT_PORT") {
                    Spacer(Modifier.height(6.dp))
                    Text("Wi-Fi: $address", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun JoinScreen(
    address: String,
    onAddressChange: (String) -> Unit,
    status: String,
    onBack: () -> Unit,
    onConnect: () -> Unit,
    onScanQr: () -> Unit,
    discoveredRooms: List<DiscoveredRoom>,
    isSearching: Boolean,
    onSearchNearby: () -> Unit,
    onSelectDiscovered: (DiscoveredRoom) -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        TextButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = null); Text("  Назад") }
        Text("Подключиться", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text("Введите адрес в той же Wi-Fi или виртуальной сети (например, Tailscale).", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(20.dp))
        OutlinedButton(onClick = onScanQr, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.QrCodeScanner, contentDescription = null)
            Text("  Сканировать QR-код")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onSearchNearby,
            modifier = Modifier.fillMaxWidth(),
            enabled = !isSearching,
        ) {
            Icon(Icons.Default.Search, contentDescription = null)
            Text(if (isSearching) "  Ищем рядом…" else "  Найти рядом")
        }
        if (discoveredRooms.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("Найденные комнаты", style = MaterialTheme.typography.labelLarge)
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(discoveredRooms, key = { it.address }) { room ->
                    OutlinedButton(
                        onClick = { onSelectDiscovered(room) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            Text("@${room.nickname}", fontWeight = FontWeight.SemiBold)
                            Text(room.address, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = address,
            onValueChange = onAddressChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("IP или имя устройства:порт") },
            placeholder = { Text("100.80.0.10:9099") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, capitalization = KeyboardCapitalization.None),
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = onConnect, modifier = Modifier.fillMaxWidth()) { Text("Подключиться") }
        Spacer(Modifier.height(12.dp))
        Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}


@Composable
private fun QrCodeImage(payload: String, modifier: Modifier = Modifier) {
    val bitmap = remember(payload) { createQrBitmap(payload) }
    Image(
        bitmap = bitmap.asImageBitmap(),
        contentDescription = "QR-код подключения SuperNova",
        modifier = modifier,
    )
}

private fun createQrBitmap(payload: String): Bitmap {
    val matrix = QRCodeWriter().encode(
        payload,
        BarcodeFormat.QR_CODE,
        640,
        640,
        mapOf(EncodeHintType.MARGIN to 2),
    )
    val pixels = IntArray(matrix.width * matrix.height)
    for (y in 0 until matrix.height) {
        for (x in 0 until matrix.width) {
            pixels[y * matrix.width + x] =
                if (matrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
    }
    return Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, matrix.width, 0, 0, matrix.width, matrix.height)
    }
}

private fun buildJoinQr(address: String): String? {
    val endpoint = parseHostPort(address, DEFAULT_PORT) ?: return null
    if (!isValidConnectHost(endpoint.host) || endpoint.port !in 1..65535) return null
    return JSONObject()
        .put("app", "SuperNova")
        .put("version", 1)
        .put("host", endpoint.host)
        .put("port", endpoint.port)
        .toString()
}

private fun parseJoinQr(rawValue: String): String? {
    val payload = try {
        JSONObject(rawValue)
    } catch (_: Exception) {
        return null
    }
    if (payload.optString("app") != "SuperNova" || payload.optInt("version") != 1) return null

    val host = payload.optString("host").trim()
    val port = payload.optInt("port", -1)
    if (!isValidConnectHost(host) || port !in 1..65535) return null
    return if (host.contains(':')) "[$host]:$port" else "$host:$port"
}


@Composable
private fun QrScannerScreen(
    onQrScanned: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findComponentActivity() }
    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var scanError by remember { mutableStateOf<String?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> cameraGranted = granted }

    Column(
        Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, contentDescription = null)
                Text("  Назад")
            }
        }
        Text("Сканировать QR-код", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        Text(
            "Наведите камеру на QR-код комнаты SuperNova.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))

        when {
            !cameraGranted -> {
                Spacer(Modifier.weight(1f))
                Text("Для сканирования нужен доступ к камере.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                    Text("Разрешить камеру")
                }
                Spacer(Modifier.weight(1f))
            }
            activity == null -> {
                Spacer(Modifier.weight(1f))
                Text("Не удалось получить доступ к камере устройства.")
                Spacer(Modifier.weight(1f))
            }
            else -> {
                val previewView = remember(context) {
                    PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
                }
                val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
                val providerRef = remember { AtomicReference<ProcessCameraProvider?>(null) }
                val scanDelivered = remember { AtomicBoolean(false) }
                val scannerActive = remember { AtomicBoolean(true) }
                val lastScanAt = remember { AtomicLong(0L) }
                val latestOnQrScanned by rememberUpdatedState(onQrScanned)

                LaunchedEffect(previewView, activity) {
                    val providerFuture = ProcessCameraProvider.getInstance(context)
                    providerFuture.addListener({
                        runCatching {
                            val provider = providerFuture.get()
                            if (!scannerActive.get()) return@runCatching
                            providerRef.set(provider)

                            val preview = Preview.Builder().build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }
                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                                try {
                                    val now = System.currentTimeMillis()
                                    val shouldAnalyze = scannerActive.get() &&
                                        !scanDelivered.get() &&
                                        now - lastScanAt.get() >= 250L
                                    if (shouldAnalyze) {
                                        lastScanAt.set(now)
                                        val value = runCatching { decodeQrFromImage(imageProxy) }.getOrNull()
                                        if (value != null && scannerActive.get() &&
                                            scanDelivered.compareAndSet(false, true)
                                        ) {
                                            Handler(Looper.getMainLooper()).post {
                                                if (scannerActive.get()) latestOnQrScanned(value)
                                            }
                                        }
                                    }
                                } finally {
                                    imageProxy.close()
                                }
                            }
                            provider.unbindAll()
                            provider.bindToLifecycle(
                                activity,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                analysis,
                            )
                        }.onFailure { error ->
                            scanError = error.localizedMessage ?: "Не удалось запустить камеру."
                        }
                    }, ContextCompat.getMainExecutor(context))
                }

                DisposableEffect(previewView) {
                    onDispose {
                        scannerActive.set(false)
                        providerRef.getAndSet(null)?.unbindAll()
                        cameraExecutor.shutdownNow()
                    }
                }

                AndroidView(
                    factory = { previewView },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    scanError ?: "Сканер готов",
                    color = if (scanError == null) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

private fun decodeQrFromImage(imageProxy: ImageProxy): String? {
    val image = imageProxy.image ?: return null
    val plane = image.planes.firstOrNull() ?: return null
    val width = image.width
    val height = image.height
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    val yBuffer = plane.buffer.duplicate()
    val baseOffset = yBuffer.position()
    val luminance = ByteArray(width * height)

    if (pixelStride == 1) {
        for (row in 0 until height) {
            yBuffer.position(baseOffset + row * rowStride)
            yBuffer.get(luminance, row * width, width)
        }
    } else {
        for (row in 0 until height) {
            for (column in 0 until width) {
                luminance[row * width + column] =
                    yBuffer.get(baseOffset + row * rowStride + column * pixelStride)
            }
        }
    }

    var source: LuminanceSource = PlanarYUVLuminanceSource(
        luminance,
        width,
        height,
        0,
        0,
        width,
        height,
        false,
    )
    val hints = mapOf(DecodeHintType.TRY_HARDER to true)
    repeat(4) {
        try {
            return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        } catch (_: NotFoundException) {
            // Try the next image rotation.
        } catch (_: ChecksumException) {
            // The camera frame was not clear enough; wait for another frame.
        } catch (_: FormatException) {
            // Ignore malformed frames while scanning.
        }
        source = runCatching { source.rotateCounterClockwise() }.getOrElse { return null }
    }
    return null
}

private fun Context.findComponentActivity(): ComponentActivity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is ComponentActivity) return current
        current = current.baseContext
    }
    return current as? ComponentActivity
}

@Composable
private fun VerifyScreen(
    peerName: String,
    fingerprint: String,
    fingerprintInput: String,
    onFingerprintInput: (String) -> Unit,
    status: String,
    onConfirm: () -> Unit,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        TextButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = null); Text("  Отключиться") }
        Text("Проверка собеседника", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text("Сверьте отпечаток с собеседником по другому каналу связи. Продолжайте, только если коды совпадают.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(20.dp))
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(20.dp)) {
                Text("Отпечаток сеанса", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Text(fingerprint, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(
            value = fingerprintInput,
            onValueChange = onFingerprintInput,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Код, показанный на другом телефоне") },
            singleLine = true,
        )
        Spacer(Modifier.height(12.dp))
        Button(onClick = onConfirm, modifier = Modifier.fillMaxWidth(), enabled = fingerprintInput.isNotBlank()) {
            Text("Подтвердить совпадение")
        }
        Spacer(Modifier.height(12.dp))
        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ChatScreen(
    peerName: String,
    messages: List<ChatLine>,
    message: String,
    onMessageChange: (String) -> Unit,
    status: String,
    onSend: () -> Unit,
    onBack: () -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = "Отключиться") }
            Column(Modifier.weight(1f)) {
                Text("@$peerName", fontWeight = FontWeight.Bold)
                Text(status, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            Icon(Icons.Default.Lock, contentDescription = "Шифрование активно", tint = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(messages) { line ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (line.mine) Arrangement.End else Arrangement.Start,
                ) {
                    Card(
                        modifier = Modifier.fillMaxWidth(0.85f),
                        colors = CardDefaults.cardColors(
                            containerColor = if (line.mine) Color(0xFF285238) else MaterialTheme.colorScheme.surface,
                        ),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(line.author, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            Text(line.text, color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = message,
                onValueChange = onMessageChange,
                modifier = Modifier.weight(1f),
                placeholder = { Text("Сообщение…") },
                maxLines = 4,
            )
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = onSend, enabled = message.isNotBlank()) {
                Icon(Icons.Default.Send, contentDescription = "Отправить", tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

private fun findHotspotIpv4(): String? {
    return try {
        val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { network ->
                val name = network.name.lowercase()
                if (name.contains("wlan") || name.contains("ap") || name.contains("wifi")) 0 else 1
            }
        interfaces.asSequence()
            .flatMap { Collections.list(it.inetAddresses).asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull {
                !it.isLoopbackAddress && !it.isLinkLocalAddress && isPrivateIpv4(it.hostAddress ?: "")
            }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }
}

/** Finds an IPv4 address assigned to a common mesh-VPN/tunnel interface. */
private fun findMeshIpv4(): String? {
    return try {
        val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { network ->
                if (!network.isUp || network.isLoopback) return@filter false
                val name = network.name.lowercase()
                name.contains("tun") || name.contains("tailscale") ||
                    name.contains("wireguard") || name.contains("netbird") ||
                    name.startsWith("wg") || name.startsWith("zt")
            }
        interfaces.asSequence()
            .flatMap { Collections.list(it.inetAddresses).asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { address ->
                !address.isLoopbackAddress && !address.isLinkLocalAddress &&
                    address.hostAddress != "0.0.0.0" && address.hostAddress != "100.100.100.100"
            }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }
}

