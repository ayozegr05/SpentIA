package com.spentia.app.di

import android.content.Context
import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): SpentIADatabase =
        SpentIADatabase.get(context)

    @Provides fun provideExpenseDao(db: SpentIADatabase) = db.expenseDao()
    @Provides fun provideMerchantRuleDao(db: SpentIADatabase) = db.merchantRuleDao()
    @Provides fun provideCategoryDao(db: SpentIADatabase) = db.categoryDao()
    @Provides fun provideInstallmentDao(db: SpentIADatabase) = db.installmentDao()
    @Provides fun provideTripDao(db: SpentIADatabase) = db.tripDao()
}
