package com.spentia.app

import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.spentia.app.data.repository.SettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import com.spentia.app.ui.categories.CategoriesScreen
import com.spentia.app.ui.chat.ChatScreen
import com.spentia.app.ui.dashboard.DashboardScreen
import com.spentia.app.ui.navigation.Screen
import com.spentia.app.ui.onboarding.OnboardingScreen
import com.spentia.app.ui.rules.RulesScreen
import com.spentia.app.ui.settings.AjustesScreen
import com.spentia.app.ui.trips.TripsScreen
import com.spentia.app.ui.annual.AnnualScreen
import com.spentia.app.ui.theme.SpentIATheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var settingsRepository: SettingsRepository

    private val highlightExpenseId = mutableLongStateOf(-1L)
    private val openAddExpense = mutableStateOf(false)

    /** Imagen compartida a la app: copia local para analizar + original para borrar. */
    private val sharedImage = mutableStateOf<List<Pair<Uri, Uri>>?>(null)

    // Imágenes compartidas a la espera del CONSENTIMIENTO del escáner:
    // solo referencias en memoria — no se lee, copia ni consulta nada
    // del URI hasta que el usuario acepta, y no se piden permisos de
    // fotos antes. Si la autorización temporal del URI caduca mientras
    // se muestra el aviso, la lectura falla y se pide compartir de nuevo.
    private val sharedPendingConsent = mutableStateOf<List<Uri>?>(null)

    // Imágenes compartidas a la espera del permiso de fotos (necesario
    // para localizar el original en la galería y poder borrarlo).
    private var pendingShared: List<Uri>? = null

    private val imagePermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            pendingShared?.let { processShared(it) }
            pendingShared = null
        }

    private val imagePermission =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
        else Manifest.permission.READ_EXTERNAL_STORAGE

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        setContent {
            SpentIATheme {
                val onboardingDone by settingsRepository.onboardingDone.collectAsState()
                if (onboardingDone) {
                    SpentIARoot(
                        highlightExpenseId = highlightExpenseId.longValue,
                        openAddExpense = openAddExpense.value,
                        onAddExpenseOpened = { openAddExpense.value = false },
                        sharedImage = sharedImage.value,
                        onSharedImageConsumed = { sharedImage.value = null },
                        sharedPendingConsent = sharedPendingConsent.value,
                        onSharedConsentAnswer = ::onSharedConsentAnswer
                    )
                } else {
                    OnboardingScreen(onFinish = { settingsRepository.setOnboardingDone() })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        val expenseId =
            intent.getLongExtra(com.spentia.app.core.CaptureNotifier.EXTRA_EXPENSE_ID, -1L)
        if (expenseId > 0) highlightExpenseId.longValue = expenseId
        if (intent.action == ACTION_ADD_EXPENSE) openAddExpense.value = true
        if (intent.type?.startsWith("image/") != true) return
        val sources: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            )
            Intent.ACTION_SEND_MULTIPLE ->
                if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }.orEmpty()
            else -> emptyList()
        }
        if (sources.isEmpty()) return
        // Puerta de consentimiento: sin aceptación previa no se toca
        // ningún URI (ni permiso de fotos, ni copia, ni consulta).
        if (!settingsRepository.ticketScanConsent.value) {
            sharedPendingConsent.value = sources
            return
        }
        routeShared(sources)
    }

    private fun routeShared(sources: List<Uri>) {
        val needsLookup = sources.any { quickMediaUri(it) == null }
        if (needsLookup &&
            checkSelfPermission(imagePermission) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingShared = sources
            imagePermLauncher.launch(imagePermission)
        } else {
            processShared(sources)
        }
    }

    /** Respuesta del aviso de consentimiento para imágenes compartidas. */
    private fun onSharedConsentAnswer(accepted: Boolean) {
        val sources = sharedPendingConsent.value
        sharedPendingConsent.value = null
        if (!accepted || sources == null) return
        routeShared(sources)
    }

    // El permiso de lectura de la URI es temporal: se copia a caché y se
    // resuelve ya la URI real de MediaStore del original (para papelera).
    private fun processShared(sources: List<Uri>) {
        lifecycleScope.launch {
            val copies = sources.mapNotNull { uri ->
                copySharedImage(uri)?.let { copy ->
                    copy to (withContext(Dispatchers.IO) { resolveOriginal(uri) } ?: uri)
                }
            }
            if (copies.isNotEmpty()) {
                sharedImage.value = copies
            } else {
                // La autorización temporal del URI caducó (p.ej. mientras
                // se mostraba el aviso de consentimiento).
                android.widget.Toast.makeText(
                    this@MainActivity,
                    "No se pudieron leer las imágenes. " +
                        "Compártelas o selecciónalas de nuevo.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /**
     * URI de MediaStore sin consultar la galería: ya es de MediaStore, o
     * la app que comparte la lleva codificada dentro (Google Fotos).
     */
    private fun quickMediaUri(uri: Uri): Uri? {
        if (uri.authority == MediaStore.AUTHORITY) return uri
        return Regex("""content://media/[^/]+/images/media/\d+""")
            .find(Uri.decode(uri.toString()))?.value?.let(Uri::parse)
    }

    /**
     * Galerías de fabricante (vivo, Samsung...) comparten con enlaces
     * propios que MediaStore no acepta para borrar: se busca en la galería
     * la foto con el mismo nombre y tamaño. Solo vale si hay UNA
     * coincidencia exacta, para no mandar nunca otra foto a la papelera.
     */
    private fun resolveOriginal(uri: Uri): Uri? {
        quickMediaUri(uri)?.let { return it }
        return runCatching {
            var name: String? = null
            var size: Long? = null
            contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0)
                    size = if (c.isNull(1)) null else c.getLong(1)
                }
            }
            val n = name ?: return null
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val sel = if (size != null)
                "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${MediaStore.Images.Media.SIZE} = ?"
            else "${MediaStore.Images.Media.DISPLAY_NAME} = ?"
            val args = listOfNotNull(n, size?.toString()).toTypedArray()
            contentResolver.query(
                collection, arrayOf(MediaStore.Images.Media._ID), sel, args, null
            )?.use { c ->
                if (c.count == 1 && c.moveToFirst()) {
                    ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)
                    )
                } else null
            }
        }.getOrNull()
    }

    private suspend fun copySharedImage(source: Uri): Uri? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(cacheDir, "shared").apply { mkdirs() }
            val file = File(dir, "shared_${System.nanoTime()}.jpg")
            contentResolver.openInputStream(source)?.use { input ->
                file.outputStream().use { input.copyTo(it) }
            } ?: return@runCatching null
            Uri.fromFile(file)
        }.getOrNull()
    }

    companion object {
        const val ACTION_ADD_EXPENSE = "com.spentia.app.ADD_EXPENSE"
    }
}

