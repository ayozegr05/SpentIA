package com.spentia.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.spentia.app.data.local.dao.CaptureEventDao
import com.spentia.app.data.local.dao.CategoryDao
import com.spentia.app.data.local.dao.DedupDao
import com.spentia.app.data.local.dao.ExpenseDao
import com.spentia.app.data.local.dao.FxRateDao
import com.spentia.app.data.local.dao.InstallmentDao
import com.spentia.app.data.local.dao.MailDao
import com.spentia.app.data.local.dao.MerchantRuleDao
import com.spentia.app.data.local.dao.ReconDao
import com.spentia.app.data.local.dao.TripDao
import com.spentia.app.data.local.entity.CaptureEventEntity
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.DedupLinkEntity
import com.spentia.app.data.local.entity.DedupVetoEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.FxRateEntity
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.MerchantAliasEntity
import com.spentia.app.data.local.entity.MailIdentityEntity
import com.spentia.app.data.local.entity.MailPlanProposalEntity
import com.spentia.app.data.local.entity.NotifReviewItemEntity
import com.spentia.app.data.local.entity.MerchantRuleEntity
import com.spentia.app.data.local.entity.ReconLinkEntity
import com.spentia.app.data.local.entity.ReconVetoEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.local.seed.DefaultCategories
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@Database(
    entities = [
        ExpenseEntity::class, MerchantRuleEntity::class, CategoryEntity::class,
        InstallmentEntity::class, TripEntity::class, CaptureEventEntity::class,
        FxRateEntity::class, ReconLinkEntity::class, ReconVetoEntity::class,
        DedupLinkEntity::class, DedupVetoEntity::class,
        MerchantAliasEntity::class,
        MailIdentityEntity::class, MailPlanProposalEntity::class,
        NotifReviewItemEntity::class
    ],
    version = 29,
    exportSchema = false
)
abstract class SpentIADatabase : RoomDatabase() {

