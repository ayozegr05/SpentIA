package com.spentia.app.ui.recon

import android.widget.Toast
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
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
import com.spentia.app.data.local.entity.ExpenseEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * DEDUP-04c: "Conciliaciones" — the four review sections over the
 * audited engines. No financial logic lives here: each action calls
 * the ViewModel, which delegates to DedupMerge / DedupReview /
 * ReconUndo and reports its typed result.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReconScreen(
    onBack: () -> Unit,
    viewModel: ReconViewModel = hiltViewModel(),
    gmailViewModel: GmailReviewViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { viewModel.refresh(); gmailViewModel.refresh() }
    // Keyed on the notice id: consecutive identical texts still
    // deliver — an equal string would never restart the effect and
    // the queue would stall on its head.
    LaunchedEffect(viewModel.messageId) {
        viewModel.message?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            viewModel.consumeMessage()
        }
    }
    LaunchedEffect(gmailViewModel.messageId) {
        gmailViewModel.message?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            gmailViewModel.consumeMessage()
        }
    }

    var compare by remember { mutableStateOf<ReconViewModel.SuggestionUi?>(null) }
    var undoLink by remember { mutableStateOf<ReconViewModel.UnionUi?>(null) }
    var reconAction by remember {
        mutableStateOf<Pair<ReconViewModel.ReconLinkUi, Boolean>?>(null)
    }
    var revokeDedup by remember {
        mutableStateOf<ReconViewModel.DedupVetoUi?>(null)
    }
    var revokeRecon by remember {
        mutableStateOf<ReconViewModel.ReconVetoUi?>(null)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Conciliaciones") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Volver"
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)
        ) {
            if (viewModel.loading || viewModel.busy ||
                gmailViewModel.loading || gmailViewModel.busy
            ) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            LazyColumn(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "gmail-review") {
                    GmailReviewBlock(gmailViewModel)
                }

                item { SectionHeader("Sugerencias") }
                if (viewModel.suggestions.isEmpty()) {
                    item { EmptyText("No hay posibles duplicados pendientes") }
                } else {
                    items(viewModel.suggestions, key = {
                        "${it.suggestion.canonicalId}-${it.suggestion.absorbedId}"
                    }) { s ->
                        SuggestionCard(s, enabled = !viewModel.busy) {
                            compare = s
                        }
                    }
                }

                item { SectionHeader("Unidos") }
                if (viewModel.unions.isEmpty()) {
                    item { EmptyText("No hay uniones manuales activas") }
                } else {
                    items(viewModel.unions, key = { it.link.id }) { u ->
                        UnionCard(u, enabled = !viewModel.busy) { undoLink = u }
                    }
                }

                item { SectionHeader("Enlazados CSV") }
                if (viewModel.reconLinks.isEmpty()) {
                    item { EmptyText("No hay reconciliaciones con el extracto") }
                } else {
                    items(viewModel.reconLinks, key = { it.link.id }) { r ->
                        ReconLinkCard(r,
                            enabled = !viewModel.busy,
                            onSeparate = { reconAction = r to false },
                            onMaterialize = { reconAction = r to true })
                    }
                }

                item { SectionHeader("Mantener separados") }
                if (viewModel.dedupVetoes.isEmpty() &&
                    viewModel.reconVetoes.isEmpty()
                ) {
                    item { EmptyText("No hay decisiones de mantener separados") }
                } else {
                    items(viewModel.dedupVetoes, key = { "d${it.veto.id}" }) { v ->
                        VetoRow(
                            "${v.labelA} ↔ ${v.labelB}",
                            "Pareja de movimientos",
                            enabled = !viewModel.busy
                        ) { revokeDedup = v }
                    }
                    items(viewModel.reconVetoes, key = { "r${it.veto.id}" }) { v ->
                        VetoRow(
                            v.expense?.merchant ?: "movimiento #${v.veto.expenseId}",
                            "Extracto ${v.veto.transactionId}",
                            enabled = !viewModel.busy
                        ) { revokeRecon = v }
                    }
                }
            }
        }
    }

    compare?.let { s ->
        CompareDialog(
            s = s,
            actionsEnabled = !viewModel.busy,
            onDismiss = { compare = null },
            onMerge = { alias ->
                if (viewModel.confirmMerge(s, alias)) compare = null
            },
            onKeepSeparate = {
                if (viewModel.keepSeparate(s)) compare = null
            }
        )
    }

    undoLink?.let { u ->
        AlertDialog(
            onDismissRequest = { undoLink = null },
            title = { Text("Deshacer unión") },
            text = {
                Text(
                    "Se restaurará «${u.absorbed?.merchant ?: "movimiento"}» " +
                        "como movimiento propio y se revertirán las " +
                        "contribuciones de esta unión (campos y " +
                        "procedencias). Tus ediciones posteriores se " +
                        "conservan. Además quedará registrado que son " +
                        "gastos distintos."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (viewModel.unmerge(u.link.id)) undoLink = null
                    },
                    enabled = !viewModel.busy
                ) { Text("Deshacer") }
            },
            dismissButton = {
                TextButton(onClick = { undoLink = null }) { Text("Cancelar") }
            }
        )
    }

    reconAction?.let { (r, materialize) ->
        AlertDialog(
            onDismissRequest = { reconAction = null },
            title = {
                Text(if (materialize) "Materializar el otro lado"
                else "Separar del extracto")
            },
            text = {
                Text(
                    if (materialize)
                        "Se deshará el enlace y el otro lado se recreará " +
                            "como movimiento propio a partir de los datos " +
                            "guardados. Quedará registrado como pareja " +
                            "distinta."
                    else
                        "Se deshará el enlace con la fila " +
                            "${r.link.transactionId} del extracto y se " +
                            "revertirán sus contribuciones. Quedará " +
                            "registrado como pareja distinta."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val accepted = if (materialize)
                            viewModel.materializeRecon(r.link.id)
                        else viewModel.separateRecon(r.link.id)
                        if (accepted) reconAction = null
                    },
                    enabled = !viewModel.busy
                ) { Text(if (materialize) "Materializar" else "Separar") }
            },
            dismissButton = {
                TextButton(onClick = { reconAction = null }) { Text("Cancelar") }
            }
        )
    }

    revokeDedup?.let { v ->
        RevokeDialog(
            "Revocar «mantener separados»",
            "La pareja ${v.labelA} ↔ ${v.labelB} volverá a poder " +
                "sugerirse como duplicado.",
            confirmEnabled = !viewModel.busy,
            onConfirm = {
                if (viewModel.revokeDedupVeto(v.veto.id)) revokeDedup = null
            },
            onDismiss = { revokeDedup = null }
        )
    }

    revokeRecon?.let { v ->
        RevokeDialog(
            "Revocar «mantener separados»",
            "La fila ${v.veto.transactionId} del extracto volverá a " +
                "poder enlazarse con este movimiento.",
            confirmEnabled = !viewModel.busy,
            onConfirm = {
                if (viewModel.revokeReconVeto(v.veto.id)) revokeRecon = null
            },
            onDismiss = { revokeRecon = null }
        )
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 12.dp)
    )
}

