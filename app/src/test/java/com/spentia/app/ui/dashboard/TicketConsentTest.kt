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
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.data.repository.TripRepository
import com.spentia.app.tickets.ParsedTicket
import com.spentia.app.tickets.TicketExtraction
import com.spentia.app.tickets.TicketField
import com.spentia.app.tickets.TicketRoute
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Route selection for the ticket scanner (S1+S2). `ticketScanConsent`
 * is now a CLOUD opt-in: with it the image goes to Gemini, without it
 * everything is read on-device (ML Kit + deterministic parser). All
 * image routes (camera, gallery multi-pick, ACTION_SEND/SEND_MULTIPLE
 * share) funnel through `DashboardViewModel.analyzeTicket`, so fake
 * extractors that count invocations prove zero cloud calls happen
 * without consent — no real tickets, no network, no credentials.
 * Fully synthetic.
 */
@RunWith(RobolectricTestRunner::class)
class TicketConsentTest {

    private lateinit var db: SpentIADatabase
    private lateinit var settings: SettingsRepository
    private lateinit var vm: DashboardViewModel
    private val localCalls = AtomicInteger(0)
    private val cloudCalls = AtomicInteger(0)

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
        localCalls.set(0)
        cloudCalls.set(0)
        vm.localTicketExtractor = { _, _, _ ->
            localCalls.incrementAndGet()
            Result.success(
                TicketExtraction(
                    TicketRoute.LOCAL_OCR,
                    ParsedTicket(merchant = TicketField.of("LocalMart"))
                )
            )
        }
        vm.cloudTicketExtractor = { _, _, _ ->
            cloudCalls.incrementAndGet()
            Result.success(
                TicketExtraction(
                    TicketRoute.CLOUD_GEMINI,
                    ParsedTicket(merchant = TicketField.of("CloudMart")),
                    modelUsed = "fake-model"
                )
            )
        }
    }

    @After
    fun tearDown() {
        // No dejar preferencias escritas para el siguiente test.
        settings.setTicketScanConsent(false)
        db.close()
    }

    @Test
    fun `sin consentimiento se usa la ruta local y la nube nunca es llamada`() = runBlocking {
        assertFalse(settings.ticketScanConsent.value)
        val result = vm.analyzeTicket("QUJD", "image/jpeg")
        assertTrue(result.isSuccess)
        assertEquals(TicketRoute.LOCAL_OCR, result.getOrNull()?.route)
        assertEquals("LocalMart", result.getOrNull()?.ticket?.merchant?.value)
        assertEquals(1, localCalls.get())
        assertEquals(0, cloudCalls.get())
    }

    @Test
    fun `aceptar habilita la ruta nube`() = runBlocking {
        vm.setTicketScanConsent(true)
        val result = vm.analyzeTicket("QUJD", "image/jpeg")
        assertTrue(result.isSuccess)
        assertEquals(TicketRoute.CLOUD_GEMINI, result.getOrNull()?.route)
        assertEquals("CloudMart", result.getOrNull()?.ticket?.merchant?.value)
        assertEquals("fake-model", result.getOrNull()?.modelUsed)
        assertEquals(1, cloudCalls.get())
        assertEquals(0, localCalls.get())
    }

    @Test
    fun `rechazar no deja el consentimiento activado`() {
        // Rechazar el aviso = no escribir nada: el consentimiento sigue
        // desactivado (default) y el análisis usa la ruta local — la
        // nube no se toca.
        assertFalse(settings.ticketScanConsent.value)
        assertFalse(vm.ticketScanConsent.value)
        runBlocking {
            val result = vm.analyzeTicket("QUJD", "image/jpeg")
            assertTrue(result.isSuccess)
            assertEquals(TicketRoute.LOCAL_OCR, result.getOrNull()?.route)
        }
        assertEquals(1, localCalls.get())
        assertEquals(0, cloudCalls.get())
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
    fun `revocar a mitad de cola manda los elementos restantes por la ruta local`() {
        // Cola REAL (la misma clase que usa DashboardScreen): 3 imágenes,
        // la primera se procesa por la nube; al revocar, la cola sigue
        // alimentando elementos pero cada uno va por la ruta local — la
        // nube no recibe ni una llamada más.
        val uriA = Uri.parse("content://test/img/a")
        val uriB = Uri.parse("content://test/img/b")
        val uriC = Uri.parse("content://test/img/c")
        val queue = ScanQueue()

        vm.setTicketScanConsent(true)
        val first = queue.enqueue(listOf(uriA to uriA, uriB to uriB, uriC to uriC))
        assertEquals(uriA, first?.first)
        runBlocking {
            assertEquals(
                TicketRoute.CLOUD_GEMINI,
                vm.analyzeTicket("QUJD", "image/jpeg").getOrNull()?.route
            )
        }
        assertEquals(1, cloudCalls.get())

        // Revocación con dos elementos pendientes: salen por local.
        vm.setTicketScanConsent(false)
        assertEquals(uriB, queue.advance()?.first)
        runBlocking {
            assertEquals(
                TicketRoute.LOCAL_OCR,
                vm.analyzeTicket("QUJD", "image/jpeg").getOrNull()?.route
            )
        }
        assertEquals(uriC, queue.advance()?.first)
        runBlocking {
            assertEquals(
                TicketRoute.LOCAL_OCR,
                vm.analyzeTicket("QUJD", "image/jpeg").getOrNull()?.route
            )
        }
        assertNull(queue.advance())
        assertEquals(1, cloudCalls.get())
        assertEquals(2, localCalls.get())
    }

    @Test
    fun `la cola procesa siempre y respeta el orden`() {
        // Sin consentimiento la cola encola igualmente — la lectura en
        // el dispositivo no envía nada.
        val uri1 = Uri.parse("content://test/img/1")
        val uri2 = Uri.parse("content://test/img/2")
        val queue = ScanQueue()
        assertEquals(uri1, queue.enqueue(listOf(uri1 to uri1, uri2 to uri2))?.first)
        assertEquals(uri2, queue.advance()?.first)
        assertNull(queue.advance())
    }

    @Test
    fun `ACTION_SEND sin consentimiento retiene solo la referencia del URI`() {
        // La extracción del intent solo lee extras; la importación (que
        // lee/copia contenido) no se ejecuta hasta que el usuario
        // responde el aviso.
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
        // persistir el consentimiento ANTES de importar, así las
        // imágenes salen por la ruta nube.
        gate.onConsentAnswer(true)
        assertTrue(settings.ticketScanConsent.value)
        assertEquals(listOf(uris), captured)
        assertNull(gate.pendingConsent)

        // La cola real acepta el primer elemento: no se pierde nada.
        val queue = ScanQueue()
        val pair = uris.first() to uris.first()
        assertEquals(pair, queue.enqueue(listOf(pair)))
    }

    @Test
    fun `rechazar tras compartir importa para lectura local sin consentimiento`() {
        // "Ahora no" no descarta la imagen compartida: se importa y se
        // leerá en el dispositivo — nada sale del teléfono.
        val imported = mutableListOf<List<Uri>>()
        val gate = productionGate { imported += it }
        val uris = listOf(Uri.parse("content://other.app/photos/1"))
        gate.onSharedImages(uris)

        gate.onConsentAnswer(false)
        assertEquals(listOf(uris), imported)
        assertNull(gate.pendingConsent)
        assertFalse(settings.ticketScanConsent.value)

        // Y el análisis posterior va por la ruta local, nunca a la nube.
        runBlocking {
            assertEquals(
                TicketRoute.LOCAL_OCR,
                vm.analyzeTicket("QUJD", "image/jpeg").getOrNull()?.route
            )
        }
        assertEquals(0, cloudCalls.get())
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
