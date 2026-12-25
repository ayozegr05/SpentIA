package com.spentia.app.ui.dashboard

import com.spentia.app.core.InstallmentPlans
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import com.spentia.app.data.money.MoneyParser
import com.spentia.app.ui.util.formatCents
import java.time.Instant
import java.time.ZoneId


@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SingleDatePickerDialog(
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
internal fun mergeDateKeepingTime(dateMillis: Long, timeSourceMillis: Long): Long {
    val zone = ZoneId.systemDefault()
    val date = Instant.ofEpochMilli(dateMillis).atZone(zone).toLocalDate()
    val time = Instant.ofEpochMilli(timeSourceMillis).atZone(zone).toLocalTime()
    return date.atTime(time).atZone(zone).toInstant().toEpochMilli()
}


/**
 * Campo de nota con autocompletado: al escribir (o enfocar) despliega
 * las notas existentes que coinciden; un toque rellena el campo. El
 * popup no es enfocable para no cerrar el teclado; al perder el foco
 * se cierra para no seguir cubriendo los controles de debajo.
 */
@Composable
internal fun NoteAutocompleteField(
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
                .onFocusChanged { expanded = it.isFocused }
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


/** Interruptor "Pago a plazos" + qué plazo es + fechas de los siguientes. */
@Composable
internal fun InstallmentSection(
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
            // La vista previa usa el mismo motor de validación que el
            // botón Guardar: nunca interpreta el importe de otro modo.
            (MoneyParser.parseTransactionAmount(amountText.replace("€", "").trim())
                as? MoneyParser.Result.Valid)
                ?.cents?.takeIf { it > 0 }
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