@Composable
private fun EmptyText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

private fun fmtCents(cents: Long, currency: String): String =
    "%.2f %s".format(Locale("es", "ES"), cents / 100.0, currency)

private fun fmtTime(ts: Long): String =
    SimpleDateFormat("d MMM, HH:mm", Locale("es", "ES")).format(Date(ts))

/** Display names keyed by the issuer slug the engine already maps
 *  from known bank packages — a new bank added to
 *  `issuerOfPackage` without an entry here falls back to the full
 *  package name, which stays identifiable. */
private val BANK_DISPLAY_NAMES = mapOf(
    "traderepublic" to "Trade Republic",
    "revolut" to "Revolut",
    "n26" to "N26",
    "openbank" to "Openbank",
    "caixa" to "CaixaBank",
    "bbva" to "BBVA",
    "santander" to "Santander",
    "ing" to "ING",
    "wise" to "Wise",
    "vivid" to "Vivid",
    "bnext" to "Bnext"
)

/** Readable source name. Known sources get their name; an unknown
 *  package shows its full id — never a generic last segment like
 *  "app" or "mobile". */
internal fun pkgLabel(pkg: String): String = when (pkg) {
    com.spentia.app.core.PaymentCapture.WALLET_PKG -> "Wallet"
    com.spentia.app.core.PaymentCapture.PAYPAL_PKG -> "PayPal"
    com.spentia.app.core.PaymentCapture.GMAIL_PKG -> "Gmail"
    com.spentia.app.core.TrCsvImport.SOURCE_PACKAGE ->
        "Extracto Trade Republic"
    else -> BANK_DISPLAY_NAMES[
        com.spentia.app.core.PaymentCapture.issuerOfPackage(pkg)
    ] ?: pkg
}

/** Side label derived from the movement's OWN source — never from
 *  its position (canonical vs absorbed). */
internal fun sideLabel(pkg: String): String =
    when (com.spentia.app.core.PaymentCapture.roleOf(pkg)) {
        com.spentia.app.core.PaymentCapture.Role.BANK -> "Banco"
        com.spentia.app.core.PaymentCapture.Role.WALLET -> "Tarjeta"
        com.spentia.app.core.PaymentCapture.Role.PAYPAL -> "PayPal"
        com.spentia.app.core.PaymentCapture.Role.GMAIL -> "Gmail"
    }

