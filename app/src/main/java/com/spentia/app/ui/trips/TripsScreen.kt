package com.spentia.app.ui.trips

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.money.convertedNet
import com.spentia.app.data.money.fxKeys
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.TripRepository
import com.spentia.app.ui.util.CategoryColors
import com.spentia.app.ui.util.formatCents
import com.spentia.app.ui.util.formatTimestamp
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class TripUi(
    val trip: TripEntity,
    val totalCents: Long,
    val count: Int,
    val expenses: List<ExpenseEntity>
) {
    val isActive: Boolean
        get() = System.currentTimeMillis() in trip.startDate..trip.endDate
    val isUpcoming: Boolean
        get() = System.currentTimeMillis() < trip.startDate
}

data class TripsUiState(
    val trips: List<TripUi> = emptyList()
)

@HiltViewModel
class TripsViewModel @Inject constructor(
    private val tripRepository: TripRepository,
    expenseRepository: ExpenseRepository,
    private val fxRates: FxRateRepository
) : ViewModel() {

    val uiState: StateFlow<TripsUiState> = combine(
        tripRepository.observeAll(),
        expenseRepository.observeAll(),
        fxRates.changes
    ) { trips, expenses, _ ->
        // FX-01: neto por viaje en EUR = gasto − reintegros asignados;
        // el ingreso ordinario del viaje no rebaja el total.
        val rates = fxRates.ratesFor(expenses.fxKeys().map { it.first }.toSet())
        TripsUiState(
            trips = trips.map { trip ->
                val own = expenses.filter { it.tripId == trip.id }
                val net = own.convertedNet(rates).knownCents
                TripUi(trip, net, own.count { it.countsInTotals() }, own)
            }
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TripsUiState())

    fun save(trip: TripEntity) = viewModelScope.launch {
        if (trip.id == 0L) tripRepository.add(trip) else tripRepository.update(trip)
    }

    fun delete(trip: TripEntity) = viewModelScope.launch {
        tripRepository.deleteCascade(trip)
    }


}

private val rangeFmt = DateTimeFormatter.ofPattern("d MMM", Locale("es", "ES"))
private val fieldFmt = DateTimeFormatter.ofPattern("dd/MM/yyyy")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TripsScreen(
    onBack: () -> Unit = {},
    viewModel: TripsViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    var editing by remember { mutableStateOf<TripEntity?>(null) }
    var showNew by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<TripEntity?>(null) }
    var expandedId by remember { mutableStateOf<Long?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Viajes") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showNew = true }) {
                Icon(Icons.Default.Add, contentDescription = "Nuevo viaje")
            }
        }
    ) { padding ->
        if (state.trips.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    Icons.Default.Flight,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "Crea un viaje con sus fechas y los gastos de esos " +
                        "días se agrupan solos: podrás ver cuánto te costó " +
                        "sin contar suscripciones ni plazos.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(state.trips, key = { it.trip.id }) { item ->
                    TripCard(
                        item = item,
                        expanded = expandedId == item.trip.id,
                        onClick = {
                            expandedId = if (expandedId == item.trip.id) null else item.trip.id
                        },
                        onEdit = { editing = item.trip },
                        onDelete = { deleting = item.trip }
                    )
                }
                item { Spacer(Modifier.height(72.dp)) }
            }
        }
    }

    if (showNew) {
        TripEditDialog(
            trip = null,
            onDismiss = { showNew = false },
            onSave = {
                viewModel.save(it)
                showNew = false
            }
        )
    }
    editing?.let { trip ->
        TripEditDialog(
            trip = trip,
            onDismiss = { editing = null },
            onSave = {
                viewModel.save(it)
                editing = null
            }
        )
    }
    deleting?.let { trip ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Borrar viaje") },
            text = {
                Text(
                    "Se borra \"${trip.name}\". Los ${state.trips.firstOrNull { it.trip.id == trip.id }?.count ?: 0} " +
                        "gastos se quedan, solo dejan de estar agrupados."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(trip)
                    deleting = null
                }) { Text("Borrar") }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text("Cancelar") }
            }
        )
    }
}

