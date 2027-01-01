package com.spentia.app.di

import android.content.Context
import androidx.room.Room
import com.spentia.app.data.gmail.GmailGateway
import com.spentia.app.data.gmail.GmailSyncScheduler
import com.spentia.app.data.gmail.PlayServicesGmailGateway
import com.spentia.app.data.gmail.WorkManagerGmailSyncScheduler
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.remote.FrankfurterApi
import com.spentia.app.data.repository.FxRateRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import com.spentia.app.data.remote.toFetchResult
import dagger.hilt.components.SingletonComponent
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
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
    @Provides fun provideFxRateDao(db: SpentIADatabase) = db.fxRateDao()

    @Provides
    @Singleton
    fun provideGmailGateway(): GmailGateway = PlayServicesGmailGateway()

    @Provides
    @Singleton
    fun provideGmailSyncScheduler(
        @ApplicationContext context: Context
    ): GmailSyncScheduler = WorkManagerGmailSyncScheduler(context)

    @Provides
    @Singleton
    fun provideFrankfurterApi(): FrankfurterApi =
        Retrofit.Builder()
            .baseUrl("https://api.frankfurter.dev/v2/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(FrankfurterApi::class.java)

    @Provides
    @Singleton
    fun provideFxRateRepository(
        db: SpentIADatabase,
        api: FrankfurterApi
    ): FxRateRepository =
        FxRateRepository(
            db.fxRateDao(),
            FxRateRepository.Fetcher { date ->
                api.rates(date = date).toFetchResult()
            }
        )
}
