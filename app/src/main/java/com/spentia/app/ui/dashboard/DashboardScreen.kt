package com.spentia.app.ui.dashboard

import com.spentia.app.R
import com.spentia.app.core.InstallmentPlans
import com.spentia.app.core.InstallmentReminders
import com.spentia.app.core.PayMethods
import com.spentia.app.core.ScanQueue
import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import android.provider.MediaStore
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.tickets.TicketExtraction
import com.spentia.app.tickets.TicketRoute
import com.spentia.app.ui.components.CategoryDonut
import com.spentia.app.ui.components.DonutSlice
import com.spentia.app.ui.components.MonthlyBarChart
import com.spentia.app.ui.components.PermissionBanner
import com.spentia.app.ui.components.PublishBanner
import com.spentia.app.ui.components.ReconBanner
import com.spentia.app.ui.components.TicketConsentDialog
import com.spentia.app.ui.components.WeeklyBarChart
import com.spentia.app.ui.components.isNotificationListenerEnabled
import com.spentia.app.ui.components.publishBlockedReason
import com.spentia.app.ui.util.CategoryColors
import com.spentia.app.ui.theme.InsightYellow
import com.spentia.app.ui.util.formatCents
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit


@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DashboardScreen(
    onOpenSettings: () -> Unit = {},
    onOpenTrips: () -> Unit = {},
    onOpenAnnual: () -> Unit = {},
    onOpenRecon: () -> Unit = {},
    highlightExpenseId: Long = -1L,
    openAddExpense: Boolean = false,
    onAddExpenseOpened: () -> Unit = {},
    sharedImages: List<Pair<Uri, Uri>>? = null,
    onSharedImageConsumed: () -> Unit = {},
    pendingMonthOffset: Long? = null,
    onMonthOffsetConsumed: () -> Unit = {},
    viewModel: DashboardViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    // DEDUP-04d: banner contextual de Conciliaciones — visible solo
    // con sugerencias pendientes y no descartado esta sesión.
    val showReconBanner by viewModel.showReconBanner.collectAsState()
    val reconPendingCount by viewModel.reconPendingCount.collectAsState()
    val recurringMerchants = remember(state.recurring) {
        state.recurring.mapTo(mutableSetOf()) { it.merchant.trim().lowercase() }
    }
    val context = LocalContext.current

    var listenerEnabled by remember { mutableStateOf(isNotificationListenerEnabled(context)) }
    var publishBlock by remember { mutableStateOf(publishBlockedReason(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                listenerEnabled = isNotificationListenerEnabled(context)
                publishBlock = publishBlockedReason(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var showAddExpense by remember { mutableStateOf(false) }
    var editingExpense by remember { mutableStateOf<ExpenseEntity?>(null) }
    var askingInstallment by remember { mutableStateOf<InstallmentEntity?>(null) }
    // Plazos ya preguntados en esta sesión (si se cierra sin responder
    // no vuelve a saltar hasta reabrir la app; la noti diaria sigue).
    val askedInstallments = remember { mutableSetOf<Long>() }
    var highlightId by remember { mutableStateOf(highlightExpenseId) }

    // Salto "ver ese mes" desde el resumen anual.
    LaunchedEffect(pendingMonthOffset) {
        pendingMonthOffset?.let {
            viewModel.setMonthOffset(it)
            onMonthOffsetConsumed()
        }
    }

    // Al entrar desde una notificación de captura: mes actual y sin
    // filtros para que el movimiento seguro está en la lista.
    LaunchedEffect(highlightExpenseId) {
        if (highlightExpenseId > 0) {
            viewModel.setMonthOffset(0)
            viewModel.setFilterQuery("")
            viewModel.setFilterCategory(null)
            viewModel.setFilterPayMethod(null)
            highlightId = highlightExpenseId
        }
    }

    // Plazo vencido sin noticia del cargo: se pregunta con el diálogo
    // (Sí / 3 días / 5 días / No) en cuanto llega su día, no antes.
    LaunchedEffect(state.upcomingInstallments, askingInstallment) {
        if (askingInstallment == null) {
            state.upcomingInstallments
                .firstOrNull { InstallmentPlans.isDue(it) && it.id !in askedInstallments }
                ?.let {
                    askedInstallments += it.id
                    askingInstallment = it
                }
        }
    }

    // Entrada desde el tile de ajustes rápidos o el shortcut: abre el
    // diálogo de añadir gasto directamente.
    LaunchedEffect(openAddExpense) {
        if (openAddExpense) {
            showAddExpense = true
            onAddExpenseOpened()
        }
    }

    var showTicketChooser by remember { mutableStateOf(false) }
    var showImproveConsent by remember { mutableStateOf(false) }
    var scanningTicket by remember { mutableStateOf(false) }
    // El borrador editable de revisión vive en la sesión, no en el
    // `remember` del diálogo: sobrevive a que el diálogo se cierre y
    // recree (re-análisis en nube, aviso de consentimiento, revocación).
    val scanSession = remember {
        TicketScanSession { e -> TicketDraft(e, state.categoryList) }
    }
    var cameraUri by remember { mutableStateOf<Uri?>(null) }
    var scannedSourceUri by remember { mutableStateOf<Uri?>(null) }

    // Consentimiento del escáner: puerta reactiva para la UI (la
    // lectura dentro de corrutinas va a StateFlow, no a este estado).
    val ticketScanConsent by viewModel.ticketScanConsent.collectAsState()
    var scanJob by remember { mutableStateOf<Job?>(null) }

    // Solo las copias nuestras (file:// o FileProvider) se borran; las
    // content:// de galería o de otras apps son del usuario.
    fun deleteCachedCopy(uri: Uri) {
        if (uri.scheme == "file" ||
            uri.authority == "${context.packageName}.fileprovider"
        ) {
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
    }

    fun processTicketImage(uri: Uri) {
        // LOCAL-FIRST: todo ticket se lee primero en el dispositivo.
        // La nube solo se usa si el usuario la pide expresamente desde
        // el diálogo de revisión (reanalyzeWithCloud).
        scanJob = scope.launch {
            scanningTicket = true
            val base64 = encodeTicketImage(context, uri)
            scanSession.onEncoded(base64)
            // La copia en cache ya no hace falta: se borra al instante.
            deleteCachedCopy(uri)
            val result = base64?.let { viewModel.analyzeTicket(it, "image/jpeg") }
            scanningTicket = false
            result?.onSuccess { scanSession.onLocalResult(it) }
                ?.onFailure {
                    Toast.makeText(
                        context,
                        "No se pudo analizar el ticket: ${it.localizedMessage}",
                        Toast.LENGTH_LONG
                    ).show()
                } ?: Toast.makeText(context, "No se pudo leer la imagen", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Elección explícita del usuario: re-analizar el MISMO ticket por
     * la ruta nube. Sin consentimiento se pide primero — la petición
     * solo sale si se acepta en el aviso. La respuesta de Gemini es
     * una SUGERENCIA que el usuario aplica o descarta expresamente;
     * el borrador con sus ediciones no se toca. Si la nube falla, se
     * vuelve a la extracción local ya mostrada.
     */
    fun runCloudReanalysis(base64: String) {
        scanSession.beginCloudReanalysis()
        scanJob = scope.launch {
            scanningTicket = true
            val result = viewModel.analyzeTicket(
                base64, "image/jpeg", preferCloud = true
            )
            scanningTicket = false
            // Revocación mientras la llamada cloud ya enviada volvía:
            // la petición no se puede retirar, pero el resultado se
            // descarta.
            val extraction = result.getOrNull()
            if (extraction != null &&
                extraction.route == TicketRoute.CLOUD_GEMINI &&
                !viewModel.ticketScanConsent.value
            ) {
                scanSession.onConsentRevoked()
                return@launch
            }
            result.onSuccess { scanSession.onCloudResult(it) }
                .onFailure {
                    scanSession.onCloudFailure()
                    Toast.makeText(
                        context,
                        "No se pudo analizar en la nube: ${it.localizedMessage}",
                        Toast.LENGTH_LONG
                    ).show()
                }
        }
    }

    fun reanalyzeWithCloud() {
        val b64 = scanSession.base64 ?: return
        if (!viewModel.ticketScanConsent.value) {
            showImproveConsent = true
            return
        }
        runCloudReanalysis(b64)
    }

    // Imagen compartida a la app desde otra app (p.ej. captura de un
    // Bizum en Trade Republic): se analiza como ticket directamente.

    val takePictureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { ok ->
        if (ok) cameraUri?.let { processTicketImage(it) }
        cameraUri = null
    }

    // Cola de imágenes a escanear (multi-selección de galería): se
    // confirman una a una en orden. La ruta local/nube se decide por
    // elemento al analizar — revocar el consentimiento vacía la cola
    // desde el LaunchedEffect de abajo.
    // Cada elemento: (imagen a analizar, original a mandar a papelera).
    val scanQueue = remember { ScanQueue() }
    var scanTotal by remember { mutableStateOf(0) }
    var scanIndex by remember { mutableStateOf(0) }
    var scanSaved by remember { mutableStateOf(0) }

    // Tras guardar un gasto desde una imagen externa (captura de
    // pantalla de un Bizum, foto de galería...), Android pregunta con su
    // diálogo si mover la foto original a la papelera (recuperable).
    // En multi-escaneo se pregunta foto a foto y la cola NO avanza hasta
    // responder (el launcher solo admite una petición pendiente). Al
    // terminar todo: aviso de gastos guardados + aviso de fotos a papelera.
    var scanTrashed by remember { mutableStateOf(0) }
    var trashAnswered by remember { mutableStateOf(0) }

    val deleteImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) scanTrashed++
        trashAnswered++
    }

    // Las URIs del selector de fotos (content://media/picker/...) hay
    // que resolverlas a su URI real de MediaStore para poder borrar.
    fun resolveMediaUri(uri: Uri): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            uri.authority == MediaStore.AUTHORITY
        ) {
            runCatching { MediaStore.getMediaUri(context, uri) }
                .getOrNull()?.let { return it }
        }
        // Fallback: la URI del picker suele terminar en el ID de MediaStore.
        // Solo en URIs de MediaStore: en enlaces de otras apps el último
        // número no es el ID y podría señalar OTRA foto.
        if (uri.authority == MediaStore.AUTHORITY) uri.lastPathSegment?.toLongOrNull()?.let { id ->
            return ContentUris.withAppendedId(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
            )
        }
        return uri
    }

    // true si se lanzó el diálogo del sistema (hay que esperar respuesta).
    fun requestTrash(uri: Uri): Boolean {
        val target = resolveMediaUri(uri)
        if (target.authority != MediaStore.AUTHORITY) {
            Toast.makeText(
                context,
                "No encontré la foto original en la galería. Da permiso de " +
                    "Fotos a SpentIA en Ajustes del móvil para poder borrarla.",
                Toast.LENGTH_LONG
            ).show()
            return false
        }
        val err = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val request = MediaStore.createTrashRequest(
                    context.contentResolver, listOf(target), true
                )
                deleteImageLauncher.launch(
                    IntentSenderRequest.Builder(request.intentSender).build()
                )
                return true
            }
            if (context.contentResolver.delete(target, null, null) > 0) scanTrashed++
        }.exceptionOrNull()
        if (err != null) {
            Toast.makeText(
                context,
                "No se pudo borrar: ${err.javaClass.simpleName}: ${err.message}",
                Toast.LENGTH_LONG
            ).show()
        }
        return false
    }

    fun finishScan() {
        if (scanSaved > 0) {
            Toast.makeText(
                context,
                if (scanSaved == 1) "Gasto guardado" else "$scanSaved gastos guardados",
                Toast.LENGTH_SHORT
            ).show()
        }
        if (scanTrashed > 0) {
            Toast.makeText(
                context,
                if (scanTrashed == 1) "Foto movida a la papelera"
                else "$scanTrashed fotos movidas a la papelera",
                Toast.LENGTH_SHORT
            ).show()
        }
        scanTotal = 0
        scanSaved = 0
        scanTrashed = 0
        scanSession.onReset()
    }

    fun enqueueImages(items: List<Pair<Uri, Uri>>) {
        val first = scanQueue.enqueue(items) ?: run {
            items.forEach { deleteCachedCopy(it.first) }
            return
        }
        scanTotal = items.size
        scanIndex = 1
        scanSaved = 0
        scanTrashed = 0
        scannedSourceUri = first.second
        processTicketImage(first.first)
    }

    fun advanceImageQueue() {
        val next = scanQueue.advance()
        if (next != null) {
            scanIndex++
            scannedSourceUri = next.second
            processTicketImage(next.first)
        } else {
            finishScan()
        }
    }

    // Revocación del consentimiento de nube: se cancela el análisis en
    // curso y se descarta la cola (las copias temporales en caché se
    // borran). Una petición ya enviada a Gemini no se puede retirar —
    // su respuesta se descarta en runCloudReanalysis. La revisión
    // local con su borrador editado se restaura — revocar la nube no
    // tira el trabajo manual del usuario.
    LaunchedEffect(ticketScanConsent) {
        if (!ticketScanConsent) {
            scanJob?.cancel()
            scanQueue.remaining.forEach { deleteCachedCopy(it.first) }
            scanQueue.clear()
            scanSession.onConsentRevoked()
            scannedSourceUri = null
            scanningTicket = false
            scanTotal = 0
            scanSaved = 0
            scanTrashed = 0
        }
    }

    // Respondido el diálogo de papelera → sigue la cola.
    LaunchedEffect(trashAnswered) {
        if (trashAnswered > 0) advanceImageQueue()
    }

    val pickImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris -> enqueueImages(uris.map { it to it }) }

    // Imágenes compartidas desde otra app (una o varias): misma cola
    // que la multifoto; se analiza la copia y se ofrece borrar el original.
    LaunchedEffect(sharedImages) {
        if (!sharedImages.isNullOrEmpty()) {
            enqueueImages(sharedImages)
            onSharedImageConsumed()
        }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("SpentIA") },
                actions = {
                    IconButton(onClick = onOpenTrips) {
                        Icon(Icons.Default.Flight, contentDescription = "Viajes")
                    }
                    IconButton(onClick = {
                        // El escáner siempre arranca en local — la nube
                        // es una elección explícita en el diálogo de
                        // revisión ("Mejorar con IA"), nunca por defecto.
                        showTicketChooser = true
                    }) {
                        Icon(Icons.Default.PhotoCamera, contentDescription = "Escanear ticket")
                    }
                    IconButton(onClick = { shareCsv(context, scope, viewModel.exportCsv(), state.monthLabel) }) {
                        Icon(Icons.Default.Share, contentDescription = "Exportar CSV")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Ajustes")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showAddExpense = true }) {
                Icon(Icons.Default.Add, contentDescription = "Añadir gasto")
            }
        }
    ) { padding ->
        val filterIndex = run {
            var i = if (!listenerEnabled || publishBlock != null) 3 else 2 // banner? + navegador + resumen
            if (showReconBanner) i++
            if (state.monthOffset == 0L && state.activeTrip != null) i++
            if (state.monthlyTotals.any { it.totalCents > 0 }) i++
            if (state.weeklyTotals.any { it > 0 }) i++
            if (state.byCategory.isNotEmpty()) i++
            if (state.byCategory.any { it.budgetCents != null }) {
                i += 1 + state.byCategory.count { it.budgetCents != null }
            }
            if (state.insights.isNotEmpty()) i++
            if (state.recurring.isNotEmpty()) i++
            i
        }

        // Scrollea hasta el movimiento que abrió la notificación, si está
        // en la lista, y lo mantiene resaltado unos segundos.
        LaunchedEffect(state.expenses, highlightId) {
            if (highlightId > 0) {
                val pos = state.expenses.indexOfFirst { it.id == highlightId }
                if (pos >= 0) {
                    listState.animateScrollToItem(filterIndex + 1 + pos)
                    kotlinx.coroutines.delay(2600)
                    highlightId = -1L
                }
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (!listenerEnabled) {
                item { PermissionBanner(context) }
            } else publishBlock?.let { block ->
                // Avisos propios desactivados: la captura sigue — la
                // alerta es informativa, nunca bloqueante (NOTIF-01).
                item { PublishBanner(context, block) }
            }

            if (showReconBanner) {
                // DEDUP-04d: acceso contextual a Conciliaciones; el
                // contador se recalcula con cada cambio (unir,
                // separar, deshacer, revocar) y el descarte es solo
                // de sesión.
                item {
                    ReconBanner(
                        pendingCount = reconPendingCount,
                        onReview = onOpenRecon,
                        onDismiss = { viewModel.dismissReconBanner() }
                    )
                }
            }

            item {
                MonthNavigator(
                    label = state.monthLabel,
                    canGoForward = state.monthOffset < state.maxForwardOffset,
                    onPrev = { viewModel.previousMonth() },
                    onNext = { viewModel.nextMonth() }
                )
            }

            item {
                SummaryCard(
                    state.totalCents, state.count, state.deltaPercent,
                    state.incomeCents, state.monthTotals, state.incomeTotals,
                    state.deltaEstimated
                )
            }

            if (state.monthOffset == 0L) {
                state.activeTrip?.let { trip ->
                    item {
                        ActiveTripCard(
                            trip = trip,
                            totalCents = state.activeTripCents,
                            count = state.activeTripCount,
                            onClick = onOpenTrips
                        )
                    }
                }
            }

            if (state.monthOffset == 0L && state.upcomingInstallments.isNotEmpty()) {
                item {
                    UpcomingInstallmentsCard(state.upcomingInstallments)
                }
            }

            if (state.monthlyTotals.any { it.totalCents > 0 }) {
                item {
                    ChartCard(title = "Últimos 6 meses") {
                        MonthlyBarChart(
                            months = state.monthlyTotals,
                            selectedOffset = state.monthOffset,
                            onSelect = { viewModel.setMonthOffset(it) }
                        )
                    }
                }
            }

            if (state.weeklyTotals.any { it > 0 }) {
                item {
                    ChartCard(title = "Gasto por semana") {
                        WeeklyBarChart(
                            totalsCents = state.weeklyTotals,
                            labels = state.weeklyLabels
                        )
                    }
                }
            }

            if (state.byCategory.isNotEmpty()) {
                item {
                    var byMerchant by rememberSaveable { mutableStateOf(false) }
                    ChartCard(title = "Gasto por") {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            FilterChip(
                                selected = !byMerchant,
                                onClick = { byMerchant = false },
                                label = { Text("Categorías") }
                            )
                            FilterChip(
                                selected = byMerchant,
                                onClick = { byMerchant = true },
                                label = { Text("Comercios") }
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        if (byMerchant) {
                            MerchantList(state.byMerchant) { name ->
                                viewModel.setFilterQuery(name)
                                scope.launch { listState.animateScrollToItem(filterIndex) }
                            }
                        } else {
                            CategoryDonut(
                                slices = state.byCategory.map {
                                    DonutSlice(
                                        color = CategoryColors.parse(it.colorHex),
                                        valueCents = it.totalCents,
                                        label = it.name
                                    )
                                },
                                centerLabel = formatCents(state.totalCents)
                            )
                        }
                    }
                }
            }

            if (state.byCategory.any { it.budgetCents != null }) {
                item { Text("Presupuestos", style = MaterialTheme.typography.titleMedium) }
                items(state.byCategory.filter { it.budgetCents != null }) { cat ->
                    BudgetRow(cat)
                }
            }

            if (state.insights.isNotEmpty()) {
                item {
                    ChartCard(title = "Insights") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            state.insights.forEach { insight ->
                                Row(
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Lightbulb,
                                        contentDescription = null,
                                        tint = InsightYellow,
                                        modifier = Modifier
                                            .size(20.dp)
                                            .padding(top = 2.dp)
                                    )
                                    Text(
                                        insight.text,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item {
                AnnualTeaserCard(
                    year = state.year,
                    spentCents = state.yearSpentCents,
                    incomeCents = state.yearIncomeCents,
                    onClick = onOpenAnnual
                )
            }

            if (state.recurring.isNotEmpty()) {
                item {
                    ChartCard(title = "Suscripciones detectadas") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            state.recurring.forEach { rec ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column {
                                        Text(rec.merchant, style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            "cada ~${rec.avgIntervalDays} días · ${rec.monthsCovered} meses",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        "${formatCents(rec.avgAmountCents)}/mes",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                }
                            }
                        }
                    }
                }
            }


            stickyHeader {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    FilterRow(
                        state = state,
                        onCategorySelected = { viewModel.setFilterCategory(it) },
                        onQueryChanged = { viewModel.setFilterQuery(it) },
                        onSearchFocused = {
                            scope.launch { listState.animateScrollToItem(filterIndex) }
                        },
                        onAdvancedFilters = { from, to, min, max ->
                            viewModel.setAdvancedFilters(from, to, min, max)
                        }
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                    ) {
                        PayMethods.ALL.forEach { (value, label) ->
                            val on = state.filters.payMethod == value
                            FilterChip(
                                selected = on,
                                onClick = { viewModel.setFilterPayMethod(if (on) null else value) },
                                label = { Text(label) }
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Movimientos (${state.count})",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.height(10.dp))
                }
            }

            if (state.expenses.isEmpty()) {
                item {
                    Text(
                        "Aún no hay gastos registrados. Pulsa + para añadir un gasto.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                items(state.expenses, key = { it.id }) { expense ->
                    ExpenseRow(
                        expense = expense,
                        category = state.categories[expense.categoryId],
                        tripName = state.tripMap[expense.tripId]?.name,
                        highlighted = expense.id == highlightId,
                        eurEquivalentCents = state.equivalents[expense.id],
                        onClick = { editingExpense = expense },
                        onDelete = { viewModel.deleteExpense(expense.id) }
                    )
                }
            }

            item { Spacer(Modifier.height(80.dp)) }
        }
    }

    if (showAddExpense) {
        EditExpenseDialog(
            expense = null,
            categories = state.categoryList,
            trips = state.trips,
            recurringMerchants = recurringMerchants,
            noteSuggestions = state.noteSuggestions,
            onDismiss = { showAddExpense = false },
            onSave = { entity, chargeDay ->
                viewModel.addExpense(entity, chargeDay)
                showAddExpense = false
            }
        )
    }

    askingInstallment?.let { item ->
        fun done(action: () -> Unit) {
            action()
            InstallmentReminders.dismiss(context, item.id)
            askingInstallment = null
        }
        InstallmentAskDialog(
            item = item,
            onDismiss = { askingInstallment = null },
            onConfirm = { done { viewModel.confirmInstallment(item) } },
            onSnooze = { days -> done { viewModel.snoozeInstallment(item, days) } },
            onCancel = { done { viewModel.cancelInstallment(item) } }
        )
    }

    editingExpense?.let { expense ->
        EditExpenseDialog(
            expense = expense,
            categories = state.categoryList,
            trips = state.trips,
            recurringMerchants = recurringMerchants,
            noteSuggestions = state.noteSuggestions,
            onDismiss = { editingExpense = null },
            onSave = { updated, chargeDay ->
                viewModel.updateExpense(expense, updated, chargeDay)
                editingExpense = null
            }
        )
    }

    // Aviso de consentimiento al primer uso del escáner (icono de
    // cámara) y para imágenes compartidas desde otra app.
    if (showImproveConsent) {
        // El usuario pidió la nube sin consentimiento previo: solo
        // aceptar aquí habilita la petición a Gemini.
        TicketConsentDialog(
            onAccept = {
                viewModel.setTicketScanConsent(true)
                showImproveConsent = false
                scanSession.base64?.let { runCloudReanalysis(it) }
            },
            onReject = { showImproveConsent = false }
        )
    }

    if (showTicketChooser) {
        AlertDialog(
            onDismissRequest = { showTicketChooser = false },
            title = { Text("Escanear ticket") },
            text = {
                Text("Haz una foto del ticket o elígela de la galería y la IA extraerá el gasto automáticamente.")
            },
            confirmButton = {
                TextButton(onClick = {
                    showTicketChooser = false
                    val uri = createTicketImageUri(context)
                    cameraUri = uri
                    takePictureLauncher.launch(uri)
                }) { Text("Hacer foto") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showTicketChooser = false
                    pickImageLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }) { Text("Galería") }
            }
        )
    }

    if (scanningTicket) {
        AlertDialog(
            onDismissRequest = {},
            title = {
                Text(
                    if (scanTotal > 1) "Leyendo ticket $scanIndex de $scanTotal…"
                    else "Analizando ticket…",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            },
            text = {
                run {
                    // Progreso estimado: la llamada a Gemini es todo-o-nada,
                    // así que el segmento en curso se rellena suave hasta
                    // el 90% mientras se espera la respuesta.
                    val total = scanTotal.coerceAtLeast(1)
                    val index = if (scanTotal > 1) scanIndex else 1
                    val segmentProgress = remember { Animatable(0f) }
                    LaunchedEffect(index) {
                        segmentProgress.snapTo(0f)
                        segmentProgress.animateTo(
                            0.9f,
                            tween(9000, easing = LinearOutSlowInEasing)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        repeat(total) { i ->
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(6.dp)
                                    .background(
                                        MaterialTheme.colorScheme.outlineVariant,
                                        RoundedCornerShape(3.dp)
                                    )
                            ) {
                                when {
                                    i < index - 1 -> Box(
                                        Modifier
                                            .fillMaxSize()
                                            .background(
                                                Color(0xFF2E7D32),
                                                RoundedCornerShape(3.dp)
                                            )
                                    )
                                    i == index - 1 -> Box(
                                        Modifier
                                            .fillMaxHeight()
                                            .fillMaxWidth(segmentProgress.value)
                                            .background(
                                                Color(0xFF2E7D32),
                                                RoundedCornerShape(3.dp)
                                            )
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {}
        )
    }

    var pendingDupSave by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingDupImageUri by remember { mutableStateOf<Uri?>(null) }

    fun performTicketSave(
        merchant: String,
        cents: Long,
        currency: String,
        categoryId: Long?,
        timestamp: Long,
        source: String,
        sourceUri: Uri?,
        installmentNo: Int? = null,
        chargeDay: Int? = null,
        type: String = ExpenseType.EXPENSE,
        note: String? = null,
        tripId: Long? = null,
        tripManual: Boolean = false
    ) {
        viewModel.saveTicketExpense(
            merchant, cents, currency, categoryId, timestamp,
            note = note,
            sourcePackage = source,
            installmentNo = installmentNo,
            chargeDay = chargeDay,
            type = type,
            tripId = tripId,
            tripManual = tripManual
        )
        val monthDiff = ChronoUnit.MONTHS.between(
            YearMonth.from(Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault())),
            YearMonth.now()
        )
        if (monthDiff != 0L) viewModel.setMonthOffset(-monthDiff)
        scanSaved++
        if (sourceUri == null || !requestTrash(sourceUri)) advanceImageQueue()
    }

    // Resultado de Gemini = sugerencia, nunca sobrescritura silenciosa:
    // el usuario aplica (sustituye el borrador, con su consentimiento
    // explícito) o descarta (su extracción local y sus ediciones quedan).
    scanSession.suggestion?.let { sug ->
        AlertDialog(
            onDismissRequest = { scanSession.onDismissSuggestion() },
            title = { Text("Gemini sugiere") },
            text = { Text(cloudSuggestionSummary(sug, scanSession.draft)) },
            confirmButton = {
                TextButton(onClick = { scanSession.onApplySuggestion() }) {
                    Text("Aplicar")
                }
            },
            dismissButton = {
                TextButton(onClick = { scanSession.onDismissSuggestion() }) {
                    Text("Descartar")
                }
            }
        )
    }

    val analysis = scanSession.displayed
    val draft = scanSession.draft
    if (analysis != null && draft != null) {
        TicketConfirmDialog(
            extraction = analysis,
            draft = draft,
            onImproveWithCloud = { reanalyzeWithCloud() },
            categories = state.categoryList,
            trips = state.trips,
            recurringMerchants = recurringMerchants,
            remainingCount = scanQueue.remaining.size,
            noteSuggestions = state.noteSuggestions,
            onDismiss = {
                scanSession.onDismissReview()
                scannedSourceUri = null
                advanceImageQueue()
            },
            onSave = { merchant, cents, currency, categoryId, timestamp, source, installmentNo, chargeDay, type, note, tripId, tripManual ->
                val imageUri = scannedSourceUri
                scannedSourceUri = null
                scanSession.onDismissReview()
                scope.launch {
                    if (viewModel.isDuplicateExpense(merchant, cents, timestamp, currency)) {
                        pendingDupImageUri = imageUri
                        pendingDupSave = {
                            performTicketSave(
                                merchant, cents, currency, categoryId,
                                timestamp, source, imageUri, installmentNo, chargeDay, type, note, tripId, tripManual
                            )
                        }
                    } else {
                        performTicketSave(
                            merchant, cents, currency, categoryId,
                            timestamp, source, imageUri, installmentNo, chargeDay, type, note, tripId, tripManual
                        )
                    }
                }
            }
        )
    }

    pendingDupSave?.let { save ->
        AlertDialog(
            onDismissRequest = {
                val uri = pendingDupImageUri
                pendingDupSave = null
                pendingDupImageUri = null
                if (uri == null || !requestTrash(uri)) advanceImageQueue()
            },
            title = { Text("Posible duplicado") },
            text = { Text("Ya existe un gasto igual ese día (mismo comercio e importe). ¿Guardar de todas formas?") },
            confirmButton = {
                TextButton(onClick = {
                    save()
                    pendingDupSave = null
                }) { Text("Guardar igualmente") }
            },
            dismissButton = {
                TextButton(onClick = {
                    val uri = pendingDupImageUri
                    pendingDupSave = null
                    pendingDupImageUri = null
                    if (uri == null || !requestTrash(uri)) advanceImageQueue()
                }) { Text("Cancelar") }
            }
        )
    }
}


@Composable
private fun MonthNavigator(
    label: String,
    canGoForward: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onPrev) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Mes anterior")
        }
        Text(label, style = MaterialTheme.typography.titleMedium)
        IconButton(onClick = onNext, enabled = canGoForward) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Mes siguiente")
        }
    }
}

/**
 * Resumen de campos extraídos por Gemini para el aviso de sugerencia:
 * solo los valores que el modelo devolvió, tal cual — el usuario decide
 * si los aplica sobre su borrador.
 */
private fun cloudSuggestionSummary(
    e: TicketExtraction,
    draft: TicketDraft?
): String {
    val t = e.ticket
    val parts = mutableListOf<String>()
    // Every suggested field states what it replaces — the user knows
    // exactly which edits apply before accepting.
    fun line(label: String, value: String, current: String?) {
        parts += if (current.isNullOrBlank()) {
            "$label: $value"
        } else {
            "$label: $value  (reemplaza \"$current\")"
        }
    }
    t.merchant.value?.let { line("Comercio", it, draft?.merchant) }
    // Amount+currency is a linked pair: Apply swaps them only
    // TOGETHER and only when the suggested currency normalizes to a
    // supported one — the preview must match the apply path exactly.
    val sugCents = t.totalCents.value
    val sugCurrency = t.currency.value?.let { normalizeTicketCurrency(it) }
    if (sugCents != null && sugCurrency != null) {
        val amount = String.format(
            java.util.Locale("es", "ES"), "%.2f", sugCents / 100.0)
        val current = draft?.amountText?.takeIf { it.isNotBlank() }
            ?.let { it + (draft.currency?.let { c -> " $c" } ?: "") }
        line("Importe", "$amount $sugCurrency", current)
    }
    t.direction.value?.let { dir ->
        line("Tipo", if (dir.equals("INCOME", true)) "Ingreso" else "Gasto",
            draft?.type?.let { if (it == ExpenseType.INCOME) "Ingreso" else "Gasto" })
    }
    t.date.value?.let { parts += "Fecha: $it" }
    t.time.value?.let { parts += "Hora: $it" }
    t.category.value?.let { line("Categoría", it, draft?.selectedCategory?.name) }
    // Método EFECTIVO tras aplicar: un pago a plazos fuerza PayPal
    // aunque payMethod sugiera otra cosa — mismo cálculo que el apply.
    val effSrc = effectiveSuggestedSource(t)
    effSrc?.let { src ->
        line("Pago", sourceLabel(src), draft?.source?.let { sourceLabel(it) })
    }
    // Plazos EFECTIVOS: explícito gana; un cambio a fuente no-PayPal
    // los desactiva — el aviso muestra el resultado real de Aplicar.
    val effInst = effectiveSuggestedInstallment(t, draft?.installmentOn ?: false)
    if (t.installment.value != null || effInst != draft?.installmentOn) {
        line(
            "Plazos",
            if (effInst) "Sí" else "No",
            draft?.installmentOn?.let { if (it) "Sí" else "No" }
        )
    }
    return if (parts.isEmpty()) {
        "Gemini no extrajo campos. Tu borrador no cambiará."
    } else {
        parts.joinToString("\n") +
            "\n\nSustituirá solo los campos listados; tu nota, viaje y demás ediciones se conservan."
    }
}
