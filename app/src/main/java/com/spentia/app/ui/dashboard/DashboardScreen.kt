package com.spentia.app.ui.dashboard

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.simulator.NotificationSimulator
import com.spentia.app.ui.components.PermissionBanner
import com.spentia.app.ui.components.isNotificationListenerEnabled
import com.spentia.app.ui.util.formatCents
import com.spentia.app.ui.util.formatTimestamp
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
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

    var showSimulator by remember { mutableStateOf(false) }
    var editingExpense by remember { mutableStateOf<ExpenseEntity?>(null) }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    Scaffold(
        topBar = { TopAppBar(title = { Text("SpentIA") }) },
        floatingActionButton = {
            FloatingActionButton(onClick = { showSimulator = true }) {
                Icon(Icons.Default.Add, contentDescription = "Simular pago")
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (!listenerEnabled) {
                item { PermissionBanner(context) }
            }

            item { SummaryCard(state.totalCents, state.count) }

            if (state.byCategory.isNotEmpty()) {
                item { Text("Por categoría", style = MaterialTheme.typography.titleMedium) }
                items(state.byCategory) { cat -> CategoryRow(cat) }
            }

            if (state.byMerchant.isNotEmpty()) {
                item { Text("Por comercio", style = MaterialTheme.typography.titleMedium) }
                items(state.byMerchant) { merch ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("${merch.merchant} (${merch.count})")
                        Text(formatCents(merch.totalCents), style = MaterialTheme.typography.titleSmall)
                    }
                }
            }

            item { Text("Movimientos", style = MaterialTheme.typography.titleMedium) }

            if (state.expenses.isEmpty()) {
                item {
                    Text(
                        "Aún no hay gastos registrados. Pulsa + para simular un pago.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                items(state.expenses, key = { it.id }) { expense ->
                    ExpenseRow(
                        expense = expense,
                        categoryName = state.categories[expense.categoryId]?.name ?: "Sin categoría",
                        onClick = { editingExpense = expense },
                        onDelete = { viewModel.deleteExpense(expense.id) }
                    )
                }
            }

            item { Spacer(Modifier.height(80.dp)) }
        }
    }

    if (showSimulator) {
        SimulatorDialog(
            onDismiss = { showSimulator = false },
            onDirect = { title, text, pkg ->
                viewModel.simulateDirect(title, text, pkg)
                showSimulator = false
            },
            onNotification = { title, text ->
                if (Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    NotificationSimulator.postFakePayment(context, title, text)
                }
                showSimulator = false
            }
        )
    }

    editingExpense?.let { expense ->
        EditExpenseDialog(
            expense = expense,
            onDismiss = { editingExpense = null },
            onSave = { updated ->
                viewModel.updateExpense(updated)
                editingExpense = null
            }
        )
    }
}

@Composable
private fun SummaryCard(totalCents: Long, count: Int) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("Gasto este mes", style = MaterialTheme.typography.titleMedium)
            Text(
                formatCents(totalCents),
                style = MaterialTheme.typography.displayMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Text("$count movimientos", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun CategoryRow(cat: CategoryTotal) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("${cat.name} (${cat.count})")
            Text(formatCents(cat.totalCents), style = MaterialTheme.typography.titleSmall)
        }
        val color = runCatching { Color(android.graphics.Color.parseColor(cat.colorHex)) }
            .getOrDefault(MaterialTheme.colorScheme.primary)
        LinearProgressIndicator(
            progress = { 1f },
            modifier = Modifier.fillMaxWidth(),
            color = color
        )
    }
}

@Composable
private fun ExpenseRow(
    expense: ExpenseEntity,
    categoryName: String,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(expense.merchant ?: "Desconocido", style = MaterialTheme.typography.titleSmall)
                Text(
                    "$categoryName · ${formatTimestamp(expense.timestamp)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(formatCents(expense.amountCents), style = MaterialTheme.typography.titleMedium)
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "Borrar")
            }
        }
    }
}

@Composable
private fun SimulatorDialog(
    onDismiss: () -> Unit,
    onDirect: (String, String, String) -> Unit,
    onNotification: (String, String) -> Unit
) {
    var selected by remember { mutableStateOf(NotificationSimulator.samples.first()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Simular notificación de pago") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NotificationSimulator.samples.forEach { sample ->
                    OutlinedButton(
                        onClick = { selected = sample },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (sample == selected) "● ${sample.second}" else sample.second,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onDirect(selected.first, selected.second, selected.third) }) {
                Text("Insertar directo")
            }
        },
        dismissButton = {
            TextButton(onClick = { onNotification(selected.first, selected.second) }) {
                Text("Notificación real")
            }
        }
    )
}

@Composable
private fun EditExpenseDialog(
    expense: ExpenseEntity,
    onDismiss: () -> Unit,
    onSave: (ExpenseEntity) -> Unit
) {
    var amountText by remember {
        mutableStateOf(String.format(Locale("es", "ES"), "%.2f", expense.amountCents / 100.0))
    }
    var noteText by remember { mutableStateOf(expense.note ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Editar gasto") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { amountText = it },
                    label = { Text("Importe (€)") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = noteText,
                    onValueChange = { noteText = it },
                    label = { Text("Nota") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val euros = amountText.replace(',', '.').toDoubleOrNull()
                if (euros != null && euros > 0) {
                    onSave(
                        expense.copy(
                            amountCents = (euros * 100).toLong(),
                            note = noteText.ifBlank { null }
                        )
                    )
                }
            }) { Text("Guardar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    )
}
