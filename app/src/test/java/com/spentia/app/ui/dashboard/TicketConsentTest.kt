package com.spentia.app.ui.dashboard

import android.content.Intent
import android.net.Uri
import androidx.room.Room
import com.spentia.app.core.ScanQueue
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
 * Route selection for the ticket scanner — LOCAL-FIRST.
 * `ticketScanConsent` is a cloud opt-in only: every scan starts
 * on-device (ML Kit + deterministic parser), and the cloud is used
 * solely when the user explicitly asks for it on that analysis
 * (`preferCloud`) AND consent is granted. Persisted consent alone
 * never routes an image out. Fake extractors count invocations to
 * prove no cloud call happens without an explicit request — no real
 * tickets, no network, no credentials. Fully synthetic.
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
    fun `la ruta local es el default aunque el consentimiento esté concedido`() = runBlocking {
        // Consent persistido ≠ auto-nube: un análisis normal sigue
        // saliendo por local.
        vm.setTicketScanConsent(true)
        val result = vm.analyzeTicket("QUJD", "image/jpeg")
        assertEquals(TicketRoute.LOCAL_OCR, result.getOrNull()?.route)
        assertEquals(1, localCalls.get())
        assertEquals(0, cloudCalls.get())
    }

    @Test
    fun `la nube solo entra con elección explícita y consentimiento`() = runBlocking {
        vm.setTicketScanConsent(true)
        val result = vm.analyzeTicket("QUJD", "image/jpeg", preferCloud = true)
        assertTrue(result.isSuccess)
        assertEquals(TicketRoute.CLOUD_GEMINI, result.getOrNull()?.route)
        assertEquals("CloudMart", result.getOrNull()?.ticket?.merchant?.value)
        assertEquals("fake-model", result.getOrNull()?.modelUsed)
        assertEquals(1, cloudCalls.get())
        assertEquals(0, localCalls.get())
    }

    @Test
    fun `pedir la nube sin consentimiento cae a local — nunca hay egress`() = runBlocking {
        assertFalse(settings.ticketScanConsent.value)
        val result = vm.analyzeTicket("QUJD", "image/jpeg", preferCloud = true)
        assertTrue(result.isSuccess)
        assertEquals(TicketRoute.LOCAL_OCR, result.getOrNull()?.route)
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
    fun `revocar a mitad de uso impide cualquier llamada a la nube`() = runBlocking {
        // Con consentimiento + petición explícita va a la nube; al
        // revocar, la MISMA petición explícita cae a la ruta local —
        // el consentimiento se evalúa en cada llamada.
        vm.setTicketScanConsent(true)
        assertEquals(
            TicketRoute.CLOUD_GEMINI,
            vm.analyzeTicket("QUJD", "image/jpeg", preferCloud = true)
                .getOrNull()?.route
        )
        assertEquals(1, cloudCalls.get())

        vm.setTicketScanConsent(false)
        assertEquals(
            TicketRoute.LOCAL_OCR,
            vm.analyzeTicket("QUJD", "image/jpeg", preferCloud = true)
                .getOrNull()?.route
        )
        assertEquals(1, cloudCalls.get())
        assertEquals(1, localCalls.get())
    }

    @Test
    fun `la cola procesa siempre y respeta el orden`() {
        // Cola REAL (la misma clase que usa DashboardScreen): sin
        // consentimiento también encola — la lectura en el dispositivo
        // no envía nada.
        val uri1 = Uri.parse("content://test/img/1")
        val uri2 = Uri.parse("content://test/img/2")
        val queue = ScanQueue()
        assertEquals(uri1, queue.enqueue(listOf(uri1 to uri1, uri2 to uri2))?.first)
        assertEquals(uri2, queue.advance()?.first)
        assertNull(queue.advance())
    }

    @Test
    fun `ACTION_SEND extrae solo referencias — nunca abre el contenido`() {
        // La extracción del intent solo lee extras; la importación que
        // lee/copia contenido es un paso separado y siempre local.
        val uri = Uri.parse("content://other.app/photos/1")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
        }
        assertEquals(listOf(uri), sharedImageUris(intent))
    }

    @Test
    fun `ACTION_SEND_MULTIPLE extrae todas las referencias`() {
        val uris = arrayListOf(
            Uri.parse("content://other.app/photos/1"),
            Uri.parse("content://other.app/photos/2")
        )
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
        assertEquals(uris.toList(), sharedImageUris(intent))
    }
}
