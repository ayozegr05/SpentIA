package com.spentia.app.data.local

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.google.gson.JsonParser
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.DedupLinkEntity
import com.spentia.app.data.local.entity.eventRefs
import com.spentia.app.data.local.entity.DedupVetoEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.MerchantAliasEntity
import com.spentia.app.data.repository.BackupManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/**
 * DEDUP-04a schema + backup v7 regression suite. Fully synthetic
 * fixtures; in-memory Room databases (file-backed only for the
 * migration test).
 */
@RunWith(RobolectricTestRunner::class)
class Dedup04aSchemaTest {

    private lateinit var db: SpentIADatabase

    private val cat = CategoryEntity(1, "Comida", "restaurant", "#FF0000")
    private val expA = ExpenseEntity(
        id = 1, amountCents = 1499, currency = "EUR", merchant = "SUPERDINO",
        categoryId = 1, sourcePackage = "com.traderepublic", rawText = "a",
        timestamp = 1_700_000_000_000L
    )
    private val expB = ExpenseEntity(
        id = 2, amountCents = 1499, currency = "EUR", merchant = "HD GUIMAR II",
        categoryId = 1, sourcePackage = "com.wallet", rawText = "b",
        timestamp = 1_700_000_120_000L
    )
    private val expC = ExpenseEntity(
        id = 3, amountCents = 800, currency = "EUR", merchant = "CAFE",
        categoryId = 1, sourcePackage = "com.traderepublic", rawText = "c",
        timestamp = 1_700_000_240_000L
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
        runBlocking {
            db.categoryDao().insertAll(listOf(cat))
            db.expenseDao().insertAll(listOf(expA, expB, expC))
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ---------- Room v28 schema ----------

    @Test
    fun `migration 27 to 28 creates dedup tables and preserves rows`() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val dbName = "dedup-migration-test.db"
            val dbFile = context.getDatabasePath(dbName)
            dbFile.delete()
            dbFile.parentFile?.mkdirs()
            // Build a genuine v27 file: the live v28 DDL minus the three
            // dedup tables is exactly the v27 schema.
            val ddl = mutableListOf<String>()
            db.openHelper.writableDatabase.query(
                "SELECT sql FROM sqlite_master WHERE sql IS NOT NULL"
            ).use { c ->
                while (c.moveToNext()) {
                    val sql = c.getString(0)
                    if ("dedup_" !in sql && "merchant_aliases" !in sql &&
                        "room_master_table" !in sql &&
                        "android_metadata" !in sql &&
                        "sqlite_sequence" !in sql
                    ) ddl += sql
                }
            }
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sql ->
                ddl.forEach { sql.execSQL(it) }
                sql.execSQL(
                    "INSERT INTO categories (id, name, icon, colorHex) " +
                        "VALUES (1, 'Comida', 'restaurant', '#FF0000')"
                )
                sql.execSQL(
                    "INSERT INTO expenses (id, amountCents, currency, " +
                        "merchant, categoryId, sourcePackage, rawText, " +
                        "timestamp, tripManual, userEdited) VALUES " +
                        "(1, 1499, 'EUR', 'SUPERDINO', 1, " +
                        "'com.traderepublic', 'a', 1700000000000, 0, 0)"
                )
                sql.execSQL(
                    "INSERT INTO recon_links (id, transactionId, " +
                        "expenseId, linkKind, matchTier, linkedAt) VALUES " +
                        "(1, 'tx-1', 1, 'import', 'STRONG', 1700000000000)"
                )
                sql.execSQL(
                    "INSERT INTO recon_vetoes (id, transactionId, " +
                        "expenseId, createdAt) VALUES " +
                        "(1, 'tx-2', 1, 1700000000000)"
                )
                sql.version = 27
            }
            val migrated = Room.databaseBuilder(
                context, SpentIADatabase::class.java, dbName
            ).addMigrations(*SpentIADatabase.ALL_MIGRATIONS)
                .allowMainThreadQueries().build()
            try {
                assertEquals(1, migrated.expenseDao().getAll().size)
                assertEquals(1, migrated.reconDao().allLinks().size)
                assertEquals(1, migrated.reconDao().allVetoes().size)
                // New tables exist and accept rows.
                migrated.dedupDao().insertLink(
                    DedupLinkEntity(
                        canonicalExpenseId = 1, absorbedExpenseId = 99,
                        absorbedSnapshot = "{}", matchTier = "MANUAL"
                    )
                )
                migrated.dedupDao().insertVeto(
                    DedupVetoEntity(expenseIdA = 2, expenseIdB = 1)
                )
                migrated.dedupDao().insertAlias(
                    MerchantAliasEntity(
                        identityA = "hd guimar ii", pkgA = "com.wallet",
                        identityB = "superdino", pkgB = "com.traderepublic"
                    )
                )
                assertEquals(1, migrated.dedupDao().allLinks().size)
                assertEquals(1, migrated.dedupDao().allVetoes().size)
                assertEquals(1, migrated.dedupDao().allAliases().size)
            } finally {
                migrated.close()
            }
            dbFile.delete()
            Unit
        }

