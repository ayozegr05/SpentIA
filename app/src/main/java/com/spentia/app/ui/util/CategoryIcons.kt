package com.spentia.app.ui.util

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.BakeryDining
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Checkroom
import androidx.compose.material.icons.filled.Coffee
import androidx.compose.material.icons.filled.DirectionsBus
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.DryCleaning
import androidx.compose.material.icons.filled.ElectricBolt
import androidx.compose.material.icons.filled.Fastfood
import androidx.compose.material.icons.filled.FitnessCenter
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocalBar
import androidx.compose.material.icons.filled.LocalGasStation
import androidx.compose.material.icons.filled.LocalPharmacy
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.MedicalServices
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Percent
import androidx.compose.material.icons.filled.Pets
import androidx.compose.material.icons.filled.Receipt
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.Savings
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.SportsSoccer
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.Work
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector

object CategoryIcons {

    data class Entry(val name: String, val icon: ImageVector)

    val all = listOf(
        Entry("coffee", Icons.Filled.Coffee),
        Entry("local_gas_station", Icons.Filled.LocalGasStation),
        Entry("sports_esports", Icons.Filled.SportsEsports),
        Entry("fitness_center", Icons.Filled.FitnessCenter),
        Entry("shopping_cart", Icons.Filled.ShoppingCart),
        Entry("restaurant", Icons.Filled.Restaurant),
        Entry("directions_car", Icons.Filled.DirectionsCar),
        Entry("autorenew", Icons.Filled.Autorenew),
        Entry("fastfood", Icons.Filled.Fastfood),
        Entry("local_bar", Icons.Filled.LocalBar),
        Entry("movie", Icons.Filled.Movie),
        Entry("flight", Icons.Filled.Flight),
        Entry("home", Icons.Filled.Home),
        Entry("school", Icons.Filled.School),
        Entry("medical_services", Icons.Filled.MedicalServices),
        Entry("local_pharmacy", Icons.Filled.LocalPharmacy),
        Entry("add", Icons.Filled.Add),
        Entry("pets", Icons.Filled.Pets),
        Entry("music_note", Icons.Filled.MusicNote),
        Entry("menu_book", Icons.AutoMirrored.Filled.MenuBook),
        Entry("wifi", Icons.Filled.Wifi),
        Entry("smartphone", Icons.Filled.Smartphone),
        Entry("shopping_bag", Icons.Filled.ShoppingBag),
        Entry("savings", Icons.Filled.Savings),
        Entry("receipt", Icons.Filled.Receipt),
        Entry("directions_bus", Icons.Filled.DirectionsBus),
        Entry("electric_bolt", Icons.Filled.ElectricBolt),
        Entry("water_drop", Icons.Filled.WaterDrop),
        Entry("sports_soccer", Icons.Filled.SportsSoccer),
        Entry("bakery_dining", Icons.Filled.BakeryDining),
        Entry("work", Icons.Filled.Work),
        Entry("checkroom", Icons.Filled.Checkroom),
        Entry("dry_cleaning", Icons.Filled.DryCleaning),
        Entry("percent", Icons.Filled.Percent),
        Entry("category", Icons.Filled.Category)
    )

    fun forName(name: String?): ImageVector =
        all.firstOrNull { it.name == name }?.icon ?: Icons.Filled.Category
}

object CategoryColors {

    val palette = listOf(
        "#8D6E63", "#EF6C00", "#7B1FA2", "#C62828", "#2E7D32",
        "#F9A825", "#1565C0", "#00838F", "#546E7A", "#D81B60",
        "#5E35B1", "#43A047", "#F4511E", "#3949AB", "#00ACC1"
    )

    fun parse(hex: String): Color =
        runCatching { Color(android.graphics.Color.parseColor(hex)) }
            .getOrDefault(Color(0xFF546E7A))
}
