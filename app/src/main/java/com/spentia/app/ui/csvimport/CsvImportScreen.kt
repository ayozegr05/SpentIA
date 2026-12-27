package com.spentia.app.ui.csvimport

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import android.widget.Toast
import java.util.concurrent.CancellationException
import com.spentia.app.core.TrCsvImport
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.ui.util.formatCents
import com.spentia.app.ui.util.formatTimestamp

/**
 * CSV-01 review screen: pick → parse → per-row review → transacted
 * import. Rows are grouped by decision bucket; nothing is written
 * until the user confirms the batch explicitly.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CsvImportScreen(
    onBack: () -> Unit,
    viewModel: CsvImportViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> viewModel.onPicked(uri) }

    LaunchedEffect(viewModel.message) {
        viewModel.message?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
        viewModel.consumeMessage()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Importar CSV · Trade Republic") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Volver")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when (viewModel.stage) {
                CsvImportViewModel.Stage.IDLE -> {
                    Text(
                        "Selecciona el export CSV de Trade Republic. El archivo se lee " +
                            "localmente en este dispositivo; nada se envía fuera ni se " +
                            "guarda hasta que confirmes la revisión.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = {
                            viewModel.launchPicker()
                            try {
                                launcher.launch(arrayOf("text/*", "*/*"))
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                // launch() failed (no provider etc.):
                                // onPicked() will never arrive — hand
                                // the ViewModel back to a retryable IDLE.
                                viewModel.onPickerFailed()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Elegir archivo CSV") }
                }

                CsvImportViewModel.Stage.READING,
                CsvImportViewModel.Stage.IMPORTING -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        if (viewModel.stage == CsvImportViewModel.Stage.READING)
                            "Leyendo y analizando el archivo…"
                        else "Importando movimientos…",
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                CsvImportViewModel.Stage.REVIEW -> {
                    viewModel.fileRange?.let { (min, max) ->
                        Text(
                            "Periodo del archivo: $min → $max",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (viewModel.unknownColumns.isNotEmpty()) {
                        Text(
                            "Columnas no reconocidas (ignoradas): " +
                                viewModel.unknownColumns.joinToString(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        viewModel.rows.mapIndexed { i, r -> r to i }
                            .groupBy { it.first.bucket }
                            .forEach { (bucket, group) ->
                                item(key = "h_$bucket") {
                                    BucketHeader(bucket, group.size)
                                }
                                itemsIndexed(
                                    group,
                                    key = { _, (r, i) -> "${r.row.lineNo}_$i" }
                                ) { _, (r, i) ->
                                    RowCard(r, i, viewModel)
                                }
                            }
                        if (viewModel.rejected.isNotEmpty()) {
                            item(key = "h_rejected") {
                                Text(
                                    "Filas no interpretadas (${viewModel.rejected.size})",
                                    style = MaterialTheme.typography.titleSmall
                                )
                            }
                            itemsIndexed(
                                viewModel.rejected,
                                key = { _, r -> "rej_${r.lineNo}" }
                            ) { _, r ->
                                Text(
                                    "Línea ${r.lineNo}: ${r.reason}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TextButton(
                            onClick = onBack,
                            modifier = Modifier.weight(1f)
                        ) { Text("Cancelar") }
                        OutlinedButton(
                            onClick = { viewModel.confirm() },
                            enabled = viewModel.selectedCount > 0,
                            modifier = Modifier.weight(1f)
                        ) { Text("Importar ${viewModel.selectedCount}") }
                    }
                }

                CsvImportViewModel.Stage.DONE -> {
                    viewModel.summary?.let { s ->
                        Text(
                            "Importados: ${s.imported}\n" +
                                "Ya importados: ${s.alreadyImported}\n" +
                                "Enlazados con movimientos existentes: ${s.linked}\n" +
                                "Omitidos por duplicado: ${s.dupSkipped}\n" +
                                "Excluidos: ${s.excluded}\n" +
                                "No interpretados: ${s.unparsed}" +
                                if (s.commitSkipped.isNotEmpty())
                                    "\nYa existían (detectado al guardar): " +
                                        "${s.commitSkipped.size}"
                                else "" +
                                if (s.linkSkipped.isNotEmpty())
                                    "\nEnlace no confirmado — vuelve a " +
                                        "revisarlos: ${s.linkSkipped.size}"
                                else "",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        val reasons = s.unparsedReasons + s.commitSkipped.map {
                            "transaction_id ya existía en el registro: $it"
                        } + s.linkSkipped.map {
                            "La coincidencia de $it cambió durante la " +
                                "importación; ni se enlazó ni se importó — " +
                                "vuelve a importar el CSV para revisarlo"
                        }
                        if (reasons.isNotEmpty()) {
                            LazyColumn(modifier = Modifier.weight(1f)) {
                                itemsIndexed(
                                    reasons.take(50),
                                    key = { i, _ -> "sum_$i" }
                                ) { _, reason ->
                                    Text(
                                        "· $reason",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = onBack,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Cerrar") }
                }
            }
        }
    }
}

@Composable
private fun BucketHeader(bucket: TrCsvImport.Bucket, count: Int) {
    val label = when (bucket) {
        TrCsvImport.Bucket.NEW -> "Nuevos movimientos"
        TrCsvImport.Bucket.NEEDS_TYPE -> "Revisión necesaria (tipo)"
        TrCsvImport.Bucket.ALREADY_IMPORTED -> "Ya importados"
        TrCsvImport.Bucket.DUP_EXACT -> "Ya registrados"
        TrCsvImport.Bucket.DUP_POSSIBLE -> "Posibles duplicados"
        TrCsvImport.Bucket.EXCLUDED -> "Excluidos (transferencias, inversiones, beneficios)"
        TrCsvImport.Bucket.UNPARSED -> "Tipos no interpretados"
    }
    Text("$label ($count)", style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun RowCard(
    r: CsvImportViewModel.UiRow,
    index: Int,
    viewModel: CsvImportViewModel
) {
    var catMenu by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val checkable = r.bucket == TrCsvImport.Bucket.NEW ||
                r.bucket == TrCsvImport.Bucket.DUP_EXACT ||
                r.bucket == TrCsvImport.Bucket.DUP_POSSIBLE
            if (checkable) {
                Checkbox(
                    checked = r.selected,
                    onCheckedChange = { viewModel.toggle(index) }
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    r.row.name ?: r.row.type,
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    listOfNotNull(
                        r.row.date,
                        formatCents(
                            kotlin.math.abs(r.row.amountCents), r.row.currency
                        ),
                        r.row.originalAmountCents?.let {
                            "orig. " + formatCents(it, r.row.originalCurrency ?: "?")
                        },
                        r.reason
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                r.matched?.let { m ->
                    Text(
                        "Coincide con: ${m.merchant ?: "?"} · " +
                            "${formatTimestamp(m.timestamp)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
                // RECON-01a: una coincidencia verificada se enlaza por
                // defecto; el usuario puede forzar la importación por
                // separado — nunca se esconde la decisión.
                if (r.linkSuggested) {
                    TextButton(onClick = { viewModel.toggleLink(index) }) {
                        Text(
                            if (r.link) "Enlazar con el existente"
                            else "Importar por separado",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
                if (r.bucket == TrCsvImport.Bucket.NEEDS_TYPE ||
                    r.bucket == TrCsvImport.Bucket.EXCLUDED
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf(
                            ExpenseType.EXPENSE to "Gasto",
                            ExpenseType.INCOME to "Ingreso",
                            ExpenseType.REFUND to "Devolución",
                            ExpenseType.REIMBURSEMENT to "Reembolso"
                        ).forEach { (t, label) ->
                            FilterChip(
                                selected = r.selected && r.type == t,
                                onClick = { viewModel.setType(index, t) },
                                label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                }
                if (r.selected || r.bucket == TrCsvImport.Bucket.NEW) {
                    val catName = viewModel.categories
                        .firstOrNull { it.id == r.categoryId }?.name ?: "Sin categoría"
                    TextButton(onClick = { catMenu = true }) {
                        Text("Categoría: $catName")
                    }
                    DropdownMenu(
                        expanded = catMenu,
                        onDismissRequest = { catMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Sin categoría") },
                            onClick = { viewModel.setCategory(index, null); catMenu = false }
                        )
                        viewModel.categories.forEach { c ->
                            DropdownMenuItem(
                                text = { Text(c.name) },
                                onClick = {
                                    viewModel.setCategory(index, c.id)
                                    catMenu = false
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