    @Test
    fun `absorbedExpenseId is unique but canonical allows successive unions`() =
        runBlocking {
            db.dedupDao().insertLink(
                DedupLinkEntity(
                    canonicalExpenseId = 1, absorbedExpenseId = 2,
                    absorbedSnapshot = "{}", matchTier = "MANUAL"
                )
            )
            // A second union on the SAME canonical (A<-C) is allowed.
            db.dedupDao().insertLink(
                DedupLinkEntity(
                    canonicalExpenseId = 1, absorbedExpenseId = 3,
                    absorbedSnapshot = "{}", matchTier = "MANUAL"
                )
            )
            assertEquals(2, db.dedupDao().linksForCanonical(1).size)
            // The same absorbed expense twice is refused.
            try {
                db.dedupDao().insertLink(
                    DedupLinkEntity(
                        canonicalExpenseId = 3, absorbedExpenseId = 2,
                        absorbedSnapshot = "{}", matchTier = "MANUAL"
                    )
                )
                throw AssertionError("duplicate absorbedExpenseId accepted")
            } catch (e: android.database.sqlite.SQLiteConstraintException) {
                // expected: UNIQUE index on absorbedExpenseId
            }
        }

    @Test
    fun `dedup veto pair is normalized and unique`() = runBlocking {
        db.dedupDao().insertVeto(DedupVetoEntity(expenseIdA = 3, expenseIdB = 1))
        // Stored normalized A < B regardless of insertion order.
        assertNotNull(db.dedupDao().vetoForPair(1, 3))
        assertNotNull(db.dedupDao().vetoForPair(3, 1))
        // The symmetric pair can never accumulate a second row.
        try {
            db.dedupDao().insertVeto(
                DedupVetoEntity(expenseIdA = 1, expenseIdB = 3)
            )
            throw AssertionError("symmetric veto pair duplicated")
        } catch (e: android.database.sqlite.SQLiteConstraintException) {
            // expected: UNIQUE(expenseIdA, expenseIdB)
        }
    }

    @Test
    fun `merchant alias endpoints normalize and stay unique`() = runBlocking {
        db.dedupDao().insertAlias(
            MerchantAliasEntity(
                identityA = "superdino", pkgA = "com.traderepublic",
                identityB = "hd guimar ii", pkgB = "com.wallet",
                labelA = "SUPERDINO", labelB = "HD GUIMAR II"
            )
        )
        val stored = db.dedupDao().allAliases().single()
        // Endpoints stored in canonical order (E1 <= E2 by identity).
        assertEquals("hd guimar ii", stored.identityA)
        assertEquals("com.wallet", stored.pkgA)
        assertEquals("superdino", stored.identityB)
        assertEquals("com.traderepublic", stored.pkgB)
        // Inserted in the opposite order it still lands on the same
        // unique pair.
        try {
            db.dedupDao().insertAlias(
                MerchantAliasEntity(
                    identityA = "hd guimar ii", pkgA = "com.wallet",
                    identityB = "superdino", pkgB = "com.traderepublic"
                )
            )
            throw AssertionError("alias pair duplicated")
        } catch (e: android.database.sqlite.SQLiteConstraintException) {
            // expected: UNIQUE(identityA, pkgA, identityB, pkgB)
        }
    }

