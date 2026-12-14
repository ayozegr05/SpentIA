package com.spentia.app.scanbench

enum class FieldStatus { VALUE, UNKNOWN, INFERRED }

data class BenchField<T>(
    val status: FieldStatus,
    val value: T? = null
) {
    val isUnknown: Boolean get() = status == FieldStatus.UNKNOWN
    val inferred: Boolean get() = status == FieldStatus.INFERRED

    companion object {
        fun <T> unknown() = BenchField<T>(FieldStatus.UNKNOWN)
        fun <T> of(value: T) = BenchField(FieldStatus.VALUE, value)
        fun <T> inferred(value: T) = BenchField(FieldStatus.INFERRED, value)
    }
}

data class ParsedTicket(
    val merchant: BenchField<String> = BenchField.unknown(),
    val totalCents: BenchField<Long> = BenchField.unknown(),
    val currency: BenchField<String> = BenchField.unknown(),
    val date: BenchField<String> = BenchField.unknown(),
    val time: BenchField<String> = BenchField.unknown(),
    val category: BenchField<String> = BenchField.unknown(),
    val payMethod: BenchField<String> = BenchField.unknown(),
    val direction: BenchField<String> = BenchField.unknown(),
    val installment: BenchField<Boolean> = BenchField.unknown(),
    /**
     * Heuristic candidate (largest unlabeled amount) kept for display
     * only — NOT scored. totalCents stays UNKNOWN without labeled
     * evidence.
     */
    val totalCandidateCents: Long? = null
)

data class ExpectedFields(
    val merchant: String? = null,
    val totalCents: Long? = null,
    val currency: String? = null,
    val date: String? = null,
    val time: String? = null,
    val category: String? = null,
    val payMethod: String? = null,
    val direction: String? = null,
    val installment: Boolean? = null
)

data class BenchCase(
    val name: String,
    val ocrText: String,
    val expected: ExpectedFields,
    val categories: List<String> = emptyList()
)

/**
 * Field verdicts, per the audit-corrected semantics:
 * - expected value + equal actual      -> HIT
 * - expected value + close actual      -> APPROX
 * - expected value + wrong actual      -> WRONG_VALUE (incorrect extraction)
 * - expected value + unknown actual    -> MISS (missed extraction)
 * - expected unknown + invented value  -> UNSUPPORTED
 * - expected unknown + inferred value  -> INFERRED (flagged guess, reported apart)
 * - expected unknown + unknown actual  -> CORRECT_UNKNOWN (abstention)
 */
enum class FieldOutcome {
    HIT, APPROX, WRONG_VALUE, MISS, UNSUPPORTED, INFERRED, CORRECT_UNKNOWN
}

data class FieldResult(
    val field: String,
    val outcome: FieldOutcome,
    val detail: String,
    val inferred: Boolean = false
)

/**
 * A case that could not be processed at all (model unavailable, error,
 * invalid model output) is NOT scored — it is reported, never counted
 * as a correct extraction.
 */
enum class CaseStatus { COMPLETED, UNAVAILABLE, ERROR, INVALID_RESPONSE }

data class CaseResult(
    val caseName: String,
    val status: CaseStatus = CaseStatus.COMPLETED,
    val statusDetail: String = "",
    val fields: List<FieldResult> = emptyList()
)

data class BenchStats(
    val hits: Int = 0,
    val inferredHits: Int = 0,
    val approx: Int = 0,
    val wrongValues: Int = 0,
    val misses: Int = 0,
    val unsupported: Int = 0,
    val inferred: Int = 0,
    val correctUnknowns: Int = 0
) {
    /** Field-level evaluated answers (excludes abstentions). */
    val answered: Int get() =
        hits + inferredHits + approx + wrongValues + unsupported
    val total: Int get() = answered + misses + inferred + correctUnknowns

    /**
     * Inferred-but-correct answers are counted in [inferredHits],
     * never folded into confirmed [hits]. Inferred-and-wrong answers
     * stay in [wrongValues].
     */
    fun add(f: FieldResult) = when {
        f.outcome == FieldOutcome.HIT && f.inferred ->
            copy(inferredHits = inferredHits + 1)
        f.outcome == FieldOutcome.HIT -> copy(hits = hits + 1)
        f.outcome == FieldOutcome.APPROX -> copy(approx = approx + 1)
        f.outcome == FieldOutcome.WRONG_VALUE -> copy(wrongValues = wrongValues + 1)
        f.outcome == FieldOutcome.MISS -> copy(misses = misses + 1)
        f.outcome == FieldOutcome.UNSUPPORTED -> copy(unsupported = unsupported + 1)
        f.outcome == FieldOutcome.INFERRED -> copy(inferred = inferred + 1)
        f.outcome == FieldOutcome.CORRECT_UNKNOWN ->
            copy(correctUnknowns = correctUnknowns + 1)
        else -> this
    }

    override fun toString(): String =
        "hit=$hits inferredHit=$inferredHits approx=$approx " +
            "wrong=$wrongValues miss=$misses unsupported=$unsupported " +
            "inferred=$inferred correctUnknown=$correctUnknowns n=$total"
}
