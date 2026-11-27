package com.spentia.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.spentia.app.data.repository.SettingsRepository

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AjustesScreen(
    onBack: () -> Unit,
    viewModel: AjustesViewModel = viewModel(factory = AjustesViewModel.Factory)
) {
    val packages by viewModel.packages.collectAsState()
    var customPackage by remember { mutableStateOf("") }

    val known = SettingsRepository.KNOWN_PAYMENT_APPS
    val knownIds = known.map { it.first }.toSet()
    val custom = packages.filter { it !in knownIds }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Ajustes") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Atrás")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                Text(
                    "Apps de pago escuchadas",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    "SpentIA solo procesa notificaciones de las apps que actives aquí.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            items(known) { (packageName, label) ->
                PackageRow(
                    label = label,
                    packageName = packageName,
                    enabled = packageName in packages,
                    onToggle = { viewModel.toggle(packageName, it) }
                )
            }

            if (custom.isNotEmpty()) {
                item {
                    Text("Personalizadas", style = MaterialTheme.typography.titleMedium)
                }
                items(custom.toList()) { packageName ->
                    PackageRow(
                        label = packageName,
                        packageName = packageName,
                        enabled = true,
                        onToggle = { viewModel.toggle(packageName, it) }
                    )
                }
            }

            item {
                Text("Añadir otra app", style = MaterialTheme.typography.titleMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = customPackage,
                        onValueChange = { customPackage = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("Package name (ej. com.mibanco.app)") },
                        singleLine = true
                    )
                    IconButton(
                        onClick = {
                            viewModel.addCustom(customPackage)
                            customPackage = ""
                        },
                        enabled = customPackage.isNotBlank()
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Añadir")
                    }
                }
            }
        }
    }
}

@Composable
private fun PackageRow(
    label: String,
    packageName: String,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleSmall)
                Text(
                    packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = enabled, onCheckedChange = onToggle)
        }
    }
}