@Composable
private fun SuggestionCard(
    s: ReconViewModel.SuggestionUi,
    enabled: Boolean = true,
    onCompare: () -> Unit
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), Arrangement.spacedBy(4.dp)) {
            Text(
                "${s.canonical.merchant ?: "?"} ↔ " +
                    "${s.absorbed.merchant ?: "?"}",
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                "${fmtCents(s.suggestion.amountCents, s.suggestion.currency)} · " +
                    "${fmtTime(s.canonical.timestamp)} ↔ " +
                    fmtTime(s.absorbed.timestamp),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "${pkgLabel(s.suggestion.canonicalPackage)} · " +
                    "${sideLabel(s.canonical.sourcePackage)} ⇄ " +
                    "${pkgLabel(s.suggestion.absorbedPackage)} · " +
                    sideLabel(s.absorbed.sourcePackage) +
                    if (s.suggestion.aliasBacked) " · alias confirmado" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(Modifier.align(Alignment.End)) {
                OutlinedButton(onClick = onCompare, enabled = enabled) {
                    Text("Comparar")
                }
            }
        }
    }
}

@Composable
private fun UnionCard(
    u: ReconViewModel.UnionUi,
    enabled: Boolean = true,
    onUndo: () -> Unit
) {
    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
                Text(
                    "⇄ ${u.canonical?.merchant ?: "?"} / " +
                        "${u.absorbed?.merchant ?: "?"}",
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    "unido ${fmtTime(u.link.linkedAt)} · " +
                        "${pkgLabel(u.canonical?.sourcePackage ?: "")} / " +
                        pkgLabel(u.absorbed?.sourcePackage ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedButton(onClick = onUndo, enabled = enabled) {
                Text("Deshacer")
            }
        }
    }
}

@Composable
private fun ReconLinkCard(
    r: ReconViewModel.ReconLinkUi,
    enabled: Boolean = true,
    onSeparate: () -> Unit,
    onMaterialize: () -> Unit
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), Arrangement.spacedBy(4.dp)) {
            Text(
                r.expense?.merchant ?: "movimiento #${r.link.expenseId}",
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                "extracto ${r.link.transactionId} · " +
                    if (r.link.linkKind ==
                        com.spentia.app.core.TrCsvImport.LINK_KIND_IMPORT
                    ) "CSV posterior" else "notificación posterior",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onSeparate, enabled = enabled) {
                    Text("Separar")
                }
                OutlinedButton(onClick = onMaterialize, enabled = enabled) {
                    Text("Materializar")
                }
            }
        }
    }
}

@Composable
private fun VetoRow(
    title: String,
    subtitle: String,
    enabled: Boolean = true,
    onRevoke: () -> Unit
) {
    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = onRevoke, enabled = enabled) {
                Text("Revocar")
            }
        }
    }
}

@Composable
private fun ExpenseColumn(
    title: String,
    e: ExpenseEntity,
    modifier: Modifier = Modifier
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Text(e.merchant ?: "(sin comercio)",
            style = MaterialTheme.typography.bodyMedium)
        Text(fmtCents(e.amountCents, e.currency),
            style = MaterialTheme.typography.bodyMedium)
        Text("${fmtTime(e.timestamp)} · ${pkgLabel(e.sourcePackage)}",
            style = MaterialTheme.typography.bodySmall)
        e.issuerEvidence?.let {
            Text("emisor: $it", style = MaterialTheme.typography.bodySmall)
        }
        e.rawText?.takeIf { it.isNotBlank() }?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 4
            )
        }
    }
}

/** «Comparar»: ambos movimientos completos lado a lado y las tres
 *  decisiones — unir (con alias opcional), mantener separados o
 *  decidir después. */
@Composable
private fun CompareDialog(
    s: ReconViewModel.SuggestionUi,
    actionsEnabled: Boolean = true,
    onDismiss: () -> Unit,
    onMerge: (rememberAlias: Boolean) -> Unit,
    onKeepSeparate: () -> Unit
) {
    var rememberAlias by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("¿Es la misma operación?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ExpenseColumn(
                        sideLabel(s.canonical.sourcePackage),
                        s.canonical, Modifier.weight(1f)
                    )
                    ExpenseColumn(
                        sideLabel(s.absorbed.sourcePackage),
                        s.absorbed, Modifier.weight(1f)
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = rememberAlias,
                        onCheckedChange = { rememberAlias = it }
                    )
                    Text(
                        "Recordar esta correspondencia comercial",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(
                    onClick = { onMerge(rememberAlias) },
                    enabled = actionsEnabled
                ) {
                    Text("Es la misma operación")
                }
                TextButton(
                    onClick = onKeepSeparate,
                    enabled = actionsEnabled
                ) {
                    Text("Son gastos distintos")
                }
                TextButton(onClick = onDismiss) { Text("Decidir después") }
            }
        }
    )
}

@Composable
private fun RevokeDialog(
    title: String,
    body: String,
    confirmEnabled: Boolean = true,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = confirmEnabled) {
                Text("Revocar")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    )
}
