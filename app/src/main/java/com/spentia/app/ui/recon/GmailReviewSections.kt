package com.spentia.app.ui.recon

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.MailPlanProposalEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * GMAIL-01d: the Gmail review block inside "Conciliaciones" — a
 * single LazyColumn item rendering every Gmail section plus its
 * dialogs. ZERO financial logic: every action awaits the ViewModel's
 * engine-backed result and the dialog ONLY closes when the engine
 * applied the decision — a rejection keeps the dialog open and the
 * review preserved.
 */

private fun fmtCents(cents: Long, currency: String): String =
    "%.2f %s".format(Locale("es", "ES"), cents / 100.0, currency)

private fun fmtTime(ts: Long): String =
    SimpleDateFormat("d MMM, HH:mm", Locale("es", "ES")).format(Date(ts))

private fun fmtDate(ts: Long): String =
    SimpleDateFormat("d MMM yyyy", Locale("es", "ES")).format(Date(ts))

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

private fun expenseLine(e: ExpenseEntity): String {
    val what = e.merchant?.takeIf { it.isNotBlank() } ?: "movimiento"
    return "$what — ${fmtCents(e.amountCents, e.currency)} — " +
        "${fmtTime(e.timestamp)} — ${pkgLabel(e.sourcePackage)}"
}