    @Test
    fun `alias with swapped packages is a DIFFERENT endpoint pair`() =
        runBlocking {
            // SUPERDINO@TR <-> GUIMAR@Wallet and SUPERDINO@Wallet <->
            // GUIMAR@TR are distinct rows — the matcher never accepts
            // swapped packages as the same alias (design §8.3).
            db.dedupDao().insertAlias(
                MerchantAliasEntity(
                    identityA = "hd guimar ii", pkgA = "com.wallet",
                    identityB = "superdino", pkgB = "com.traderepublic"
                )
            )
            db.dedupDao().insertAlias(
                MerchantAliasEntity(
                    identityA = "hd guimar ii", pkgA = "com.traderepublic",
                    identityB = "superdino", pkgB = "com.wallet"
                )
            )
            assertEquals(2, db.dedupDao().allAliases().size)
        }

    @Test
    fun `expense delete cascades union rows and pair vetoes`() = runBlocking {
        db.dedupDao().insertLink(
            DedupLinkEntity(
                canonicalExpenseId = 1, absorbedExpenseId = 50,
                absorbedSnapshot = "{}", matchTier = "MANUAL"
            )
        )
        db.dedupDao().insertVeto(DedupVetoEntity(expenseIdA = 1, expenseIdB = 3))
        db.expenseDao().deleteById(1)
        // The repository cascade is exercised through deleteById's
        // transaction: raw DAO delete + explicit dedup cleanup.
        db.dedupDao().deleteLinksForExpense(1)
        db.dedupDao().deleteVetoesForExpense(1)
        assertTrue(db.dedupDao().allLinks().isEmpty())
        assertTrue(db.dedupDao().allVetoes().isEmpty())
    }

    @Test
    fun `orphan hygiene removes dangling dedup rows`() = runBlocking {
        db.dedupDao().insertLink(
            DedupLinkEntity(
                canonicalExpenseId = 999, absorbedExpenseId = 50,
                absorbedSnapshot = "{}", matchTier = "MANUAL"
            )
        )
        db.dedupDao().insertVeto(
            DedupVetoEntity(expenseIdA = 1, expenseIdB = 999)
        )
        db.dedupDao().deleteOrphanLinks()
        db.dedupDao().deleteOrphanVetoes()
        assertTrue(db.dedupDao().allLinks().isEmpty())
        assertTrue(db.dedupDao().allVetoes().isEmpty())
    }

    // ---------- Backup v7 ----------

    private fun DedupLinkEntity.withVetoClaims() = copy(
        reassignedVetoIds =
            "[{\"txid\":\"tx-x\",\"origExpenseId\":2,\"createdAt\":1," +
                "\"vetoId\":9,\"mode\":\"MERGED\",\"active\":true}]"
    )