@Composable
fun SpentIARoot(
    highlightExpenseId: Long = -1L,
    openAddExpense: Boolean = false,
    onAddExpenseOpened: () -> Unit = {},
    sharedImage: List<Pair<Uri, Uri>>? = null,
    onSharedImageConsumed: () -> Unit = {},
    sharedPendingConsent: List<Uri>? = null,
    onSharedConsentAnswer: (Boolean) -> Unit = {}
) {
    val navController = rememberNavController()

    // Entradas externas (noti de captura, tile, shortcut, imagen
    // compartida): vuelven al dashboard aunque haya subpantalla encima.
    LaunchedEffect(highlightExpenseId, openAddExpense, sharedImage, sharedPendingConsent) {
        if (highlightExpenseId > 0 || openAddExpense || sharedImage != null ||
            sharedPendingConsent != null
        ) {
            navController.popBackStack(Screen.Dashboard.route, inclusive = false)
        }
    }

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
            composable(Screen.Dashboard.route) { entry ->
                val pendingMonth by entry.savedStateHandle
                    .getStateFlow<Long?>("monthOffset", null)
                    .collectAsState()
                DashboardScreen(
                    pendingMonthOffset = pendingMonth,
                    onMonthOffsetConsumed = {
                        entry.savedStateHandle["monthOffset"] = null
                    },
                    onOpenSettings = { navController.navigate(Screen.Ajustes.route) },
                    onOpenTrips = { navController.navigate(Screen.Trips.route) },
                    onOpenAnnual = { navController.navigate(Screen.Annual.route) },
                    highlightExpenseId = highlightExpenseId,
                    openAddExpense = openAddExpense,
                    onAddExpenseOpened = onAddExpenseOpened,
                    sharedImages = sharedImage,
                    onSharedImageConsumed = onSharedImageConsumed,
                    sharedPendingConsent = sharedPendingConsent,
                    onSharedConsentAnswer = onSharedConsentAnswer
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
            composable(Screen.Trips.route) {
                TripsScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.Annual.route) {
                AnnualScreen(
                    onBack = { navController.popBackStack() },
                    onOpenMonth = { year, monthIndex ->
                        val offset = java.time.temporal.ChronoUnit.MONTHS.between(
                            java.time.YearMonth.now(),
                            java.time.YearMonth.of(year, monthIndex + 1)
                        )
                        navController.getBackStackEntry(Screen.Dashboard.route)
                            .savedStateHandle["monthOffset"] = offset
                        navController.popBackStack()
                    }
                )
            }
            composable(Screen.Ajustes.route) {
                AjustesScreen(onBack = { navController.popBackStack() })
            }
        }
    }
}
