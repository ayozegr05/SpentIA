package com.spentia.app.ui.util

import com.spentia.app.data.money.MoneyParser

/**
 * Mensaje de error visible para un resultado de [MoneyParser] que no es
 * [MoneyParser.Result.Valid]. Devuelve null para valores aceptables:
 * un campo opcional vacío o un importe válido.
 */
fun amountErrorMessage(
    result: MoneyParser.Result,
    required: Boolean = true
): String? = when (result) {
    is MoneyParser.Result.Valid -> null
    MoneyParser.Result.Empty ->
        if (required) "Introduce un importe" else null
    MoneyParser.Result.Ambiguous ->
        "Importe ambiguo: escribe los decimales (p. ej. 12,34)"
    MoneyParser.Result.OutOfRange ->
        "Importe demasiado grande"
    MoneyParser.Result.Invalid ->
        "Importe no válido: revisa separadores y decimales"
}
