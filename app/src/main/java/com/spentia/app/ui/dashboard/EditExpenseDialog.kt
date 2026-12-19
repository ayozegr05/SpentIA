package com.spentia.app.ui.dashboard

import com.spentia.app.core.InstallmentPlans
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.core.TripLinker
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.money.FxDates
import com.spentia.app.data.money.MoneyParser
import com.spentia.app.ui.util.amountErrorMessage
import com.spentia.app.ui.util.formatCentsEditable
import com.spentia.app.ui.util.CategoryColors
import com.spentia.app.ui.util.CategoryIcons
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter


@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditExpenseDialog(
    expense: ExpenseEntity?,
    categories: List<CategoryEntity>,
    trips: List<TripEntity> = emptyList(),
    recurringMerchants: Set<String> = emptySet(),
    noteSuggestions: List<String> = emptyList(),
    onDismiss: () -> Unit,
    onSave: (ExpenseEntity, chargeDay: Int?) -> Unit
) {
    var amountText by remember {
        mutableStateOf(
            expense?.let { formatCentsEditable(it.amountCents) } ?: ""
        )
    }
    var amountError by remember { mutableStateOf<String?>(null) }
    var merchantText by remember { mutableStateOf(expense?.merchant ?: "") }
    var noteText by remember { mutableStateOf(expense?.note ?: "") }
    var selectedCategoryId by remember { mutableStateOf(expense?.categoryId) }
    var selectedDateMillis by remember {
        mutableStateOf(expense?.timestamp ?: System.currentTimeMillis())
    }
    var type by remember { mutableStateOf(expense?.type ?: ExpenseType.EXPENSE) }
    var currency by remember { mutableStateOf(expense?.currency ?: "EUR") }
    var source by remember { mutableStateOf("tarjeta") }
    var installmentOn by remember { mutableStateOf(false) }
    var installmentNo by remember { mutableStateOf(1) }
    var chargeDayText by remember { mutableStateOf("") }
    var pickingDate by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var tripId by remember { mutableStateOf(expense?.tripId) }
    var tripOff by remember { mutableStateOf(false) }
    // El chip muestra el estado real del enlace: un enlace legado
    // (tripManual = false) también aparece seleccionado para que
    // editar otros campos no lo desvincule sin acción explícita.
    var tripForced by remember { mutableStateOf(expense?.tripId != null) }
    var tripToggled by remember { mutableStateOf(false) }
    val dateLabel = Instant.ofEpochMilli(selectedDateMillis)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
    var tripMenuOpen by remember { mutableStateOf(false) }
    // Viaje que cubre la fecha elegida (o el ya vinculado al gasto).
    val tripForDate = trips.firstOrNull { selectedDateMillis in it.startDate..it.endDate }
    val selectedTrip = trips.firstOrNull { it.id == tripId } ?: tripForDate
    // Motivo de exclusión automática: PayPal/recurrente se puede forzar
    // con el chip (off por defecto); ingresos y plazos nunca enlazan.
    val effPayMethod =
        if (installmentOn || source == "paypal") "PayPal" else expense?.payMethod
    val isInstallment = installmentOn ||
        expense?.installmentNo != null || expense?.installmentPlanId != null
    val tripExclusion = when {
        type == ExpenseType.INCOME -> TripLinker.Exclusion.INCOME
        isInstallment -> TripLinker.Exclusion.INSTALLMENT
        effPayMethod.equals("PayPal", ignoreCase = true) ->
            TripLinker.Exclusion.PAYPAL
        merchantText.trim().lowercase() in recurringMerchants ->
            TripLinker.Exclusion.RECURRING
        else -> null
    }
    val tripOverridable = TripLinker.isOverridable(tripExclusion)
    // Checkbox + desplegable: checked = quedará vinculado. Elegible va
    // marcado por defecto; excluido overridable solo si ya estaba
    // enlazado (legado/manual) o el usuario lo marca expresamente.
    val tripChecked = when {
        tripExclusion != null && !tripOverridable -> false
        tripOverridable -> tripForced
        else -> !tripOff
    }
    val effTripId = if (tripChecked) selectedTrip?.id else null
    // Un enlace legado no se "convierte" en manual hasta que el usuario
    // cambia la selección expresamente (tripToggled); los enlaces ya
    // manuales lo siguen siendo.
    val effTripManual = tripOverridable && effTripId != null &&
        (tripToggled || expense?.tripManual == true)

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
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    // FX-01: devolución comercial y reembolso compartido
                    // son movimientos distintos que rebajan el gasto neto.
                    FilterChip(
                        selected = type == ExpenseType.REFUND,
                        onClick = { type = ExpenseType.REFUND },
                        label = { Text("Devolución") }
                    )
                    FilterChip(
                        selected = type == ExpenseType.REIMBURSEMENT,
                        onClick = { type = ExpenseType.REIMBURSEMENT },
                        label = { Text("Reembolso") }
                    )
                }
                if (expense == null) {
                    SourceCardRow(PAY_METHOD_OPTIONS, source) { source = it }
                }
                // Divisa del movimiento (FX-01): EUR/USD/GBP; el
                // importe original nunca se convierte al guardar.
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    listOf("EUR", "USD", "GBP").forEach { c ->
                        FilterChip(
                            selected = currency == c,
                            onClick = { currency = c },
                            label = { Text(c) }
                        )
                    }
                }
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { amountText = it; amountError = null },
                    label = { Text("Importe ($currency)") },
                    singleLine = true,
                    isError = amountError != null,
                    supportingText = { amountError?.let { Text(it) } }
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
                                    tripToggled = true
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
                                    tripToggled = true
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
                                            tripId = t.id
                                            tripToggled = true
                                            tripMenuOpen = false
                                        }
                                    )
                                }
                            }
                        }
                    }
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
                val parsed = MoneyParser.parseTransactionAmount(amountText)
                if (parsed is MoneyParser.Result.Valid && parsed.cents > 0) {
                    onSave(
                        expense?.copy(
                            amountCents = parsed.cents,
                            merchant = merchantText.ifBlank { null },
                            note = noteText.ifBlank { null }?.let {
                                noteSuggestions.firstOrNull { s ->
                                    s.equals(it, ignoreCase = true)
                                } ?: it
                            },
                            categoryId = selectedCategoryId,
                            timestamp = selectedDateMillis,
                            type = type,
                            currency = currency,
                            // FX-01: si la fecha cambió, la fecha de
                            // referencia del tipo de cambio se re-sella;
                            // intacta si el usuario no tocó la fecha.
                            fxDate = if (selectedDateMillis != expense.timestamp)
                                FxDates.fxDateOf(selectedDateMillis)
                            else expense.fxDate,
                            payMethod = if (installmentOn) "PayPal" else expense.payMethod,
                            installmentNo = if (installmentOn) installmentNo else expense.installmentNo,
                            installmentTotal = if (installmentOn) InstallmentPlans.DEFAULT_TOTAL
                            else expense.installmentTotal,
                            tripId = effTripId,
                            tripManual = effTripManual
                        ) ?: ExpenseEntity(
                            amountCents = parsed.cents,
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
                            currency = currency,
                            fxDate = FxDates.fxDateOf(selectedDateMillis),
                            payMethod = if (installmentOn || source == "paypal") "PayPal" else null,
                            installmentNo = if (installmentOn) installmentNo else null,
                            installmentTotal = if (installmentOn) InstallmentPlans.DEFAULT_TOTAL else null,
                            tripId = effTripId,
                            tripManual = effTripManual
                        ),
                        if (installmentOn)
                            chargeDayText.toIntOrNull()?.coerceIn(1, 31)
                        else null
                    )
                } else {
                    amountError = if (parsed is MoneyParser.Result.Valid)
                        "Introduce un importe mayor que cero"
                    else amountErrorMessage(parsed)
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
                    val picked = trips.firstOrNull { t -> t.id == tripId }
                    if (picked != null &&
                        selectedDateMillis !in picked.startDate..picked.endDate
                    ) {
                        tripId = null
                        tripForced = false
                    }
                }
                pickingDate = false
            }
        )
    }
}
