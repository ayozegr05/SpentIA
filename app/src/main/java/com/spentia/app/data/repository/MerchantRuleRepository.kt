package com.spentia.app.data.repository

import com.spentia.app.data.local.dao.MerchantRuleDao
import com.spentia.app.data.local.entity.MerchantRuleEntity
import kotlinx.coroutines.flow.Flow

import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MerchantRuleRepository @Inject constructor(private val dao: MerchantRuleDao) {

    fun observeAll(): Flow<List<MerchantRuleEntity>> = dao.observeAll()

    suspend fun getEnabled(): List<MerchantRuleEntity> = dao.getEnabled()

    suspend fun add(rule: MerchantRuleEntity): Long = dao.insert(rule)

    suspend fun update(rule: MerchantRuleEntity) = dao.update(rule)

    suspend fun delete(rule: MerchantRuleEntity) = dao.delete(rule)
}
