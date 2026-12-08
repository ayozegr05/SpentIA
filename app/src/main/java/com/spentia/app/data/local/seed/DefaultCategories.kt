package com.spentia.app.data.local.seed

import com.spentia.app.data.local.entity.CategoryEntity

object DefaultCategories {
    val list = listOf(
        CategoryEntity(name = "Café", icon = "coffee", colorHex = "#8D6E63"),
        CategoryEntity(name = "Gasolina", icon = "local_gas_station", colorHex = "#EF6C00"),
        CategoryEntity(name = "Ocio", icon = "sports_esports", colorHex = "#7B1FA2"),
        CategoryEntity(name = "Crossfit", icon = "fitness_center", colorHex = "#C62828"),
        CategoryEntity(name = "Supermercado", icon = "shopping_cart", colorHex = "#2E7D32"),
        CategoryEntity(name = "Restaurantes", icon = "restaurant", colorHex = "#F9A825"),
        CategoryEntity(name = "Transporte", icon = "directions_car", colorHex = "#1565C0"),
        CategoryEntity(name = "Suscripciones", icon = "autorenew", colorHex = "#00838F"),
        CategoryEntity(name = "Salud", icon = "add", colorHex = "#43A047"),
        CategoryEntity(name = "Trabajo", icon = "work", colorHex = "#3949AB"),
        CategoryEntity(name = "Ropa", icon = "dry_cleaning", colorHex = "#D81B60"),
        CategoryEntity(name = "Intereses", icon = "percent", colorHex = "#00ACC1"),
        CategoryEntity(name = "Estudios", icon = "school", colorHex = "#00796B"),
        CategoryEntity(name = "Viajes", icon = "flight", colorHex = "#29B6F6"),
        CategoryEntity(name = "Inversiones", icon = "savings", colorHex = "#F48FB1"),
        CategoryEntity(name = "Nómina", icon = "receipt", colorHex = "#FFD600"),
        CategoryEntity(name = "Otros", icon = "category", colorHex = "#546E7A")
    )
}
