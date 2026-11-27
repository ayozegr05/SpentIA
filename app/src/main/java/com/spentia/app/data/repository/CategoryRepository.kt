package com.spentia.app.data.repository

import com.spentia.app.data.local.dao.CategoryDao
import com.spentia.app.data.local.entity.CategoryEntity
import kotlinx.coroutines.flow.Flow

class CategoryRepository(private val dao: CategoryDao) {

    fun observeAll(): Flow<List<CategoryEntity>> = dao.observeAll()

    suspend fun getAll(): List<CategoryEntity> = dao.getAll()

    suspend fun add(category: CategoryEntity): Long = dao.insert(category)

    suspend fun delete(category: CategoryEntity) = dao.delete(category)
}
