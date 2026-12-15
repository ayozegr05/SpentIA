package com.spentia.app.ui.dashboard

import com.spentia.app.core.InstallmentReminders
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.money.MoneyParser
import com.spentia.app.ui.util.amountErrorMessage
import com.spentia.app.ui.util.formatCentsEditable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AdvancedFiltersDialog(
    current: ExpenseFilters,
    onDismiss: () -> Unit,
    onApply: (fromTs: Long?, toTs: Long?, minCents: Long?, maxCents: Long?) -> Unit
) {
    var fromTs by remember { mutableStateOf(current.fromTs) }
    var toTs by remember { mutableStateOf(current.toTs) }
    var minText by remember {
        mutableStateOf(current.minCents?.let { formatCentsEditable(it) } ?: "")
    }
    var maxText by remember {
        mutableStateOf(current.maxCents?.let { formatCentsEditable(it) } ?: "")
    }
    var pickingFrom by remember { mutableStateOf(false) }
    var pickingTo by remember { mutableStateOf(false) }
    var minError by remember { mutableStateOf<String?>(null) }
    var maxError by remember { mutableStateOf<String?>(null) }
    var rangeError by remember { mutableStateOf<String?>(null) }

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
                        onValueChange = { minText = it; minError = null; rangeError = null },
                        modifier = Modifier.weight(1f),
                        label = { Text("Mín") },
                        singleLine = true,
                        isError = minError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    )
                    OutlinedTextField(
                        value = maxText,
                        onValueChange = { maxText = it; maxError = null; rangeError = null },
                        modifier = Modifier.weight(1f),
                        label = { Text("Máx") },
                        singleLine = true,
                        isError = maxError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    )
                }
                (minError ?: maxError ?: rangeError)?.let {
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
                // Vacío -> sin límite; inválido -> error visible y el
                // filtro actual se conserva (no se aplica nada).
                val minR = MoneyParser.parseLimitAmount(minText)
                val maxR = MoneyParser.parseLimitAmount(maxText)
                val minCents = (minR as? MoneyParser.Result.Valid)?.cents
                val maxCents = (maxR as? MoneyParser.Result.Valid)?.cents
                minError = amountErrorMessage(minR, required = false)
                maxError = amountErrorMessage(maxR, required = false)
                if (minError == null && maxError == null) {
                    if (minCents != null && maxCents != null && minCents > maxCents) {
                        rangeError = "El mínimo no puede ser mayor que el máximo"
                    } else {
                        onApply(fromTs, toTs, minCents, maxCents)
                    }
                }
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


@Composable
internal fun InstallmentAskDialog(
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
