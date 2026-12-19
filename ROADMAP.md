# SpentIA — Roadmap

App Android nativa (Kotlin + Jetpack Compose) que captura gastos **automáticamente** leyendo las
notificaciones de pago del sistema (Trade Republic, Google Wallet…), los categoriza mediante reglas
de comercio configurables y ofrece un asistente conversacional con IA (Gemini API) para analizar el
gasto en lenguaje natural.

No es solo para cafés: el objetivo es controlar **todo tipo de gasto** (café, gasolina, ocio,
crossfit, supermercado, suscripciones…) sin introducir datos a mano.

---

## Fase 1 — MVP (captura + base) `[completado]`

- [x] Estructura del proyecto con Gradle (Kotlin DSL) y git inicializado
- [x] Arquitectura MVVM + Clean Architecture ligera (UI → ViewModel/StateFlow → Repository → Room / API)
- [x] Room: `ExpenseEntity`, `MerchantRuleEntity`, `CategoryEntity`, DAOs y Database con Flow
- [x] Categorías precargadas + gestión básica (Café, Gasolina, Ocio, Crossfit, Supermercado, Restaurantes, Transporte, Suscripciones, Otros)
- [x] `PaymentNotificationListener` (`NotificationListenerService`):
  - [x] Filtrado por paquetes de pago (`com.traderepublic.app`, `com.google.android.apps.walletnfcrel`, `com.spentia.app` para tests)
  - [x] Coincidencia case-insensitive con reglas de comercio del usuario
  - [x] Extracción de importe con regex robusta (`2,40 €`, `2.40 EUR`, `1.234,56 €`, `€12,50`…)
  - [x] Modo "Simulador/Test" (inserción directa + notificación real end-to-end)
- [x] Tests unitarios del parser regex (`NotificationParserTest`)
- [x] Dashboard principal (Compose): gasto total del mes, nº de movimientos, desglose por
  categoría y por comercio, lista cronológica con edición/borrado manual
- [x] Banner/botón para abrir ajustes si falta el permiso de acceso a notificaciones
- [x] Botón "Simular notificación de pago" para probar en emulador
- [x] Pestaña Asistente IA (Gemini `gemini-2.5-flash`): chat que consulta Room, formatea contexto
  y responde en español. API key en `local.properties`/`BuildConfig` (nunca en código ni en git)
- [x] `README.md` con arquitectura, privacidad (100% local) y setup de `GEMINI_API_KEY`

## Fase 2 — Analítica y exportación

- [x] Gráficas en Compose: barras semanales + donut por categoría (Canvas, sin libs externas)
- [x] Comparativa con el mes anterior (% de variación en la tarjeta resumen)
- [x] Editor completo de categorías: crear/editar/borrar con icono, color y borrado en cascada
- [x] Navegación por meses en el dashboard (‹ Noviembre 2026 ›)
- [x] Filtros en el historial: por categoría y búsqueda de comercio
- [x] Presupuestos mensuales por categoría (campo + barra de progreso, rojo si se supera)
- [x] Exportación a CSV de la vista filtrada (FileProvider + share sheet, formato Excel ES)
- [x] Paquetes de pago configurables desde Ajustes (apps conocidas + personalizadas)
- [x] Gráficas de evolución mensual (últimos 6 meses, barras clicables para navegar al mes)
- [x] Filtros por rango de fechas e importe (diálogo de filtros avanzados con DatePicker)

## Fase 3 — Automatización inteligente y alertas

- [x] Notificaciones locales al cruzar el 80% y el 100% del presupuesto de una categoría
- [x] Detección de gastos recurrentes / suscripciones (comercio repetido ~mensual, importe ±20%)
- [x] Detección de patrones horarios (entre semana, mañanas laborales, findes, noches)
- [x] Insights/sugerencias locales generados sin IA (variaciones, presupuestos, ticket medio)
- [ ] Sugerencias de ahorro generadas con IA (el chat Gemini ya permite preguntarlo; falta generación proactiva)
- [x] Widget de pantalla de inicio con resumen del mes (Jetpack Glance, se refresca tras cada captura)

