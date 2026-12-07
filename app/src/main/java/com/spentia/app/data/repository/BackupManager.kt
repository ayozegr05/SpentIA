package com.spentia.app.data.repository

import androidx.room.withTransaction
import com.google.gson.Gson
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.MerchantRuleEntity
import com.spentia.app.data.local.entity.TripEntity

/**
 * Exporta e importa toda la base de datos en JSON.
 *
 * El formato lleva campo `version` para poder migrar backups antiguos
 * si el esquema cambia en el futuro. La restauración es destructiva:
 * vacía las tablas y reinserta con los IDs originales para conservar
 * la integridad de las claves ajenas (todo en una transacción).
 */
object BackupManager {

    private const val VERSION = 1
    private val gson = Gson()

    data class BackupData(
        val version: Int = 0,
        val exportedAt: Long = 0L,
        val categories: List<CategoryEntity>? = null,
        val rules: List<MerchantRuleEntity>? = null,
        val expenses: List<ExpenseEntity>? = null,
        val trips: List<TripEntity>? = null
    )

    suspend fun export(db: SpentIADatabase): String {
        val data = BackupData(
            version = VERSION,
            exportedAt = System.currentTimeMillis(),
            categories = db.categoryDao().getAll(),
            rules = db.merchantRuleDao().getAll(),
            expenses = db.expenseDao().getAll(),
            trips = db.tripDao().getAll()
        )
        return gson.toJson(data)
    }

    /** Devuelve true si el JSON era válido y se restauró completo. */
    suspend fun restore(db: SpentIADatabase, json: String): Boolean {
        val data = runCatching { gson.fromJson(json, BackupData::class.java) }
            .getOrNull() ?: return false
        if (data.version != VERSION) return false

        return runCatching {
            db.withTransaction {
                // Orden: primero hijas (FK), luego padres
                db.expenseDao().deleteAll()
                db.merchantRuleDao().deleteAll()
                db.tripDao().deleteAll()
                db.categoryDao().deleteAll()
                db.tripDao().insertAll(data.trips.orEmpty())
                db.categoryDao().insertAll(data.categories.orEmpty())
                db.merchantRuleDao().insertAll(data.rules.orEmpty())
                db.expenseDao().insertAll(
                    data.expenses.orEmpty().map { it.copy(type = it.type ?: "EXPENSE") }
                )
            }
        }.isSuccess
    }
}
