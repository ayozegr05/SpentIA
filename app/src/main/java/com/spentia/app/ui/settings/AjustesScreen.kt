package com.spentia.app.ui.settings

import android.app.NotificationManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.spentia.app.BuildConfig
import com.spentia.app.core.RestoreRecovery
import com.spentia.app.data.gmail.GmailConnectResult
import com.spentia.app.data.gmail.GmailConnectStep
import com.spentia.app.data.gmail.GmailDisconnectOutcome
import com.spentia.app.data.gmail.GmailStatus
import com.spentia.app.data.local.entity.MerchantAliasEntity
import com.spentia.app.data.repository.BackupCrypto
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.NotificationLogger
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.ui.components.TicketConsentDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AjustesScreen(
    onBack: () -> Unit,
    onCsvImport: () -> Unit = {},
    onRecon: () -> Unit = {},
    viewModel: AjustesViewModel = hiltViewModel()
) {
    val packages by viewModel.packages.collectAsState()
    val ignoreKeywords by viewModel.ignoreKeywords.collectAsState()
    val ticketScanConsent by viewModel.ticketScanConsent.collectAsState()
    // DEDUP-04c: alias comerciales — listado + revocación en Ajustes.
    LaunchedEffect(Unit) { viewModel.loadAliases() }
    var showTicketConsent by remember { mutableStateOf(false) }
    var aliasToRevoke by remember { mutableStateOf<MerchantAliasEntity?>(null) }
    var customPackage by remember { mutableStateOf("") }
    var newIgnoreKeyword by remember { mutableStateOf("") }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // GMAIL-01a: conexión Gmail API (solo estado + OAuth; sin sync).
    val gmailState by viewModel.gmailState.collectAsState()
    var showGmailDisconnect by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { viewModel.revalidateGmail(context as android.app.Activity) }
    var pendingImport by remember { mutableStateOf<String?>(null) }
    var pendingEncImport by remember { mutableStateOf<String?>(null) }
    var showRestoreConfirm by remember { mutableStateOf(false) }
    var showLegacyConfirm by remember { mutableStateOf(false) }
    var showEncExport by remember { mutableStateOf(false) }
    var showEncImport by remember { mutableStateOf(false) }
    var encImportFailed by remember { mutableStateOf(false) }
    var showUndoConfirm by remember { mutableStateOf(false) }
    // null = still loading — the initial read parses the whole
    // recovery snapshot and must never run on the main thread.
    var recoveryStatus by remember {
        mutableStateOf<RestoreRecovery.Status?>(null)
    }
    var autoStatus by remember {
        mutableStateOf<com.spentia.app.core.AutoBackups.Status?>(null)
    }
    /** Monotonic counter so a slow earlier read can never overwrite
     *  a newer status — only the latest issued refresh applies. */
    var recoverySeq by remember { mutableIntStateOf(0) }
    var autoSeq by remember { mutableIntStateOf(0) }
    // Gate and pending payload live in the ViewModel: they survive an
    // Activity recreation so a picker callback still finds its owner
    // and the export content. Never persisted — memory only.
    val pickerGate = viewModel.pickerGate
    // rememberSaveable flags DO survive process death (unlike the
    // ViewModel): they are the only evidence left when a picker result
    // arrives and both owner and payload are gone — they let the
    // callback tell "lost operation" apart from "stale callback".
    var exportAwaitingPicker by rememberSaveable { mutableStateOf(false) }
    var importAwaitingPicker by rememberSaveable { mutableStateOf(false) }
    var showNotifLog by remember { mutableStateOf(false) }
    var logEntries by remember { mutableStateOf(listOf<NotificationLogger.Entry>()) }

    /** Single in-flight backup operation: export, restore, undo, the
     *  SAF write and any pending confirmation all block the others. */
    val opInFlight = pickerGate.busy || viewModel.pendingExport != null ||
        pendingImport != null || pendingEncImport != null

    fun refreshRecoveryStatus() {
        val seq = ++recoverySeq
        scope.launch {
            val s = withContext(Dispatchers.IO) { viewModel.recoveryStatus() }
            if (seq == recoverySeq) recoveryStatus = s
        }
    }

    fun refreshAutoStatus() {
        val seq = ++autoSeq
        scope.launch {
            val s = withContext(Dispatchers.IO) {
                com.spentia.app.core.AutoBackups.status(context)
            }
            if (seq == autoSeq) autoStatus = s
        }
    }

    LaunchedEffect(Unit) {
        // A worker coroutine that died with the previous composition
        // (recreation mid-operation) leaves the ViewModel-held gate
        // busy — free it and inform, never silently. A pending SAF
        // picker is NOT orphaned: its callback can still arrive.
        if (viewModel.reconcileOrphanedBackupOp()) {
            Toast.makeText(
                context,
                "La operación de copia fue cancelada al recargar la pantalla",
                Toast.LENGTH_SHORT
            ).show()
        }
        refreshAutoStatus()
        refreshRecoveryStatus()
    }

    // The status line follows reality on every path that can change it:
    // returning to the screen (worker ran in the meantime) and the
    // unique-work observation (worker finishes while it stays visible).
    // No polling — lifecycle + WorkManager signals only.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val resumeObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshAutoStatus()
        }
        lifecycleOwner.lifecycle.addObserver(resumeObserver)
        val workLive = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkLiveData(
                com.spentia.app.core.AutoBackups.WORK_NAME
            )
        var lastSeen: WorkInfo.State? = null
        val workObserver = Observer<List<WorkInfo>> { infos ->
            val state = infos.firstOrNull()?.state
            if (autoBackupRunFinished(lastSeen, state)) refreshAutoStatus()
            lastSeen = state
        }
        workLive.observe(lifecycleOwner, workObserver)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(resumeObserver)
            workLive.removeObserver(workObserver)
        }
    }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        // Only the operation that opened THIS picker may finish it.
        // The saveable flag tells a lost pending export (Activity
        // recreation destroyed ViewModel + payload) apart from a
        // genuinely stale callback.
        val awaiting = exportAwaitingPicker
        exportAwaitingPicker = false
        val op = pickerGate.pickerOwner(PickerOpGate.Picker.EXPORT)
        when (safPickerOutcome(op, awaiting)) {
            SafPickerOutcome.IGNORE ->
                return@rememberLauncherForActivityResult
            SafPickerOutcome.REPORT_LOST -> {
                // Nothing was written — including any empty document
                // the provider may already have created — and the
                // user is told to repeat the export.
                toast(
                    "La exportación fue cancelada: no se guardó el " +
                        "archivo. Repite la operación."
                )
                return@rememberLauncherForActivityResult
            }
            SafPickerOutcome.PROCEED -> pickerGate.resume(op!!)
        }
        val json = viewModel.pendingExport
        viewModel.pendingExport = null
        // The picker callback always releases the busy gate — a SAF
        // cancellation (uri == null) frees it exactly like a write.
        if (uri != null && json != null) {
            viewModel.activeJob = scope.launch {
                try {
                    val ok = withContext(Dispatchers.IO) {
                        BackupCrypto.writeExport(
                            context.contentResolver.openOutputStream(uri),
                            json.toByteArray(Charsets.UTF_8)
                        )
                    }
                    toast(if (ok) "Backup exportado" else "Error al exportar")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // Cancelled work reports nothing — never an
                    // export error toast.
                    throw e
                } catch (e: Exception) {
                    toast("Error al exportar")
                } finally {
                    pickerGate.release(op)
                    viewModel.activeJob = null
                }
            }
        } else {
            pickerGate.release(op)
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val awaiting = importAwaitingPicker
        importAwaitingPicker = false
        val op = pickerGate.pickerOwner(PickerOpGate.Picker.IMPORT)
        when (safPickerOutcome(op, awaiting)) {
            SafPickerOutcome.IGNORE ->
                return@rememberLauncherForActivityResult
            SafPickerOutcome.REPORT_LOST -> {
                toast(
                    "La importación fue cancelada: vuelve a elegir " +
                        "el archivo."
                )
                return@rememberLauncherForActivityResult
            }
            SafPickerOutcome.PROCEED -> pickerGate.resume(op!!)
        }
        // Busy was armed BEFORE the picker opened — a SAF
        // cancellation releases it exactly like a finished triage.
        if (uri == null) {
            pickerGate.release(op)
        } else {
            // Bounded read + kind detection + size policy ALL off the
            // main thread inside BackupCrypto.readImport; the UI only
            // sees the routing outcome. A rejection leaves DB and
            // recovery untouched.
            viewModel.activeJob = scope.launch {
                try {
                    when (
                        val read = withContext(Dispatchers.IO) {
                            BackupCrypto.readImport(
                                context.contentResolver.openInputStream(uri)
                            )
                        }
                    ) {
                        BackupCrypto.ImportRead.TooLarge ->
                            toast("El archivo supera el tamaño máximo soportado")
                        is BackupCrypto.ImportRead.Encrypted -> {
                            pendingEncImport = read.text
                            encImportFailed = false
                            showEncImport = true
                        }
                        is BackupCrypto.ImportRead.Plain -> {
                            pendingImport = read.text
                            showRestoreConfirm = true
                        }
                        BackupCrypto.ImportRead.Unreadable ->
                            toast("No se pudo leer el archivo")
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // Cancelled work reports nothing — never an
                    // unreadable-file toast.
                    throw e
                } catch (e: Exception) {
                    toast("No se pudo leer el archivo")
                } finally {
                    // The gate releases with the triage — a pending
                    // dialog keeps other operations blocked through
                    // opInFlight, not through busy work.
                    pickerGate.release(op)
                    viewModel.activeJob = null
                }
            }
        }
    }

    val known = SettingsRepository.KNOWN_PAYMENT_APPS
    val knownIds = known.map { it.first }.toSet()
    val custom = packages.filter { it !in knownIds }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Ajustes") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Atrás")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                Text(
                    "Apps de pago escuchadas",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    "SpentIA solo procesa notificaciones de las apps que actives aquí.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            items(known) { (packageName, label) ->
                PackageRow(
                    label = label,
                    packageName = packageName,
                    enabled = packageName in packages,
                    onToggle = { viewModel.toggle(packageName, it) }
                )
            }

            if (custom.isNotEmpty()) {
                item {
                    Text("Personalizadas", style = MaterialTheme.typography.titleMedium)
                }
                items(custom.toList()) { packageName ->
                    PackageRow(
                        label = packageName,
                        packageName = packageName,
                        enabled = true,
                        onToggle = { viewModel.toggle(packageName, it) }
                    )
                }
            }

            item {
                Text("Escáner de tickets", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Si lo activas, las fotos de tickets se envían a Google " +
                        "Gemini para extraer el gasto. Desactivado, las " +
                        "imágenes no salen del móvil: el gasto se añade a mano.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Enviar tickets a Gemini",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = ticketScanConsent,
                            onCheckedChange = { wanted ->
                                // Activar exige el aviso informado: el
                                // consentimiento solo se guarda si se
                                // acepta en el diálogo. Desactivar es
                                // inmediato (revocación).
                                if (wanted) showTicketConsent = true
                                else viewModel.setTicketScanConsent(false)
                            }
                        )
                    }
                }
            }

            item {
                // GMAIL-01a: conexión OAuth con gmail.readonly. Solo
                // gestiona la autorización — aún no hay lectura ni
                // sync de correo (GMAIL-01b+), y la captura por
                // notificaciones de Gmail sigue siendo el toggle de
                // "Apps de pago escuchadas", independiente de esto.
                Text("Gmail (API)", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Conecta tu cuenta para que SpentIA pueda leer los " +
                        "correos de pago (solo lectura). El consentimiento " +
                        "se pide aquí, nunca al instalar, y puedes " +
                        "desconectar cuando quieras — tus gastos y " +
                        "decisiones no se borran.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            when (gmailState.status) {
                                GmailStatus.CONNECTED ->
                                    "Conectado como ${gmailState.account ?: "?"}"
                                GmailStatus.AUTH_REQUIRED ->
                                    "Autorización requerida — vuelve a conectar"
                                GmailStatus.ERROR ->
                                    if (gmailState.errorCode == "not_configured")
                                        "Falta configurar el proyecto de Google Cloud"
                                    else
                                        "Error de conexión (${gmailState.errorCode ?: "?"})"
                                GmailStatus.DISCONNECTED ->
                                    if (gmailState.revocationPending)
                                        "Desconectado — revocación pendiente " +
                                            "para ${gmailState.account ?: "?"}"
                                    else "Desconectado"
                            },
                            style = MaterialTheme.typography.titleSmall
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            when {
                                gmailState.revocationPending -> {
                                    // La revocación remota falló: la cuenta
                                    // queda retenida para reintentarla y la
                                    // conexión de otra cuenta está bloqueada
                                    // hasta resolverla.
                                    TextButton(onClick = {
                                        viewModel.retryGmailRevocation(
                                            context as android.app.Activity
                                        ) { outcome ->
                                            toast(
                                                if (outcome ==
                                                    GmailDisconnectOutcome.DONE
                                                ) "Revocación completada"
                                                else "La revocación sigue " +
                                                    "pendiente — reintenta " +
                                                    "con conexión"
                                            )
                                        }
                                    }) {
                                        Text("Reintentar revocación")
                                    }
                                }
                                gmailState.status == GmailStatus.CONNECTED -> {
                                    TextButton(onClick = { showGmailDisconnect = true }) {
                                        Text("Desconectar")
                                    }
                                }
                                else -> {
                                    TextButton(onClick = {
                                        scope.launch {
                                            when (val step = viewModel
                                                .startGmailConnect(
                                                    context as android.app.Activity
                                                )
                                            ) {
                                                is GmailConnectStep.LaunchConsent ->
                                                    step.intentSender?.let {
                                                        // Legacy per-launch request code ON PURPOSE:
                                                        // step.requestId round-trips through the
                                                        // framework into onActivityResult, binding
                                                        // the response to THIS launch — a late answer
                                                        // can never be attributed to a newer request
                                                        // (the modern Result API allocates one code
                                                        // per launcher and cannot correlate this).
                                                        @Suppress("DEPRECATION")
                                                        (context as android.app.Activity)
                                                            .startIntentSenderForResult(
                                                                it, step.requestId,
                                                                null, 0, 0, 0
                                                            )
                                                    }
                                                is GmailConnectStep.Done ->
                                                    (step.result as?
                                                        GmailConnectResult.Failed)
                                                        ?.let { f ->
                                                            toast(
                                                                if (f.code ==
                                                                    "not_configured"
                                                                ) "Falta configurar " +
                                                                    "el proyecto de " +
                                                                    "Google Cloud"
                                                                else "Error de " +
                                                                    "conexión " +
                                                                    "(${f.code})"
                                                            )
                                                        }
                                            }
                                        }
                                    }) {
                                        Text(
                                            if (gmailState.status == GmailStatus.AUTH_REQUIRED)
                                                "Volver a autorizar" else "Conectar Gmail"
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                Text("Añadir otra app", style = MaterialTheme.typography.titleMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = customPackage,
                        onValueChange = { customPackage = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("Package name (ej. com.mibanco.app)") },
                        singleLine = true
                    )
                    IconButton(
                        onClick = {
                            viewModel.addCustom(customPackage)
                            customPackage = ""
                        },
                        enabled = customPackage.isNotBlank()
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Añadir")
                    }
                }
            }

            item {
                Text("Palabras ignoradas", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Las notificaciones que contengan estas palabras no se " +
                        "convierten en gasto ni ingreso. Útil para publi, " +
                        "Saveback o transferencias entre tus propias cuentas.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ignoreKeywords.forEach { keyword ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(keyword, style = MaterialTheme.typography.bodyMedium)
                        IconButton(onClick = { viewModel.removeIgnore(keyword) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Quitar")
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = newIgnoreKeyword,
                        onValueChange = { newIgnoreKeyword = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("ej. tu nombre o la palabra de la publi") },
                        singleLine = true
                    )
                    IconButton(
                        onClick = {
                            viewModel.addIgnore(newIgnoreKeyword)
                            newIgnoreKeyword = ""
                        },
                        enabled = newIgnoreKeyword.isNotBlank()
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Añadir")
                    }
                }
            }

            item {
                Text("Copia de seguridad", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Exporta todos tus datos (gastos, categorías, reglas, viajes y plazos) a " +
                        "un archivo JSON que puedes guardar donde quieras y restaurar después. " +
                        "Incluye el texto original de las notificaciones capturadas: " +
                        "guárdalo en un lugar seguro.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val op = pickerGate.arm()
                                ?: return@OutlinedButton
                            // busy is only handed to the SAF callback
                            // once the picker is actually open — every
                            // earlier exit (failure, launch throw,
                            // cancellation) releases it here.
                            viewModel.activeJob = scope.launch {
                                try {
                                    // DB dump + JSON serialization off
                                    // the main thread.
                                    when (val r = withContext(Dispatchers.Default) {
                                        viewModel.exportBackup()
                                    }) {
                                        null ->
                                            toast("Ya hay una operación en curso")
                                        is BackupManager.ExportResult.Success -> {
                                            viewModel.pendingExport = r.json
                                            try {
                                                exportLauncher.launch(
                                                    "spentia_backup.json"
                                                )
                                                exportAwaitingPicker = true
                                                pickerGate.handOff(
                                                    op, PickerOpGate.Picker.EXPORT
                                                )
                                            } catch (e: kotlinx.coroutines.CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                viewModel.pendingExport = null
                                                toast("No se pudo abrir el selector")
                                            }
                                        }
                                        is BackupManager.ExportResult.Incompatible ->
                                            toast("No se pudo generar un backup válido")
                                    }
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    toast("Error al exportar")
                                } finally {
                                    pickerGate.settle(op)
                                    viewModel.activeJob = null
                                }
                            }
                        },
                        enabled = !opInFlight,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Exportar")
                    }
                    OutlinedButton(
                        onClick = {
                            // Exclusion armed BEFORE the selector
                            // opens: it covers selection, read and
                            // classification, and releases on SAF
                            // cancel or triage completion.
                            val op = pickerGate.arm()
                                ?: return@OutlinedButton
                            try {
                                importLauncher.launch(
                                    arrayOf(
                                        "application/json", "text/plain",
                                        "application/octet-stream"
                                    )
                                )
                                importAwaitingPicker = true
                                pickerGate.handOff(op, PickerOpGate.Picker.IMPORT)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                pickerGate.release(op)
                                throw e
                            } catch (e: Exception) {
                                pickerGate.release(op)
                            }
                        },
                        enabled = !opInFlight,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Restaurar")
                    }
                }
                OutlinedButton(
                    onClick = { showEncExport = true },
                    enabled = !opInFlight,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Exportar copia cifrada")
                }
                // CSV-01: importación revisable de movimientos de
                // Trade Republic — la revisión vive en su propia
                // pantalla (picker, análisis y commit transaccional).
                OutlinedButton(
                    onClick = onCsvImport,
                    enabled = !opInFlight,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Importar CSV de Trade Republic")
                }
                // DEDUP-04c: revisión de duplicados y reconciliaciones —
                // sugerencias, uniones manuales, enlaces CSV y vetos.
                OutlinedButton(
                    onClick = onRecon,
                    enabled = !opInFlight,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Conciliaciones")
                }
                // Alias comerciales confirmados al unir: se consultan y
                // se revocan aquí; revocar no deshace uniones pasadas.
                if (viewModel.merchantAliases.isNotEmpty()) {
                    Text(
                        "Alias comerciales",
                        style = MaterialTheme.typography.titleSmall
                    )
                    viewModel.merchantAliases.forEach { alias ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "${alias.labelA ?: alias.identityA} ↔ " +
                                        (alias.labelB ?: alias.identityB),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    "${alias.pkgA.substringAfterLast('.')} ↔ " +
                                        alias.pkgB.substringAfterLast('.'),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = {
                                aliasToRevoke = alias
                            }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "Revocar alias"
                                )
                            }
                        }
                    }
                }
                aliasToRevoke?.let { alias ->
                    AlertDialog(
                        onDismissRequest = { aliasToRevoke = null },
                        title = { Text("Revocar alias") },
                        text = {
                            Text(
                                "«${alias.labelA ?: alias.identityA} ↔ " +
                                    (alias.labelB ?: alias.identityB) +
                                    "» dejará de corroborar parejas " +
                                    "futuras. Las uniones ya hechas " +
                                    "no se deshacen."
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                viewModel.revokeAlias(alias.id)
                                aliasToRevoke = null
                            }) { Text("Revocar") }
                        },
                        dismissButton = {
                            TextButton(onClick = { aliasToRevoke = null }) {
                                Text("Cancelar")
                            }
                        }
                    )
                }
                if (pickerGate.busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                val auto = autoStatus
                Text(
                    when {
                        auto == null -> "Copia automática: comprobando…"
                        !auto.attempted ->
                            "Copia automática: pendiente de la primera ejecución"
                        else -> {
                            val whenStr = java.time.Instant.ofEpochMilli(auto.lastAttemptMs)
                                .atZone(java.time.ZoneId.systemDefault())
                                .format(
                                    java.time.format.DateTimeFormatter.ofPattern(
                                        "d MMM yyyy, HH:mm", java.util.Locale("es", "ES")
                                    )
                                )
                            val outcome = when {
                                auto.lastFile != null && !auto.lastFileExists ->
                                    "archivo ausente"
                                else -> when (auto.lastResult) {
                                    com.spentia.app.core.AutoBackups.ResultCode.WRITTEN ->
                                        "guardada"
                                    com.spentia.app.core.AutoBackups.ResultCode.UNCHANGED ->
                                        "sin cambios"
                                    com.spentia.app.core.AutoBackups.ResultCode.EXPORT_INCOMPATIBLE ->
                                        "error: datos no exportables"
                                    com.spentia.app.core.AutoBackups.ResultCode.WRITE_FAILED ->
                                        "error de escritura"
                                    else -> "desconocido"
                                }
                            }
                            "Copia automática: $outcome ($whenStr) · " +
                                "${auto.dailyCount} diarias + ${auto.weeklyCount} semanales"
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val recovery = recoveryStatus
                if (recovery == null) {
                    Text(
                        "Copia de recuperación: comprobando…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (recovery.available) {
                    val undoWhen = java.time.Instant.ofEpochMilli(recovery.createdMs)
                        .atZone(java.time.ZoneId.systemDefault())
                        .format(
                            java.time.format.DateTimeFormatter.ofPattern(
                                "d MMM yyyy, HH:mm", java.util.Locale("es", "ES")
                            )
                        )
                    Text(
                        "Hay una copia de seguridad previa a la última restauración ($undoWhen).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = { showUndoConfirm = true },
                        enabled = !opInFlight,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Deshacer restauración")
                    }
                }
            }

            item {
                Text("Depuración", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Últimas notificaciones recibidas de las apps activadas, " +
                        "aunque no se hayan convertido en gasto. Sirve para ver " +
                        "qué texto envía cada banco.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            logEntries = withContext(Dispatchers.IO) {
                                NotificationLogger.getAll(context)
                            }
                            showNotifLog = true
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Ver registro de notificaciones")
                }
                OutlinedButton(
                    onClick = {
                        (context.getSystemService(Context.NOTIFICATION_SERVICE)
                            as NotificationManager).cancelAll()
                        toast("Notificaciones de SpentIA borradas")
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Borrar mis notificaciones")
                }
            }

            item {
                Text("Tipos de cambio", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Los importes en USD o GBP se convierten a euros con los " +
                        "tipos de referencia del Banco Central Europeo, " +
                        "servidos por Frankfurter (frankfurter.dev). Solo se " +
                        "envía la fecha del movimiento — nunca importes ni " +
                        "datos personales. Los equivalentes en € son " +
                        "estimaciones (≈), no el apunte real de tu banco.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            item {
                Text(
                    "SpentIA v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp)
                )
            }
        }
    }

    if (showGmailDisconnect) {
        AlertDialog(
            onDismissRequest = { showGmailDisconnect = false },
            title = { Text("Desconectar Gmail") },
            text = {
                Text(
                    "Se revoca el acceso de lectura de correo en este " +
                        "dispositivo. Tus gastos, enlaces y decisiones " +
                        "anteriores se conservan."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.disconnectGmail(context as android.app.Activity) { outcome ->
                        if (outcome == GmailDisconnectOutcome.REVOCATION_PENDING) {
                            toast(
                                "Sesión cerrada en el móvil; la revocación " +
                                    "en Google sigue pendiente y se reintentará."
                            )
                        }
                    }
                    showGmailDisconnect = false
                }) { Text("Desconectar") }
            },
            dismissButton = {
                TextButton(onClick = { showGmailDisconnect = false }) {
                    Text("Cancelar")
                }
            }
        )
    }

    if (showTicketConsent) {
        TicketConsentDialog(
            onAccept = {
                viewModel.setTicketScanConsent(true)
                showTicketConsent = false
            },
            onReject = { showTicketConsent = false }
        )
    }

    if (showEncExport) {
        var pw1 by remember { mutableStateOf("") }
        var pw2 by remember { mutableStateOf("") }
        var pwError by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showEncExport = false },
            title = { Text("Copia cifrada") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "La copia se cifrará con esta contraseña (AES-256-GCM). " +
                            "Si la pierdes, nadie podrá recuperar los datos: " +
                            "la contraseña no se guarda en ningún sitio.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = pw1,
                        onValueChange = { pw1 = it; pwError = null },
                        label = { Text("Contraseña") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                    )
                    OutlinedTextField(
                        value = pw2,
                        onValueChange = { pw2 = it; pwError = null },
                        label = { Text("Repetir contraseña") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                    )
                    pwError?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    when {
                        pw1.length < BackupCrypto.MIN_PASSWORD_CHARS ->
                            pwError = "Mínimo ${BackupCrypto.MIN_PASSWORD_CHARS} caracteres"
                        pw1 != pw2 ->
                            pwError = "Las contraseñas no coinciden"
                        else -> {
                            showEncExport = false
                            val chars = pw1.toCharArray()
                            pw1 = ""
                            pw2 = ""
                            val op = pickerGate.arm() ?: run {
                                chars.fill('\u0000')
                                toast("Ya hay una operación en curso")
                                return@TextButton
                            }
                            // The busy gate stays held through the SAF
                            // picker — the exportLauncher callback
                            // releases it on write AND on cancel.
                            viewModel.activeJob = scope.launch {
                                try {
                                    when (val r = withContext(Dispatchers.Default) {
                                        viewModel.exportBackup()
                                    }) {
                                        null ->
                                            toast("Ya hay una operación en curso")
                                        is BackupManager.ExportResult.Success -> {
                                            val enc = withContext(Dispatchers.Default) {
                                                BackupCrypto.encrypt(r.json, chars)
                                            }
                                            when (enc) {
                                                is BackupCrypto.EncryptResult.Ok -> {
                                                    viewModel.pendingExport = enc.envelope
                                                    try {
                                                        exportLauncher.launch(
                                                            "spentia_backup_cifrado.json"
                                                        )
                                                        exportAwaitingPicker = true
                                                        pickerGate.handOff(
                                                            op,
                                                            PickerOpGate.Picker.EXPORT
                                                        )
                                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        viewModel.pendingExport = null
                                                        toast(
                                                            "No se pudo abrir " +
                                                                "el selector"
                                                        )
                                                    }
                                                }
                                                BackupCrypto.EncryptResult.TooLarge ->
                                                    toast(
                                                        "El backup supera el tamaño " +
                                                            "máximo de cifrado"
                                                    )
                                            }
                                        }
                                        is BackupManager.ExportResult.Incompatible ->
                                            toast("No se pudo generar un backup válido")
                                    }
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    toast("Error al exportar")
                                } finally {
                                    chars.fill('\u0000')
                                    pickerGate.settle(op)
                                    viewModel.activeJob = null
                                }
                            }
                        }
                    }
                }) { Text("Cifrar y exportar") }
            },
            dismissButton = {
                TextButton(onClick = { showEncExport = false }) { Text("Cancelar") }
            }
        )
    }

    if (showEncImport) {
        var pw by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = {
                if (!busy) {
                    showEncImport = false
                    pendingEncImport = null
                }
            },
            title = { Text("Copia cifrada") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Esta copia está protegida con contraseña. " +
                            "Introdúcela para poder restaurarla.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = pw,
                        onValueChange = { pw = it; encImportFailed = false },
                        label = { Text("Contraseña") },
                        singleLine = true,
                        enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                    )
                    if (encImportFailed) {
                        Text(
                            "Contraseña incorrecta o archivo dañado",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && pw.isNotEmpty(),
                    onClick = {
                        val enc = pendingEncImport ?: return@TextButton
                        val chars = pw.toCharArray()
                        pw = ""
                        busy = true
                        scope.launch {
                            val result = try {
                                withContext(Dispatchers.Default) {
                                    try {
                                        BackupCrypto.decrypt(enc, chars)
                                    } finally {
                                        chars.fill('\u0000')
                                    }
                                }
                            } finally {
                                // Released even on cancellation — the
                                // dialog can never get stuck busy.
                                busy = false
                            }
                            when (result) {
                                is BackupCrypto.DecryptResult.Ok -> {
                                    pendingEncImport = null
                                    showEncImport = false
                                    pendingImport = result.plaintext
                                    showRestoreConfirm = true
                                }
                                BackupCrypto.DecryptResult.AuthFailed ->
                                    encImportFailed = true
                                is BackupCrypto.DecryptResult.Malformed -> {
                                    showEncImport = false
                                    pendingEncImport = null
                                    toast("Archivo de backup no válido")
                                }
                            }
                        }
                    }
                ) { Text("Desbloquear") }
            },
            dismissButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        showEncImport = false
                        pendingEncImport = null
                    }
                ) { Text("Cancelar") }
            }
        )
    }

    if (showRestoreConfirm) {
        AlertDialog(
            onDismissRequest = {
                showRestoreConfirm = false
                pendingImport = null
            },
            title = { Text("Restaurar backup") },
            text = {
                Text("Esto reemplazará TODOS los datos actuales por los del archivo. ¿Continuar?")
            },
            confirmButton = {
                TextButton(
                    enabled = !pickerGate.busy,
                    onClick = {
                        val op = pickerGate.arm() ?: run {
                            toast("Ya hay una operación en curso")
                            return@TextButton
                        }
                        val json = pendingImport
                        pendingImport = null
                        showRestoreConfirm = false
                        if (json == null) {
                            pickerGate.settle(op)
                        } else {
                            viewModel.activeJob = scope.launch {
                                try {
                                    // Validator parse + restore off the main
                                    // thread — the file can be tens of MB.
                                    when (withContext(Dispatchers.Default) {
                                        viewModel.restoreBackup(json)
                                    }) {
                                        null ->
                                            toast("Ya hay una operación en curso")
                                        is BackupManager.RestoreResult.Success ->
                                            toast("Backup restaurado")
                                        BackupManager.RestoreResult.LegacyConfirmationRequired -> {
                                            pendingImport = json
                                            showLegacyConfirm = true
                                        }
                                        is BackupManager.RestoreResult.Invalid ->
                                            toast("Archivo de backup no válido")
                                        is BackupManager.RestoreResult.UnsupportedVersion ->
                                            toast("Versión de backup no soportada")
                                        BackupManager.RestoreResult.Failed ->
                                            toast("Error al restaurar el backup")
                                    }
                                    // A restore regenerates the automatic
                                    // copy — the line must not keep the
                                    // pre-restore status.
                                    refreshAutoStatus()
                                    refreshRecoveryStatus()
                                } finally {
                                    pickerGate.settle(op)
                                    viewModel.activeJob = null
                                }
                            }
                        }
                    }
                ) { Text("Restaurar") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showRestoreConfirm = false
                    pendingImport = null
                }) { Text("Cancelar") }
            }
        )
    }

    if (showLegacyConfirm) {
        AlertDialog(
            onDismissRequest = {
                showLegacyConfirm = false
                pendingImport = null
            },
            title = { Text("Backup antiguo") },
            text = {
                Text(
                    "Este archivo usa un formato antiguo (v1) y puede estar incompleto: " +
                        "los plazos pendientes nunca se exportaban y podrían faltar otros datos. " +
                        "Se restaurará lo que haya. ¿Continuar?"
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !pickerGate.busy,
                    onClick = {
                        val op = pickerGate.arm() ?: run {
                            toast("Ya hay una operación en curso")
                            return@TextButton
                        }
                        val json = pendingImport
                        pendingImport = null
                        showLegacyConfirm = false
                        if (json == null) {
                            pickerGate.settle(op)
                        } else {
                            viewModel.activeJob = scope.launch {
                                try {
                                    when (withContext(Dispatchers.Default) {
                                        viewModel.restoreBackup(json, confirmLegacy = true)
                                    }) {
                                        null ->
                                            toast("Ya hay una operación en curso")
                                        is BackupManager.RestoreResult.Success ->
                                            toast("Backup restaurado")
                                        is BackupManager.RestoreResult.Invalid ->
                                            toast("Archivo de backup no válido")
                                        is BackupManager.RestoreResult.UnsupportedVersion ->
                                            toast("Versión de backup no soportada")
                                        BackupManager.RestoreResult.LegacyConfirmationRequired,
                                        BackupManager.RestoreResult.Failed ->
                                            toast("Error al restaurar el backup")
                                    }
                                    refreshAutoStatus()
                                    refreshRecoveryStatus()
                                } finally {
                                    pickerGate.settle(op)
                                    viewModel.activeJob = null
                                }
                            }
                        }
                    }
                ) { Text("Restaurar") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showLegacyConfirm = false
                    pendingImport = null
                }) { Text("Cancelar") }
            }
        )
    }

    if (showUndoConfirm) {
        AlertDialog(
            onDismissRequest = { showUndoConfirm = false },
            title = { Text("Deshacer restauración") },
            text = {
                Text(
                    "Se restaurará la copia de seguridad que se guardó justo antes de la " +
                        "última restauración. Los cambios que hayas hecho después de esa " +
                        "restauración se reemplazarán. ¿Continuar?"
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !pickerGate.busy,
                    onClick = {
                        val op = pickerGate.arm() ?: run {
                            toast("Ya hay una operación en curso")
                            return@TextButton
                        }
                        showUndoConfirm = false
                        viewModel.activeJob = scope.launch {
                            try {
                                when (withContext(Dispatchers.Default) {
                                    viewModel.undoRestore()
                                }) {
                                    null ->
                                        toast("Ya hay una operación en curso")
                                    is BackupManager.RestoreResult.Success ->
                                        toast("Restauración deshecha")
                                    else ->
                                        toast("No se pudo deshacer la restauración")
                                }
                                refreshAutoStatus()
                                refreshRecoveryStatus()
                            } finally {
                                pickerGate.settle(op)
                                viewModel.activeJob = null
                            }
                        }
                    }
                ) { Text("Deshacer") }
            },
            dismissButton = {
                TextButton(onClick = { showUndoConfirm = false }) { Text("Cancelar") }
            }
        )
    }

    if (showNotifLog) {
        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
        AlertDialog(
            onDismissRequest = { showNotifLog = false },
            title = { Text("Registro de notificaciones") },
            text = {
                if (logEntries.isEmpty()) {
                    Text("Sin notificaciones registradas todavía.")
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(logEntries) { e ->
                            Column {
                                Text(
                                    "${fmt.format(Date(e.ts))} · ${e.pkg.substringAfterLast('.')}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    "${e.title ?: ""} — ${e.text ?: ""}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                e.result?.let {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (it.startsWith("✗"))
                                            MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.tertiary
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showNotifLog = false }) { Text("Cerrar") }
            },
            dismissButton = {
                TextButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            NotificationLogger.clear(context)
                        }
                        logEntries = emptyList()
                    }
                }) { Text("Limpiar") }
            }
        )
    }
}