@Composable
private fun TripCard(
    item: TripUi,
    expanded: Boolean,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val zone = ZoneId.systemDefault()
    val start = Instant.ofEpochMilli(item.trip.startDate).atZone(zone).format(rangeFmt)
    val end = Instant.ofEpochMilli(item.trip.endDate).atZone(zone).format(rangeFmt)
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Default.Flight,
                            contentDescription = null,
                            tint = CategoryColors.parse("#29B6F6"),
                            modifier = Modifier.size(20.dp)
                        )
                        Text(item.trip.name, style = MaterialTheme.typography.titleSmall)
                        if (item.isActive) {
                            Text(
                                "En curso",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold
                            )
                        } else if (item.isUpcoming) {
                            Text(
                                "Programado",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Text(
                        "$start – $end · ${item.count} gastos",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    formatCents(item.totalCents),
                    style = MaterialTheme.typography.titleMedium
                )
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = "Editar")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = "Borrar")
                }
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                if (item.expenses.isEmpty()) {
                    Text(
                        "Sin gastos vinculados todavía.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    item.expenses.forEach { e ->
                        val isIncome = e.type == "INCOME" ||
                            e.type == "REFUND" || e.type == "REIMBURSEMENT"
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "${e.merchant ?: "?"} · ${formatTimestamp(e.timestamp)}",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                (if (isIncome) "+" else "") +
                                    formatCents(e.amountCents, e.currency),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TripEditDialog(
    trip: TripEntity?,
    onDismiss: () -> Unit,
    onSave: (TripEntity) -> Unit
) {
    var name by remember { mutableStateOf(trip?.name ?: "") }
    var startMillis by remember {
        mutableStateOf(trip?.startDate ?: System.currentTimeMillis())
    }
    var endMillis by remember {
        mutableStateOf(trip?.endDate ?: System.currentTimeMillis())
    }
    var picking by remember { mutableStateOf(0) } // 0 nada, 1 inicio, 2 fin
    val zone = ZoneId.systemDefault()
    val startLabel = Instant.ofEpochMilli(startMillis).atZone(zone).format(fieldFmt)
    val endLabel = Instant.ofEpochMilli(endMillis).atZone(zone).format(fieldFmt)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (trip == null) "Nuevo viaje" else "Editar viaje")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Nombre (p.ej. La Graciosa)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Box {
                    OutlinedTextField(
                        value = startLabel,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Desde") },
                        trailingIcon = {
                            Icon(Icons.Default.DateRange, contentDescription = null)
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Box(
                        Modifier
                            .matchParentSize()
                            .clickable { picking = 1 }
                    )
                }
                Box {
                    OutlinedTextField(
                        value = endLabel,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Hasta") },
                        trailingIcon = {
                            Icon(Icons.Default.DateRange, contentDescription = null)
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Box(
                        Modifier
                            .matchParentSize()
                            .clickable { picking = 2 }
                    )
                }
                Text(
                    "Los gastos de esos días se vinculan solos " +
                        "(no cuentan ingresos, plazos ni suscripciones).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && startMillis <= endMillis,
                onClick = {
                    val startDay = Instant.ofEpochMilli(startMillis)
                        .atZone(zone).toLocalDate()
                    val endDay = Instant.ofEpochMilli(endMillis)
                        .atZone(zone).toLocalDate()
                    onSave(
                        TripEntity(
                            id = trip?.id ?: 0,
                            name = name.trim(),
                            startDate = startDay.atStartOfDay(zone)
                                .toInstant().toEpochMilli(),
                            endDate = endDay.atTime(LocalTime.MAX)
                                .atZone(zone).toInstant().toEpochMilli()
                        )
                    )
                }
            ) { Text("Guardar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    )

    if (picking != 0) {
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = if (picking == 1) startMillis else endMillis
        )
        DatePickerDialog(
            onDismissRequest = { picking = 0 },
            confirmButton = {
                TextButton(onClick = {
                    pickerState.selectedDateMillis?.let {
                        if (picking == 1) startMillis = it else endMillis = it
                    }
                    picking = 0
                }) { Text("OK") }
            },
            dismissButton = {
                TextButton(onClick = { picking = 0 }) { Text("Cancelar") }
            }
        ) {
            DatePicker(state = pickerState)
        }
    }
}
