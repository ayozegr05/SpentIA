package com.spentia.app.ui.dashboard

import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.GeminiRepository.TicketAnalysis
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.data.repository.TripRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.atomic.AtomicInteger

/**
 * Consent gate for the ticket scanner. All image routes (camera,
 * gallery multi-pick, ACTION_SEND/SEND_MULTIPLE share) funnel through
 * `DashboardViewModel.analyzeTicket`, so a fake analyzer that counts
 * invocations proves zero calls happen without consent — no real
 * tickets, no network, no credentials. Fully synthetic.
 */
@RunWith(RobolectricTestRunner::class)
class TicketConsentTest {

    private lateinit var db: SpentIADatabase
    private lateinit var settings: SettingsRepository
    private lateinit var vm: DashboardViewModel
    private val analyzerCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, SpentIADatabase::class.java)
            .allowMainThreadQueries().build()
        val expenseRepo = ExpenseRepository(db.expenseDao())
        val categoryRepo = CategoryRepository(db, db.categoryDao())
        val tripRepo = TripRepository(db, db.tripDao())
        val geminiRepo = GeminiRepository(expenseRepo, categoryRepo, tripRepo)
        settings = SettingsRepository(context)
        vm = DashboardViewModel(
            db, context, expenseRepo, categoryRepo, geminiRepo, settings
        )
        analyzerCalls.set(0)
        vm.ticketAnalyzer = { _, _, _ ->
            analyzerCalls.incrementAndGet()
            Result.success(TicketAnalysis(merchant = "FakeMart", total = 1.0))
        }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `sin consentimiento el analizador nunca es llamado`() = runBlocking {
        assertFalse(settings.ticketScanConsent.value)
        val result = vm.analyzeTicket("QUJD", "image/jpeg")
        assertTrue(result.exceptionOrNull() is TicketScanNotConsented)
        assertEquals(0, analyzerCalls.get())
    }

    @Test
    fun `aceptar habilita el analisis`() = runBlocking {
        vm.setTicketScanConsent(true)
        val result = vm.analyzeTicket("QUJD", "image/jpeg")
        assertTrue(result.isSuccess)
        assertEquals("FakeMart", result.getOrNull()?.merchant)
        assertEquals(1, analyzerCalls.get())
    }

    @Test
    fun `el consentimiento queda desactivado por defecto`() {
        // Un usuario que nunca aceptó (rechazo = no persistir nada).
        assertFalse(settings.ticketScanConsent.value)
        assertFalse(vm.ticketScanConsent.value)
    }

    @Test
    fun `el consentimiento sobrevive a una nueva instancia`() {
        // Simula reinicio: otro SettingsRepository sobre el mismo
        // contexto lee la decisión persistida.
        val context = RuntimeEnvironment.getApplication()
        SettingsRepository(context).setTicketScanConsent(true)
        assertTrue(SettingsRepository(context).ticketScanConsent.value)
        SettingsRepository(context).setTicketScanConsent(false)
        assertFalse(SettingsRepository(context).ticketScanConsent.value)
    }

    @Test
    fun `revocar impide procesar el resto de la cola`() = runBlocking {
        // Cola de dos imágenes: la primera se analiza con consentimiento;
        // al revocar, la segunda nunca llega al analizador.
        vm.setTicketScanConsent(true)
        assertTrue(vm.analyzeTicket("QUJD", "image/jpeg").isSuccess)
        assertEquals(1, analyzerCalls.get())

        vm.setTicketScanConsent(false)
        val second = vm.analyzeTicket("REVG", "image/jpeg")
        assertTrue(second.exceptionOrNull() is TicketScanNotConsented)
        assertEquals(1, analyzerCalls.get())
    }

    @Test
    fun `revocar desde ajustes se refleja en el view model`() {
        // El toggle de Ajustes escribe en SettingsRepository; el
        // ViewModel lo observa en el mismo StateFlow.
        settings.setTicketScanConsent(true)
        assertTrue(vm.ticketScanConsent.value)
        settings.setTicketScanConsent(false)
        assertFalse(vm.ticketScanConsent.value)
    }
}
