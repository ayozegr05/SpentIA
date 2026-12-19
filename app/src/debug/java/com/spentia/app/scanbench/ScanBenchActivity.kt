package com.spentia.app.scanbench

import com.spentia.app.tickets.ParsedTicket
import com.spentia.app.tickets.TicketParser
import com.spentia.app.tickets.TicketField

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class ScanBenchActivity : ComponentActivity() {

    private val benchCategories = listOf("Ocio", "Alimentación", "Transporte")

    /** Single reused OCR client for the whole bench session. */
    private val ocr = OcrBench()

    private fun elapsedMs(t0: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                var log by remember {
                    mutableStateOf(
                        "Local scan bench (debug only)\n" +
                            "Buttons 1-4 run fully offline once the Nano " +
                            "model is provisioned; 'Nano dl' needs network.\n"
                    )
                }
                var running by remember { mutableStateOf(false) }
                val scope = rememberCoroutineScope()
                val append: (String) -> Unit = { log += it + "\n" }
                fun run(name: String, block: suspend () -> Unit) {
                    if (running) return
                    running = true
                    scope.launch {
                        append("=== $name ===")
                        runCatching { block() }
                            .onFailure { append("ERROR: ${it.message}") }
                        running = false
                    }
                }
                val picker = rememberLauncherForActivityResult(
                    ActivityResultContracts.PickVisualMedia()
                ) { uri ->
                    if (uri != null) run("picked image -> OCR + Nano (same input)") {
                        val bmp = decodeBitmap(uri)
                        if (bmp == null) {
                            append("could not decode image")
                            return@run
                        }
                        runBothRoutes(append, bmp, "user_image", benchCategories)
                    }
                }

                Column(
                    Modifier.fillMaxSize().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !running,
                            onClick = {
                                run("parser bench (synthetic text)") {
                                    val results = BenchCorpus.cases().map {
                                        TicketScorer.scoreCase(
                                            it,
                                            TicketParser.parse(
                                                it.ocrText, it.categories
                                            )
                                        )
                                    }
                                    results.forEach { r ->
                                        append("- ${r.caseName}")
                                        r.fields.forEach {
                                            append(
                                                "    ${it.field}: " +
                                                    "${it.outcome} ${it.detail}"
                                            )
                                        }
                                    }
                                    append("-- totals --")
                                    TicketScorer.scoreAll(results).forEach {
                                        append("  ${it.key}: ${it.value}")
                                    }
                                }
                            }
                        ) { Text("Parser") }
                        Button(
                            enabled = !running,
                            onClick = {
                                run("parity bench: OCR + Nano, same images") {
                                    val ocrResults = mutableListOf<CaseResult>()
                                    val nanoResults = mutableListOf<CaseResult>()
                                    val cases = BenchCorpus.cases()
                                    cases.forEachIndexed { i, c ->
                                        val bmp = SyntheticTicketRenderer
                                            .render(c.ocrText)
                                        val tag = if (i == 0) "cold" else "warm"
                                        val (ocrRes, ocrMs) = runOcrRoute(c, bmp)
                                        val t0 = System.nanoTime()
                                        val nanoOutcome = GenAiBench.extractTicket(bmp)
                                        val nanoMs = elapsedMs(t0)
                                        val nanoRes = scoreNano(c, nanoOutcome)
                                        ocrResults += ocrRes
                                        nanoResults += nanoRes
                                        append(
                                            "- ${c.name}: " +
                                                "ocr=${ocrMs}ms($tag) " +
                                                "nano=${nanoMs}ms e2e " +
                                                nanoStatusLabel(nanoOutcome)
                                        )
                                        reportNonHits(
                                            append, "ocr", ocrRes
                                        )
                                        reportNonHits(
                                            append, "nano", nanoRes
                                        )
                                    }
                                    append("-- totals [ocr] n=${ocrResults.size} --")
                                    TicketScorer.scoreAll(ocrResults).forEach {
                                        append("  ${it.key}: ${it.value}")
                                    }
                                    append("-- totals [nano] n=${nanoResults.size} --")
                                    TicketScorer.scoreAll(nanoResults).forEach {
                                        append("  ${it.key}: ${it.value}")
                                    }
                                    countByStatus(append, "ocr", ocrResults)
                                    countByStatus(append, "nano", nanoResults)
                                }
                            }
                        ) { Text("Bench") }
                        Button(
                            enabled = !running,
                            onClick = {
                                picker.launch(
                                    PickVisualMediaRequest(
                                        ActivityResultContracts.PickVisualMedia
                                            .ImageOnly
                                    )
                                )
                            }
                        ) { Text("Imagen") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !running,
                            onClick = {
                                run("GenAI status") {
                                    append("checkStatus: ${GenAiBench.statusName()}")
                                }
                            }
                        ) { Text("GenAI") }
                        Button(
                            enabled = !running,
                            onClick = {
                                run("GenAI model download (network)") {
                                    append(GenAiBench.downloadIfNeeded())
                                }
                            }
                        ) { Text("Nano dl") }
                    }
                    Text(
                        log,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState())
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        ocr.close()
        super.onDestroy()
    }

    private suspend fun decodeBitmap(uri: Uri): Bitmap? =
        withContext(Dispatchers.IO) {
            runCatching {
                contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it)
                }
            }.getOrNull()
        }

    private suspend fun runOcrRoute(
        c: BenchCase, bmp: Bitmap
    ): Pair<CaseResult, Long> {
        val t0 = System.nanoTime()
        val lines = ocr.recognizeLines(bmp)
        val ms = elapsedMs(t0)
        val parsed = TicketParser.parse(lines.joinToString("\n"), c.categories)
        return TicketScorer.scoreCase(c, parsed) to ms
    }

    private fun scoreNano(c: BenchCase, outcome: GenAiBench.Outcome): CaseResult =
        when (outcome) {
            is GenAiBench.Outcome.Parsed ->
                TicketScorer.scoreCase(c, outcome.ticket)
            is GenAiBench.Outcome.Unavailable ->
                TicketScorer.unprocessed(
                    c.name, CaseStatus.UNAVAILABLE, outcome.status
                )
            is GenAiBench.Outcome.Error ->
                TicketScorer.unprocessed(c.name, CaseStatus.ERROR, outcome.message)
            is GenAiBench.Outcome.Invalid ->
                TicketScorer.unprocessed(
                    c.name, CaseStatus.INVALID_RESPONSE,
                    "${outcome.reason}: ${outcome.raw}"
                )
        }

    private fun nanoStatusLabel(o: GenAiBench.Outcome): String = when (o) {
        is GenAiBench.Outcome.Parsed -> "parsed"
        is GenAiBench.Outcome.Unavailable -> "UNAVAILABLE:${o.status}"
        is GenAiBench.Outcome.Error -> "ERROR:${o.message}"
        is GenAiBench.Outcome.Invalid -> "INVALID:${o.reason}"
    }

    private suspend fun runBothRoutes(
        append: (String) -> Unit, bmp: Bitmap, label: String,
        categories: List<String>
    ) {
        val t0 = System.nanoTime()
        val lines = ocr.recognizeLines(bmp)
        val ocrMs = elapsedMs(t0)
        append("[ocr] ${lines.size} lines, ${ocrMs}ms")
        val parsed = TicketParser.parse(lines.joinToString("\n"), categories)
        val n0 = System.nanoTime()
        val nano = GenAiBench.extractTicket(bmp)
        val nanoMs = elapsedMs(n0)
        append("[nano] ${nanoMs}ms e2e ${nanoStatusLabel(nano)}")
        val nanoTicket = (nano as? GenAiBench.Outcome.Parsed)?.ticket
        append("-- field comparison ($label) --")
        printSideBySide(append, parsed, nanoTicket)
    }

    private fun printSideBySide(
        append: (String) -> Unit, ocr: ParsedTicket, nano: ParsedTicket?
    ) {
        fun <T> row(name: String, a: TicketField<T>, b: TicketField<T>?) {
            append(
                "  $name: ocr=${TicketScorer.formatField(a)} | nano=" +
                    (b?.let { TicketScorer.formatField(it) } ?: "n/a")
            )
        }
        row("merchant", ocr.merchant, nano?.merchant)
        row("totalCents", ocr.totalCents, nano?.totalCents)
        append(
            "  totalCandidateCents: ocr=${ocr.totalCandidateCents ?: "-"}" +
                " (heuristic, not scored)"
        )
        row("currency", ocr.currency, nano?.currency)
        row("date", ocr.date, nano?.date)
        row("time", ocr.time, nano?.time)
        row("category", ocr.category, nano?.category)
        row("payMethod", ocr.payMethod, nano?.payMethod)
        row("direction", ocr.direction, nano?.direction)
        row("installment", ocr.installment, nano?.installment)
    }

    private fun reportNonHits(
        append: (String) -> Unit, route: String, r: CaseResult
    ) {
        if (r.status != CaseStatus.COMPLETED) {
            append("    [$route] ${r.status}: ${r.statusDetail}")
            return
        }
        r.fields.filter { it.outcome != FieldOutcome.HIT }
            .forEach {
                append("    [$route] ${it.field}: ${it.outcome} ${it.detail}")
            }
    }

    private fun countByStatus(
        append: (String) -> Unit, route: String, results: List<CaseResult>
    ) {
        val counts = results.groupingBy { it.status }.eachCount()
        append(
            "  [$route] cases: " + counts.entries.joinToString(" ") {
                "${it.key}=${it.value}"
            }
        )
    }
}