    abstract fun expenseDao(): ExpenseDao
    abstract fun merchantRuleDao(): MerchantRuleDao
    abstract fun categoryDao(): CategoryDao
    abstract fun installmentDao(): InstallmentDao
    abstract fun tripDao(): TripDao
    abstract fun captureEventDao(): CaptureEventDao
    abstract fun fxRateDao(): FxRateDao
    abstract fun reconDao(): ReconDao
    abstract fun dedupDao(): DedupDao
    abstract fun mailDao(): MailDao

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
                    Triple("Salud", "local_pharmacy", "#43A047")
                ).forEach { (name, icon, color) ->
                    db.execSQL(
                        "INSERT INTO categories (name, icon, colorHex) " +
                            "SELECT '$name', '$icon', '$color' " +
                            "WHERE NOT EXISTS (SELECT 1 FROM categories WHERE name = '$name')"
                    )
                }
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Se retiran Cultura/Libros/Videojuegos: sus gastos y reglas
                // pasan a Ocio (si existe) antes de borrar las categorias.
                val removed = "('Cultura', 'Libros', 'Videojuegos')"
                db.execSQL(
                    "UPDATE expenses SET categoryId = " +
                        "(SELECT id FROM categories WHERE name = 'Ocio' LIMIT 1) " +
                        "WHERE categoryId IN (SELECT id FROM categories WHERE name IN $removed)"
                )
                db.execSQL(
                    "UPDATE merchant_rules SET categoryId = " +
                        "(SELECT id FROM categories WHERE name = 'Ocio' LIMIT 1) " +
                        "WHERE categoryId IN (SELECT id FROM categories WHERE name IN $removed) " +
                        "AND EXISTS (SELECT 1 FROM categories WHERE name = 'Ocio')"
                )
                db.execSQL(
                    "DELETE FROM merchant_rules WHERE categoryId IN " +
                        "(SELECT id FROM categories WHERE name IN $removed)"
                )
                db.execSQL("DELETE FROM categories WHERE name IN $removed")
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Icono de Salud pasa a la cruz de farmacia; se repite el
                // borrado de las categorias retiradas por si alguna quedo.
                db.execSQL(
                    "UPDATE categories SET icon = 'local_pharmacy' " +
                        "WHERE name = 'Salud' AND icon = 'medical_services'"
                )
                db.execSQL(
                    "DELETE FROM categories " +
                        "WHERE name IN ('Cultura', 'Libros', 'Videojuegos')"
                )
            }
        }

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Nueva categoria "Trabajo" para instalaciones existentes.
                db.execSQL(
                    "INSERT INTO categories (name, icon, colorHex) " +
                        "SELECT 'Trabajo', 'work', '#3949AB' " +
                        "WHERE NOT EXISTS (SELECT 1 FROM categories WHERE name = 'Trabajo')"
                )
            }
        }

        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // payMethod: metodo de pago cuando difiere del banco origen
                // (p.ej. cargo en Trade Republic hecho via PayPal).
                db.execSQL("ALTER TABLE expenses ADD COLUMN payMethod TEXT")
            }
        }

        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Trabajo pasa a indigo: el marron se confundia con Cafe
                // en el grafico de categorias.
                db.execSQL(
                    "UPDATE categories SET colorHex = '#3949AB' " +
                        "WHERE name = 'Trabajo' AND colorHex = '#795548'"
                )
            }
        }

        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Nueva categoria "Ropa" para instalaciones existentes.
                db.execSQL(
                    "INSERT INTO categories (name, icon, colorHex) " +
                        "SELECT 'Ropa', 'dry_cleaning', '#D81B60' " +
                        "WHERE NOT EXISTS (SELECT 1 FROM categories WHERE name = 'Ropa')"
                )
            }
        }

        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Ropa: icono de percha (checkroom) -> prenda colgada
                // (dry_cleaning), mas parecido a una camiseta.
                db.execSQL(
                    "UPDATE categories SET icon = 'dry_cleaning' " +
                        "WHERE name = 'Ropa' AND icon = 'checkroom'"
                )
            }
        }

        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Nueva categoria "Intereses" (ingresos por intereses del
                // banco, p.ej. la rentabilidad de Trade Republic).
                db.execSQL(
                    "INSERT INTO categories (name, icon, colorHex) " +
                        "SELECT 'Intereses', 'percent', '#00ACC1' " +
                        "WHERE NOT EXISTS (SELECT 1 FROM categories WHERE name = 'Intereses')"
                )
            }
        }

        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Pagos a plazos: el gasto sabe a qué plan y plazo
                // pertenece, y los plazos aún no cobrados van aparte.
                db.execSQL("ALTER TABLE expenses ADD COLUMN installmentPlanId INTEGER")
                db.execSQL("ALTER TABLE expenses ADD COLUMN installmentNo INTEGER")
                db.execSQL("ALTER TABLE expenses ADD COLUMN installmentTotal INTEGER")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS installments (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "planId INTEGER NOT NULL, number INTEGER NOT NULL, " +
                        "total INTEGER NOT NULL, amountCents INTEGER NOT NULL, " +
                        "currency TEXT NOT NULL, merchant TEXT, categoryId INTEGER, " +
                        "dueDate INTEGER NOT NULL, status TEXT NOT NULL, " +
                        "expenseId INTEGER, remindAfter INTEGER)"
                )
            }
        }

        private val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Salud: el edificio de farmacia pasa a una cruz limpia.
                db.execSQL(
                    "UPDATE categories SET icon = 'add' " +
                        "WHERE name = 'Salud' AND icon = 'local_pharmacy'"
                )
            }
        }

        private val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Viajes programados: agrupan los gastos de un rango de
                // fechas (p.ej. "La Graciosa, 3-8 dic").
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS trips (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "name TEXT NOT NULL, startDate INTEGER NOT NULL, " +
                        "endDate INTEGER NOT NULL)"
                )
                db.execSQL("ALTER TABLE expenses ADD COLUMN tripId INTEGER")
            }
        }

        private val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Nueva categoria "Nomina" (ingresos de verdad, separada de
                // los gastos de trabajo para que el neto no la devore).
                db.execSQL(
                    "INSERT INTO categories (name, icon, colorHex) " +
                        "SELECT 'Nómina', 'receipt', '#FFD600' " +
                        "WHERE NOT EXISTS (SELECT 1 FROM categories WHERE name = 'Nómina')"
                )
            }
        }

        private val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // tripManual distingue el enlace a viaje deliberado del
                // automatico. Los tripId existentes se conservan y quedan
                // como legado (false) — nada se reclasifica ni se borra.
                db.execSQL(
                    "ALTER TABLE expenses ADD COLUMN tripManual INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        private val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Nueva categoria "Inversiones" para instalaciones existentes.
                db.execSQL(
                    "INSERT INTO categories (name, icon, colorHex) " +
                        "SELECT 'Inversiones', 'savings', '#F48FB1' " +
                        "WHERE NOT EXISTS (SELECT 1 FROM categories WHERE name = 'Inversiones')"
                )
            }
        }

        private val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Viajes: naranja -> azul cielo (salía del cluster naranja).
                db.execSQL(
                    "UPDATE categories SET colorHex = '#29B6F6' " +
                        "WHERE name = 'Viajes' AND colorHex = '#F4511E'"
                )
            }
        }

        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Nueva categoria "Viajes" para instalaciones existentes.
                db.execSQL(
                    "INSERT INTO categories (name, icon, colorHex) " +
                        "SELECT 'Viajes', 'flight', '#F4511E' " +
                        "WHERE NOT EXISTS (SELECT 1 FROM categories WHERE name = 'Viajes')"
                )
            }
        }

        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Nueva categoria "Estudios" para instalaciones existentes.
                db.execSQL(
                    "INSERT INTO categories (name, icon, colorHex) " +
                        "SELECT 'Estudios', 'school', '#00796B' " +
                        "WHERE NOT EXISTS (SELECT 1 FROM categories WHERE name = 'Estudios')"
                )
            }
        }

        private val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Notification-event identity (DEDUP-01a): replay/update
                // detection across process restarts. Operational metadata
                // only — not exported, invalidated on restore.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS capture_events (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "sourcePackage TEXT NOT NULL, sbnKey TEXT, " +
                        "postTime INTEGER NOT NULL, contentHash INTEGER NOT NULL, " +
                        "outcome TEXT NOT NULL, reason TEXT, " +
                        "expenseId INTEGER, recordedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "index_capture_events_sourcePackage_sbnKey " +
                        "ON capture_events (sourcePackage, sbnKey)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_capture_events_recordedAt " +
                        "ON capture_events (recordedAt)"
                )
            }
        }

        private val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // seenSources: provenance of the sources already
                // represented by a movement (DEDUP-01a audit round 2).
                db.execSQL("ALTER TABLE expenses ADD COLUMN seenSources TEXT")
            }
        }

        private val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // chargeState: probable authorization hold lifecycle
                // (NULL | PENDING | RELEASED — DEDUP-01b).
                db.execSQL("ALTER TABLE expenses ADD COLUMN chargeState TEXT")
                // userEdited: a manual edit of hold-identity fields
                // opts the row out of automatic adjust/release matching.
                db.execSQL(
                    "ALTER TABLE expenses ADD COLUMN userEdited " +
                        "INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        private val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // fx_rates: caché histórico de tipos BCE (FX-01).
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS fx_rates (" +
                        "requestDate TEXT NOT NULL, effectiveDate TEXT NOT NULL, " +
                        "base TEXT NOT NULL, quote TEXT NOT NULL, " +
                        "rateMicros INTEGER NOT NULL, source TEXT NOT NULL, " +
                        "pinned INTEGER NOT NULL, fetchedAt INTEGER NOT NULL, " +
                        "PRIMARY KEY(requestDate, base, quote))"
                )
                // fxDate: fecha de referencia del tipo de cambio,
                // congelada una vez en la zona del dispositivo — un
                // backup restaurado en otra zona jamás re-fecha el
                // movimiento ni cambia su equivalente histórico.
                db.execSQL("ALTER TABLE expenses ADD COLUMN fxDate TEXT")
                db.execSQL(
                    "UPDATE expenses SET fxDate = " +
                        "strftime('%Y-%m-%d', timestamp / 1000, " +
                        "'unixepoch', 'localtime') WHERE fxDate IS NULL"
                )
                // type NULL en filas históricas = EXPENSE (decisión
                // establecida): se normaliza para que el predicado
                // endurecido (type == EXPENSE) no los excluya.
                db.execSQL(
                    "UPDATE expenses SET type = 'EXPENSE' WHERE type IS NULL"
                )
            }
        }

        private val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // CSV-01: original charge amount/currency (context for
                // international card movements — never summed) and the
                // stable external transaction id used for idempotent
                // CSV reimports. All nullable; existing rows keep NULL.
                db.execSQL(
                    "ALTER TABLE expenses ADD COLUMN originalAmountCents INTEGER"
                )
                db.execSQL("ALTER TABLE expenses ADD COLUMN originalCurrency TEXT")
                db.execSQL("ALTER TABLE expenses ADD COLUMN externalId TEXT")
            }
        }

        private val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // RECON-01a: durable CSV↔notification identity links,
                // explicit keep-separate vetoes and the immutable
                // issuer evidence captured from real notifications.
                // issuerEvidence stays NULL on every existing row —
                // no issuer is ever fabricated for legacy data.
                db.execSQL("ALTER TABLE expenses ADD COLUMN issuerEvidence TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS recon_links (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "transactionId TEXT NOT NULL, expenseId INTEGER NOT NULL, " +
                        "linkKind TEXT NOT NULL, matchTier TEXT NOT NULL, " +
                        "fieldsAdded TEXT, sourcesAdded TEXT, csvSnapshot TEXT, " +
                        "captureEvents TEXT, issuerObserved TEXT, " +
                        "linkedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "index_recon_links_transactionId " +
                        "ON recon_links (transactionId)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "index_recon_links_expenseId " +
                        "ON recon_links (expenseId)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS recon_vetoes (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "transactionId TEXT NOT NULL, expenseId INTEGER NOT NULL, " +
                        "createdAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "index_recon_vetoes_transactionId_expenseId " +
                        "ON recon_vetoes (transactionId, expenseId)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "index_recon_vetoes_expenseId " +
                        "ON recon_vetoes (expenseId)"
                )
            }
        }

        private val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // DEDUP-04a: reversible manual unions of captured
                // movements, symmetric per-pair vetoes and
                // user-confirmed merchant aliases as complete
                // (identity, package) endpoints. Purely additive —
                // every existing row is preserved.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS dedup_links (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "canonicalExpenseId INTEGER NOT NULL, " +
                        "absorbedExpenseId INTEGER NOT NULL, " +
                        "absorbedSnapshot TEXT NOT NULL, " +
                        "fieldsAdded TEXT, sourcesAdded TEXT, " +
                        "absorbedEventRefs TEXT, reassignedVetoIds TEXT, " +
                        "matchTier TEXT NOT NULL, linkedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "index_dedup_links_absorbedExpenseId " +
                        "ON dedup_links (absorbedExpenseId)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "index_dedup_links_canonicalExpenseId " +
                        "ON dedup_links (canonicalExpenseId)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS dedup_vetoes (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "expenseIdA INTEGER NOT NULL, " +
                        "expenseIdB INTEGER NOT NULL, " +
                        "createdAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "index_dedup_vetoes_expenseIdA_expenseIdB " +
                        "ON dedup_vetoes (expenseIdA, expenseIdB)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "index_dedup_vetoes_expenseIdB " +
                        "ON dedup_vetoes (expenseIdB)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS merchant_aliases (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "identityA TEXT NOT NULL, pkgA TEXT NOT NULL, " +
                        "identityB TEXT NOT NULL, pkgB TEXT NOT NULL, " +
                        "labelA TEXT, labelB TEXT, " +
                        "createdAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "index_merchant_aliases_identityA_pkgA_identityB_pkgB " +
                        "ON merchant_aliases (identityA, pkgA, identityB, pkgB)"
                )
            }
        }


        private val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // GMAIL-01c: durable mail identity and plan-proposal
                // tables (design §4.1/§4.2.1). Purely additive — the
                // only two new tables of the task; no existing table
                // is touched and every row is preserved.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS mail_identities (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "messageKey TEXT NOT NULL, accountHash TEXT NOT NULL, " +
                        "expenseId INTEGER, vetoedExpenseIds TEXT NOT NULL, " +
                        "status TEXT NOT NULL, snapshotJson TEXT, " +
                        "linkedAt INTEGER, decidedAt INTEGER)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "index_mail_identities_messageKey " +
                        "ON mail_identities (messageKey)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "index_mail_identities_expenseId " +
                        "ON mail_identities (expenseId)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS mail_plan_proposals (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "messageKey TEXT NOT NULL, totalCents INTEGER, " +
                        "installmentsNo INTEGER, installmentCents INTEGER, " +
                        "scheduleJson TEXT, candidateExpenseId INTEGER, " +
                        "status TEXT NOT NULL, anchorEvidence TEXT, " +
                        "createdAt INTEGER NOT NULL, decidedAt INTEGER)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "index_mail_plan_proposals_messageKey " +
                        "ON mail_plan_proposals (messageKey)"
                )
                // §4.5.1 audit: durable review inbox of transition-mode
                // Gmail notifications — capture_events pruning can
                // never lose a payment still pending review.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS notif_review_items (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "sbnKey TEXT, postTime INTEGER NOT NULL, " +
                        "contentHash INTEGER NOT NULL, amountCents INTEGER, " +
                        "currency TEXT, merchant TEXT, rawText TEXT, " +
                        "overlapCount INTEGER NOT NULL, messageClass TEXT, " +
                        "status TEXT NOT NULL, " +
                        "expenseId INTEGER, createdAt INTEGER NOT NULL, " +
                        "decidedAt INTEGER)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "index_notif_review_items_sbnKey_postTime_contentHash " +
                        "ON notif_review_items (sbnKey, postTime, contentHash)"
                )
            }
        }

        /** All migrations, in order — exposed for migration tests. */
        internal val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4,
            MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7,
            MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10,
            MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13,
            MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16,
            MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19,
            MIGRATION_19_20, MIGRATION_20_21, MIGRATION_21_22,
            MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25,
            MIGRATION_25_26, MIGRATION_26_27, MIGRATION_27_28,
            MIGRATION_28_29
        )

        fun get(context: Context): SpentIADatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    SpentIADatabase::class.java,
                    "spentia.db"
                )
                    .addMigrations(*ALL_MIGRATIONS)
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
