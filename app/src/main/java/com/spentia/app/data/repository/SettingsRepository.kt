package com.spentia.app.data.repository

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Ajustes de la app en SharedPreferences:
 * qué paquetes de pago escucha el NotificationListenerService.
 */
@Singleton
class SettingsRepository @Inject constructor(@ApplicationContext context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _paymentPackages = MutableStateFlow(loadPackages())
    val paymentPackages: StateFlow<Set<String>> = _paymentPackages.asStateFlow()

    private val _onboardingDone = MutableStateFlow(
        prefs.getBoolean(KEY_ONBOARDING, false)
    )
    val onboardingDone: StateFlow<Boolean> = _onboardingDone.asStateFlow()

    private val _ignoreKeywords = MutableStateFlow(
        prefs.getStringSet(KEY_IGNORE, null) ?: DEFAULT_IGNORE_KEYWORDS
    )
    val ignoreKeywords: StateFlow<Set<String>> = _ignoreKeywords.asStateFlow()

    // Consentimiento del escáner de tickets: por defecto NO. Sin él
    // ninguna imagen se lee, copia, codifica ni se envía a Gemini.
    // Revocable en cualquier momento desde Ajustes.
    private val _ticketScanConsent = MutableStateFlow(
        prefs.getBoolean(KEY_TICKET_CONSENT, false)
    )
    val ticketScanConsent: StateFlow<Boolean> = _ticketScanConsent.asStateFlow()

    fun setTicketScanConsent(granted: Boolean) {
        prefs.edit().putBoolean(KEY_TICKET_CONSENT, granted).apply()
        _ticketScanConsent.value = granted
    }

    fun addIgnoreKeyword(keyword: String) {
        if (keyword.isBlank()) return
        val updated = _ignoreKeywords.value + keyword.trim()
        prefs.edit().putStringSet(KEY_IGNORE, updated).apply()
        _ignoreKeywords.value = updated
    }

    fun removeIgnoreKeyword(keyword: String) {
        val updated = _ignoreKeywords.value - keyword
        prefs.edit().putStringSet(KEY_IGNORE, updated).apply()
        _ignoreKeywords.value = updated
    }

    fun setOnboardingDone() {
        prefs.edit().putBoolean(KEY_ONBOARDING, true).apply()
        _onboardingDone.value = true
    }

    fun isPackageEnabled(packageName: String): Boolean =
        _paymentPackages.value.contains(packageName)

    fun setPackageEnabled(packageName: String, enabled: Boolean) {
        val updated = _paymentPackages.value.toMutableSet().apply {
            if (enabled) add(packageName) else remove(packageName)
        }
        prefs.edit().putStringSet(KEY_PACKAGES, updated).apply()
        _paymentPackages.value = updated
    }

    fun addCustomPackage(packageName: String) {
        if (packageName.isNotBlank()) setPackageEnabled(packageName.trim(), true)
    }

    // ---------- Marcadores de alertas de presupuesto (FX-01) ----------
    //
    // `budget_alerts:{catId}:{yyyy-MM}` guarda la máscara de umbrales ya
    // notificados (bit0=80%, bit1=100%) para que una alerta dispare UNA
    // vez por umbral/categoría/mes, incluso tras reinicio de proceso.
    // `budget_pending:{catId}:{yyyy-MM}` marca categorías con evaluación
    // diferida (movimientos sin tipo de cambio que podrían invalidar el
    // cruce). Se limpian TODOS en una restauración exitosa: los ids de
    // categoría restaurados pueden reutilizarse y un marcador residual
    // silenciaría una alerta legítima.

    fun budgetAlertMask(categoryId: Long, monthKey: String): Int =
        prefs.getInt("budget_alerts:$categoryId:$monthKey", 0)

    fun setBudgetAlertMask(categoryId: Long, monthKey: String, mask: Int) {
        prefs.edit().putInt("budget_alerts:$categoryId:$monthKey", mask).apply()
    }

    fun isBudgetPending(categoryId: Long, monthKey: String): Boolean =
        prefs.getBoolean("budget_pending:$categoryId:$monthKey", false)

    fun setBudgetPending(categoryId: Long, monthKey: String, pending: Boolean) {
        prefs.edit().putBoolean("budget_pending:$categoryId:$monthKey", pending).apply()
    }

    fun pendingBudgetKeys(): List<String> =
        prefs.all.keys.filter { it.startsWith("budget_pending:") }
            .filter { prefs.getBoolean(it, false) }

    /** Tras una restauración exitosa: se reevalúa todo desde cero. */
    fun clearBudgetAlertMarkers() {
        val edit = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith("budget_alerts:") || it.startsWith("budget_pending:") }
            .forEach { edit.remove(it) }
        edit.apply()
    }

    private fun loadPackages(): Set<String> {
        val stored = prefs.getStringSet(KEY_PACKAGES, null) ?: DEFAULT_PACKAGES
        val migrated = stored - LEGACY_PACKAGES.keys +
            LEGACY_PACKAGES.filterKeys { it in stored }.values
        if (migrated == stored) return stored
        prefs.edit().putStringSet(KEY_PACKAGES, migrated).apply()
        return migrated
    }

    companion object {
        private const val PREFS_NAME = "spentia_settings"
        private const val KEY_PACKAGES = "payment_packages"
        private const val KEY_IGNORE = "ignore_keywords"
        private const val KEY_ONBOARDING = "onboarding_done"
        private const val KEY_TICKET_CONSENT = "ticket_scan_consent"
        private const val TR_PACKAGE = "de.traderepublic.app"

        /** Paquetes erroneos -> paquete real (migracion transparente). */
        private val LEGACY_PACKAGES = mapOf(
            "com.traderepublic.app" to TR_PACKAGE,
            "com.openbank.mobile" to "es.openbank.mobile",
            "com.ingdirect.ing" to "www.ingdirect.nativeframe",
            "es.cm.android" to "es.lacaixa.mobile.android.newwapicon"
        )

        val DEFAULT_PACKAGES = setOf(
            TR_PACKAGE,
            "com.google.android.apps.walletnfcrel"
        )

        /** Notis que contengan esto nunca se convierten en movimiento. */
        val DEFAULT_IGNORE_KEYWORDS = setOf("Saveback")

        /** Apps de pago conocidas para mostrar en el selector de ajustes. */
        val KNOWN_PAYMENT_APPS = listOf(
            TR_PACKAGE to "Trade Republic",
            "com.google.android.apps.walletnfcrel" to "Google Wallet",
            "com.revolut.revolut" to "Revolut",
            "de.number26.android" to "N26",
            "com.paypal.android.p2pmobile" to "PayPal",
            "com.google.android.gm" to "Gmail (solo correos de PayPal)",
            "com.samsung.android.spay" to "Samsung Pay",
            "com.transferwise.android" to "Wise",
            "com.vivid.money" to "Vivid",
            "com.bnext.app" to "Bnext",
            "es.lacaixa.mobile.android.newwapicon" to "CaixaBank",
            "com.bbva.bbvacontigo" to "BBVA",
            "es.bancosantander.apps" to "Santander",
            "www.ingdirect.nativeframe" to "ING",
            "es.openbank.mobile" to "Openbank"
        )
    }
}
