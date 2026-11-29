package com.spentia.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.spentia.app.data.local.dao.CategoryDao
import com.spentia.app.data.local.dao.ExpenseDao
import com.spentia.app.data.local.dao.MerchantRuleDao
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.MerchantRuleEntity
import com.spentia.app.data.local.seed.DefaultCategories
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@Database(
    entities = [ExpenseEntity::class, MerchantRuleEntity::class, CategoryEntity::class],
    version = 4,
    exportSchema = false
)
abstract class SpentIADatabase : RoomDatabase() {

    abstract fun expenseDao(): ExpenseDao
    abstract fun merchantRuleDao(): MerchantRuleDao
    abstract fun categoryDao(): CategoryDao

    companion object {
        @Volatile
        private var INSTANCE: SpentIADatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE categories ADD COLUMN budgetCents INTEGER")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // type nullable: las filas antiguas quedan NULL = EXPENSE
                db.execSQL("ALTER TABLE expenses ADD COLUMN type TEXT")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Nuevas categorias por defecto: solo se insertan las que
                // falten por nombre para no pisar las del usuario.
                listOf(
                    Triple("Salud", "medical_services", "#43A047"),
                    Triple("Cultura", "movie", "#5E35B1"),
                    Triple("Libros", "menu_book", "#F4511E"),
                    Triple("Videojuegos", "sports_esports", "#3949AB")
                ).forEach { (name, icon, color) ->
                    db.execSQL(
                        "INSERT INTO categories (name, icon, colorHex) " +
                            "SELECT '$name', '$icon', '$color' " +
                            "WHERE NOT EXISTS (SELECT 1 FROM categories WHERE name = '$name')"
                    )
                }
            }
        }

        fun get(context: Context): SpentIADatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    SpentIADatabase::class.java,
                    "spentia.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .addCallback(SeedCallback(context.applicationContext))
                    .build()
                    .also { INSTANCE = it }
            }
    }

    private class SeedCallback(
        private val appContext: Context
    ) : Callback() {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        override fun onCreate(db: SupportSQLiteDatabase) {
            super.onCreate(db)
            scope.launch {
                get(appContext).categoryDao().insertAll(DefaultCategories.list)
            }
        }
    }
}
