package com.spentia.app.data.repository

import androidx.room.withTransaction
import com.spentia.app.core.TripLinker
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.dao.TripDao
import com.spentia.app.data.local.entity.TripEntity
import kotlinx.coroutines.flow.Flow

import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TripRepository @Inject constructor(
    private val db: SpentIADatabase,
    private val dao: TripDao
) {

    fun observeAll(): Flow<List<TripEntity>> = dao.observeAll()

    suspend fun getAll(): List<TripEntity> = dao.getAll()

    suspend fun add(trip: TripEntity): Long {
        val id = dao.insert(trip)
        // Un viaje creado a posteriori reclama los gastos elegibles que
        // ya cayeron dentro de sus fechas.
        TripLinker.backfill(db, trip.copy(id = id))
        return id
    }

    suspend fun update(trip: TripEntity) {
        dao.update(trip)
        TripLinker.backfill(db, trip)
    }

    /** Borra el viaje y desvincula sus gastos (los gastos se quedan). */
    suspend fun deleteCascade(trip: TripEntity) = db.withTransaction {
        db.expenseDao().clearTrip(trip.id)
        dao.delete(trip)
    }
}
