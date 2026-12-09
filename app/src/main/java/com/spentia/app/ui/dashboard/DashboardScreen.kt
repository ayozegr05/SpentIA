package com.spentia.app.ui.dashboard

import com.spentia.app.R
import com.spentia.app.core.InstallmentPlans
import com.spentia.app.core.InstallmentReminders
import com.spentia.app.core.PayMethods
import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Base64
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Receipt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.foundation.text.KeyboardOptions
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.parser.NotificationParser
import com.spentia.app.data.repository.GeminiRepository.TicketAnalysis
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.ui.components.CategoryDonut
import com.spentia.app.ui.components.DonutSlice
import com.spentia.app.ui.components.MonthlyBarChart
import com.spentia.app.ui.components.PermissionBanner
import com.spentia.app.ui.components.WeeklyBarChart
import com.spentia.app.ui.components.isNotificationListenerEnabled
import com.spentia.app.ui.util.CategoryColors
import com.spentia.app.ui.util.CategoryIcons
import com.spentia.app.ui.theme.ExpenseRed
import com.spentia.app.ui.theme.IncomeGreen
import com.spentia.app.ui.theme.InsightYellow
import com.spentia.app.ui.util.formatCents
import com.spentia.app.ui.util.formatTimestamp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale

private fun shareCsv(
    context: android.content.Context,
    scope: CoroutineScope,
    csv: String,
    monthLabel: String
) {
    scope.launch(Dispatchers.IO) {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val fileName = "spentia_${monthLabel.lowercase().replace(" ", "_")}.csv"
        val file = File(dir, fileName).apply { writeText(csv) }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        withContext(Dispatchers.Main) {
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                putExtra(android.content.Intent.EXTRA_SUBJECT, "Gastos SpentIA — $monthLabel")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(
                android.content.Intent.createChooser(intent, "Exportar CSV")
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DashboardScreen(
    onOpenSettings: () -> Unit = {},
    onOpenTrips: () -> Unit = {},
    onOpenAnnual: () -> Unit = {},
    highlightExpenseId: Long = -1L,
    openAddExpense: Boolean = false,
    onAddExpenseOpened: () -> Unit = {},
    sharedImages: List<Pair<Uri, Uri>>? = null,
    onSharedImageConsumed: () -> Unit = {},
    pendingMonthOffset: Long? = null,
    onMonthOffsetConsumed: () -> Unit = {},
    viewModel: DashboardViewModel = viewModel(factory = DashboardViewModel.Factory)
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    var listenerEnabled by remember { mutableStateOf(isNotificationListenerEnabled(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                listenerEnabled = isNotificationListenerEnabled(context)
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
    var scanningTicket by remember { mutableStateOf(false) }
    var scannedAnalysis by remember { mutableStateOf<TicketAnalysis?>(null) }
    var cameraUri by remember { mutableStateOf<Uri?>(null) }
    var scannedSourceUri by remember { mutableStateOf<Uri?>(null) }

    fun processTicketImage(uri: Uri) {
        scope.launch {
            scanningTicket = true
            val base64 = encodeTicketImage(context, uri)
            // La copia en cache ya no hace falta: se borra al instante.
            if (uri.scheme == "file" ||
                uri.authority == "${context.packageName}.fileprovider"
            ) {
                runCatching { context.contentResolver.delete(uri, null, null) }
            }
            val result = base64?.let { viewModel.analyzeTicket(it, "image/jpeg") }
            scanningTicket = false
            result?.onSuccess { scannedAnalysis = it }
                ?.onFailure {
                    Toast.makeText(
                        context,
                        "No se pudo analizar el ticket: ${it.localizedMessage}",
                        Toast.LENGTH_LONG
                    ).show()
                } ?: Toast.makeText(context, "No se pudo leer la imagen", Toast.LENGTH_LONG).show()
        }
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
    // confirman una a una en orden.
    // Cada elemento: (imagen a analizar, original a mandar a papelera).
    var pendingImageUris by remember { mutableStateOf(listOf<Pair<Uri, Uri>>()) }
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
    }

    fun enqueueImages(items: List<Pair<Uri, Uri>>) {
        if (items.isEmpty()) return
        scanTotal = items.size
        scanIndex = 1
        scanSaved = 0
        scanTrashed = 0
        pendingImageUris = items.drop(1)
        scannedSourceUri = items.first().second
        processTicketImage(items.first().first)
    }

    fun advanceImageQueue() {
        val next = pendingImageUris.firstOrNull()
        pendingImageUris = pendingImageUris.drop(1)
        if (next != null) {
            scanIndex++
            scannedSourceUri = next.second
            processTicketImage(next.first)
        } else {
            finishScan()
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
                    IconButton(onClick = { showTicketChooser = true }) {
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
            var i = if (!listenerEnabled) 3 else 2 // banner? + navegador + resumen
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
            }

            item {
                MonthNavigator(
                    label = state.monthLabel,
                    canGoForward = state.monthOffset < state.maxForwardOffset,
                    onPrev = { viewModel.previousMonth() },
                    onNext = { viewModel.nextMonth() }
                )
            }

            item { SummaryCard(state.totalCents, state.count, state.deltaPercent, state.incomeCents) }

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
            noteSuggestions = state.noteSuggestions,
            onDismiss = { editingExpense = null },
            onSave = { updated, chargeDay ->
                viewModel.updateExpense(updated, chargeDay)
                editingExpense = null
            }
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
        tripId: Long? = null
    ) {
        viewModel.saveTicketExpense(
            merchant, cents, currency, categoryId, timestamp,
            note = note,
            sourcePackage = source,
            installmentNo = installmentNo,
            chargeDay = chargeDay,
            type = type,
            tripId = tripId
        )
        val monthDiff = ChronoUnit.MONTHS.between(
            YearMonth.from(Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault())),
            YearMonth.now()
        )
        if (monthDiff != 0L) viewModel.setMonthOffset(-monthDiff)
        scanSaved++
        if (sourceUri == null || !requestTrash(sourceUri)) advanceImageQueue()
    }

    scannedAnalysis?.let { analysis ->
        TicketConfirmDialog(
            analysis = analysis,
            categories = state.categoryList,
            trips = state.trips,
            remainingCount = pendingImageUris.size,
            noteSuggestions = state.noteSuggestions,
            onDismiss = {
                scannedAnalysis = null
                scannedSourceUri = null
                advanceImageQueue()
            },
            onSave = { merchant, cents, currency, categoryId, timestamp, source, installmentNo, chargeDay, type, note, tripId ->
                val imageUri = scannedSourceUri
                scannedSourceUri = null
                scannedAnalysis = null
                scope.launch {
                    if (viewModel.isDuplicateExpense(merchant, cents, timestamp)) {
                        pendingDupImageUri = imageUri
                        pendingDupSave = {
                            performTicketSave(
                                merchant, cents, currency, categoryId,
                                timestamp, source, imageUri, installmentNo, chargeDay, type, note, tripId
                            )
                        }
                    } else {
                        performTicketSave(
                            merchant, cents, currency, categoryId,
                            timestamp, source, imageUri, installmentNo, chargeDay, type, note, tripId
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

@Composable
private fun SummaryCard(totalCents: Long, count: Int, deltaPercent: Float?, incomeCents: Long) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("Gasto del mes", style = MaterialTheme.typography.titleMedium)
            Text(
                formatCents(totalCents),
                style = MaterialTheme.typography.displayMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text("$count movimientos", style = MaterialTheme.typography.bodyMedium)
            if (incomeCents > 0) {
                val max = maxOf(incomeCents, totalCents).toFloat()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CompareBar("Ingresos", incomeCents, max, IncomeGreen)
                    CompareBar("Gastos", totalCents, max, ExpenseRed)
                }
                val balance = incomeCents - totalCents
                Text(
                    "Balance: ${if (balance >= 0) "+" else "−"}${formatCents(kotlin.math.abs(balance))}",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (balance >= 0)
                        IncomeGreen
                    else
                        ExpenseRed
                )
            }
            deltaPercent?.let { delta ->
                val sign = if (delta >= 0) "+" else ""
                val color = if (delta > 0)
                    MaterialTheme.colorScheme.error
                else
                    MaterialTheme.colorScheme.tertiary
                Text(
                    String.format(Locale("es", "ES"), "%s%.0f%% vs mes anterior", sign, delta),
                    style = MaterialTheme.typography.bodyMedium,
                    color = color
                )
            }
        }
    }
}

@Composable
private fun CompareBar(label: String, cents: Long, max: Float, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.width(56.dp)
        )
        LinearProgressIndicator(
            progress = { (cents / max).coerceIn(0f, 1f) },
            modifier = Modifier
                .weight(1f)
                .height(8.dp),
            color = color,
            trackColor = MaterialTheme.colorScheme.surfaceVariant
        )
        Spacer(Modifier.width(8.dp))
        Text(formatCents(cents), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ChartCard(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

/**
 * Ranking de comercios: inicial con color de categoría + barra de peso.
 * La inicial se sustituirá por el icono del comercio cuando lo haya.
 */
@Composable
private fun MerchantList(items: List<MerchantTotal>, onSelect: (String) -> Unit) {
    if (items.isEmpty()) return
    var showAll by remember { mutableStateOf(false) }
    val max = items.maxOf { it.totalCents }.coerceAtLeast(1)
    val visible = if (showAll) items else items.take(5)
    run {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            visible.forEach { m ->
                val color = CategoryColors.parse(m.colorHex)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onSelect(m.merchant) }
                        .padding(vertical = 6.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(color.copy(alpha = 0.22f))
                    ) {
                        Text(
                            m.merchant.firstOrNull { it.isLetterOrDigit() }
                                ?.uppercase() ?: "?",
                            style = MaterialTheme.typography.titleMedium,
                            color = color
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                m.merchant,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                formatCents(m.totalCents),
                                style = MaterialTheme.typography.titleSmall
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (m.count == 1) "1 movimiento" else "${m.count} movimientos",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(96.dp)
                            )
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(m.totalCents.toFloat() / max)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(color)
                                )
                            }
                        }
                    }
                }
            }
            if (items.size > 5) {
                TextButton(
                    onClick = { showAll = !showAll },
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) {
                    Text(if (showAll) "Ver menos ▴" else "Ver todos (${items.size}) ▾")
                }
            }
        }
    }
}

@Composable
private fun BudgetRow(cat: CategoryTotal) {
    val ratio = cat.spentRatio ?: return
    val overBudget = ratio > 1f
    val color = if (overBudget)
        MaterialTheme.colorScheme.error
    else
        CategoryColors.parse(cat.colorHex)

    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(cat.name)
            Text(
                "${formatCents(cat.totalCents)} / ${formatCents(cat.budgetCents!!)}",
                style = MaterialTheme.typography.titleSmall,
                color = if (overBudget) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface
            )
        }
        LinearProgressIndicator(
            progress = { ratio.coerceAtMost(1f) },
            modifier = Modifier.fillMaxWidth(),
            color = color
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterRow(
    state: DashboardUiState,
    onCategorySelected: (Long?) -> Unit,
    onQueryChanged: (String) -> Unit,
    onSearchFocused: () -> Unit,
    onAdvancedFilters: (Long?, Long?, Long?, Long?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    val selectedName = state.filters.categoryId
        ?.let { state.categories[it]?.name }
        ?: "Todas las categorías"

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = it },
            modifier = Modifier.weight(1f)
        ) {
            OutlinedTextField(
                value = selectedName,
                onValueChange = {},
                readOnly = true,
                singleLine = true,
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                modifier = Modifier
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth()
                    .height(56.dp)
            )
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.exposedDropdownSize()
            ) {
                DropdownMenuItem(
                    text = { Text("Todas las categorías") },
                    onClick = {
                        onCategorySelected(null)
                        expanded = false
                    }
                )
                state.categoryList.forEach { category ->
                    DropdownMenuItem(
                        text = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    CategoryIcons.forName(category.icon),
                                    contentDescription = null,
                                    tint = CategoryColors.parse(category.colorHex),
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(category.name)
                            }
                        },
                        onClick = {
                            onCategorySelected(category.id)
                            expanded = false
                        }
                    )
                }
            }
        }
        OutlinedTextField(
            value = state.filters.query,
            onValueChange = onQueryChanged,
            modifier = Modifier
                .weight(1f)
                .height(56.dp)
                .onFocusChanged { if (it.isFocused) onSearchFocused() },
            placeholder = { Text("Buscar") },
            singleLine = true,
            trailingIcon = {
                if (state.filters.query.isNotEmpty()) {
                    IconButton(onClick = { onQueryChanged("") }) {
                        Icon(Icons.Default.Clear, contentDescription = "Limpiar")
                    }
                }
            }
        )
        IconButton(onClick = { showAdvanced = true }) {
            Icon(
                Icons.Default.Tune,
                contentDescription = "Filtros avanzados",
                tint = if (state.filters.hasAdvanced)
                    MaterialTheme.colorScheme.primary
                else
                    MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (showAdvanced) {
        AdvancedFiltersDialog(
            current = state.filters,
            onDismiss = { showAdvanced = false },
            onApply = { from, to, min, max ->
                onAdvancedFilters(from, to, min, max)
                showAdvanced = false
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AdvancedFiltersDialog(
    current: ExpenseFilters,
    onDismiss: () -> Unit,
    onApply: (fromTs: Long?, toTs: Long?, minCents: Long?, maxCents: Long?) -> Unit
) {
    var fromTs by remember { mutableStateOf(current.fromTs) }
    var toTs by remember { mutableStateOf(current.toTs) }
    var minText by remember {
        mutableStateOf(current.minCents?.let { "%.2f".format(Locale("es", "ES"), it / 100.0) } ?: "")
    }
    var maxText by remember {
        mutableStateOf(current.maxCents?.let { "%.2f".format(Locale("es", "ES"), it / 100.0) } ?: "")
    }
    var pickingFrom by remember { mutableStateOf(false) }
    var pickingTo by remember { mutableStateOf(false) }

    val dateFormat = remember { SimpleDateFormat("dd/MM/yyyy", Locale("es", "ES")) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Filtros avanzados") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Rango de fechas", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { pickingFrom = true },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(fromTs?.let { dateFormat.format(Date(it)) } ?: "Desde")
                    }
                    OutlinedButton(
                        onClick = { pickingTo = true },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(toTs?.let { dateFormat.format(Date(it)) } ?: "Hasta")
                    }
                }
                Text("Importe (€)", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = minText,
                        onValueChange = { minText = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("Mín") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    )
                    OutlinedTextField(
                        value = maxText,
                        onValueChange = { maxText = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("Máx") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onApply(
                    fromTs,
                    toTs,
                    minText.replace(',', '.').toDoubleOrNull()?.let { (it * 100).toLong() },
                    maxText.replace(',', '.').toDoubleOrNull()?.let { (it * 100).toLong() }
                )
            }) { Text("Aplicar") }
        },
        dismissButton = {
            TextButton(onClick = {
                onApply(null, null, null, null)
            }) { Text("Limpiar") }
        }
    )

    if (pickingFrom) {
        SingleDatePickerDialog(
            initialMillis = fromTs,
            onDismiss = { pickingFrom = false },
            onSelected = { fromTs = it; pickingFrom = false }
        )
    }
    if (pickingTo) {
        SingleDatePickerDialog(
            initialMillis = toTs,
            onDismiss = { pickingTo = false },
            onSelected = { millis ->
                // Incluye todo el día seleccionado
                toTs = millis?.plus(86_399_999L)
                pickingTo = false
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SingleDatePickerDialog(
    initialMillis: Long?,
    onDismiss: () -> Unit,
    onSelected: (Long?) -> Unit
) {
    val pickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { onSelected(pickerState.selectedDateMillis) }) {
                Text("Aceptar")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    ) {
        DatePicker(state = pickerState)
    }
}

/**
 * Combina la fecha elegida en el calendario con la hora que ya tenía
 * el movimiento, para no perderla al cambiar solo el día.
 */
private fun mergeDateKeepingTime(dateMillis: Long, timeSourceMillis: Long): Long {
    val zone = ZoneId.systemDefault()
    val date = Instant.ofEpochMilli(dateMillis).atZone(zone).toLocalDate()
    val time = Instant.ofEpochMilli(timeSourceMillis).atZone(zone).toLocalTime()
    return date.atTime(time).atZone(zone).toInstant().toEpochMilli()
}

/**
 * Nombre legible del origen: el banco que lo financia, más el método
 * entre paréntesis cuando difiere — "Trade Republic (PayPal)".
 */
private data class SourceOption(
    val value: String,
    val label: String,
    val icon: ImageVector,
    val iconRes: Int = 0
)

private val PAY_METHOD_OPTIONS = listOf(
    SourceOption(
        "tarjeta", "Tarjeta", Icons.Default.CreditCard,
        iconRes = R.drawable.ic_trade_republic
    ),
    SourceOption(
        "bizum", "Bizum", Icons.Default.PhoneAndroid,
        iconRes = R.drawable.ic_bizum
    ),
    SourceOption(
        "efectivo", "Efectivo", Icons.Default.Payments,
        iconRes = R.drawable.ic_efectivo
    ),
    SourceOption(
        "paypal", "PayPal", Icons.Default.CreditCard,
        iconRes = R.drawable.ic_paypal
    )
)

private val TICKET_SOURCE_OPTIONS = listOf(
    SourceOption("ticket-scan", "Ticket", Icons.Default.Receipt)
) + PAY_METHOD_OPTIONS

@Composable
private fun SourceCardRow(
    options: List<SourceOption>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { opt ->
            val isSelected = selected == opt.value
            Surface(
                onClick = { onSelect(opt.value) },
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(
                    width = if (isSelected) 2.dp else 1.dp,
                    color = if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outlineVariant
                ),
                color = if (isSelected)
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                else
                    Color.Transparent,
                modifier = Modifier.weight(1f)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp)
                ) {
                    if (opt.iconRes != 0) {
                        Icon(
                            painterResource(opt.iconRes),
                            contentDescription = null,
                            tint = Color.Unspecified,
                            modifier = Modifier.size(30.dp)
                        )
                    } else {
                        Icon(
                            opt.icon,
                            contentDescription = null,
                            tint = if (isSelected)
                                MaterialTheme.colorScheme.primary
                            else
                                MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        opt.label,
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        color = if (isSelected)
                            MaterialTheme.colorScheme.primary
                        else
                            MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

private fun sourceLabel(expense: ExpenseEntity): String? {
    val base = when (expense.sourcePackage) {
        "ticket-scan" ->
            if (expense.merchant.equals("Ticket escaneado", ignoreCase = true)) null
            else "Ticket"
        "manual" -> "Manual"
        "tarjeta" -> "Tarjeta"
        "bizum" -> "Bizum"
        "efectivo" -> "Efectivo"
        "paypal" -> "PayPal"
        else -> SettingsRepository.KNOWN_PAYMENT_APPS
            .firstOrNull { it.first == expense.sourcePackage }?.second
    }
    val method = expense.payMethod
    return when {
        method == null || base.equals(method, ignoreCase = true) -> base ?: method
        else -> base?.let { "$it ($method)" } ?: method
    }
}

@Composable
private fun ExpenseRow(
    expense: ExpenseEntity,
    category: CategoryEntity?,
    tripName: String? = null,
    highlighted: Boolean = false,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        border = if (highlighted)
            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        else null
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(expense.merchant ?: "Desconocido", style = MaterialTheme.typography.titleSmall)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        CategoryIcons.forName(category?.icon),
                        contentDescription = null,
                        tint = category?.let { CategoryColors.parse(it.colorHex) }
                            ?: MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        listOfNotNull(
                            category?.name ?: "Sin categoría",
                            formatTimestamp(expense.timestamp)
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val details = listOfNotNull(
                    sourceLabel(expense),
                    expense.installmentNo?.let { "Plazo $it/${expense.installmentTotal ?: 3}" },
                    tripName?.let { "✈ $it" },
                    expense.note?.takeIf { it.isNotBlank() }
                ).joinToString(" · ")
                if (details.isNotEmpty()) {
                    Text(
                        details,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            val isIncome = expense.type == "INCOME"
            Text(
                (if (isIncome) "+" else "−") + formatCents(expense.amountCents, expense.currency),
                style = MaterialTheme.typography.titleMedium,
                color = if (isIncome) IncomeGreen else MaterialTheme.colorScheme.onSurface
            )
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "Borrar")
            }
        }
    }
}

/**
 * Campo de nota con autocompletado: al escribir (o enfocar) despliega
 * las notas existentes que coinciden; un toque rellena el campo. El
 * popup no es enfocable para no cerrar el teclado.
 */
@Composable
private fun NoteAutocompleteField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    suggestions: List<String>,
    modifier: Modifier = Modifier
) {
    val matches = suggestions
        .filter { it != value }
        .filter { value.isBlank() || it.contains(value, ignoreCase = true) }
        .take(6)
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedTextField(
            value = value,
            onValueChange = { onValueChange(it); expanded = true },
            label = { Text(label) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { if (it.isFocused) expanded = true }
        )
        DropdownMenu(
            expanded = expanded && matches.isNotEmpty(),
            onDismissRequest = { expanded = false },
            properties = PopupProperties(focusable = false)
        ) {
            matches.forEach { s ->
                DropdownMenuItem(
                    text = { Text(s) },
                    onClick = { onValueChange(s); expanded = false }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditExpenseDialog(
    expense: ExpenseEntity?,
    categories: List<CategoryEntity>,
    trips: List<TripEntity> = emptyList(),
    noteSuggestions: List<String> = emptyList(),
    onDismiss: () -> Unit,
    onSave: (ExpenseEntity, chargeDay: Int?) -> Unit
) {
    var amountText by remember {
        mutableStateOf(
            expense?.let {
                String.format(Locale("es", "ES"), "%.2f", it.amountCents / 100.0)
            } ?: ""
        )
    }
    var merchantText by remember { mutableStateOf(expense?.merchant ?: "") }
    var noteText by remember { mutableStateOf(expense?.note ?: "") }
    var selectedCategoryId by remember { mutableStateOf(expense?.categoryId) }
    var selectedDateMillis by remember {
        mutableStateOf(expense?.timestamp ?: System.currentTimeMillis())
    }
    var type by remember { mutableStateOf(expense?.type ?: ExpenseType.EXPENSE) }
    var source by remember { mutableStateOf("tarjeta") }
    var installmentOn by remember { mutableStateOf(false) }
    var installmentNo by remember { mutableStateOf(1) }
    var chargeDayText by remember { mutableStateOf("") }
    var pickingDate by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var tripId by remember { mutableStateOf(expense?.tripId) }
    var tripOff by remember { mutableStateOf(false) }
    val dateLabel = Instant.ofEpochMilli(selectedDateMillis)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
    // Viaje que cubre la fecha elegida (o el ya vinculado al gasto).
    val tripForDate = trips.firstOrNull { selectedDateMillis in it.startDate..it.endDate }
    val chipTrip = trips.firstOrNull { it.id == tripId } ?: tripForDate
    val effTripId =
        if (!installmentOn) {
            tripId ?: if (tripOff) null else chipTrip?.id
        } else null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (expense == null) "Añadir gasto" else "Editar gasto",
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    FilterChip(
                        selected = type == ExpenseType.EXPENSE,
                        onClick = { type = ExpenseType.EXPENSE },
                        label = { Text("Gasto") }
                    )
                    FilterChip(
                        selected = type == ExpenseType.INCOME,
                        onClick = { type = ExpenseType.INCOME },
                        label = { Text("Ingreso") }
                    )
                }
                if (expense == null) {
                    SourceCardRow(PAY_METHOD_OPTIONS, source) { source = it }
                }
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { amountText = it },
                    label = { Text("Importe (€)") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = merchantText,
                    onValueChange = { merchantText = it },
                    label = { Text("Comercio") },
                    singleLine = true
                )
                ExposedDropdownMenuBox(
                    expanded = expanded,
                    onExpandedChange = { expanded = it }
                ) {
                    OutlinedTextField(
                        value = categories.firstOrNull { it.id == selectedCategoryId }?.name
                            ?: "Sin categoría",
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Categoría") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                        modifier = Modifier
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth()
                    )
                    DropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                        modifier = Modifier.exposedDropdownSize()
                    ) {
                        DropdownMenuItem(
                            text = { Text("Sin categoría") },
                            onClick = {
                                selectedCategoryId = null
                                expanded = false
                            }
                        )
                        categories.forEach { category ->
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            CategoryIcons.forName(category.icon),
                                            contentDescription = null,
                                            tint = CategoryColors.parse(category.colorHex),
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(category.name)
                                    }
                                },
                                onClick = {
                                    selectedCategoryId = category.id
                                    expanded = false
                                }
                            )
                        }
                    }
                }
                Box {
                    OutlinedTextField(
                        value = dateLabel,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Fecha") },
                        trailingIcon = {
                            Icon(Icons.Default.DateRange, contentDescription = null)
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Box(
                        Modifier
                            .matchParentSize()
                            .clickable { pickingDate = true }
                    )
                }
                NoteAutocompleteField(
                    value = noteText,
                    onValueChange = { noteText = it },
                    label = "Nota",
                    suggestions = noteSuggestions
                )
                if (chipTrip != null && !installmentOn) {
                    FilterChip(
                        selected = effTripId != null,
                        onClick = {
                            if (effTripId != null) {
                                tripId = null
                                tripOff = true
                            } else {
                                tripId = chipTrip.id
                                tripOff = false
                            }
                        },
                        label = { Text("✈ ${chipTrip.name}") }
                    )
                }
                if (type == ExpenseType.EXPENSE) {
                    val planNo = expense?.installmentNo
                    if (planNo != null) {
                        Text(
                            "Plazo $planNo/${expense.installmentTotal ?: 3} de un pago a plazos",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (expense != null || source == "paypal") {
                        InstallmentSection(
                            installmentOn, { installmentOn = it },
                            installmentNo, { installmentNo = it },
                            chargeDayText, { chargeDayText = it },
                            amountText, selectedDateMillis
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val euros = amountText.replace(',', '.').toDoubleOrNull()
                if (euros != null && euros > 0) {
                    onSave(
                        expense?.copy(
                            amountCents = (euros * 100).toLong(),
                            merchant = merchantText.ifBlank { null },
                            note = noteText.ifBlank { null }?.let {
                                noteSuggestions.firstOrNull { s ->
                                    s.equals(it, ignoreCase = true)
                                } ?: it
                            },
                            categoryId = selectedCategoryId,
                            timestamp = selectedDateMillis,
                            type = type,
                            payMethod = if (installmentOn) "PayPal" else expense.payMethod,
                            installmentNo = if (installmentOn) installmentNo else expense.installmentNo,
                            installmentTotal = if (installmentOn) InstallmentPlans.DEFAULT_TOTAL
                            else expense.installmentTotal,
                            tripId = effTripId
                        ) ?: ExpenseEntity(
                            amountCents = (euros * 100).toLong(),
                            merchant = merchantText.ifBlank { null },
                            note = noteText.ifBlank { null }?.let {
                                noteSuggestions.firstOrNull { s ->
                                    s.equals(it, ignoreCase = true)
                                } ?: it
                            },
                            categoryId = selectedCategoryId,
                            sourcePackage = source,
                            rawText = null,
                            timestamp = selectedDateMillis,
                            type = type,
                            payMethod = if (installmentOn || source == "paypal") "PayPal" else null,
                            installmentNo = if (installmentOn) installmentNo else null,
                            installmentTotal = if (installmentOn) InstallmentPlans.DEFAULT_TOTAL else null,
                            tripId = effTripId
                        ),
                        if (installmentOn)
                            chargeDayText.toIntOrNull()?.coerceIn(1, 31)
                        else null
                    )
                }
            }) { Text("Guardar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    )

    if (pickingDate) {
        SingleDatePickerDialog(
            initialMillis = selectedDateMillis,
            onDismiss = { pickingDate = false },
            onSelected = {
                it?.let { millis ->
                    selectedDateMillis = mergeDateKeepingTime(millis, selectedDateMillis)
                }
                pickingDate = false
            }
        )
    }
}

private val shortDate = DateTimeFormatter.ofPattern("d MMM", Locale("es", "ES"))

/** Interruptor "Pago a plazos" + qué plazo es + fechas de los siguientes. */
@Composable
private fun InstallmentSection(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    number: Int,
    onNumberChange: (Int) -> Unit,
    chargeDayText: String,
    onChargeDayChange: (String) -> Unit,
    amountText: String,
    dateMillis: Long
) {
    val total = InstallmentPlans.DEFAULT_TOTAL
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onEnabledChange(!enabled) },
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Pago a plazos (PayPal)")
            Switch(checked = enabled, onCheckedChange = onEnabledChange)
        }
        if (enabled) {
            Text(
                "Este pago es el",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (1..total).forEach { n ->
                    FilterChip(
                        selected = number == n,
                        onClick = { onNumberChange(n) },
                        label = { Text("$n/$total") }
                    )
                }
            }
            NotificationParser.toCents(amountText.replace("€", "").trim())
                ?.takeIf { it > 0 }
                ?.let {
                    Text(
                        "Total del plan: ≈ ${formatCents(it * total)}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Se cobra el día",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = chargeDayText,
                    onValueChange = {
                        onChargeDayChange(it.filter(Char::isDigit).take(2))
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(72.dp)
                )
                Text(
                    "de cada mes",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            val base = Instant.ofEpochMilli(dateMillis).atZone(ZoneId.systemDefault()).toLocalDate()
            val day = chargeDayText.toIntOrNull()?.coerceIn(1, 31) ?: base.dayOfMonth
            val next = InstallmentPlans.dueDates(base, number, total, day)
            Text(
                if (next.isEmpty()) "Es el último plazo"
                else "Próximos: " + next.joinToString(" · ") { it.second.format(shortDate) },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Acceso al resumen anual con el adelanto del año en curso. */
@Composable
private fun AnnualTeaserCard(
    year: Int,
    spentCents: Long,
    incomeCents: Long,
    onClick: () -> Unit
) {
    val saved = incomeCents - spentCents
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        listOf(Color(0xFF3949AB), Color(0xFF7B1FA2))
                    )
                )
                .padding(16.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Resumen $year",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    AnnualTeaserCell("Gastado", formatCents(spentCents), Color.White)
                    AnnualTeaserCell("Ingresado", formatCents(incomeCents), Color(0xFFA5D6A7))
                    AnnualTeaserCell(
                        if (saved >= 0) "Ahorro" else "Déficit",
                        formatCents(kotlin.math.abs(saved)),
                        if (saved >= 0) Color(0xFFA5D6A7) else Color(0xFFFFAB91)
                    )
                }
            }
        }
    }
}

@Composable
private fun AnnualTeaserCell(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = Color(0xFFE8EAF6))
        Text(
            value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = color
        )
    }
}

/** Tarjeta del viaje en curso: total acumulado y días restantes. */
@Composable
private fun ActiveTripCard(
    trip: TripEntity,
    totalCents: Long,
    count: Int,
    onClick: () -> Unit
) {
    val zone = ZoneId.systemDefault()
    val start = Instant.ofEpochMilli(trip.startDate).atZone(zone).format(shortDate)
    val end = Instant.ofEpochMilli(trip.endDate).atZone(zone).format(shortDate)
    val daysLeft = ChronoUnit.DAYS.between(
        LocalDate.now(),
        Instant.ofEpochMilli(trip.endDate).atZone(zone).toLocalDate()
    )
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    Icons.Default.Flight,
                    contentDescription = null,
                    tint = CategoryColors.parse("#29B6F6"),
                    modifier = Modifier.size(28.dp)
                )
                Column {
                    Text(
                        trip.name,
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        "$start – $end · " +
                            if (daysLeft > 0) "quedan $daysLeft días" else "último día",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(formatCents(totalCents), style = MaterialTheme.typography.titleMedium)
                Text(
                    "$count gastos",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** Plazos pendientes de este mes y el siguiente. */
@Composable
private fun UpcomingInstallmentsCard(items: List<InstallmentEntity>) {
    val endThisMonth = MonthStats.range(0).second
    val thisMonth = items.filter { it.dueDate <= endThisMonth }.sumOf { it.amountCents }
    val nextMonth = items.filter { it.dueDate > endThisMonth }.sumOf { it.amountCents }
    val now = System.currentTimeMillis()
    ChartCard(title = "Próximos plazos") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Este mes: ${formatCents(thisMonth)} · Mes que viene: ${formatCents(nextMonth)}",
                style = MaterialTheme.typography.bodyMedium
            )
            items.filter { it.dueDate <= endThisMonth }.forEach { item ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "${item.merchant ?: "PayPal"} · ${item.number}/${item.total}",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            Instant.ofEpochMilli(item.dueDate)
                                .atZone(ZoneId.systemDefault())
                                .format(shortDate),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        formatCents(item.amountCents, item.currency),
                        style = MaterialTheme.typography.titleSmall
                    )
                }
            }
        }
    }
}

@Composable
private fun InstallmentAskDialog(
    item: InstallmentEntity,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    onSnooze: (Int) -> Unit,
    onCancel: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                "Plazo pendiente",
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(InstallmentReminders.question(item))
                OutlinedButton(onClick = onConfirm, modifier = Modifier.fillMaxWidth()) {
                    Text("Sí, se cobró")
                }
                OutlinedButton(onClick = { onSnooze(3) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Recordar en 3 días")
                }
                OutlinedButton(onClick = { onSnooze(5) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Recordar en 5 días")
                }
                OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                    Text("No, anular plazo")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Cerrar") }
        }
    )
}

private fun createTicketImageUri(context: android.content.Context): Uri {
    val dir = File(context.cacheDir, "tickets").apply { mkdirs() }
    val file = File(dir, "ticket_${System.currentTimeMillis()}.jpg")
    return FileProvider.getUriForFile(
        context, "${context.packageName}.fileprovider", file
    )
}

/** Decodifica la imagen, la reduce a máx. 1280px y la pasa a JPEG+Base64. */
private fun encodeTicketImage(context: android.content.Context, uri: Uri): String? {
    val bitmap = context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it)
    } ?: return null

    val maxDim = 1280
    val biggest = maxOf(bitmap.width, bitmap.height)
    val scaled = if (biggest > maxDim) {
        val ratio = maxDim.toFloat() / biggest
        Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt(),
            (bitmap.height * ratio).toInt(),
            true
        )
    } else bitmap

    val out = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
    return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TicketConfirmDialog(
    analysis: TicketAnalysis,
    categories: List<CategoryEntity>,
    trips: List<TripEntity> = emptyList(),
    remainingCount: Int = 0,
    noteSuggestions: List<String> = emptyList(),
    onDismiss: () -> Unit,
    onSave: (merchant: String, amountCents: Long, currency: String, categoryId: Long?, timestamp: Long, source: String, installmentNo: Int?, chargeDay: Int?, type: String, note: String?, tripId: Long?) -> Unit
) {
    val context = LocalContext.current
    var merchant by remember { mutableStateOf(analysis.merchant ?: "") }
    var noteText by remember { mutableStateOf("") }
    var type by remember {
        mutableStateOf(
            if (analysis.direction.equals(ExpenseType.INCOME, true)) ExpenseType.INCOME
            else ExpenseType.EXPENSE
        )
    }
    var amountText by remember {
        mutableStateOf(
            analysis.total?.let { String.format(Locale("es", "ES"), "%.2f", it) } ?: ""
        )
    }
    var selectedCategory by remember {
        mutableStateOf(categories.firstOrNull { it.name.equals(analysis.category, true) })
    }
    var expanded by remember { mutableStateOf(false) }
    var selectedDateMillis by remember {
        mutableStateOf(
            (runCatching {
                val date = analysis.date?.let {
                    runCatching { LocalDate.parse(it) }.getOrNull()
                        ?: runCatching {
                            LocalDate.parse(
                                it, DateTimeFormatter.ofPattern("dd/MM/yyyy")
                            )
                        }.getOrNull()
                }
                val time = analysis.time?.let { LocalTime.parse(it) }
                date?.atTime(time ?: LocalTime.now())
                    ?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()
            }.getOrNull() ?: System.currentTimeMillis())
                .coerceAtMost(System.currentTimeMillis())
        )
    }
    var source by remember {
        mutableStateOf(
            if (analysis.installment == true) "paypal"
            else analysis.payMethod?.takeIf { pm ->
                TICKET_SOURCE_OPTIONS.any { it.value == pm }
            } ?: "ticket-scan"
        )
    }
    var installmentOn by remember { mutableStateOf(analysis.installment == true) }
    var installmentNo by remember { mutableStateOf(1) }
    var chargeDayText by remember { mutableStateOf("") }
    var pickingDate by remember { mutableStateOf(false) }
    var tripOff by remember { mutableStateOf(false) }
    val dateLabel = Instant.ofEpochMilli(selectedDateMillis)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
    val tripForDate = trips.firstOrNull { selectedDateMillis in it.startDate..it.endDate }
    val effTripId =
        if (!installmentOn && !tripOff) tripForDate?.id else null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                "Ticket escaneado" +
                    if (remainingCount > 0) " (+$remainingCount)" else "",
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    FilterChip(
                        selected = type == ExpenseType.EXPENSE,
                        onClick = { type = ExpenseType.EXPENSE },
                        label = { Text("Gasto") }
                    )
                    FilterChip(
                        selected = type == ExpenseType.INCOME,
                        onClick = { type = ExpenseType.INCOME },
                        label = { Text("Ingreso") }
                    )
                }
                SourceCardRow(TICKET_SOURCE_OPTIONS, source) { source = it }
                OutlinedTextField(
                    value = merchant,
                    onValueChange = { merchant = it },
                    label = { Text(if (type == ExpenseType.INCOME) "Remitente" else "Comercio") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { amountText = it },
                    label = { Text("Importe (${analysis.currency ?: "EUR"})") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                )
                ExposedDropdownMenuBox(
                    expanded = expanded,
                    onExpandedChange = { expanded = it }
                ) {
                    OutlinedTextField(
                        value = selectedCategory?.name ?: "Sin categoría",
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Categoría") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                        modifier = Modifier
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth()
                    )
                    DropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                        modifier = Modifier.exposedDropdownSize()
                    ) {
                        DropdownMenuItem(
                            text = { Text("Sin categoría") },
                            onClick = {
                                selectedCategory = null
                                expanded = false
                            }
                        )
                        categories.forEach { category ->
                            DropdownMenuItem(
                                text = { Text(category.name) },
                                onClick = {
                                    selectedCategory = category
                                    expanded = false
                                }
                            )
                        }
                    }
                }
                Box {
                    OutlinedTextField(
                        value = dateLabel,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Fecha") },
                        trailingIcon = {
                            Icon(Icons.Default.DateRange, contentDescription = null)
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Box(
                        Modifier
                            .matchParentSize()
                            .clickable { pickingDate = true }
                    )
                }
                NoteAutocompleteField(
                    value = noteText,
                    onValueChange = { noteText = it },
                    label = "Nota (opcional)",
                    suggestions = noteSuggestions
                )
                if (tripForDate != null && !installmentOn) {
                    FilterChip(
                        selected = effTripId != null,
                        onClick = { tripOff = !tripOff },
                        label = { Text("✈ ${tripForDate.name}") }
                    )
                }
                if (source == "paypal" && type == ExpenseType.EXPENSE) {
                    InstallmentSection(
                        installmentOn, { installmentOn = it },
                        installmentNo, { installmentNo = it },
                        chargeDayText, { chargeDayText = it },
                        amountText, selectedDateMillis
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val cents = NotificationParser.toCents(amountText.replace("€", "").trim())
                if (cents == null || cents <= 0) {
                    Toast.makeText(context, "Importe no válido", Toast.LENGTH_SHORT).show()
                } else {
                    val timestamp = selectedDateMillis
                    val currency = when (analysis.currency?.uppercase()?.trim()) {
                        "USD", "$" -> "USD"
                        "GBP", "£" -> "GBP"
                        else -> "EUR"
                    }
                    onSave(
                        merchant,
                        cents,
                        currency,
                        selectedCategory?.id,
                        timestamp,
                        source,
                        if (installmentOn && type == ExpenseType.EXPENSE) installmentNo else null,
                        if (installmentOn && type == ExpenseType.EXPENSE)
                            chargeDayText.toIntOrNull()?.coerceIn(1, 31)
                        else null,
                        type,
                        noteText.trim().ifBlank { null }?.let {
                            noteSuggestions.firstOrNull { s ->
                                s.equals(it, ignoreCase = true)
                            } ?: it
                        },
                        effTripId
                    )
                }
            }) { Text("Guardar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    )

    if (pickingDate) {
        SingleDatePickerDialog(
            initialMillis = selectedDateMillis,
            onDismiss = { pickingDate = false },
            onSelected = {
                it?.let { millis ->
                    selectedDateMillis = mergeDateKeepingTime(millis, selectedDateMillis)
                }
                pickingDate = false
            }
        )
    }
}
