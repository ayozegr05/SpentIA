package com.spentia.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.Rule
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.spentia.app.ui.categories.CategoriesScreen
import com.spentia.app.ui.chat.ChatScreen
import com.spentia.app.ui.dashboard.DashboardScreen
import com.spentia.app.ui.navigation.Screen
import com.spentia.app.ui.onboarding.OnboardingScreen
import com.spentia.app.ui.rules.RulesScreen
import com.spentia.app.ui.settings.AjustesScreen
import com.spentia.app.ui.theme.SpentIATheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        val highlightExpenseId =
            intent.getLongExtra(com.spentia.app.core.CaptureNotifier.EXTRA_EXPENSE_ID, -1L)
        setContent {
            SpentIATheme {
                val app = LocalContext.current.applicationContext as SpentIAApp
                val onboardingDone by app.settingsRepository.onboardingDone.collectAsState()
                if (onboardingDone) {
                    SpentIARoot(highlightExpenseId)
                } else {
                    OnboardingScreen(onFinish = { app.settingsRepository.setOnboardingDone() })
                }
            }
        }
    }
}

@Composable
fun SpentIARoot(highlightExpenseId: Long = -1L) {
    val navController = rememberNavController()
    val items = listOf(
        Screen.Dashboard to Icons.Default.Home,
        Screen.Rules to Icons.AutoMirrored.Filled.Rule,
        Screen.Chat to Icons.AutoMirrored.Filled.Chat
    )

    Scaffold(
        bottomBar = {
            NavigationBar {
                val navBackStackEntry by navController.currentBackStackEntryAsState()
                val currentRoute = navBackStackEntry?.destination?.route
                items.forEach { (screen, icon) ->
                    NavigationBarItem(
                        icon = { Icon(icon, contentDescription = screen.label) },
                        label = { Text(screen.label) },
                        selected = currentRoute == screen.route,
                        onClick = {
                            if (!navController.popBackStack(screen.route, inclusive = false)) {
                                navController.navigate(screen.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        }
                    )
                }
            }
        }
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = Screen.Dashboard.route,
            modifier = Modifier.padding(padding)
        ) {
            composable(Screen.Dashboard.route) {
                DashboardScreen(
                    onOpenSettings = { navController.navigate(Screen.Ajustes.route) },
                    highlightExpenseId = highlightExpenseId
                )
            }
            composable(Screen.Rules.route) {
                RulesScreen(
                    onManageCategories = { navController.navigate(Screen.Categories.route) }
                )
            }
            composable(Screen.Chat.route) { ChatScreen() }
            composable(Screen.Categories.route) {
                CategoriesScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.Ajustes.route) {
                AjustesScreen(onBack = { navController.popBackStack() })
            }
        }
    }
}
