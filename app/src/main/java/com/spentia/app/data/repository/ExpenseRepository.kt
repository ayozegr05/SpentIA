package com.spentia.app.data.repository

import androidx.room.withTransaction
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.dao.ExpenseDao
import com.spentia.app.data.local.entity.ExpenseEntity
import kotlinx.coroutines.flow.Flow
import java.util.Calendar

import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ExpenseRepository @Inject constructor(
    private val dao: ExpenseDao,
    private val database: SpentIADatabase
) {

    fun observeAll(): Flow<List<ExpenseEntity>> = dao.observeAll()

    fun observeBetween(from: Long, to: Long): Flow<List<ExpenseEntity>> =
        dao.observeBetween(from, to)

    fun observeCurrentMonth(): Flow<List<ExpenseEntity>> {
        val (from, to) = currentMonthRange()
        return dao.observeBetween(from, to)
    }

    fun observeCurrentMonthTotalCents(): Flow<Long> {
        val (from, to) = currentMonthRange()
        return dao.observeTotalCentsBetween(from, to)
    }

    fun observeCurrentMonthCount(): Flow<Int> {
        val (from, to) = currentMonthRange()
        return dao.observeCountBetween(from, to)
    }

    suspend fun getCurrentMonth(): List<ExpenseEntity> {
        val (from, to) = currentMonthRange()
        return dao.getBetween(from, to)
    }

    suspend fun getAll(): List<ExpenseEntity> = dao.getAll()

    suspend fun add(expense: ExpenseEntity): Long =
        dao.insert(
            expense.copy(
                merchant = expense.merchant?.trim()?.ifBlank { null },
                // FX-01: la fecha de referencia se congela una vez al
                // escribir — una restauración en otra zona jamás la
                // recalcula (ya viene persistida).
                fxDate = expense.fxDate
                    ?: com.spentia.app.data.money.FxDates.fxDateOf(expense.timestamp)
            )
        )

    /**
     * Ruta de edición manual. Si cambia un campo que determina la
     * identidad de una retención (importe, moneda, comercio o fuente)
     * la fila queda marcada [ExpenseEntity.userEdited] y sale de la
     * asociación automática de ajustes/liberaciones (DEDUP-01b).
     * Categoría, nota y viaje no invalidan.
     */
    suspend fun update(expense: ExpenseEntity, original: ExpenseEntity? = null) {
        // Lectura+escritura atómicas: una liquidación/liberación que se
        // produce entre getById y update no puede ser revertida por el
        // guardado de un formulario obsoleto (auditoría ronda 3).
        database.withTransaction {
            val stored = dao.getById(expense.id)
            // Formulario obsoleto (FX-01 audit r1): el diálogo abre una
            // copia; si el ciclo de vida movió la fila mientras tanto
            // (ajuste 150->38.03, liberación) solo se aplican los campos
            // que el usuario cambió DE VERDAD respecto a su snapshot.
            // Un campo igual al snapshot conserva el valor actual de BD
            // — el formulario obsoleto jamás restaura el importe viejo.
            var effective = if (original != null && stored != null) {
                expense.copy(
                    amountCents = if (expense.amountCents != original.amountCents)
                        expense.amountCents else stored.amountCents,
                    currency = if (expense.currency != original.currency)
                        expense.currency else stored.currency,
                    merchant = if (expense.merchant != original.merchant)
                        expense.merchant else stored.merchant,
                    timestamp = if (expense.timestamp != original.timestamp)
                        expense.timestamp else stored.timestamp,
                    type = if (expense.type != original.type)
                        expense.type else stored.type,
                    sourcePackage = stored.sourcePackage,
                    rawText = stored.rawText,
                    chargeState = stored.chargeState,
                    seenSources = stored.seenSources,
                    userEdited = stored.userEdited || expense.userEdited
                )
            } else if (stored != null &&
                stored.chargeState != expense.chargeState &&
                stored.type == expense.type
            ) {
                // Fallback sin snapshot (rutas programáticas): el ciclo
                // de vida movió la fila — conserva importe definitivo,
                // estado y evidencia, aplica solo campos editables.
                expense.copy(
                    amountCents = stored.amountCents,
                    currency = stored.currency,
                    rawText = stored.rawText,
                    chargeState = stored.chargeState
                )
            } else expense
            // Precedencia manual (FX-01): reclasificar el TYPE de una
            // retención PENDING o liberada la desvincula del ciclo de
            // vida automático en la MISMA escritura — chargeState a NULL
            // + userEdited, de forma que un timeout, un ajuste tardío o
            // una liberación jamás la sobrescriben. La evidencia
            // (rawText, seenSources) se conserva intacta.
            if (stored != null && stored.chargeState != null &&
                effective.type != stored.type
            ) {
                effective = effective.copy(chargeState = null)
            }
            // fxDate (FX-01): se conserva; solo se recalcula si el
            // usuario edita la FECHA del movimiento.
            val fxDate = when {
                stored == null -> effective.fxDate
                    ?: com.spentia.app.data.money.FxDates.fxDateOf(effective.timestamp)
                stored.timestamp != effective.timestamp ->
                    com.spentia.app.data.money.FxDates.fxDateOf(effective.timestamp)
                else -> effective.fxDate ?: stored.fxDate
            }
            val identityChanged = stored != null && (
                stored.amountCents != effective.amountCents ||
                    stored.currency != effective.currency ||
                    stored.merchant?.trim()?.lowercase() !=
                        effective.merchant?.trim()?.lowercase() ||
                    stored.sourcePackage != effective.sourcePackage ||
                    stored.type != effective.type
                )
            dao.update(
                effective.copy(
                    merchant = effective.merchant?.trim()?.ifBlank { null },
                    fxDate = fxDate,
                    userEdited = effective.userEdited ||
                        stored?.userEdited == true || identityChanged
                )
            )
        }
    }

    suspend fun deleteById(id: Long) = database.withTransaction {
        // DEDUP-04b (§8.2c): si el gasto es canónico de uniones
        // manuales vivas, sus absorbidos se restauran PRIMERO en la
        // misma transacción — si alguna restauración falla (id
        // ocupado) lanza y el borrado entero aborta, sin pérdidas.
        com.spentia.app.core.DedupMerge.restoreAbsorbedForDelete(database, id)
        dao.deleteById(id)
        // RECON-01a: links/vetoes die with their expense — the txid is
        // freed (case A) or the CSV canonical row is gone (case B).
        database.reconDao().deleteLinksForExpense(id)
        database.reconDao().deleteVetoesForExpense(id)
        // DEDUP-04a: union rows and pair vetoes die with either
        // endpoint — the unmerge engine restores absorbids first;
        // this cascade is the hygiene net for raw deletes.
        database.dedupDao().deleteLinksForExpense(id)
        database.dedupDao().deleteVetoesForExpense(id)
    }

    suspend fun recategorizeByKeyword(keyword: String, categoryId: Long) =
        dao.recategorizeByKeyword(keyword, categoryId)

    private fun currentMonthRange(): Pair<Long, Long> {
        val cal = Calendar.getInstance()
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val from = cal.timeInMillis
        cal.add(Calendar.MONTH, 1)
        return from to cal.timeInMillis - 1
    }
}
