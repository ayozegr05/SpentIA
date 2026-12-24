package com.spentia.app.ui.dashboard

import com.spentia.app.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Receipt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.repository.SettingsRepository


/**
 * Nombre legible del origen: el banco que lo financia, más el método
 * entre paréntesis cuando difiere — "Trade Republic (PayPal)".
 */
internal data class SourceOption(
    val value: String,
    val label: String,
    val icon: ImageVector,
    val iconRes: Int = 0
)


internal val PAY_METHOD_OPTIONS = listOf(
    SourceOption(
        "tarjeta", "Tarjeta", Icons.Default.CreditCard,
        iconRes = R.drawable.ic_trade_republic
    ),
    SourceOption(
        "bizum", "Bizum", Icons.Default.PhoneAndroid,
        iconRes = R.drawable.ic_bizum
    ),
    SourceOption(
        "efectivo", "Efectivo", Icons.Default.Payments,
        iconRes = R.drawable.ic_efectivo
    ),
    SourceOption(
        "paypal", "PayPal", Icons.Default.CreditCard,
        iconRes = R.drawable.ic_paypal
    )
)


internal val TICKET_SOURCE_OPTIONS = listOf(
    SourceOption("ticket-scan", "Ticket", Icons.Default.Receipt)
) + PAY_METHOD_OPTIONS


@Composable
internal fun SourceCardRow(
    options: List<SourceOption>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { opt ->
            val isSelected = selected == opt.value
            Surface(
                onClick = { onSelect(opt.value) },
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(
                    width = if (isSelected) 2.dp else 1.dp,
                    color = if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outlineVariant
                ),
                color = if (isSelected)
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                else
                    Color.Transparent,
                modifier = Modifier.weight(1f)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp)
                ) {
                    if (opt.iconRes != 0) {
                        Icon(
                            painterResource(opt.iconRes),
                            contentDescription = null,
                            tint = Color.Unspecified,
                            modifier = Modifier.size(30.dp)
                        )
                    } else {
                        Icon(
                            opt.icon,
                            contentDescription = null,
                            tint = if (isSelected)
                                MaterialTheme.colorScheme.primary
                            else
                                MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        opt.label,
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        color = if (isSelected)
                            MaterialTheme.colorScheme.primary
                        else
                            MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}


internal fun sourceLabel(expense: ExpenseEntity): String? {
    val base = when (expense.sourcePackage) {
        "ticket-scan" ->
            if (expense.merchant.equals("Ticket escaneado", ignoreCase = true)) null
            else "Ticket"
        "manual" -> "Manual"
        com.spentia.app.core.TrCsvImport.SOURCE_PACKAGE -> "Trade Republic (CSV)"
        "tarjeta" -> "Tarjeta"
        "bizum" -> "Bizum"
        "efectivo" -> "Efectivo"
        "paypal" -> "PayPal"
        else -> SettingsRepository.KNOWN_PAYMENT_APPS
            .firstOrNull { it.first == expense.sourcePackage }?.second
    }
    val method = expense.payMethod
    return when {
        method == null || base.equals(method, ignoreCase = true) -> base ?: method
        else -> base?.let { "$it ($method)" } ?: method
    }
}
