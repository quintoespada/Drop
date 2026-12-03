package app.drop.local

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model: DropModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = DropModel(application) as T
        }
    }
    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        model.choose(it)
    }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && FileAccess.isLocalFolder(uri)) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            if (runCatching { contentResolver.takePersistableUriPermission(uri, flags) }.isSuccess) model.setFolder(uri)
            else android.widget.Toast.makeText(this, "Папка не дала разрешение на запись", android.widget.Toast.LENGTH_SHORT).show()
        } else if (uri != null) model.setFolder(uri)
    }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) importIntent(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    model.refreshInForeground()
                    delay(12_000)
                }
            }
        }
        setContent {
            val state by model.state.collectAsState()
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = state.light
                    isAppearanceLightNavigationBars = state.light
                }
            }
            BackHandler(enabled = state.settings) { model.settings(false) }
            DropScreen(state, model,
                chooseFiles = { pickFiles.launch(arrayOf("*/*")) },
                chooseFolder = { pickFolder.launch(state.folder) },
                showTransfer = ::showTransferNotification,
                notifications = {
                    if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
                })
        }
        intent = Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        importIntent(intent)
        setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
    }

    private fun showTransferNotification() {
        if (model.state.value.busy) runCatching { startForegroundService(Intent(this, TransferService::class.java)) }
    }

    @Suppress("DEPRECATION")
    private fun importIntent(intent: Intent?) {
        if (intent?.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return
        val incomingIntent = intent ?: return
        val shared = runCatching {
            if (incomingIntent.action == Intent.ACTION_SEND_MULTIPLE) {
                if (Build.VERSION.SDK_INT >= 33) incomingIntent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else incomingIntent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            } else listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) incomingIntent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else incomingIntent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            )
        }.getOrNull().orEmpty()
        val clips = incomingIntent.clipData?.let { clip ->
            (0 until minOf(clip.itemCount, 32)).mapNotNull { clip.getItemAt(it).uri }
        }.orEmpty()
        model.choose(shared + clips)
    }
}

private val Mint = Color(0xFF73E6BD)
private val Dark = darkColorScheme(
    primary = Mint, onPrimary = Color(0xFF08251D), background = Color(0xFF101416), onBackground = Color(0xFFF0F6F4),
    surface = Color(0xFF1B2224), onSurface = Color(0xFFF0F6F4), onSurfaceVariant = Color(0xFF9BA8AA),
    surfaceVariant = Color(0xFF202B2C), outline = Color(0xFF52716A), outlineVariant = Color(0xFF364745),
    secondaryContainer = Color(0xFF1D3A32), onSecondaryContainer = Color(0xFFB3F5DB),
    error = Color(0xFFF8ABA9),
)
private val Light = lightColorScheme(
    primary = Color(0xFF136B55), onPrimary = Color.White, background = Color(0xFFF0F7F4), onBackground = Color(0xFF132822),
    surface = Color(0xFFFBFEFC), onSurface = Color(0xFF132822), onSurfaceVariant = Color(0xFF405752),
    surfaceVariant = Color(0xFFE6F3EC), outline = Color(0xFF638278), outlineVariant = Color(0xFFB9CCC4),
    secondaryContainer = Color(0xFFC4EAD8), onSecondaryContainer = Color(0xFF174431),
)
private val CardShape = RoundedCornerShape(20.dp)
private val ActionShape = RoundedCornerShape(14.dp)

@Composable
private fun DropScreen(
    state: DropState, model: DropModel, chooseFiles: () -> Unit, chooseFolder: () -> Unit,
    showTransfer: () -> Unit, notifications: () -> Unit,
) {
    val chosenScheme = remember(state.accent, state.light) {
        val accent = Color(if (state.light) state.accent.deep else state.accent.bright)
        if (state.accent == AccentChoice.Mint) {
            if (state.light) Light else Dark
        } else if (state.light) {
            Light.copy(primary = accent, secondaryContainer = lerp(Color.White, accent, 0.17f),
                onSecondaryContainer = Light.onSurface, outline = lerp(Light.outline, accent, 0.24f))
        } else {
            Dark.copy(primary = accent, onPrimary = Color(0xFF142021),
                secondaryContainer = lerp(Dark.surface, accent, 0.18f), onSecondaryContainer = accent,
                outline = lerp(Dark.outline, accent, 0.30f))
        }
    }
    MaterialTheme(colorScheme = chosenScheme) {
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 610.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Header(state) { model.settings(!state.settings) }
                    if (state.settings) {
                        if (state.verification != null) TransferCard(state, model)
                        SettingsScreen(state, model, chooseFolder, notifications)
                    } else {
                        Hero(state, model, chooseFiles)
                        if (state.busy || state.progress != null || state.status.isNotEmpty()) TransferCard(state, model)
                        Devices(state, model, showTransfer)
                        if (state.recent.isNotEmpty()) Panel {
                            Overline("В ЭТОМ СЕАНСЕ")
                            state.recent.forEach { entry ->
                                Text(entry, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("No cables. No cloud. Just transfer.", fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterHorizontally))
                }
            }
        }
        state.popup?.let { IncomingDialog(it, model, showTransfer) }
    }
}