@Composable
private fun PackageRow(
    label: String,
    packageName: String,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleSmall)
                Text(
                    packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = enabled, onCheckedChange = onToggle)
        }
    }
}

/**
 * Single-owner lifecycle of one backup operation, SAF picker included.
 *
 * arm()          - starts an operation and returns its owner token, or
 *                  null while another operation is still active: the
 *                  second one is rejected, never queued or merged.
 * handOff(t, p)  - picker p actually opened: from now on only its
 *                  launcher callback may finish the operation.
 * pickerOwner(p) - token of the operation waiting on picker p, or null
 *                  when the callback is stale (no such operation).
 * resume(t)      - the picker callback claimed ownership back from the
 *                  picker to its own worker phase.
 * settle(t)      - the current phase ended (result, error or
 *                  cancellation): releases unless handed to a picker.
 * release(t)     - the operation finished (write done, SAF cancel or
 *                  failure).
 * abandonIfOrphaned - frees an owner whose worker vanished (the
 *                  composition hosting its coroutine was destroyed). A
 *                  pending SAF picker is NOT orphaned — its callback
 *                  may still arrive.
 *
 * Every mutator demands the current token: a stale or foreign token is
 * a no-op, so an old callback can never release a later operation.
 * Main-thread confined (composition scope); busy is snapshot state.
 */