## Fase 4 — Pulido UI/UX y CI/CD

- [x] Material You / color dinámico y modo oscuro (dynamicColorScheme en Android 12+, fallback a paleta propia)
- [x] Onboarding de permisos y configuración inicial guiada (pantalla de bienvenida + acceso directo al ajuste del listener)
- [x] Icono y splash definitivos (adaptive icon robot+moneda+campana generado con IA; splash con el mismo robot sobre el color del icono)
- [x] Respaldo/restauración local de la base de datos en JSON (SAF: exportar/importar archivo)
- [x] BAK-01 — Backup & restore integrity: v2 format covering all five tables (installments included), strict pre-write validation, atomic restore, structured results with explicit legacy confirmation
- [x] MON-01 — Monetary integrity: shared exact MoneyParser (integer cents, no Double), full-token validation (no suffix reinterpretation), explicit separator policy EU/US with ambiguity rejection, multi-amount notifications discarded instead of blind selection, unified manual input validation with visible errors, scanner currency requires explicit selection when unknown
- [x] DEDUP-00 — Installment preservation: startup maintenance no longer deletes pending installments of other plans by merchant/amount/number similarity (cross-plan decisions deferred to DEDUP-01c)
- [x] DEDUP-01a — Capture integrity: persistent notification-event identity (capture_events), source-aware transaction matching (bank↔Wallet with issuer corroboration; independent banks never merge), atomic dedup, PayPal upcoming/performed/ambiguous classification, notification tag isolation and currency-aware formatting. Automatic PayPal/Gmail cross-source reconciliation intentionally deferred to DEDUP-01c — possible duplicates are preferable to silently losing legitimate expenses
- [x] GitHub Actions: tests unitarios + assembleDebug + APK como artifact en cada push
- [x] FX-01 — Multi-currency financial integrity: EUR primary + USD/GBP via ECB rates (Frankfurter, date-only requests), persisted fxDate + fx_rates cache with pinned/provisional lifecycle, exact integer conversion with explicit exact/estimated/partial totals across every surface, four movement types (EXPENSE/INCOME/REFUND/REIMBURSEMENT) with net spending & net budgets, contextual Bizum reimbursements, completed-refund capture, manual precedence over holds, Room v25 + backup v4 (legacy v1–v3 compatible)
- [ ] BAK-02 — Automatic backups & recovery (scheduled before Google Play publication; preserve BAK-01 validation/atomicity/legacy compatibility and manual JSON export/restore)
  - [ ] BAK-02a — Periodic automatic local backups: daily backup when financial data changed, retain latest 7 daily + 4 weekly backups, private local storage with defined retention/privacy/limits
  - [ ] BAK-02b — Recovery safety: validated recovery snapshot before any destructive restore + clear recovery/undo mechanism
  - [ ] BAK-02c — Optional Google Drive backup: explicit opt-in Google account connection (no mandatory auth, no custom backend, local-first/offline unchanged), user consent for external backups, evaluate file encryption, no silent uploads, manual recovery on another device — no continuous multi-device sync or conflict resolution

## Plan de publicación — orden de implementación acordado

1. **DEDUP-01a** — Capture integrity (PR en curso)
2. **DEDUP-01b** — Authorization holds, settlements and reversals (incl. Plenergy)
3. **Multi-currency financial integrity (FX-01)** — implemented, PR pending independent review
4. **Production scanner refinement**
5. **AI assistant refinement**
6. **BAK-02a** — automatic local backups & retention (ver Fase 4)
7. **BAK-02b** — pre-restore recovery snapshot & undo (ver Fase 4)
8. **BAK-02c** — optional Google Drive backups (ver Fase 4)
9. **DEDUP-01c** — Installment integrity & PayPal reconciliation: reliable PayPal app + Gmail + bank notification reconciliation of the same payment, identification/association of the correct payment plan and installment, prevention of incorrect installment associations, preservation of legitimate independent transactions, validated with genuine anonymized notification samples. PayPal charges arrive via Trade Republic (Openbank removed as PayPal payment method; Openbank stays compatible — missing/unreliable bank notifications are an external limitation, not a SpentIA defect). Monthly installment cadence requires weeks of genuine sample collection before implementation
10. **Final privacy, security, UX & publication readiness**
11. **Google Play publication & professional portfolio documentation**