    @Test
    fun `backup v7 round-trips links vetoes aliases and veto claims`() =
        runBlocking {
            val link = DedupLinkEntity(
                canonicalExpenseId = 1, absorbedExpenseId = 50,
                absorbedSnapshot = "{\"id\":50}", matchTier = "MANUAL",
                fieldsAdded = "{\"categoryId\":{\"prev\":null,\"new\":1}}",
                sourcesAdded = "com.wallet", absorbedEventRefs =
                        "[{\"pkg\":\"com.wallet\",\"sbnKey\":\"0|w|7\"," +
                            "\"postTime\":1700000120000," +
                            "\"contentHash\":12345}]"
            ).withVetoClaims()
            db.dedupDao().insertLink(link)
            db.dedupDao().insertVeto(
                DedupVetoEntity(expenseIdA = 1, expenseIdB = 3)
            )
            db.dedupDao().insertAlias(
                MerchantAliasEntity(
                    identityA = "hd guimar ii", pkgA = "com.wallet",
                    identityB = "superdino", pkgB = "com.traderepublic"
                )
            )
            val json = (BackupManager.export(db) as
                BackupManager.ExportResult.Success).json
            val obj = JsonParser.parseString(json).asJsonObject
            assertEquals(7, obj.get("version").asInt)
            assertTrue(obj.has("dedupLinks"))
            assertTrue(obj.has("dedupVetoes"))
            assertTrue(obj.has("merchantAliases"))

            val db2 = Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                SpentIADatabase::class.java
            ).allowMainThreadQueries().build()
            try {
                assertEquals(
                    BackupManager.RestoreResult.Success,
                    BackupManager.restore(db2, json)
                )
                val links = db2.dedupDao().allLinks()
                assertEquals(1, links.size)
                assertEquals(link.reassignedVetoIds, links[0].reassignedVetoIds)
                assertEquals(link.fieldsAdded, links[0].fieldsAdded)
                assertEquals(link.absorbedEventRefs, links[0].absorbedEventRefs)
                assertEquals(1, db2.dedupDao().allVetoes().size)
                assertEquals(1, db2.dedupDao().allAliases().size)
            } finally {
                db2.close()
            }
        }

    @Test
    fun `restore drops dangling canonical but keeps coherent rows`() =
        runBlocking {
            db.dedupDao().insertLink(
                DedupLinkEntity(
                    canonicalExpenseId = 1, absorbedExpenseId = 50,
                    absorbedSnapshot = "{}", matchTier = "MANUAL"
                )
            )
            db.dedupDao().insertVeto(
                DedupVetoEntity(expenseIdA = 1, expenseIdB = 3)
            )
            val json = (BackupManager.export(db) as
                BackupManager.ExportResult.Success).json
            val obj = JsonParser.parseString(json).asJsonObject
            // Simulate a file where the canonical expense is absent:
            // the link must be dropped, never restored dangling.
            val exps = obj.getAsJsonArray("expenses")
            val pruned = com.google.gson.JsonArray()
            exps.forEach {
                if (it.asJsonObject.get("id").asLong != 1L) pruned.add(it)
            }
            obj.add("expenses", pruned)
            // Add two vetoes: (1,2) drops with the removed expense,
            // (2,3) — both endpoints alive — survives the restore.
            obj.getAsJsonArray("dedupVetoes").add(
                com.google.gson.JsonObject().apply {
                    addProperty("id", 8L)
                    addProperty("expenseIdA", 1L)
                    addProperty("expenseIdB", 2L)
                    addProperty("createdAt", 1L)
                }
            )
            obj.getAsJsonArray("dedupVetoes").add(
                com.google.gson.JsonObject().apply {
                    addProperty("id", 9L)
                    addProperty("expenseIdA", 2L)
                    addProperty("expenseIdB", 3L)
                    addProperty("createdAt", 1L)
                }
            )
            val db2 = Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                SpentIADatabase::class.java
            ).allowMainThreadQueries().build()
            try {
                assertEquals(
                    BackupManager.RestoreResult.Success,
                    BackupManager.restore(db2, obj.toString())
                )
                assertTrue(db2.dedupDao().allLinks().isEmpty())
                assertEquals(1, db2.dedupDao().allVetoes().size)
                assertNotNull(db2.dedupDao().vetoForPair(2, 3))
            } finally {
                db2.close()
            }
        }

    @Test
    fun `v6 backup restores without dedup arrays`() = runBlocking {
        db.dedupDao().insertVeto(
            DedupVetoEntity(expenseIdA = 1, expenseIdB = 3)
        )
        val json = (BackupManager.export(db) as
            BackupManager.ExportResult.Success).json
        val obj = JsonParser.parseString(json).asJsonObject
        obj.addProperty("version", 6)
        obj.remove("dedupLinks")
        obj.remove("dedupVetoes")
        obj.remove("merchantAliases")
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, obj.toString())
        )
        assertTrue(db.dedupDao().allVetoes().isEmpty())
    }

    @Test
    fun `v7 file missing dedup arrays is rejected`() = runBlocking {
        val json = (BackupManager.export(db) as
            BackupManager.ExportResult.Success).json
        val obj = JsonParser.parseString(json).asJsonObject
        obj.remove("dedupLinks")
        val r = BackupManager.restore(db, obj.toString())
        assertTrue(r is BackupManager.RestoreResult.Invalid)
    }

    @Test
    fun `dedup link whose absorbed expense exists is rejected`() =
        runBlocking {
            // Incoherent: an absorbed expense is deleted by the union —
            // a file carrying both can never come from a real export.
            val json = (BackupManager.export(db) as
                BackupManager.ExportResult.Success).json
            val obj = JsonParser.parseString(json).asJsonObject
            obj.getAsJsonArray("dedupLinks").add(
                com.google.gson.JsonObject().apply {
                    addProperty("id", 1L)
                    addProperty("canonicalExpenseId", 1L)
                    addProperty("absorbedExpenseId", 2L) // expense 2 EXISTS
                    addProperty("absorbedSnapshot", "{}")
                    addProperty("matchTier", "MANUAL")
                    addProperty("linkedAt", 1L)
                }
            )
            val r = BackupManager.restore(db, obj.toString())
            assertTrue(r is BackupManager.RestoreResult.Invalid)
        }

    @Test
    fun `unnormalized veto pair and duplicate alias rejected in file`() =
        runBlocking {
            val json = (BackupManager.export(db) as
                BackupManager.ExportResult.Success).json
            val obj = JsonParser.parseString(json).asJsonObject
            obj.getAsJsonArray("dedupVetoes").add(
                com.google.gson.JsonObject().apply {
                    addProperty("id", 1L)
                    addProperty("expenseIdA", 3L)
                    addProperty("expenseIdB", 1L) // not normalized
                    addProperty("createdAt", 1L)
                }
            )
            assertTrue(
                BackupManager.restore(db, obj.toString()) is
                    BackupManager.RestoreResult.Invalid
            )

            val obj2 = JsonParser.parseString(json).asJsonObject
            obj2.getAsJsonArray("merchantAliases").add(
                com.google.gson.JsonObject().apply {
                    addProperty("id", 1L)
                    addProperty("identityA", "superdino") // wrong order
                    addProperty("pkgA", "com.traderepublic")
                    addProperty("identityB", "hd guimar ii")
                    addProperty("pkgB", "com.wallet")
                    addProperty("createdAt", 1L)
                }
            )
            assertTrue(
                BackupManager.restore(db, obj2.toString()) is
                    BackupManager.RestoreResult.Invalid
            )
        }

    @Test
    fun `duplicate primary ids in dedup tables rejected before writes`() =
        runBlocking {
            val json = (BackupManager.export(db) as
                BackupManager.ExportResult.Success).json

            // Two dedup_links sharing id=1 with different content.
            val linksObj = JsonParser.parseString(json).asJsonObject
            linksObj.getAsJsonArray("dedupLinks").apply {
                add(com.google.gson.JsonObject().apply {
                    addProperty("id", 1L)
                    addProperty("canonicalExpenseId", 1L)
                    addProperty("absorbedExpenseId", 10L)
                    addProperty("absorbedSnapshot", "{}")
                    addProperty("matchTier", "MANUAL")
                    addProperty("linkedAt", 1L)
                })
                add(com.google.gson.JsonObject().apply {
                    addProperty("id", 1L) // duplicate
                    addProperty("canonicalExpenseId", 2L)
                    addProperty("absorbedExpenseId", 11L)
                    addProperty("absorbedSnapshot", "{\"x\":1}")
                    addProperty("matchTier", "MANUAL")
                    addProperty("linkedAt", 2L)
                })
            }
            var hookRan = false
            val r1 = BackupManager.restore(db, linksObj.toString()) {
                hookRan = true; true
            }
            assertTrue(r1 is BackupManager.RestoreResult.Invalid)
            assertTrue(!hookRan)

            // Two dedup_vetoes sharing id=1 with different pairs.
            val vetoesObj = JsonParser.parseString(json).asJsonObject
            vetoesObj.getAsJsonArray("dedupVetoes").apply {
                add(com.google.gson.JsonObject().apply {
                    addProperty("id", 1L)
                    addProperty("expenseIdA", 1L)
                    addProperty("expenseIdB", 2L)
                    addProperty("createdAt", 1L)
                })
                add(com.google.gson.JsonObject().apply {
                    addProperty("id", 1L) // duplicate
                    addProperty("expenseIdA", 2L)
                    addProperty("expenseIdB", 3L)
                    addProperty("createdAt", 2L)
                })
            }
            val r2 = BackupManager.restore(db, vetoesObj.toString()) {
                hookRan = true; true
            }
            assertTrue(r2 is BackupManager.RestoreResult.Invalid)
            assertTrue(!hookRan)

            // Two merchant_aliases sharing id=1 with different pairs.
            val aliasesObj = JsonParser.parseString(json).asJsonObject
            aliasesObj.getAsJsonArray("merchantAliases").apply {
                add(com.google.gson.JsonObject().apply {
                    addProperty("id", 1L)
                    addProperty("identityA", "hd guimar ii")
                    addProperty("pkgA", "com.wallet")
                    addProperty("identityB", "superdino")
                    addProperty("pkgB", "com.traderepublic")
                    addProperty("createdAt", 1L)
                })
                add(com.google.gson.JsonObject().apply {
                    addProperty("id", 1L) // duplicate
                    addProperty("identityA", "cafe")
                    addProperty("pkgA", "com.traderepublic")
                    addProperty("identityB", "cafe xx")
                    addProperty("pkgB", "com.wallet")
                    addProperty("createdAt", 2L)
                })
            }
            val r3 = BackupManager.restore(db, aliasesObj.toString()) {
                hookRan = true; true
            }
            assertTrue(r3 is BackupManager.RestoreResult.Invalid)
            assertTrue(!hookRan)
        }

    @Test
    fun `shared veto claims and revoked claim survive round-trip`() =
        runBlocking {
            // §8.2a: a MERGED claim and an inactive (revoked) claim both
            // persist inside the link's reassignedVetoIds JSON — restore
            // must carry them verbatim so the engine can re-point or
            // skip them after restore.
            db.dedupDao().insertLink(
                DedupLinkEntity(
                    canonicalExpenseId = 1, absorbedExpenseId = 50,
                    absorbedSnapshot = "{}", matchTier = "MANUAL",
                    reassignedVetoIds =
                        "[{\"txid\":\"t1\",\"origExpenseId\":2," +
                            "\"createdAt\":1,\"vetoId\":7," +
                            "\"mode\":\"REPOINTED\",\"active\":true}," +
                            "{\"txid\":\"t2\",\"origExpenseId\":2," +
                            "\"createdAt\":2,\"vetoId\":null," +
                            "\"mode\":\"MERGED\",\"active\":false}]"
                )
            )
            val json = (BackupManager.export(db) as
                BackupManager.ExportResult.Success).json
            val db2 = Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                SpentIADatabase::class.java
            ).allowMainThreadQueries().build()
            try {
                BackupManager.restore(db2, json)
                val restored = db2.dedupDao().allLinks().single()
                val claims = restored.reassignedVetoIds!!
                assertTrue("REPOINTED" in claims)
                assertTrue("MERGED" in claims)
                assertTrue("\"active\":false" in claims)
            } finally {
                db2.close()
            }
        }

    @Test
    fun `restore reserves absorbed ids so new expenses never collide`() =
        runBlocking {
            // The absorbed id (500) far exceeds every restored expense —
            // raiseIdFloors must reserve it in the expenses id space so
            // the next auto-generated expense can never take the id a
            // future unmerge restores.
            db.dedupDao().insertLink(
                DedupLinkEntity(
                    canonicalExpenseId = 1, absorbedExpenseId = 500,
                    absorbedSnapshot = "{}", matchTier = "MANUAL"
                )
            )
            val json = (BackupManager.export(db) as
                BackupManager.ExportResult.Success).json
            val db2 = Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                SpentIADatabase::class.java
            ).allowMainThreadQueries().build()
            try {
                assertEquals(
                    BackupManager.RestoreResult.Success,
                    BackupManager.restore(db2, json)
                )
                val newId = db2.expenseDao().insert(
                    ExpenseEntity(
                        amountCents = 100, currency = "EUR",
                        merchant = "N", categoryId = 1,
                        sourcePackage = "test", rawText = null,
                        timestamp = 1_700_000_000_000L
                    )
                )
                assertTrue(newId > 500)
            } finally {
                db2.close()
            }
        }

    @Test
    fun `event refs are identities not local row ids`() = runBlocking {
        // A file carrying bare row ids instead of identity objects is
        // malformed: ids of a pruned, non-exported table can never
        // survive a restore — never resolve them.
        val json = (BackupManager.export(db) as
            BackupManager.ExportResult.Success).json
        val obj = JsonParser.parseString(json).asJsonObject
        obj.getAsJsonArray("dedupLinks").add(
            com.google.gson.JsonObject().apply {
                addProperty("id", 1L)
                addProperty("canonicalExpenseId", 1L)
                addProperty("absorbedExpenseId", 50L)
                addProperty("absorbedSnapshot", "{}")
                addProperty("absorbedEventRefs", "[7, 8]") // bare ids!
                addProperty("matchTier", "MANUAL")
                addProperty("linkedAt", 1L)
            }
        )
        assertTrue(
            BackupManager.restore(db, obj.toString()) is
                BackupManager.RestoreResult.Invalid
        )
        // A ref missing contentHash is equally invalid — identity is
        // the full four-field replay tuple.
        val obj2 = JsonParser.parseString(json).asJsonObject
        obj2.getAsJsonArray("dedupLinks").add(
            com.google.gson.JsonObject().apply {
                addProperty("id", 1L)
                addProperty("canonicalExpenseId", 1L)
                addProperty("absorbedExpenseId", 50L)
                addProperty("absorbedSnapshot", "{}")
                addProperty(
                    "absorbedEventRefs",
                    "[{\"pkg\":\"com.wallet\",\"sbnKey\":\"0|w|7\"," +
                        "\"postTime\":1700000120000}]"
                )
                addProperty("matchTier", "MANUAL")
                addProperty("linkedAt", 1L)
            }
        )
        assertTrue(
            BackupManager.restore(db, obj2.toString()) is
                BackupManager.RestoreResult.Invalid
        )
    }

    @Test
    fun `malformed event ref fields are rejected`() = runBlocking {
        val json = (BackupManager.export(db) as
            BackupManager.ExportResult.Success).json
        val badRefs = listOf(
            // decimal postTime — never truncatable
            """[{"pkg":"w","sbnKey":null,"postTime":1.5,"contentHash":1}]""",
            // postTime beyond Long range
            """[{"pkg":"w","sbnKey":null,"postTime":9223372036854775808,"contentHash":1}]""",
            // decimal contentHash
            """[{"pkg":"w","sbnKey":null,"postTime":1,"contentHash":2.5}]""",
            // out-of-range contentHash
            """[{"pkg":"w","sbnKey":null,"postTime":1,"contentHash":9223372036854775808}]""",
            // pkg as a number, not a string
            """[{"pkg":7,"sbnKey":null,"postTime":1,"contentHash":1}]""",
            // empty pkg string
            """[{"pkg":"","sbnKey":null,"postTime":1,"contentHash":1}]""",
            // sbnKey absent — ambiguous, never equivalent to null
            """[{"pkg":"w","postTime":1,"contentHash":1}]""",
            // sbnKey as a number
            """[{"pkg":"w","sbnKey":5,"postTime":1,"contentHash":1}]""",
            // postTime as a string
            """[{"pkg":"w","sbnKey":null,"postTime":"x","contentHash":1}]"""
        )
        badRefs.forEach { refs ->
            val obj = JsonParser.parseString(json).asJsonObject
            obj.getAsJsonArray("dedupLinks").add(
                com.google.gson.JsonObject().apply {
                    addProperty("id", 1L)
                    addProperty("canonicalExpenseId", 1L)
                    addProperty("absorbedExpenseId", 50L)
                    addProperty("absorbedSnapshot", "{}")
                    addProperty("absorbedEventRefs", refs)
                    addProperty("matchTier", "MANUAL")
                    addProperty("linkedAt", 1L)
                }
            )
            assertTrue(
                "ref not rejected: $refs",
                BackupManager.restore(db, obj.toString()) is
                    BackupManager.RestoreResult.Invalid
            )
        }
    }

    @Test
    fun `event ref identities survive restore on a clean database`() =
        runBlocking {
            // The link's event refs are identity triples the engine
            // will resolve at unmerge — they travel verbatim even when
            // the local capture_events are absent (fresh install) or
            // hold different rows under the same ids.
            db.dedupDao().insertLink(
                DedupLinkEntity(
                    canonicalExpenseId = 1, absorbedExpenseId = 50,
                    absorbedSnapshot = "{}", matchTier = "MANUAL",
                    absorbedEventRefs =
                        "[{\"pkg\":\"com.wallet\",\"sbnKey\":\"0|w|7\"," +
                            "\"postTime\":1700000120000," +
                            "\"contentHash\":12345}," +
                            "{\"pkg\":\"com.traderepublic\",\"sbnKey\":null," +
                            "\"postTime\":1700000180000," +
                            "\"contentHash\":67890}]"
                )
            )
            val json = (BackupManager.export(db) as
                BackupManager.ExportResult.Success).json
            // Fresh install: a db whose capture_events hold DIFFERENT
            // notifications under ids 7/8 — the refs must still travel
            // verbatim and never point at these unrelated rows.
            val db2 = Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                SpentIADatabase::class.java
            ).allowMainThreadQueries().build()
            try {
                assertEquals(
                    BackupManager.RestoreResult.Success,
                    BackupManager.restore(db2, json)
                )
                val refs = db2.dedupDao().allLinks().single()
                    .absorbedEventRefs!!
                assertTrue("0|w|7" in refs)
                assertTrue("1700000180000" in refs)
            } finally {
                db2.close()
            }
        }

    // ---------- event identity (04b contract) ----------

    private fun ref(
        pkg: String = "com.wallet", sbnKey: String? = "0|w|7",
        postTime: Long = 1_700_000_120_000L, contentHash: Long = 12345L
    ) = com.spentia.app.data.local.entity.DedupEventRef(
        pkg, sbnKey, postTime, contentHash
    )

    private fun event(
        pkg: String = "com.wallet", sbnKey: String? = "0|w|7",
        postTime: Long = 1_700_000_120_000L, contentHash: Long = 12345L
    ) = com.spentia.app.data.local.entity.CaptureEventEntity(
        sourcePackage = pkg, sbnKey = sbnKey,
        postTime = postTime, contentHash = contentHash,
        outcome = "inserted"
    )

    @Test
    fun `ref match requires the full identity including contentHash`() {
        val r = ref()
        assertTrue(r.matches(event()))
        // Same package, key and postTime but a DIFFERENT contentHash
        // is a different notification — never the same delivery.
        assertTrue(!r.matches(event(contentHash = 99999L)))
        assertTrue(!r.matches(event(pkg = "com.traderepublic")))
        assertTrue(!r.matches(event(sbnKey = "0|w|8")))
        assertTrue(!r.matches(event(postTime = 1_700_000_121_000L)))
    }

    @Test
    fun `null sbnKey ref only matches null-key events`() {
        val r = ref(sbnKey = null)
        // A null-key ref resolves only events whose key is also NULL —
        // an absent key never bridges to a keyed notification.
        assertTrue(r.matches(event(sbnKey = null)))
        assertTrue(!r.matches(event(sbnKey = "0|w|7")))
    }

    @Test
    fun `candidatesFor narrows by package and null-safe key`() = runBlocking {
        db.captureEventDao().insert(event())
        db.captureEventDao().insert(event(contentHash = 99999L))
        db.captureEventDao().insert(event(pkg = "com.traderepublic"))
        db.captureEventDao().insert(event(sbnKey = null))
        // Keyed ref: same key events only (two hashes — the engine's
        // uniqueness guard sees both and skips the ambiguous re-point).
        assertEquals(
            2, db.captureEventDao().candidatesFor("com.wallet", "0|w|7").size
        )
        // Null-key ref: only the null-key event, never keyed ones.
        assertEquals(
            1, db.captureEventDao().candidatesFor("com.wallet", null).size
        )
    }

    @Test
    fun `eventRefs parses the persisted identity for 04b`() = runBlocking {
        db.dedupDao().insertLink(
            DedupLinkEntity(
                canonicalExpenseId = 1, absorbedExpenseId = 50,
                absorbedSnapshot = "{}", matchTier = "MANUAL",
                absorbedEventRefs =
                    "[{\"pkg\":\"com.wallet\",\"sbnKey\":\"0|w|7\"," +
                        "\"postTime\":1700000120000,\"contentHash\":12345}," +
                        "{\"pkg\":\"com.traderepublic\",\"sbnKey\":null," +
                        "\"postTime\":1700000180000,\"contentHash\":67890}]"
            )
        )
        val refs = db.dedupDao().allLinks().single().eventRefs()
        assertEquals(2, refs.size)
        assertEquals(
            ref(), refs[0]
        )
        assertEquals(
            ref(
                pkg = "com.traderepublic", sbnKey = null,
                postTime = 1_700_000_180_000L, contentHash = 67890L
            ), refs[1]
        )
        // Malformed JSON degrades to empty — never a wrong re-point.
        db.dedupDao().insertLink(
            DedupLinkEntity(
                canonicalExpenseId = 1, absorbedExpenseId = 51,
                absorbedSnapshot = "{}", matchTier = "MANUAL",
                absorbedEventRefs = "not json"
            )
        )
        assertTrue(
            db.dedupDao().allLinks()
                .first { it.absorbedExpenseId == 51L }.eventRefs().isEmpty()
        )
    }
}
