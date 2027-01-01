package com.spentia.app.core

import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.LocalDate
import java.time.ZoneId

/** DEDUP-04 diagnostic probe — synthetic fixtures only, uncommitted. */
@RunWith(RobolectricTestRunner::class)
class Dedup04ProbeTest {

    private lateinit var db: SpentIADatabase
    private val trPkg = "de.traderepublic.app"
    private val walletPkg = "com.google.android.apps.walletnfcrel"
    private val t0 = LocalDate.parse("2026-01-10").atTime(16, 3)
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    private fun notify(
        pkg: String, text: String, title: String? = null,
        key: String, postTime: Long
    ) = runBlocking {
        PaymentCapture.process(db, pkg, title, text, emptySet(), key, postTime)
    }

    @Test
    fun `superdino tr then hd guimar wallet stays separate`() = runBlocking {
        notify(trPkg, "Gastaste 14,99 € en SUPERDINO.",
            key = "tr", postTime = t0)
        val r = notify(
            walletPkg, "14,99 € con Trade Republic Visa Card",
            title = "HD GUIMAR II", key = "w", postTime = t0 + 120_000
        )
        println(">>> result=$r")
        println(">>> events=" + db.captureEventDao().getAll()
            .joinToString(" | ") { "${it.sourcePackage}:${it.outcome}:${it.reason}" })
        println(">>> expenses=" + db.expenseDao().getAll()
            .joinToString(" | ") {
                "${it.merchant}/${it.sourcePackage}/${it.seenSources}"
            })
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, db.expenseDao().getAll().size)
    }

    @Test
    fun `same names merge as control`() = runBlocking {
        notify(trPkg, "Gastaste 14,99 € en SUPERDINO.",
            key = "tr", postTime = t0)
        val r = notify(
            walletPkg, "14,99 € con Trade Republic Visa Card",
            title = "SUPERDINO", key = "w", postTime = t0 + 120_000
        )
        assertTrue(r is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, db.expenseDao().getAll().size)
    }
}
