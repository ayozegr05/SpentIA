package com.spentia.app.ui.navigation

sealed class Screen(val route: String, val label: String) {
    data object Dashboard : Screen("dashboard", "Inicio")
    data object Rules : Screen("rules", "Reglas")
    data object Chat : Screen("chat", "Asistente")
    data object Categories : Screen("categories", "Categorías")
    data object Trips : Screen("trips", "Viajes")
    data object Annual : Screen("annual", "Resumen anual")
    data object Ajustes : Screen("ajustes", "Ajustes")
    data object CsvImport : Screen("csvImport", "Importar CSV")
    data object Recon : Screen("recon", "Conciliaciones")
}
