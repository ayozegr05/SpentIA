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
        CategoryEntity(name = "Salud", icon = "medical_services", colorHex = "#43A047"),
        CategoryEntity(name = "Cultura", icon = "movie", colorHex = "#5E35B1"),
        CategoryEntity(name = "Libros", icon = "menu_book", colorHex = "#F4511E"),
        CategoryEntity(name = "Videojuegos", icon = "sports_esports", colorHex = "#3949AB"),
        CategoryEntity(name = "Otros", icon = "category", colorHex = "#546E7A")
    )
}
