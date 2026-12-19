package com.spentia.app.ui.dashboard

import android.content.Intent
import android.net.Uri
import androidx.room.Room
import com.spentia.app.core.ScanQueue
import com.spentia.app.core.SharedImageGate
import com.spentia.app.core.sharedImageUris
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.GeminiRepository.TicketAnalysis
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.data.repository.TripRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.atomic.AtomicBoolean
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
        val expenseRepo = ExpenseRepository(db.expenseDao(), db)
        val categoryRepo = CategoryRepository(db, db.categoryDao())
        val tripRepo = TripRepository(db, db.tripDao())
        val fxRepo = FxRateRepository(db.fxRateDao())
        val geminiRepo = GeminiRepository(expenseRepo, categoryRepo, tripRepo, fxRepo)
        settings = SettingsRepository(context)
        vm = DashboardViewModel(
            db, context, expenseRepo, categoryRepo, geminiRepo, settings, fxRepo
        )
        // Aislamiento: cada test arranca SIN consentimiento.
        settings.setTicketScanConsent(false)
        analyzerCalls.set(0)
        vm.ticketAnalyzer = { _, _, _ ->
            analyzerCalls.incrementAndGet()
            Result.success(TicketAnalysis(merchant = "FakeMart", total = 1.0))
        }
    }

    @After
    fun tearDown() {
        // No dejar preferencias escritas para el siguiente test.
        settings.setTicketScanConsent(false)
        db.close()
    }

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
    fun `rechazar no deja el consentimiento activado`() {
        // Rechazar el aviso = no escribir nada: el consentimiento sigue
        // desactivado (default) y el gate sigue bloqueando.
        assertFalse(settings.ticketScanConsent.value)
        assertFalse(vm.ticketScanConsent.value)
        runBlocking {
            assertTrue(
                vm.analyzeTicket("QUJD", "image/jpeg")
                    .exceptionOrNull() is TicketScanNotConsented
            )
        }
        assertEquals(0, analyzerCalls.get())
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
    fun `revocar durante la cola impide procesar el siguiente elemento`() {
        // Cola REAL (la misma clase que usa DashboardScreen): 3 imágenes,
        // la primera se procesa con consentimiento; al revocar a media
        // cola el siguiente elemento no sale ni llega al analizador.
        val uriA = Uri.parse("content://test/img/a")
        val uriB = Uri.parse("content://test/img/b")
        val uriC = Uri.parse("content://test/img/c")
        val queue = ScanQueue { settings.ticketScanConsent.value }

        vm.setTicketScanConsent(true)
        val first = queue.enqueue(listOf(uriA to uriA, uriB to uriB, uriC to uriC))
        assertEquals(uriA, first?.first)
        runBlocking { vm.analyzeTicket("QUJD", "image/jpeg") }
        assertEquals(1, analyzerCalls.get())

        // Revocación con dos elementos pendientes.
        vm.setTicketScanConsent(false)
        assertNull(queue.advance())
        assertTrue(queue.remaining.isEmpty())
        assertNull(queue.advance())
        assertEquals(1, analyzerCalls.get())
    }

    @Test
    fun `la cola respeta el consentimiento al encolar`() {
        val uri = Uri.parse("content://test/img/1")
        val queue = ScanQueue { settings.ticketScanConsent.value }
        assertNull(queue.enqueue(listOf(uri to uri)))
        assertTrue(queue.remaining.isEmpty())
    }

    @Test
    fun `ACTION_SEND sin consentimiento retiene solo la referencia del URI`() {
        // La extracción del intent solo lee extras; la importación (que
        // lee/copia contenido) no se ejecuta sin consentimiento.
        val uri = Uri.parse("content://other.app/photos/1")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
        }
        val sources = sharedImageUris(intent)
        assertEquals(listOf(uri), sources)

        val importCalls = AtomicInteger(0)
        val gate = productionGate { importCalls.incrementAndGet() }
        gate.onSharedImages(sources)
        assertEquals(0, importCalls.get())
        assertEquals(listOf(uri), gate.pendingConsent)
    }

    @Test
    fun `ACTION_SEND_MULTIPLE sin consentimiento no importa ninguna imagen`() {
        val uris = arrayListOf(
            Uri.parse("content://other.app/photos/1"),
            Uri.parse("content://other.app/photos/2")
        )
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
        val sources = sharedImageUris(intent)
        assertEquals(2, sources.size)

        val importCalls = AtomicInteger(0)
        val gate = productionGate { importCalls.incrementAndGet() }
        gate.onSharedImages(sources)
        assertEquals(0, importCalls.get())
        assertEquals(sources, gate.pendingConsent)
    }

    /**
     * Gate cableado EXACTAMENTE como en MainActivity: consent y
     * grantConsent van contra el SettingsRepository real. Así el test
     * ejercita el callback de producción completo (persistir →
     * importar), no una simulación.
     */
    private fun productionGate(import: (List<Uri>) -> Unit) = SharedImageGate(
        consent = { settings.ticketScanConsent.value },
        grantConsent = { settings.setTicketScanConsent(true) },
        import = import
    )

    @Test
    fun `aceptar tras compartir persiste consentimiento e importa`() {
        val captured = mutableListOf<List<Uri>>()
        val gate = productionGate { captured += it }
        val uris = listOf(Uri.parse("content://other.app/photos/1"))

        gate.onSharedImages(uris)
        assertEquals(0, captured.size)
        assertFalse(settings.ticketScanConsent.value)

        // Aceptar el diálogo = onConsentAnswer(true): la aceptación debe
        // persistir el consentimiento ANTES de importar, o la cola
        // descartaría las imágenes recién copiadas.
        gate.onConsentAnswer(true)
        assertTrue(settings.ticketScanConsent.value)
        assertEquals(listOf(uris), captured)
        assertNull(gate.pendingConsent)

        // La cola real acepta el primer elemento: no se pierde nada.
        val queue = ScanQueue { settings.ticketScanConsent.value }
        val pair = uris.first() to uris.first()
        assertEquals(pair, queue.enqueue(listOf(pair)))
    }

    @Test
    fun `rechazar tras compartir no importa y deja el consentimiento apagado`() {
        val importCalls = AtomicInteger(0)
        val gate = productionGate { importCalls.incrementAndGet() }
        gate.onSharedImages(listOf(Uri.parse("content://other.app/photos/1")))

        gate.onConsentAnswer(false)
        assertEquals(0, importCalls.get())
        assertNull(gate.pendingConsent)
        assertFalse(settings.ticketScanConsent.value)

        // Y la cola sigue rechazando: las referencias no llegan a nada.
        val queue = ScanQueue { settings.ticketScanConsent.value }
        val pair = Uri.parse("content://x/1") to Uri.parse("content://x/1")
        assertNull(queue.enqueue(listOf(pair)))
    }

    @Test
    fun `compartir con consentimiento previo importa directamente`() {
        val imported = mutableListOf<List<Uri>>()
        val gate = productionGate { imported += it }
        vm.setTicketScanConsent(true)
        val uris = listOf(Uri.parse("content://other.app/photos/9"))
        gate.onSharedImages(uris)
        assertEquals(listOf(uris), imported)
        assertNull(gate.pendingConsent)
    }
}
