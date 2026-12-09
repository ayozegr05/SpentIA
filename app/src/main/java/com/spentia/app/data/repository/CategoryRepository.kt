package com.spentia.app.data.repository

import androidx.room.withTransaction
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.dao.CategoryDao
import com.spentia.app.data.local.entity.CategoryEntity
import kotlinx.coroutines.flow.Flow

import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CategoryRepository @Inject constructor(
    private val db: SpentIADatabase,
    private val dao: CategoryDao
) {

    fun observeAll(): Flow<List<CategoryEntity>> = dao.observeAll()

    suspend fun getAll(): List<CategoryEntity> = dao.getAll()

    suspend fun add(category: CategoryEntity): Long = dao.insert(category)

    suspend fun update(category: CategoryEntity) = dao.update(category)

    suspend fun countRulesFor(categoryId: Long): Int =
        db.merchantRuleDao().countByCategory(categoryId)

    /**
     * Borra la categoría y, en la misma transacción:
     *  - las reglas de comercio que apuntaban a ella
     *  - desasigna los gastos (quedan como "Sin categoría")
     */
    suspend fun deleteCascade(category: CategoryEntity) = db.withTransaction {
        db.merchantRuleDao().deleteByCategory(category.id)
        db.expenseDao().clearCategory(category.id)
        dao.delete(category)
    }
}
