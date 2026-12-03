package app.drop.local

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

internal data class Trusted(val name: String, val fingerprint: String)
internal data class ProgressInfo(
    val peer: String, val filename: String, val bytes: Long, val total: Long, val speed: Double, val sending: Boolean,
)
internal data class Popup(
    val title: String, val detail: String, val pairingCode: String? = null,
    val future: CompletableFuture<Consent> = CompletableFuture(),
)
internal enum class AccentChoice(val label: String, val bright: Long, val deep: Long) {
    Mint("Мята", 0xFF73E6BD, 0xFF136B55),
    Cyan("Голубой", 0xFF7ADDFC, 0xFF175D77),
    Lilac("Сиреневый", 0xFFBDACFF, 0xFF5941A3),
    Amber("Янтарный", 0xFFF4C978, 0xFF795213),
    Rose("Розовый", 0xFFFF9FB5, 0xFF893D59),
}

internal data class DropState(
    val name: String = "",
    val manualIp: String = "",
    val localIps: String = "",
    val peers: List<Peer> = emptyList(),
    val selectedIp: String? = null,
    val pending: List<Uri> = emptyList(),
    val trusted: List<Trusted> = emptyList(),
    val folder: Uri? = null,
    val light: Boolean = false,
    val accent: AccentChoice = AccentChoice.Mint,
    val busy: Boolean = false,
    val status: String = "",
    val problem: Boolean = false,
    val ready: Boolean = false,
    val progress: ProgressInfo? = null,
    val recent: List<String> = emptyList(),
    val popup: Popup? = null,
    val verification: String? = null,
    val settings: Boolean = false,
)

internal class DropModel(private val app: Application) : AndroidViewModel(app), TransferEvents {
    private val prefs = app.getSharedPreferences("drop-settings-v1", 0)
    private val trust = app.getSharedPreferences("drop-trusted-v1", 0)
    private val localNetwork = LocalNetwork(app)
    private val transport = Transfer(app, localNetwork)
    private val files = FileAccess(app)
    private val _state = MutableStateFlow(DropState(
        name = safeDeviceName(prefs.getString("name", Build.MODEL).orEmpty()),
        trusted = trustedList(),
        folder = prefs.getString("folder", null)?.let(Uri::parse),
        light = prefs.getBoolean("light", false),
        accent = AccentChoice.entries.firstOrNull { it.name == prefs.getString("accent", "") } ?: AccentChoice.Mint,
    ))
    val state: StateFlow<DropState> get() = _state
    private val active = AtomicReference<Operation?>()
    @Volatile private var listener: SSLServerSocket? = null
    @Volatile private var closed = false
    private val seen = ConcurrentHashMap<String, Long>()
    private val discovery = Discovery(localNetwork, { state.value.name }) { peer ->
        seen[peer.ip] = android.os.SystemClock.elapsedRealtime()
        if (seen.size > 96) seen.entries.removeAll { android.os.SystemClock.elapsedRealtime() - it.value > 33_000 }
        _state.update { data ->
            val updated = (data.peers.filterNot { it.ip == peer.ip } + peer).takeLast(32)
            data.copy(peers = updated.sortedBy { it.name.lowercase() })
        }
    }

