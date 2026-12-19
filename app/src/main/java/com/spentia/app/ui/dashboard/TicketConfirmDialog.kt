package com.spentia.app.ui.dashboard

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.core.TripLinker
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.money.MoneyParser
import com.spentia.app.ui.util.amountErrorMessage
import com.spentia.app.tickets.TicketExtraction
import com.spentia.app.tickets.TicketRoute
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale


/**
 * Provenance line shown under the dialog title: which route produced
 * the extraction (and model, for cloud) plus the fields that were
 * INFERRED rather than directly read — so the user knows what needs
 * a second look. UNKNOWN fields surface as empty inputs.
 */
private fun extractionProvenanceLabel(extraction: TicketExtraction): String {
    val route = when (extraction.route) {
        TicketRoute.LOCAL_OCR -> "Leído en el dispositivo"
        TicketRoute.CLOUD_GEMINI -> "Leído con Gemini" +
            (extraction.modelUsed?.let { " ($it)" } ?: "")
    }
    val ticket = extraction.ticket
    val inferred = listOfNotNull(
        if (ticket.merchant.inferred) "comercio" else null,
        if (ticket.totalCents.inferred) "importe" else null,
        if (ticket.currency.inferred) "moneda" else null,
        if (ticket.date.inferred) "fecha" else null,
        if (ticket.time.inferred) "hora" else null,
        if (ticket.direction.inferred) "tipo" else null
    )
    return route +
        if (inferred.isEmpty()) "" else " · inferido: " + inferred.joinToString(", ")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TicketConfirmDialog(
    extraction: TicketExtraction,
    categories: List<CategoryEntity>,
    trips: List<TripEntity> = emptyList(),
    recurringMerchants: Set<String> = emptySet(),
    remainingCount: Int = 0,
    noteSuggestions: List<String> = emptyList(),
    onImproveWithCloud: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    onSave: (merchant: String, amountCents: Long, currency: String, categoryId: Long?, timestamp: Long, source: String, installmentNo: Int?, chargeDay: Int?, type: String, note: String?, tripId: Long?, tripManual: Boolean) -> Unit
) {
    val context = LocalContext.current
    val ticket = extraction.ticket
    // Provenance: every field may be extracted (VALUE), filled by a
    // documented inference rule (INFERRED) or honestly UNKNOWN — an
    // unknown field starts empty and is never silently invented.
    var merchant by remember { mutableStateOf(ticket.merchant.value ?: "") }
    var noteText by remember { mutableStateOf("") }
    var type by remember {
        mutableStateOf(
            if (ticket.direction.value.equals(ExpenseType.INCOME, true)) ExpenseType.INCOME
            else ExpenseType.EXPENSE
        )
    }
    var amountText by remember {
        mutableStateOf(
            ticket.totalCents.value?.let {
                String.format(Locale("es", "ES"), "%.2f", it / 100.0)
            } ?: ""
        )
    }
    var amountError by remember { mutableStateOf<String?>(null) }
    // Moneda del ticket: solo se preselecciona si la extracción la
    // reconoció. Desconocida o ausente -> el usuario la elige antes
    // de guardar (nunca se guarda EUR en silencio por un código
    // extraño como CHF).
    var currency by remember {
        mutableStateOf(
            when (ticket.currency.value?.uppercase()?.trim()) {
                "EUR", "€", "EURO", "EUROS" -> "EUR"
                "USD", "$", "US$", "DOLARES", "DÓLARES" -> "USD"
                "GBP", "£", "LIBRAS" -> "GBP"
                else -> null
            }
        )
    }
    var currencyMenuOpen by remember { mutableStateOf(false) }
    var currencyError by remember { mutableStateOf<String?>(null) }
    var selectedCategory by remember {
        mutableStateOf(categories.firstOrNull { it.name.equals(ticket.category.value, true) })
    }
    var expanded by remember { mutableStateOf(false) }
    var selectedDateMillis by remember {
        mutableStateOf(
            (runCatching {
                val date = ticket.date.value?.let {
                    runCatching { LocalDate.parse(it) }.getOrNull()
                        ?: runCatching {
                            LocalDate.parse(
                                it, DateTimeFormatter.ofPattern("dd/MM/yyyy")
                            )
                        }.getOrNull()
                }
                val time = ticket.time.value?.let { LocalTime.parse(it) }
                date?.atTime(time ?: LocalTime.now())
                    ?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()
            }.getOrNull() ?: System.currentTimeMillis())
                .coerceAtMost(System.currentTimeMillis())
        )
    }
    var source by remember {
        mutableStateOf(
            if (ticket.installment.value == true) "paypal"
            else ticket.payMethod.value?.takeIf { pm ->
                TICKET_SOURCE_OPTIONS.any { it.value == pm }
            } ?: "ticket-scan"
        )
    }
    var installmentOn by remember { mutableStateOf(ticket.installment.value == true) }
    var installmentNo by remember { mutableStateOf(1) }
    var chargeDayText by remember { mutableStateOf("") }
    var pickingDate by remember { mutableStateOf(false) }
    var tripOff by remember { mutableStateOf(false) }
    var tripForced by remember { mutableStateOf(false) }
    var tripPickedId by remember { mutableStateOf<Long?>(null) }
    var tripMenuOpen by remember { mutableStateOf(false) }
    val dateLabel = Instant.ofEpochMilli(selectedDateMillis)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
    val tripForDate = trips.firstOrNull { selectedDateMillis in it.startDate..it.endDate }
    val selectedTrip = trips.firstOrNull { it.id == tripPickedId } ?: tripForDate
    // Motivo de exclusión automática: PayPal/recurrente se puede forzar
    // con el chip (off por defecto); ingresos y plazos nunca enlazan.
    val tripExclusion = when {
        type == ExpenseType.INCOME -> TripLinker.Exclusion.INCOME
        installmentOn -> TripLinker.Exclusion.INSTALLMENT
        source == "paypal" -> TripLinker.Exclusion.PAYPAL
        merchant.trim().lowercase() in recurringMerchants ->
            TripLinker.Exclusion.RECURRING
        else -> null
    }
    val tripOverridable = TripLinker.isOverridable(tripExclusion)
    // Checkbox + desplegable: elegible va marcado por defecto; PayPal/
    // recurrente solo si el usuario lo marca expresamente; ingresos y
    // plazos no muestran la fila.
    val tripChecked = when {
        tripExclusion != null && !tripOverridable -> false
        tripOverridable -> tripForced
        else -> !tripOff
    }
    val effTripId = if (tripChecked) selectedTrip?.id else null
    val effTripManual = tripOverridable && effTripId != null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Ticket escaneado" +
                        if (remainingCount > 0) " (+$remainingCount)" else "",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
                // Provenance: the route that produced this extraction
                // plus the fields filled by inference rules, so the
                // user knows what to double-check before saving.
                Text(
                    extractionProvenanceLabel(extraction),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                // Nube = elección explícita del usuario sobre ESTE
                // ticket ya leído en el dispositivo. Solo se ofrece
                // cuando la extracción fue local.
                if (extraction.route == TicketRoute.LOCAL_OCR &&
                    onImproveWithCloud != null
                ) {
                    TextButton(
                        onClick = onImproveWithCloud,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Mejorar con IA (Gemini)") }
                }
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
                    onValueChange = { amountText = it; amountError = null },
                    label = { Text("Importe") },
                    singleLine = true,
                    isError = amountError != null,
                    supportingText = { amountError?.let { Text(it) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                )
                ExposedDropdownMenuBox(
                    expanded = currencyMenuOpen,
                    onExpandedChange = { currencyMenuOpen = it }
                ) {
                    OutlinedTextField(
                        value = currency ?: "",
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Moneda") },
                        placeholder = { Text("Elige la moneda del ticket") },
                        isError = currencyError != null,
                        supportingText = { currencyError?.let { Text(it) } },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(currencyMenuOpen)
                        },
                        modifier = Modifier
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth()
                    )
                    DropdownMenu(
                        expanded = currencyMenuOpen,
                        onDismissRequest = { currencyMenuOpen = false },
                        modifier = Modifier.exposedDropdownSize()
                    ) {
                        listOf("EUR", "USD", "GBP").forEach { code ->
                            DropdownMenuItem(
                                text = { Text(code) },
                                onClick = {
                                    currency = code
                                    currencyError = null
                                    currencyMenuOpen = false
                                }
                            )
                        }
                    }
                }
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
                if (selectedTrip != null &&
                    (tripExclusion == null || tripOverridable)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (tripOverridable) {
                                    tripForced = !tripForced
                                } else {
                                    tripOff = !tripOff
                                }
                            }
                    ) {
                        Checkbox(
                            checked = tripChecked,
                            onCheckedChange = { checked ->
                                if (tripOverridable) {
                                    tripForced = checked
                                } else {
                                    tripOff = !checked
                                }
                            }
                        )
                        Text("Incluir en viaje")
                    }
                    if (tripChecked) {
                        ExposedDropdownMenuBox(
                            expanded = tripMenuOpen,
                            onExpandedChange = { tripMenuOpen = it }
                        ) {
                            OutlinedTextField(
                                value = selectedTrip.name,
                                onValueChange = {},
                                readOnly = true,
                                label = { Text("Viaje") },
                                trailingIcon = {
                                    ExposedDropdownMenuDefaults
                                        .TrailingIcon(tripMenuOpen)
                                },
                                modifier = Modifier
                                    .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                                    .fillMaxWidth()
                            )
                            DropdownMenu(
                                expanded = tripMenuOpen,
                                onDismissRequest = { tripMenuOpen = false },
                                modifier = Modifier.exposedDropdownSize()
                            ) {
                                trips.forEach { t ->
                                    val covers = selectedDateMillis in
                                        t.startDate..t.endDate
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                t.name +
                                                    if (!covers) {
                                                        " (fuera de fechas)"
                                                    } else ""
                                            )
                                        },
                                        enabled =
                                            covers || t.id == selectedTrip.id,
                                        onClick = {
                                            tripPickedId = t.id
                                            tripMenuOpen = false
                                        }
                                    )
                                }
                            }
                        }
                    }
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
                val parsed = MoneyParser.parseTransactionAmount(amountText)
                val cents = (parsed as? MoneyParser.Result.Valid)?.cents
                if (cents == null || cents <= 0) {
                    amountError = if (cents != null)
                        "Introduce un importe mayor que cero"
                    else amountErrorMessage(parsed)
                } else if (currency == null) {
                    currencyError = "Selecciona la moneda del ticket"
                    Toast.makeText(
                        context, "Selecciona la moneda", Toast.LENGTH_SHORT
                    ).show()
                } else {
                    val timestamp = selectedDateMillis
                    onSave(
                        merchant,
                        cents,
                        currency!!,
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
                        effTripId,
                        effTripManual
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
                    // Si el viaje elegido ya no cubre la nueva fecha se
                    // suelta la selección (y el override manual con
                    // ella): otro viaje que sí cubra se elige en el
                    // desplegable.
                    val picked = trips.firstOrNull { t -> t.id == tripPickedId }
                    if (picked != null &&
                        selectedDateMillis !in picked.startDate..picked.endDate
                    ) {
                        tripPickedId = null
                        tripForced = false
                    }
                }
                pickingDate = false
            }
        )
    }
}