## Fase 5 — Ideas futuras (backlog)

- [x] Multi-divisa ($, £) en el parser (detecta EUR/USD/GBP y guarda la moneda del gasto)
- [x] Soporte para más apps de pago/banca (Samsung Pay, Wise, Vivid, Bnext + parser reforzado para formatos de bancos españoles: "Compra en X por Y€", Bizum, cargos con tarjeta ••NNNN)
- [x] Escaneo de tickets con foto + Gemini Vision (cámara/galería → JSON estructurado → confirmar y guardar)
- [ ] Sincronización opcional en la nube (cifrada) — Supabase/Firebase como candidatos
- [ ] "Mis tarjetas" en Ajustes — tarjetas configurables por banco (nombre + icono de marca), cada una genera su tarjetita en el selector de medio de pago (hoy fijo: Trade Republic)
- [ ] Fallback a Groq como cerebro alternativo si la cadena de modelos Gemini agota el free tier
- [ ] Pagos a plazos (PayPal "Paga en 3 plazos"): interruptor "Pago a plazos" en añadir/escáner/editar con "Este pago es el 1/3·2/3·3/3"; genera los plazos pendientes el mismo día de cada mes (clamp a fin de mes, calculado desde la fecha original); enlaza solo con la notificación que encaje (PayPal + importe ±1 céntimo + fecha cercana); si no llega, pregunta "¿Se cobró el plazo N/3?" con Sí / Recordar en 3 días / No (+ "en 5 días" dentro de la app). Cada plazo cuenta en su mes. Primera versión: solo 3 plazos
- [ ] Pagos a plazos con más de 3 plazos (4, 6, 12…) — ampliar el selector cuando haga falta
- [ ] Revisar la paleta de categorías: con 15 hay familias pisadas (naranjas Gasolina/Restaurantes, teals Intereses/Suscripciones/Estudios, verdes Supermercado/Salud, azul/índigo Transporte/Trabajo). Propuesta sobre la mesa: Estudios→marrón oscuro, Salud→lima, Suscripciones→teal oscuro, Ocio→púrpura. Ojo: sobrescribir colorHex toca datos del usuario
- [ ] Revisar aviso anticipado de adeudo de Openbank ("recibirás un cargo por importe de X el día YYYY-MM-DD"): hoy se captura ya como gasto (se fusiona bien con el provisional de Gmail/PayPal y la fecha suele ser el mismo día). Si llegan avisos con varios días de adelanto o una segunda noti al ejecutarse el adeudo, valorar parsear la fecha del texto y registrar el gasto en ese día (o descartar el aviso si el cargo real también notifica)
- [ ] Iconos de comercios en filas y en la pestaña "Comercios" de la tarjeta "Gasto por": set local de vector drawables 24×24 (sin descargas online, la app sigue 100% local). Sustituyen a los avatares con inicial actuales (`MerchantList`); la inicial queda como fallback para comercios sin icono
  - Con logo de marca (XML de IA externa): Mediamarkt, Decathlon, Leroy Merlin, AliExpress, Temu, Burger King, IKEA, Plenergy
  - Con icono Material genérico: LIMA&LIMON y BAR OROTIANDA (café/bar), Rebeca cine y Garriga Alba (personas/Bizum), ZONA0CROSSFIT (gym), MULTIDULCE CC MERIDIANO (cine/tienda), Gewetopcut / J L Fernandez Cogolludo / SUMINISTROS GUIMAR (tienda)