    init {
        updateAddresses()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                transport.listen().use { server ->
                    listener = server
                    if (closed) return@use
                    _state.update { it.copy(ready = true) }
                    while (!server.isClosed) {
                        val socket = server.accept() as SSLSocket
                        if (!localNetwork.eligible(socket.inetAddress)) { socket.close(); continue }
                        val op = Operation()
                        if (!active.compareAndSet(null, op)) { socket.close(); continue }
                        op.socket = socket
                        start("Входящее соединение")
                        // Keep accepting sockets while busy, closing unneeded connections immediately.
                        viewModelScope.launch(Dispatchers.IO) {
                            runOperation(op) {
                                socket.use { transport.receive(it, state.value.name, this@DropModel) }
                                complete("Файл получен")
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                if (!closed) _state.update { it.copy(ready = false, status = "Не удалось открыть локальное подключение", problem = true) }
            } finally {
                listener = null
                _state.update { it.copy(ready = false) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { discovery.run() }.onFailure {
                if (!closed) _state.update { old ->
                    if (old.status.isBlank()) old.copy(status = "Автопоиск недоступен. Введи IP вручную.") else old
                }
            }
        }
    }

    fun refresh() {
        _state.update { it.copy(peers = emptyList()) }
        viewModelScope.launch(Dispatchers.IO) { updateAddresses(); discovery.refresh() }
    }

    fun refreshInForeground() {
        viewModelScope.launch(Dispatchers.IO) {
            val staleAt = android.os.SystemClock.elapsedRealtime() - 33_000
            _state.update { data -> data.copy(peers = data.peers.filter { (seen[it.ip] ?: 0L) >= staleAt }) }
            updateAddresses()
            discovery.refresh()
        }
    }

    private fun updateAddresses() {
        val ips = runCatching { localNetwork.addresses().joinToString(" · ") { it.hostAddress.orEmpty() } }.getOrDefault("")
        _state.update { it.copy(localIps = ips) }
    }

    fun settings(open: Boolean) { _state.update { it.copy(settings = open) } }
    fun setName(name: String) {
        val clean = safeDeviceName(name)
        prefs.edit().putString("name", clean).apply()
        _state.update { it.copy(name = clean) }
        viewModelScope.launch(Dispatchers.IO) { discovery.refresh() }
    }
    fun setLight(enabled: Boolean) {
        prefs.edit().putBoolean("light", enabled).apply()
        _state.update { it.copy(light = enabled) }
    }
    fun setAccent(accent: AccentChoice) {
        prefs.edit().putString("accent", accent.name).apply()
        _state.update { it.copy(accent = accent) }
    }
    fun setFolder(uri: Uri?) {
        if (uri != null && !FileAccess.isLocalFolder(uri)) {
            status("Выбери папку во внутренней памяти или на SD-карте", true)
            return
        }
        prefs.edit().putString("folder", uri?.toString()).apply()
        _state.update { it.copy(folder = uri, status = "", problem = false) }
    }
    fun select(peer: Peer) { _state.update { it.copy(selectedIp = peer.ip, manualIp = peer.ip) } }
    fun setIp(ip: String) { _state.update { it.copy(selectedIp = if (it.selectedIp == ip) ip else null, manualIp = ip.take(15)) } }
    fun choose(uris: List<Uri>) {
        val files = uris.filter { it.scheme == "content" }.distinct().take(32)
        if (files.isEmpty()) return
        _state.update { it.copy(pending = files, settings = false, status = "", problem = false) }
        refresh()
    }
    fun clear() { _state.update { if (it.busy) it else it.copy(pending = emptyList()) } }
    fun send(): Boolean {
        val snapshot = state.value
        if (snapshot.pending.isEmpty()) return false
        val address = snapshot.manualIp.trim()
        if (ipv4(address) == null) { status("Выбери устройство или введи его IPv4", true); return false }
        val op = Operation()
        if (!active.compareAndSet(null, op)) return false
        start("Подготовка файлов")
        viewModelScope.launch(Dispatchers.IO) {
            runOperation(op) {
                var sent = 0
                snapshot.pending.forEach { uri ->
                    require(!op.cancelled.get()) { "Передача отменена" }
                    _state.update { it.copy(status = "Подготовка файла ${sent + 1} из ${snapshot.pending.size}", progress = null) }
                    files.outgoing(uri, op.cancelled::get) {
                        transport.send(address, it, snapshot.name, this@DropModel, op::claim)
                    }
                    sent++
                    _state.update { it.copy(pending = it.pending.filterNot { candidate -> candidate == uri }) }
                }
                complete(if (sent == 1) "Файл отправлен" else "Отправлено файлов: $sent")
            }
        }
        return true
    }
    fun answer(popup: Popup, allowed: Boolean, remember: Boolean = false) {
        popup.future.complete(Consent(allowed, remember))
        _state.update { if (it.popup === popup) it.copy(popup = null) else it }
    }

    fun cancel() {
        val op = active.get() ?: return
        if (!op.cancelled.compareAndSet(false, true)) return
        state.value.popup?.let { answer(it, false) }
        viewModelScope.launch(Dispatchers.IO) { runCatching { op.socket?.close() } }
    }

    fun revoke(fingerprint: String) {
        trust.edit().remove(fingerprint).apply()
        _state.update { it.copy(trusted = trustedList()) }
    }

    override fun pair(peer: Peer, fingerprint: String, code: String): Consent =
        ask(Popup("Подключение к ${peer.name}", "Сверь отпечаток на обоих устройствах. Если он совпадает полностью, подтверди подключение.",
            codeLabel(code)))

    override fun isTrusted(fingerprint: String): Boolean = trust.contains(fingerprint)
    override fun trustedCode(code: String?) { _state.update { it.copy(verification = code?.let(::codeLabel)) } }
    override fun remember(peer: Peer, fingerprint: String) {
        trust.edit().putString(fingerprint, peer.name).apply()
        _state.update { it.copy(trusted = trustedList()) }
    }

    override fun allow(peer: Peer, file: Incoming): Boolean {
        notify("Входящий файл", "${peer.name}: ${file.name}", true)
        return ask(Popup("Принять файл?", "${file.name}\n${bytesLabel(file.size)} · от ${peer.name}")).allowed
    }

    override fun progress(peer: Peer, filename: String, bytes: Long, total: Long, speed: Double, sending: Boolean) {
        val phase = when {
            bytes >= total && sending -> "Ожидаю подтверждение доставки"
            bytes >= total -> "Проверка и сохранение файла"
            sending -> "Отправка файла"
            else -> "Получение файла"
        }
        _state.update { it.copy(status = phase, progress = ProgressInfo(peer.name, filename, bytes, total, speed, sending)) }
    }

    override fun commit(file: Incoming, staged: File) {
        val operation = active.get() ?: error("Передача отменена")
        files.save(file, staged, state.value.folder, operation.cancelled::get)
    }

    private fun ask(popup: Popup): Consent {
        val op = active.get() ?: return Consent(false)
        if (op.cancelled.get()) return Consent(false)
        _state.update { it.copy(popup = popup) }
        if (op.cancelled.get()) popup.future.complete(Consent(false))
        return try { popup.future.get(90, TimeUnit.SECONDS) }
        catch (_: Exception) { Consent(false) }
        finally { _state.update { if (it.popup === popup) it.copy(popup = null) else it } }
    }

    private fun codeLabel(code: String) = code.chunked(8).chunked(2).joinToString("\n") { it.joinToString("  ") }

    private fun status(message: String, problem: Boolean) { _state.update { it.copy(status = message, problem = problem) } }
    private fun start(message: String) { _state.update {
        it.copy(busy = true, status = message, problem = false, progress = null)
    } }
    private fun complete(message: String) {
        val filename = state.value.progress?.filename
        _state.update { it.copy(status = message, problem = false,
            recent = (listOfNotNull(filename?.let { file -> "$message · $file" }) + it.recent).take(5)) }
        notify(message, filename.orEmpty(), false)
    }

    private fun runOperation(op: Operation, block: () -> Unit) {
        try { block() }
        catch (failure: Exception) {
            val message = if (op.cancelled.get()) "Передача отменена" else when (failure) {
                is java.net.SocketTimeoutException -> "Устройство не ответило вовремя"
                is java.net.ConnectException -> "Устройство недоступно. Проверь Wi-Fi и открой Drop на обоих устройствах."
                is java.io.EOFException, is java.net.SocketException -> "Соединение прервано"
                is javax.net.ssl.SSLException -> "Не удалось установить зашифрованное соединение"
                is SecurityException -> "Нет разрешения на доступ к файлу или сети"
                is IllegalArgumentException, is IllegalStateException -> failure.message ?: "Не удалось передать файл"
                else -> "Не удалось передать или сохранить файл"
            }
            status(message, !op.cancelled.get())
        } finally {
            if (active.get() === op) {
                app.stopService(Intent(app, TransferService::class.java))
                _state.update { it.copy(busy = false, popup = null) }
                active.compareAndSet(op, null)
            }
        }
    }

    private fun trustedList() = trust.all.mapNotNull { (fingerprint, name) ->
        (name as? String)?.let { Trusted(it, fingerprint) }
    }.sortedBy { it.name }

    private fun notify(title: String, detail: String, asking: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("drop-transfers", "Передачи Drop", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notification = Notification.Builder(app, "drop-transfers")
                .setContentTitle(title).setContentText(detail).setContentIntent(open)
                .setSmallIcon(android.R.drawable.stat_sys_download).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true).build()
            manager.notify(if (asking) 38472 else 38473, notification)
        }
    }

    override fun onCleared() {
        closed = true
        val op = active.get()
        op?.cancelled?.set(true)
        state.value.popup?.future?.complete(Consent(false))
        runCatching { op?.socket?.close() }
        runCatching { listener?.close() }
        discovery.close()
        app.stopService(Intent(app, TransferService::class.java))
        super.onCleared()
    }

    private class Operation {
        val cancelled = AtomicBoolean()
        @Volatile var socket: Socket? = null
        fun claim(next: Socket) {
            socket = next
            if (cancelled.get()) { next.close(); error("Передача отменена") }
        }
    }
}

internal fun bytesLabel(bytes: Long): String = when {
    bytes < 1024 -> "$bytes Б"
    bytes < 1024L * 1024 -> "%.1f КБ".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f МБ".format(bytes / (1024.0 * 1024))
    else -> "%.1f ГБ".format(bytes / (1024.0 * 1024 * 1024))
}
