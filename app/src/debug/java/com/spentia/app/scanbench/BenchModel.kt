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
    val installment: BenchField<Boolean> = BenchField.unknown()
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

enum class FieldOutcome {
    HIT, APPROX, MISS, CORRECT_UNKNOWN, WRONG_VALUE, MISS_UNKNOWN
}

data class FieldResult(val field: String, val outcome: FieldOutcome, val detail: String)

data class CaseResult(val caseName: String, val fields: List<FieldResult>)

data class BenchStats(
    val hits: Int = 0,
    val approx: Int = 0,
    val misses: Int = 0,
    val correctUnknowns: Int = 0,
    val wrongValues: Int = 0,
    val missUnknowns: Int = 0
) {
    fun add(o: FieldOutcome) = when (o) {
        FieldOutcome.HIT -> copy(hits = hits + 1)
        FieldOutcome.APPROX -> copy(approx = approx + 1)
        FieldOutcome.MISS -> copy(misses = misses + 1)
        FieldOutcome.CORRECT_UNKNOWN -> copy(correctUnknowns = correctUnknowns + 1)
        FieldOutcome.WRONG_VALUE -> copy(wrongValues = wrongValues + 1)
        FieldOutcome.MISS_UNKNOWN -> copy(missUnknowns = missUnknowns + 1)
    }
}
