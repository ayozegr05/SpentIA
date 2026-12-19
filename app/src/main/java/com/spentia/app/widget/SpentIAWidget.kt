package com.spentia.app.widget

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalContext
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.spentia.app.MainActivity
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.local.entity.isSpendOffset
import com.spentia.app.data.money.convertedNet
import com.spentia.app.data.money.fxKeys
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.FxRateRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import com.spentia.app.ui.dashboard.MonthStats
import com.spentia.app.ui.util.formatCents

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WidgetDeps {
    fun expenseRepository(): ExpenseRepository
    fun categoryRepository(): CategoryRepository
    fun fxRateRepository(): FxRateRepository
}

class SpentIAWidget : GlanceAppWidget() {

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val deps = EntryPointAccessors.fromApplication(
            context,
            WidgetDeps::class.java
        )
        val month = deps.expenseRepository().getCurrentMonth()
        val categories = deps.categoryRepository().getAll().associateBy { it.id }

        // FX-01: el widget muestra el neto EUR convertido (≈ cuando
        // lleva equivalente BCE); los movimientos sin tipo no se
        // inventan — quedan fuera del total.
        val rates = deps.fxRateRepository()
            .ratesFor(month.fxKeys().map { it.first }.toSet())
        val totals = month.convertedNet(rates)
        val total = totals.knownCents
        val estimated = totals.hasConverted || !totals.complete
        val count = month.count {
            it.countsInTotals() || it.type == "REFUND" || it.type == "REIMBURSEMENT"
        }
        val topCategories = month
            .filter { it.countsInTotals() || it.isSpendOffset() }
            .groupBy { it.categoryId }
            .map { (catId, list) ->
                Triple(catId, list.convertedNet(rates).knownCents, list.size)
            }
            .sortedByDescending { it.second }
            .take(3)

        provideContent {
            GlanceTheme {
                WidgetContent(
                    monthLabel = MonthStats.label(0),
                    totalCents = total,
                    estimated = estimated,
                    count = count,
                    topCategories = topCategories.map { (catId, cents, _) ->
                        (categories[catId]?.name ?: "Sin categoría") to cents
                    }
                )
            }
        }
    }

    companion object {
        /** Relee la BD y repinta todos los widgets colocados en la home. */
        suspend fun updateAll(context: Context) {
            val ids = GlanceAppWidgetManager(context)
                .getGlanceIds(SpentIAWidget::class.java)
            val widget = SpentIAWidget()
            ids.forEach { widget.update(context, it) }
        }
    }
}

@Composable
private fun WidgetContent(
    monthLabel: String,
    totalCents: Long,
    count: Int,
    estimated: Boolean = false,
    topCategories: List<Pair<String, Long>>
) {
    val context = LocalContext.current
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(GlanceTheme.colors.widgetBackground)
            .clickable(actionStartActivity(Intent(context, MainActivity::class.java)))
            .padding(14.dp),
        verticalAlignment = Alignment.Top,
        horizontalAlignment = Alignment.Start
    ) {
        Text(
            "SpentIA · $monthLabel",
            style = TextStyle(
                fontSize = 12.sp,
                color = GlanceTheme.colors.onSurfaceVariant
            )
        )
        Spacer(GlanceModifier.height(4.dp))
        Text(
            (if (estimated) "≈ " else "") + formatCents(totalCents),
            style = TextStyle(
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                color = GlanceTheme.colors.primary
            )
        )
        Text(
            "$count movimientos",
            style = TextStyle(
                fontSize = 12.sp,
                color = GlanceTheme.colors.onSurface
            )
        )
        if (topCategories.isNotEmpty()) {
            Spacer(GlanceModifier.height(8.dp))
            topCategories.forEach { (name, cents) ->
                Row(
                    modifier = GlanceModifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.Start
                ) {
                    Text(
                        name,
                        modifier = GlanceModifier.defaultWeight(),
                        maxLines = 1,
                        style = TextStyle(
                            fontSize = 12.sp,
                            color = GlanceTheme.colors.onSurface
                        )
                    )
                    Text(
                        formatCents(cents),
                        maxLines = 1,
                        style = TextStyle(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = GlanceTheme.colors.onSurfaceVariant
                        )
                    )
                }
            }
        }
    }
}

class SpentIAWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = SpentIAWidget()
}
