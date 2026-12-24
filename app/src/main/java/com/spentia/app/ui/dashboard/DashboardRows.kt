package com.spentia.app.ui.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.BorderStroke
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.ui.util.CategoryColors
import com.spentia.app.ui.util.CategoryIcons
import com.spentia.app.ui.theme.IncomeGreen
import com.spentia.app.ui.util.formatCents
import com.spentia.app.ui.util.formatTimestamp


@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilterRow(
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


@Composable
internal fun ExpenseRow(
    expense: ExpenseEntity,
    category: CategoryEntity?,
    tripName: String? = null,
    highlighted: Boolean = false,
    eurEquivalentCents: Long? = null,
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
                    // CSV-01: original charge in merchant currency —
                    // context only, never summed or re-converted.
                    expense.originalAmountCents?.let {
                        "orig. " + formatCents(it, expense.originalCurrency ?: "")
                    },
                    expense.installmentNo?.let { "Plazo $it/${expense.installmentTotal ?: 3}" },
                    tripName?.let { "✈ $it" },
                    when (expense.chargeState) {
                        "PENDING" -> "Retención"
                        "RELEASED" -> "Liberado"
                        else -> null
                    },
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
            // FX-01: ingresos y reintegros (devolución/reembolso) suman;
            // el gasto resta. El equivalente EUR se muestra estimado
            // junto al importe original, nunca sustituyéndolo.
            val isOffset = expense.type == "INCOME" ||
                expense.type == "REFUND" || expense.type == "REIMBURSEMENT"
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    (if (isOffset) "+" else "−") +
                        formatCents(expense.amountCents, expense.currency),
                    style = MaterialTheme.typography.titleMedium,
                    color = when {
                        isOffset -> IncomeGreen
                        expense.chargeState != null ->
                            MaterialTheme.colorScheme.onSurfaceVariant
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                )
                if (expense.currency != "EUR") {
                    Text(
                        eurEquivalentCents?.let { "≈ ${formatCents(it)}" }
                            ?: "sin tipo de cambio",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "Borrar")
            }
        }
    }
}
