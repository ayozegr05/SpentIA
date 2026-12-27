# Issues de calidad — SpentIA

Puntos detectados en la revisión de portfolio (dic 2026). Se van cerrando
y marcando `[x]` conforme se resuelven.

## 1. Higiene del repo

- [x] Borrar binarios commiteados: `qr_v27.png`…`qr_v45.png`, `paypal_preview.html`, `spentia_qr.png`, APKs sueltos (`spentia_v32.apk`…)
- [x] Añadir `qr_*.png`, `*.apk` (ya está), previews HTML a `.gitignore`

## 2. README / presentación

- [x] Actualizar features: escáner de tickets (visión), viajes, plazos PayPal + fuente provisional Gmail, resumen anual, widget, recordatorios de presupuesto, dedup multi-fuente, cadena de fallback de modelos (OpenRouter → Gemini)
- [x] Corregir "gemini-2.5-flash" → describe la cadena real
- [ ] Añadir capturas de pantalla / GIF (docs/screenshots/) — nadie instala el APK
- [x] Sección "Decisiones técnicas": dedup por ventana, provisional de Gmail, neteo de devoluciones por categoría, migraciones Room
- [ ] Considerar bloque English breve para recruiters internacionales

## 3. Arquitectura / código

- [x] Trocear `DashboardScreen.kt` (~2.500 → ~930 líneas): `DashboardCards`, `DashboardRows`, `DashboardSources`, `DashboardMedia`, `DashboardDialogsShared`, `EditExpenseDialog`, `TicketConfirmDialog`, `FilterDialogs`
- [x] Inyección de dependencias: Hilt (7 ViewModels → `@HiltViewModel`, repos `@Singleton @Inject`, listener/widget/MainActivity vía `@AndroidEntryPoint`/`@EntryPoint`, `AppModule` provee Room + DAOs)
- [ ] Extraer `PaymentCapture`/`NotificationParser` a capa testeable si encaja

## 4. Tests

- [x] `PaymentCapture` con Room in-memory (Robolectric): dedup entre fuentes, provisional Gmail→banco, palabras ignoradas, publicidad, vocabulario, noti propia — 13 casos
- [ ] Cubrir `InstallmentPlans` (ya hay algo) y ampliar `NotificationParser` con textos reales capturados
- [ ] (Opcional) test de Compose del dashboard o screenshot test

## 5. Build / release

- [ ] Release firmado (keystore en secrets, `signingConfigs.release`)
- [ ] ProGuard/R8 + `minifyEnabled` en release
- [ ] Release automático: push de tag `vN` → CI construye, firma y publica GitHub Release (adiós a subir APK a mano)

## 5b. Pendientes de verificación en dispositivo

- [ ] Probar el Quick Settings tile en un móvil con Android stock (o capa que
      permita tiles de terceros). Verificado en emulador Pixel 7 Pro API 34;
      en vivo OriginOS los tiles de terceros no se pueden añadir (limitación OEM).

## 6. Internacionalización (opcional)

- [ ] README bilingüe
- [ ] (Solo si se apunta a remoto/internacional) externalizar strings a `strings.xml` con `values-en`

## 7. Privacidad / proveedores externos

- [ ] Evaluar la adecuación contractual y territorial (EEE) del envío de
      imágenes de tickets a Google Gemini: qué datos salen, retención,
      uso para entrenamiento y encaje del consentimiento actual.
      Evaluación independiente del control de consentimiento de F1-05 —
      NO se da por resuelta con este cambio.

## 8. Incidencias observadas en auditoría

- [ ] `DashboardScreen.filterIndex`: posible desajuste previo del índice de
      scroll cuando `AnnualTeaserCard` y/o `UpcomingInstallmentsCard` están
      presentes (observación de Codex durante NOTIF-01, fuera del alcance
      de esa corrección). Revisar el cómputo de `i` frente a los `item {}`
      reales de la lista.