internal class PickerOpGate {
    enum class Picker { EXPORT, IMPORT }

    var busy by mutableStateOf(false)
        private set
    private var owner: Long? = null
    private var picker: Picker? = null
    private var nextToken = 0L

    fun arm(): Long? {
        if (owner != null) return null
        val token = ++nextToken
        owner = token
        picker = null
        busy = true
        return token
    }

    fun handOff(token: Long, target: Picker) {
        if (token == owner) picker = target
    }

    fun pickerOwner(target: Picker): Long? =
        owner.takeIf { picker == target }

    fun resume(token: Long) {
        if (token == owner) picker = null
    }

    fun settle(token: Long) {
        if (token == owner && picker == null) clear()
    }

    fun release(token: Long) {
        if (token == owner) clear()
    }

    fun abandonIfOrphaned(workerAlive: Boolean): Boolean {
        if (owner == null || picker != null || workerAlive) return false
        clear()
        return true
    }

    private fun clear() {
        owner = null
        picker = null
        busy = false
    }
}

/** What a SAF picker callback may do, decided from gate ownership plus
 *  the saveable "picker was open" flag (which survives even process
 *  death, unlike the gate and the pending payload). */
internal enum class SafPickerOutcome { PROCEED, REPORT_LOST, IGNORE }

internal fun safPickerOutcome(op: Long?, awaiting: Boolean): SafPickerOutcome = when {
    op != null -> SafPickerOutcome.PROCEED
    awaiting -> SafPickerOutcome.REPORT_LOST
    else -> SafPickerOutcome.IGNORE
}

/** Whether a WorkInfo state transition means the auto-backup worker
 *  finished a run and wrote its result. Periodic work never reaches
 *  SUCCEEDED — a completed run cycles RUNNING -> ENQUEUED (re-queued
 *  for the next period), and a failed one leaves RUNNING too. Any
 *  transition out of RUNNING is a finished run; the initial ENQUEUED
 *  observation (no run seen) is not. */
internal fun autoBackupRunFinished(
    previous: WorkInfo.State?,
    current: WorkInfo.State?,
): Boolean = previous == WorkInfo.State.RUNNING &&
    current != null && current != WorkInfo.State.RUNNING