@Composable
fun GmailReviewBlock(
    viewModel: GmailReviewViewModel,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()

    // dialog state
    var confirmMaterialize by remember {
        mutableStateOf<GmailReviewViewModel.MailItemUi?>(null)
    }
    var attachPair by remember {
        mutableStateOf<GmailReviewViewModel.AttachSuggestionUi?>(null)
    }
    var attachPickerFor by remember { mutableStateOf<String?>(null) }
    var vetoPair by remember {
        mutableStateOf<GmailReviewViewModel.AttachSuggestionUi?>(null)
    }
    var anchorProposal by remember {
        mutableStateOf<GmailReviewViewModel.ProposalUi?>(null)
    }
    var samePaymentItem by remember {
        mutableStateOf<GmailReviewViewModel.NotifItemUi?>(null)
    }
    var distinctItem by remember {
        mutableStateOf<GmailReviewViewModel.NotifItemUi?>(null)
    }

    Column(modifier = modifier) {
        if (viewModel.loadError) {
            Text(
                "No se pudo cargar la revisión Gmail — vuelve a entrar o reintenta.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 12.dp)
            )
        }
        // ---------- correos Gmail API ----------
        SectionHeader("Correos PayPal — Gmail API")
        if (viewModel.mailItems.isEmpty()) {
            EmptyText("No hay correos pendientes de revisión")
        } else {
            viewModel.mailItems.forEach { m ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            AssistChip(
                                onClick = {},
                                label = { Text("Correo Gmail API") }
                            )
                            AssistChip(
                                onClick = {},
                                label = { Text(m.kindLabel) }
                            )
                        }
                        val snap = m.snapshot
                        Text(
                            (snap?.merchant ?: "PayPal") + " — " +
                                (snap?.amountCents?.let {
                                    fmtCents(it, snap.currency ?: "EUR")
                                } ?: "importe desconocido") +
                                (snap?.internalDate?.let { " — ${fmtDate(it)}" } ?: ""),
                            style = MaterialTheme.typography.bodyLarge
                        )
                        if (!m.chargeable) {
                            Text(
                                "No cargable: ${m.blockedReason}. " +
                                    "Se conserva como evidencia de revisión.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (m.chargeable) {
                                OutlinedButton(
                                    onClick = { confirmMaterialize = m },
                                    enabled = !viewModel.busy
                                ) { Text("Confirmar movimiento") }
                                if (viewModel.attachCandidatesFor(
                                        m.identity.messageKey
                                    ).isNotEmpty()
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            attachPickerFor = m.identity.messageKey
                                        },
                                        enabled = !viewModel.busy
                                    ) { Text("Anexar a…") }
                                }
                            }
                        }
                    }
                }
            }
        }

        // ---------- sugerencias de anexión ----------
        SectionHeader("Anexiones correo ↔ movimiento")
        if (viewModel.attachSuggestions.isEmpty()) {
            EmptyText("No hay anexiones sugeridas")
        } else {
            viewModel.attachSuggestions.forEach { s ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(
                            if (s.highConfidence) "Sugerencia de alta confianza — referencia común verificable"
                            else "Posible mismo pago — revísalo",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (s.highConfidence)
                                MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Correo: " + (s.snapshot?.merchant ?: "PayPal") +
                                " — " + (s.snapshot?.amountCents?.let {
                                    fmtCents(it, s.snapshot.currency ?: "EUR")
                                } ?: "?") +
                                (s.snapshot?.internalDate?.let { " — ${fmtDate(it)}" } ?: ""),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            "Movimiento: " + expenseLine(s.expense),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { attachPair = s },
                                enabled = !viewModel.busy
                            ) { Text("Comparar y anexar") }
                            OutlinedButton(
                                onClick = { vetoPair = s },
                                enabled = !viewModel.busy
                            ) { Text("Mantener separados") }
                        }
                    }
                }
            }
        }

        // ---------- propuestas de plan ----------
        SectionHeader("Planes PayPal propuestos")
        if (viewModel.proposals.isEmpty()) {
            EmptyText("No hay planes pendientes de revisión")
        } else {
            viewModel.proposals.forEach { p ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            AssistChip(onClick = {}, label = { Text("Correo Gmail API") })
                            AssistChip(
                                onClick = {},
                                label = {
                                    Text(
                                        if (p.proposal.status ==
                                            MailPlanProposalEntity.CONFIRMED
                                        ) "confirmado — pendiente de ancla"
                                        else "propuesta"
                                    )
                                }
                            )
                        }
                        val snap = p.snapshot
                        Text(
                            (snap?.merchant ?: "PayPal") + " — total " +
                                (p.proposal.totalCents?.let {
                                    fmtCents(it, snap?.currency ?: "EUR")
                                } ?: "desconocido") +
                                (p.proposal.installmentsNo?.let { " en $it cuotas" } ?: ""),
                            style = MaterialTheme.typography.bodyLarge
                        )
                        val rows = snap?.schedule.orEmpty()
                        if (rows.isNotEmpty()) {
                            Text(
                                rows.take(4).joinToString("\n") { r ->
                                    "Cuota ${r.number}: " +
                                        (r.cents?.let {
                                            fmtCents(it, snap?.currency ?: "EUR")
                                        } ?: "importe ?") +
                                        " — " + (r.date ?: "fecha ?")
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                        } else {
                            Text(
                                "Sin desglose fiable — nada se inventará.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (p.candidate != null) {
                            Text(
                                "Candidato detectado: " + expenseLine(p.candidate),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (p.proposal.status == MailPlanProposalEntity.PROPOSAL) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            viewModel.confirmPlan(p.proposal.messageKey)
                                        }
                                    },
                                    enabled = !viewModel.busy
                                ) { Text("Confirmar plan") }
                            } else {
                                OutlinedButton(
                                    onClick = {
                                        anchorProposal = p
                                        viewModel.openAnchorPicker(p)
                                    },
                                    enabled = !viewModel.busy
                                ) { Text("Anclar a un cargo…") }
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        viewModel.rejectPlan(p.proposal.messageKey)
                                    }
                                },
                                enabled = !viewModel.busy
                            ) { Text("Rechazar") }
                        }
                    }
                }
            }
        }

        // ---------- notificaciones de transición ----------
        SectionHeader("Notificaciones Gmail por revisar")
        if (viewModel.notifItems.isEmpty()) {
            EmptyText("No hay notificaciones pendientes")
        } else {
            viewModel.notifItems.forEach { n ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            AssistChip(
                                onClick = {},
                                label = { Text("Notificación Android") }
                            )
                            n.item.messageClass?.let {
                                AssistChip(onClick = {}, label = { Text(it) })
                            }
                        }
                        Text(
                            (n.item.merchant ?: "PayPal") + " — " +
                                (n.item.amountCents?.let {
                                    fmtCents(it, n.item.currency ?: "EUR")
                                } ?: "importe desconocido") +
                                " — ${fmtTime(n.item.postTime)}",
                            style = MaterialTheme.typography.bodyLarge
                        )
                        if (n.item.overlapCount > 0) {
                            Text(
                                "${n.item.overlapCount} movimiento(s) solapado(s) en ventana",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (!n.chargeable) {
                            Text(
                                "No registrable como pago: ${n.blockedReason}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    samePaymentItem = n
                                    viewModel.openSamePaymentPicker(n.item)
                                },
                                enabled = !viewModel.busy
                            ) { Text("Es este movimiento…") }
                            if (n.chargeable) {
                                OutlinedButton(
                                    onClick = { distinctItem = n },
                                    enabled = !viewModel.busy
                                ) { Text("Es un pago distinto") }
                            }
                        }
                    }
                }
            }
        }
    }

    // ================= dialogs =================

    confirmMaterialize?.let { m ->
        val snap = m.snapshot
        AlertDialog(
            onDismissRequest = { confirmMaterialize = null },
            title = { Text("Confirmar movimiento propio") },
            text = {
                Text(
                    "Se creará UN movimiento desde la evidencia del correo " +
                        "(${snap?.merchant ?: "PayPal"}, " +
                        (snap?.amountCents?.let {
                            fmtCents(it, snap.currency ?: "EUR")
                        } ?: "?") + "), clasificado como ${m.kindLabel}. " +
                        "Es idempotente: reintentar nunca duplica."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            if (viewModel.materializeMail(m.identity.messageKey)) {
                                confirmMaterialize = null
                            }
                        }
                    },
                    enabled = !viewModel.busy
                ) { Text("Confirmar") }
            },
            dismissButton = {
                TextButton(onClick = { confirmMaterialize = null }) { Text("Cancelar") }
            }
        )
    }

    attachPickerFor?.let { key ->
        val candidates = viewModel.attachCandidatesFor(key)
        AlertDialog(
            onDismissRequest = { attachPickerFor = null },
            title = { Text("¿A qué movimiento pertenece el correo?") },
            text = {
                Column {
                    Text(
                        "Candidatos en la ventana temporal del correo. " +
                            "Compara antes de decidir — tu confirmación " +
                            "explícita es la evidencia."
                    )
                    LazyColumn(Modifier.heightIn(max = 280.dp).padding(top = 6.dp)) {
                        items(candidates, key = { it.expense.id }) { c ->
                            TextButton(
                                onClick = {
                                    attachPickerFor = null
                                    attachPair = c
                                },
                                enabled = !viewModel.busy
                            ) {
                                Text(
                                    (if (c.highConfidence) "● " else "○ ") +
                                        expenseLine(c.expense)
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { attachPickerFor = null }) { Text("Cancelar") }
            },
            dismissButton = {}
        )
    }

    attachPair?.let { s ->
        AlertDialog(
            onDismissRequest = { attachPair = null },
            title = { Text("¿Mismo pago?") },
            text = {
                Column {
                    Text(
                        "CORREO (Gmail API): " +
                            (s.snapshot?.merchant ?: "PayPal") + " — " +
                            (s.snapshot?.amountCents?.let {
                                fmtCents(it, s.snapshot.currency ?: "EUR")
                            } ?: "?") +
                            (s.snapshot?.internalDate?.let { " — ${fmtDate(it)}" } ?: "")
                    )
                    Text(
                        "MOVIMIENTO: " + expenseLine(s.expense),
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    Text(
                        if (s.hasReference)
                            "Comparten una referencia verificable literal."
                        else
                            "Sin referencia común — tu confirmación es la evidencia.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            if (viewModel.attachMail(s.messageKey, s.expense.id)) {
                                attachPair = null
                            }
                        }
                    },
                    enabled = !viewModel.busy
                ) { Text("Anexar") }
            },
            dismissButton = {
                TextButton(onClick = { attachPair = null }) { Text("Cancelar") }
            }
        )
    }

    vetoPair?.let { s ->
        AlertDialog(
            onDismissRequest = { vetoPair = null },
            title = { Text("Mantener separados") },
            text = {
                Text(
                    "Se registrará que el correo y «" +
                        (s.expense.merchant ?: "movimiento") +
                        "» son pagos distintos. El veto es por pareja: " +
                        "el correo podrá anexarse a OTRO movimiento después."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            if (viewModel.separateMail(s.messageKey, s.expense.id)) {
                                vetoPair = null
                            }
                        }
                    },
                    enabled = !viewModel.busy
                ) { Text("Son distintos") }
            },
            dismissButton = {
                TextButton(onClick = { vetoPair = null }) { Text("Cancelar") }
            }
        )
    }

    anchorProposal?.let { p ->
        // DEFECT-01: loading state is owned by the ViewModel — the
        // dialog only renders it. No composition lifecycle event can
        // lose a completed load or its result ever again.
        val loadState = viewModel.anchorPickerState
        var picked by remember { mutableStateOf<ExpenseEntity?>(null) }
        AlertDialog(
            onDismissRequest = {
                anchorProposal = null
                viewModel.closeAnchorPicker()
            },
            title = { Text("Anclar plan a un cargo real") },
            text = {
                Column {
                    if (picked == null) {
                        when (val st = loadState) {
                            is GmailReviewViewModel.PickerLoadState.Ready -> {
                                val list = st.candidates
                                if (list.isEmpty()) {
                                    Text(
                                        "No hay cargos en la ventana del plan. " +
                                            "Sin cargo real no hay anclaje."
                                    )
                                } else {
                                    Text("Elige el cargo real de la primera cuota:")
                                    LazyColumn(Modifier.heightIn(max = 280.dp).padding(top = 6.dp)) {
                                        items(list, key = { it.expense.id }) { c ->
                                            TextButton(
                                                onClick = { picked = c.expense },
                                                enabled = !viewModel.busy
                                            ) {
                                                Text(
                                                    (if (c.closeMatch) "● " else "○ ") +
                                                        expenseLine(c.expense)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            is GmailReviewViewModel.PickerLoadState.LoadError -> {
                                Text("No se pudieron cargar los candidatos.")
                                TextButton(
                                    onClick = { viewModel.openAnchorPicker(p) }
                                ) { Text("Reintentar") }
                            }
                            else -> Text("Buscando candidatos…")
                        }
                    } else {
                        Text(
                            "Se anclará el plan a:\n" + expenseLine(picked!!) +
                                "\n\nEl motor solo creará las cuotas con importe " +
                                "y fecha reales del desglose — nada se inventa."
                        )
                    }
                }
            },
            confirmButton = {
                if (picked != null) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                if (viewModel.anchorPlan(
                                        p.proposal.messageKey, picked!!.id
                                    )
                                ) {
                                    anchorProposal = null
                                    viewModel.closeAnchorPicker()
                                }
                            }
                        },
                        enabled = !viewModel.busy
                    ) { Text("Anclar") }
                } else {
                    TextButton(onClick = {}, enabled = false) { Text("Anclar") }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (picked != null) {
                        picked = null
                    } else {
                        anchorProposal = null
                        viewModel.closeAnchorPicker()
                    }
                }) { Text(if (picked != null) "Atrás" else "Cancelar") }
            }
        )
    }

    samePaymentItem?.let { n ->
        // DEFECT-01: same ViewModel-owned loading architecture as the
        // anchor picker — the shared composition-owned pattern carried
        // the same risk here.
        val loadState = viewModel.samePaymentPickerState
        var picked by remember { mutableStateOf<ExpenseEntity?>(null) }
        AlertDialog(
            onDismissRequest = {
                samePaymentItem = null
                viewModel.closeSamePaymentPicker()
            },
            title = { Text("¿A qué movimiento pertenece?") },
            text = {
                Column {
                    if (picked == null) {
                        when (val st = loadState) {
                            is GmailReviewViewModel.PickerLoadState.Ready -> {
                                val list = st.candidates
                                if (list.isEmpty()) {
                                    Text(
                                        "No hay movimientos en la ventana temporal. " +
                                            "Si es un pago no registrado, usa " +
                                            "«Es un pago distinto»."
                                    )
                                } else {
                                    Text("La notificación quedará vinculada — nunca crea un duplicado:")
                                    LazyColumn(Modifier.heightIn(max = 280.dp).padding(top = 6.dp)) {
                                        items(list, key = { it.expense.id }) { c ->
                                            TextButton(
                                                onClick = { picked = c.expense },
                                                enabled = !viewModel.busy
                                            ) {
                                                Text(
                                                    (if (c.closeMatch) "● " else "○ ") +
                                                        expenseLine(c.expense)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            is GmailReviewViewModel.PickerLoadState.LoadError -> {
                                Text("No se pudieron cargar los movimientos.")
                                TextButton(
                                    onClick = { viewModel.openSamePaymentPicker(n.item) }
                                ) { Text("Reintentar") }
                            }
                            else -> Text("Buscando movimientos…")
                        }
                    } else {
                        Text(
                            "COMPARA:\nNotificación: " +
                                (n.item.merchant ?: "PayPal") + " — " +
                                (n.item.amountCents?.let {
                                    fmtCents(it, n.item.currency ?: "EUR")
                                } ?: "?") + " — ${fmtTime(n.item.postTime)}" +
                                "\nMovimiento: " + expenseLine(picked!!)
                        )
                    }
                }
            },
            confirmButton = {
                if (picked != null) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                if (viewModel.confirmSamePayment(n.item.id, picked!!.id)) {
                                    samePaymentItem = null
                                    viewModel.closeSamePaymentPicker()
                                }
                            }
                        },
                        enabled = !viewModel.busy
                    ) { Text("Vincular") }
                } else {
                    TextButton(onClick = {}, enabled = false) { Text("Vincular") }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (picked != null) {
                        picked = null
                    } else {
                        samePaymentItem = null
                        viewModel.closeSamePaymentPicker()
                    }
                }) { Text(if (picked != null) "Atrás" else "Cancelar") }
            }
        )
    }

    distinctItem?.let { n ->
        AlertDialog(
            onDismissRequest = { distinctItem = null },
            title = { Text("Registrar pago distinto") },
            text = {
                Text(
                    "Se creará UN movimiento desde la evidencia de la " +
                        "notificación (${n.item.merchant ?: "PayPal"}, " +
                        (n.item.amountCents?.let {
                            fmtCents(it, n.item.currency ?: "EUR")
                        } ?: "?") + "). Es idempotente: reintentar nunca duplica."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            if (viewModel.confirmDistinctPayment(n.item.id)) {
                                distinctItem = null
                            }
                        }
                    },
                    enabled = !viewModel.busy
                ) { Text("Registrar") }
            },
            dismissButton = {
                TextButton(onClick = { distinctItem = null }) { Text("Cancelar") }
            }
        )
    }
}
