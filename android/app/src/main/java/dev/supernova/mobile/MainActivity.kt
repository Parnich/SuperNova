package dev.supernova.mobile

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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

private enum class AppScreen { HOME, HOST, JOIN, VERIFY, CHAT }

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

    var nickname by remember { mutableStateOf(preferences.getString(PREF_NICKNAME, "") ?: "") }
    var screen by remember { mutableStateOf(AppScreen.HOME) }
    var status by remember { mutableStateOf("") }
    var hostAddress by remember { mutableStateOf("Определяем адрес Wi-Fi…") }
    var joinAddress by remember { mutableStateOf("") }
    var pendingPeer by remember { mutableStateOf<PendingPeer?>(null) }
    var session by remember { mutableStateOf<NativeSessionInfo?>(null) }
    var fingerprintInput by remember { mutableStateOf("") }
    var messageInput by remember { mutableStateOf("") }
    var chatLines by remember { mutableStateOf(listOf<ChatLine>()) }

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
                    handler.post { status = error.message ?: "Соединение потеряно" }
                    break
                }
                if (incoming == null) {
                    handler.post { status = "Собеседник отключился." }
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
        status = "Запускаем локальный сервер…"
        screen = AppScreen.HOST
        hostWanted.set(true)
        background {
            val response = JSONObject(NativeBridge.nativeStartHost(cleanNick, "0.0.0.0:$DEFAULT_PORT"))
            val id = response.getLong("hostId")
            activeHostId.set(id)
            if (!alive.get() || !hostWanted.get()) {
                activeHostId.compareAndSet(id, -1L)
                runCatching { NativeBridge.nativeStopHost(id) }
                return@background
            }
            val localIp = findHotspotIpv4()
            handler.post {
                hostAddress = localIp?.let { "$it:$DEFAULT_PORT" } ?: "IP не найден · порт $DEFAULT_PORT"
                status = "Комната открыта. Ожидаем второго участника."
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
        }
    }

    fun approvePeer(peer: PendingPeer) {
        val hostId = activeHostId.get()
        val cleanNick = saveNickname() ?: return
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

    fun connectToRoom() {
        val cleanNick = saveNickname() ?: return
        val address = joinAddress.trim()
        if (!address.contains(":")) {
            status = "Укажите IP и порт, например 192.168.43.1:9099."
            return
        }
        screen = AppScreen.JOIN
        status = "Подключаемся и ждём подтверждения хоста…"
        background {
            val info = NativeSessionInfo.fromJson(NativeBridge.nativeConnect(cleanNick, address))
            enterSession(info)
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
private fun HostScreen(address: String, status: String, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        TextButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = null); Text("  Назад") }
        Text("Комната создана", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text("Включите точку доступа Wi-Fi и подключите к ней второй телефон.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(20.dp)) {
                Text("Адрес для подключения", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Text(address, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("TCP · Порт $DEFAULT_PORT", color = MaterialTheme.colorScheme.primary)
            }
        }
        Spacer(Modifier.height(20.dp))
        Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun JoinScreen(
    address: String,
    onAddressChange: (String) -> Unit,
    status: String,
    onBack: () -> Unit,
    onConnect: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        TextButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = null); Text("  Назад") }
        Text("Подключиться", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text("Введите IP телефона, который создал комнату.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(
            value = address,
            onValueChange = onAddressChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("IP:порт") },
            placeholder = { Text("192.168.43.1:9099") },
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
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }
}
