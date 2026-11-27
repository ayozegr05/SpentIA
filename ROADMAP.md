# SpentIA — Roadmap

App Android nativa (Kotlin + Jetpack Compose) que captura gastos **automáticamente** leyendo las
notificaciones de pago del sistema (Trade Republic, Google Wallet…), los categoriza mediante reglas
de comercio configurables y ofrece un asistente conversacional con IA (Gemini API) para analizar el
gasto en lenguaje natural.

No es solo para cafés: el objetivo es controlar **todo tipo de gasto** (café, gasolina, ocio,
crossfit, supermercado, suscripciones…) sin introducir datos a mano.

---

## Fase 1 — MVP (captura + base) `[en progreso]`

- [ ] Estructura del proyecto con Gradle (Kotlin DSL) y git inicializado
- [ ] Arquitectura MVVM + Clean Architecture ligera (UI → ViewModel/StateFlow → Repository → Room / API)
- [ ] Room: `ExpenseEntity`, `MerchantRuleEntity`, `CategoryEntity`, DAOs y Database con Flow
- [ ] Categorías precargadas + gestión básica (Café, Gasolina, Ocio, Crossfit, Supermercado, Otros)
- [ ] `PaymentNotificationListener` (`NotificationListenerService`):
  - [ ] Filtrado por paquetes de pago configurables (`com.traderepublic.app`, `com.google.android.apps.walletnfcrel`)
  - [ ] Coincidencia case-insensitive con reglas de comercio del usuario
  - [ ] Extracción de importe con regex robusta (`2,40 €`, `2.40 EUR`, multi-divisa futura)
  - [ ] Modo "Simulador/Test" para desarrollo
- [ ] Tests unitarios del parser regex
- [ ] Dashboard principal (Compose): gasto total del mes, nº de movimientos, desglose por
  categoría y por comercio, lista cronológica con edición/borrado manual
- [ ] Banner/botón para abrir ajustes si falta el permiso de acceso a notificaciones
- [ ] Botón "Simular notificación de pago" para probar en emulador
- [ ] Pestaña Asistente IA (Gemini `gemini-2.5-flash`): chat que consulta Room, formatea contexto
  y responde en español. API key en `local.properties`/`BuildConfig` (nunca en código ni en git)
- [ ] `README.md` con arquitectura, privacidad (100% local) y setup de `GEMINI_API_KEY`

## Fase 2 — Analítica y exportación

- [ ] Gráficas en Compose: evolución semanal/mensual y distribución por categoría
- [ ] Comparativa con el mes anterior (% de variación por categoría)
- [ ] Editor completo de categorías: crear/editar/borrar con icono y color
- [ ] Filtros en el historial: por categoría, comercio, rango de fechas e importe
- [ ] Presupuestos mensuales por categoría
- [ ] Exportación de movimientos filtrados a CSV

## Fase 3 — Automatización inteligente y alertas

- [ ] Notificaciones locales al superar presupuesto de una categoría
- [ ] Detección de gastos recurrentes / suscripciones (cuota Crossfit, Netflix, gimnasio…)
- [ ] Detección de patrones horarios (gasto en horario laboral, findes, noches)
- [ ] Sugerencias de ahorro generadas con IA a partir de los patrones detectados
- [ ] Widget de pantalla de inicio con resumen del mes

## Fase 4 — Pulido UI/UX y CI/CD

- [ ] Material You / color dinámico y modo oscuro
- [ ] Onboarding de permisos y configuración inicial guiada
- [ ] Respaldo/restauración local cifrada de la base de datos
- [ ] GitHub Actions: tests unitarios + lint en cada push
- [ ] Icono y splash screen definitivos

## Fase 5 — Ideas futuras (backlog)

- [ ] Multi-divisa ($, £) en el parser
- [ ] Soporte para más apps de pago/banca (Bizum, Revolut, bancos tradicionales)
- [ ] Escaneo de tickets con foto + Gemini Vision
- [ ] Sincronización opcional en la nube (cifrada)
