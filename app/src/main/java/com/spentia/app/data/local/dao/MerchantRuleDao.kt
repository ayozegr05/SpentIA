package com.spentia.app.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.spentia.app.data.local.entity.MerchantRuleEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface MerchantRuleDao {

    @Insert
    suspend fun insert(rule: MerchantRuleEntity): Long

    @Update
    suspend fun update(rule: MerchantRuleEntity)

    @Delete
    suspend fun delete(rule: MerchantRuleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rules: List<MerchantRuleEntity>)

    @Query("SELECT * FROM merchant_rules ORDER BY merchantName")
    suspend fun getAll(): List<MerchantRuleEntity>

    @Query("DELETE FROM merchant_rules")
    suspend fun deleteAll()

    @Query("SELECT * FROM merchant_rules ORDER BY merchantName")
    fun observeAll(): Flow<List<MerchantRuleEntity>>

    @Query("SELECT * FROM merchant_rules WHERE enabled = 1")
    suspend fun getEnabled(): List<MerchantRuleEntity>

    @Query("SELECT COUNT(*) FROM merchant_rules WHERE categoryId = :categoryId")
    suspend fun countByCategory(categoryId: Long): Int

    @Query("DELETE FROM merchant_rules WHERE categoryId = :categoryId")
    suspend fun deleteByCategory(categoryId: Long)
}