@Composable
private fun Header(state: DropState, onSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            androidx.compose.foundation.Image(painterResource(R.drawable.drop_icon), null, Modifier.size(44.dp))
            Column {
                Text("Drop", fontSize = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1).sp)
                Text("Локальная передача", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        TextButton(onClick = onSettings, shape = ActionShape) {
            Text(if (state.settings) "Назад" else "Настройки")
        }
    }
}

@Composable
private fun Hero(state: DropState, model: DropModel, chooseFiles: () -> Unit) {
    Panel(highlight = true) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(8.dp).background(if (state.ready && state.localIps.isNotEmpty())
                MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape))
            Overline(if (state.localIps.isEmpty()) "НЕТ WI-FI" else if (state.ready) "ЛОКАЛЬНАЯ СЕТЬ" else "ПОДКЛЮЧЕНИЕ")
        }
        val pending = state.pending.size
        Text(if (pending > 0) "Выбери устройство" else "Файлы рядом", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text(if (pending > 0) "Файлов к отправке: $pending" else
            "Отправь файл с телефона на ПК или прими его здесь.",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        if (state.localIps.isNotBlank()) Text("Мой IP: ${state.localIps}", fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = chooseFiles, enabled = !state.busy, shape = ActionShape) {
                Text(if (pending > 0) "Другие файлы" else "Выбрать файлы")
            }
            if (pending > 0) TextButton(onClick = model::clear, enabled = !state.busy) { Text("Очистить") }
        }
    }
}

