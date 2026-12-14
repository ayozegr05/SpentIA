package com.spentia.app.scanbench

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
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ScanBenchActivity : ComponentActivity() {

    private val jsonPrompt =
        "Read this receipt image and reply ONLY with JSON: " +
            "{\"merchant\": string|null, \"total\": number|null, " +
            "\"currency\": \"EUR|USD|GBP\"|null, \"date\": \"YYYY-MM-DD\"|null, " +
            "\"direction\": \"INCOME|EXPENSE\"|null}. No markdown."

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                var log by remember { mutableStateOf("Local scan bench (debug only)\n") }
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
                    if (uri != null) run("picked image -> OCR+parser") {
                        val image = withContext(Dispatchers.IO) {
                            InputImage.fromFilePath(this@ScanBenchActivity, uri)
                        }
                        val bmp = withContext(Dispatchers.IO) {
                            val r = com.google.mlkit.vision.text.TextRecognition
                                .getClient(
                                    com.google.mlkit.vision.text.latin
                                        .TextRecognizerOptions.DEFAULT_OPTIONS
                                )
                            val res = com.google.android.gms.tasks.Tasks
                                .await(r.process(image))
                            res.textBlocks.flatMap { it.lines }.map { it.text }
                        }
                        append("OCR lines: ${bmp.size}")
                        bmp.forEach { append("  $it") }
                        val parsed = TicketParser.parse(
                            bmp.joinToString("\n"),
                            listOf("Ocio", "Alimentación", "Transporte")
                        )
                        appendParsed(append, parsed)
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
                                            append("    ${it.field}: ${it.outcome} ${it.detail}")
                                        }
                                    }
                                    append("-- totals --")
                                    TicketScorer.scoreAll(results).forEach {
                                        append(
                                            "  ${it.key}: ${it.value}"
                                        )
                                    }
                                }
                            }
                        ) { Text("Parser") }
                        Button(
                            enabled = !running,
                            onClick = {
                                run("OCR bench (rendered synthetic)") {
                                    val cases = BenchCorpus.cases().take(5)
                                    var initMs = 0L
                                    cases.forEachIndexed { i, c ->
                                        val bmp = SyntheticTicketRenderer.render(
                                            c.ocrText
                                        )
                                        val t0 = System.currentTimeMillis()
                                        val lines = OcrBench.recognizeLines(bmp)
                                        val ms = System.currentTimeMillis() - t0
                                        if (i == 0) initMs = ms
                                        append(
                                            "- ${c.name}: ${lines.size} lines, ${ms}ms"
                                        )
                                        val parsed = TicketParser.parse(
                                            lines.joinToString("\n"), c.categories
                                        )
                                        TicketScorer.scoreCase(c, parsed).fields
                                            .filter { it.outcome != FieldOutcome.HIT }
                                            .forEach {
                                                append(
                                                    "    ${it.field}: ${it.outcome} ${it.detail}"
                                                )
                                            }
                                    }
                                    append("init+cold ms=$initMs")
                                }
                            }
                        ) { Text("OCR") }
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
                                run("GenAI describe (synthetic ticket)") {
                                    val bmp = SyntheticTicketRenderer.render(
                                        BenchCorpus.cases().first().ocrText
                                    )
                                    val t0 = System.currentTimeMillis()
                                    append(
                                        GenAiBench.describeImage(bmp, jsonPrompt)
                                    )
                                    append(
                                        "ms=${System.currentTimeMillis() - t0}"
                                    )
                                }
                            }
                        ) { Text("Nano img") }
                        Button(
                            enabled = !running,
                            onClick = {
                                run("GenAI download") {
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
}

private fun appendParsed(append: (String) -> Unit, p: ParsedTicket) {
    append("parsed:")
    append("  merchant=${TicketScorer.formatField(p.merchant)}")
    append("  totalCents=${TicketScorer.formatField(p.totalCents)}")
    append("  currency=${TicketScorer.formatField(p.currency)}")
    append("  date=${TicketScorer.formatField(p.date)}")
    append("  time=${TicketScorer.formatField(p.time)}")
    append("  category=${TicketScorer.formatField(p.category)}")
    append("  payMethod=${TicketScorer.formatField(p.payMethod)}")
    append("  direction=${TicketScorer.formatField(p.direction)}")
    append("  installment=${TicketScorer.formatField(p.installment)}")
}