@Composable
private fun Devices(state: DropState, model: DropModel, showTransfer: () -> Unit) {
    Panel {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Устройства", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = model::refresh, enabled = !state.busy) { Text("Обновить") }
        }
        if (state.peers.isEmpty()) Text("Пока никого. Открой Drop на ПК и проверь, что устройства в одной сети.",
            fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        state.peers.forEach { peer ->
            val selected = state.selectedIp == peer.ip
            val scheme = MaterialTheme.colorScheme
            Row(Modifier.fillMaxWidth().background(if (selected) scheme.secondaryContainer else scheme.surfaceVariant, ActionShape)
                .border(1.dp, if (selected) scheme.primary else scheme.outlineVariant, ActionShape)
                .clickable(enabled = !state.busy) { model.select(peer) }
                .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(38.dp).background(scheme.surface, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center) { Text("↔", color = scheme.primary, fontSize = 21.sp) }
                Column(Modifier.weight(1f)) {
                    Text(peer.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(peer.ip, fontSize = 12.sp, color = scheme.onSurfaceVariant)
                }
                if (selected) Text("✓", color = scheme.primary, fontWeight = FontWeight.Bold)
            }
        }
        OutlinedTextField(value = state.manualIp, onValueChange = model::setIp, singleLine = true,
            enabled = !state.busy, modifier = Modifier.fillMaxWidth(),
            label = { Text("Локальный IP вручную") }, placeholder = { Text("192.168.1.10") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), shape = ActionShape)
        val ready = state.pending.isNotEmpty() && ipv4(state.manualIp.trim()) != null && !state.busy
        Button(onClick = { if (model.send()) showTransfer() }, enabled = ready, modifier = Modifier.fillMaxWidth(), shape = ActionShape) {
            Text(if (state.pending.size > 1) "Отправить файлы" else "Отправить")
        }
    }
}

@Composable
private fun TransferCard(state: DropState, model: DropModel) {
    Panel {
        val transfer = state.progress
        Overline(if (state.busy) "ПЕРЕДАЧА" else if (state.problem) "ОШИБКА" else "СТАТУС")
        if (transfer != null) {
            Text(transfer.filename, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text((if (transfer.sending) "Для " else "От ") + transfer.peer,
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val fraction = if (transfer.total > 0) (transfer.bytes.toDouble() / transfer.total).coerceIn(0.0, 1.0).toFloat()
                else if (state.busy || state.problem) 0f else 1f
            val animated by animateFloatAsState(fraction, tween(durationMillis = 140), label = "transferProgress")
            LinearProgressIndicator(progress = { animated }, modifier = Modifier.fillMaxWidth().height(5.dp))
            val eta = if (state.busy && transfer.speed > 0 && transfer.bytes < transfer.total) {
                " · ~${((transfer.total - transfer.bytes) / transfer.speed).toLong().coerceAtLeast(1)} с"
            } else ""
            Text("${(fraction * 100).toInt()}%  ·  ${bytesLabel(transfer.bytes)} / ${bytesLabel(transfer.total)}",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (state.busy && transfer.speed > 0) Text("${bytesLabel(transfer.speed.toLong())}/с$eta",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        state.verification?.let {
            Text("Сверь отпечаток, если другое устройство ещё не запомнило Drop.",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(it, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary)
        }
        if (state.status.isNotBlank()) Text(state.status, fontSize = 14.sp,
            color = if (state.problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.busy) OutlinedButton(onClick = model::cancel, shape = ActionShape) { Text("Отменить") }
    }
}

@Composable
private fun SettingsScreen(state: DropState, model: DropModel, chooseFolder: () -> Unit, notifications: () -> Unit) {
    var name by remember(state.name) { mutableStateOf(state.name) }
    Panel {
        Text("Настройки", fontSize = 25.sp, fontWeight = FontWeight.Bold)
        OutlinedTextField(name, { name = it.take(48) }, label = { Text("Имя устройства") },
            modifier = Modifier.fillMaxWidth(), shape = ActionShape, singleLine = true)
        Button(onClick = { model.setName(name) }, enabled = name.isNotBlank() && name != state.name, shape = ActionShape) {
            Text("Сохранить имя")
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Text("Папка сохранения", fontWeight = FontWeight.SemiBold)
        Text(state.folder?.lastPathSegment ?: "Загрузки", color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (state.settings && state.problem && state.status.isNotBlank()) {
            Text(state.status, fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = chooseFolder, enabled = !state.busy, shape = ActionShape) { Text("Выбрать папку") }
            if (state.folder != null) TextButton(onClick = { model.setFolder(null) }, enabled = !state.busy) { Text("Сбросить") }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Светлая тема")
            Switch(checked = state.light, onCheckedChange = model::setLight)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Text("Акцент: ${state.accent.label}", fontWeight = FontWeight.SemiBold)
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val scheme = MaterialTheme.colorScheme
            AccentChoice.entries.forEach { option ->
                val selected = option == state.accent
                Box(Modifier.weight(1f).height(48.dp)
                    .selectable(selected, role = Role.RadioButton, onClick = { model.setAccent(option) })
                    .semantics { contentDescription = option.label }, contentAlignment = Alignment.Center) {
                    val swatch = Color(option.bright)
                    Box(Modifier.size(32.dp).background(swatch, CircleShape)
                        .border(2.dp, if (selected) scheme.onSurface else scheme.outline, CircleShape),
                        contentAlignment = Alignment.Center) {
                        if (selected) Text("✓", color = Color(0xFF142021), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        OutlinedButton(onClick = notifications, shape = ActionShape) { Text("Уведомления") }
    }
    Panel {
        Overline("ДОВЕРЕННЫЕ УСТРОЙСТВА")
        if (state.trusted.isEmpty()) Text("После первого подключения устройство можно запомнить.",
            fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        state.trusted.forEach { peer ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text(peer.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(peer.fingerprint.take(12), fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { model.revoke(peer.fingerprint) }, enabled = !state.busy) { Text("Забыть") }
            }
        }
    }
}

@Composable
private fun IncomingDialog(popup: Popup, model: DropModel, showTransfer: () -> Unit) {
    var rememberDevice by remember(popup) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { model.answer(popup, false) },
        shape = CardShape,
        title = { Text(popup.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(popup.detail)
                popup.pairingCode?.let { code ->
                    Text(code, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = rememberDevice, onCheckedChange = { rememberDevice = it })
                        Text("Запомнить устройство")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (popup.pairingCode == null) showTransfer(); model.answer(popup, true, rememberDevice) }) {
                Text(if (popup.pairingCode == null) "Принять" else "Совпадает")
            }
        },
        dismissButton = { TextButton(onClick = { model.answer(popup, false) }) { Text("Отклонить") } }
    )
}

@Composable
private fun Panel(highlight: Boolean = false, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(shape = CardShape, color = if (highlight) scheme.surfaceVariant else scheme.surface,
        border = BorderStroke(1.dp, if (highlight) scheme.outline else scheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp), content = content)
    }
}

@Composable
private fun Overline(label: String) = Text(label, color = MaterialTheme.colorScheme.primary,
    fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.5.sp)
