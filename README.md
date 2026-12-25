# SpentIA

[![Android CI](https://github.com/ayozegr05/SpentIA/actions/workflows/android-ci.yml/badge.svg)](https://github.com/ayozegr05/SpentIA/actions/workflows/android-ci.yml)

App Android nativa que **registra tus gastos automáticamente** leyendo las notificaciones de
pago de tus apps bancarias (Trade Republic, Revolut, Openbank, Google Wallet, PayPal…), los
analiza en lenguaje natural con un asistente IA y los organiza en categorías, viajes y
planes de pago a plazos. 100 % local, sin cuentas y sin tracking.

## El problema

Los pequeños gastos recurrentes (el café de la gasolinera, la cuota del gimnasio, la cena
del viernes) se acumulan sin que te des cuenta. La app del banco muestra el cargo, pero no
responde a *"¿cuánto gasté en viajes este año?"* ni detecta que Netflix subió de precio.

SpentIA lo resuelve capturando el gasto **en el momento en que ocurre**:

1. Un `NotificationListenerService` escucha las notificaciones de las apps de pago que el
   usuario activa. Un parser extrae importe, moneda, comercio y dirección (gasto/ingreso).
2. Cada movimiento pasa por una **pipeline de deduplicación entre fuentes**: si dos apps
   notifican el mismo cargo (Google Wallet + banco), se fusionan en un solo gasto.
3. El usuario puede añadir gastos a mano, escanear tickets con la cámara (visión) o
   compartir fotos a la app; el asistente responde preguntas en español natural.

## Features

- **Captura automática multi-fuente** — Trade Republic, Revolut, Openbank, N26, Google
  Wallet, PayPal, Wise, Samsung Pay y más; cada notificación registra su veredicto
  (`✓ capturado`, `⇄ fusionado`, `✗ motivo`) para diagnóstico.
- **Pagos a plazos (PayPal "Paga en 3 plazos")** — al marcar un gasto como cuota N/3 se
  generan los plazos pendientes; los cargos posteriores se enlazan solos por importe y
  fecha, y si no llegan la app pregunta. El correo de PayPal vía **Gmail actúa como fuente
  provisional** que el cargo bancario sustituye sin duplicar.
- **Escáner de tickets** — cámara, galería o fotos compartidas → la visión extrae
  comercio, total e ítems y propone categoría; soporta compartir varias fotos en cola y
  enviar el original a la papelera tras guardar.
- **Viajes** — rango de fechas, auto-vinculación de gastos discrecionales al viaje activo,
  totales por viaje y badge en el historial.
- **Resumen anual** — totales gastado/ingresado/ahorro, gasto por mes con barras
  horizontales y donut anual neto por categoría; tocar un mes salta a ese mes.
- **Asistente local** — chat determinista 100 % en el dispositivo: calcula sobre Room
  (comercios, categorías, viajes, periodos, comparaciones y presupuestos) y redacta
  en español natural; no envía ningún dato por red.
- **Dashboard mensual** — resumen, donut por categoría (neto: las devoluciones restan de
  su categoría), gasto por semana y por comercio, presupuestos con aviso al 80 %/100 %,
  suscripciones detectadas e insights locales sin IA.
- **Widget** de pantalla de inicio (Glance), tile de añadir rápido, export/import JSON
  completo y export CSV, autocompletado de notas con formas canónicas.

## Arquitectura

MVVM + capa de dominio ligera, 100 % Kotlin:

```
NotificationListenerService ─┐
Compartir foto / cámara ─────┼─> PaymentCapture ──> Room (SQLite, 100 % local)
Scanner (visión) / manual ───┘        │                    │
                                      ▼                    ▼
        Dashboard · Viajes · Anual · Chat (Compose) <── ViewModel (StateFlow)
                                                             │
                                                     Repositories
                                                             │
                                       ┌─────────────────────┤
                                       ▼                     ▼
                                  Gemini          PatternAnalyzer
                             (visión tickets)     (insights locales)
```

- **UI**: Jetpack Compose (Material 3, dynamic color), Navigation Compose, `StateFlow`.
- **DI**: Dagger Hilt — ViewModels con `@HiltViewModel`, servicio y widget inyectados
  (`@AndroidEntryPoint` / `@EntryPoint`), módulo `AppModule` para Room y DAOs.
- **Datos**: Room con 20 migraciones explícitas (nunca destructivas), Coroutines + Flow.
- **Captura**: pipeline compartida `PaymentCapture` — todas las fuentes convergen en las
  mismas reglas de parseo, dedup, enlace de plazos y auto-vinculación de viajes.
- **IA**: Retrofit → Gemini (visión de tickets, opt-in con consentimiento). El
  asistente del chat es determinista y 100 % local — no usa la red.
- **Tests**: JUnit sobre el parser de notificaciones, planes de plazos y estadísticas.

## Decisiones técnicas

- **NotificationListenerService** y no accesibilidad/scraping: es la única vía oficial
  para leer notificaciones ajenas, no requiere credenciales bancarias y no depende del
  layout de cada app.
- **Deduplicación por ventana temporal** (10 min entre fuentes, 10 días para fuentes
  provisionales) en vez de IDs transaccionales: las notificaciones no comparten ID entre
  apps, así que la correlación es importe + moneda + tiempo + ranking de fuente.
- **Datos 100 % locales**: Room en almacenamiento privado; el asistente del chat
  calcula y redacta en el dispositivo — solo la visión de tickets envía la imagen,
  con consentimiento explícito. Sin analytics ni backend propio.
- **Migraciones Room explícitas** y conservadoras: la app lleva 20 versiones de schema
  sobre datos reales sin perder nada; `fallbackToDestructiveMigration` no está permitido.
- **Fallback de modelos** en vez de vendor lock-in: la visión de tickets recorre una
  cadena de modelos Gemini degradando graceful ante errores de cuota.

## Setup

1. Clona el repo y abre el proyecto en Android Studio.
2. (Opcional, solo para la visión de tickets) Saca una API key gratuita en
   [Google AI Studio](https://aistudio.google.com/app/apikey).
3. Añádela a `local.properties` (gitignored):

   ```properties
   sdk.dir=C:\Users\<tu-usuario>\AppData\Local\Android\Sdk
   GEMINI_API_KEY=tu_api_key_aqui   # opcional, escáner de tickets
   ```

4. `./gradlew assembleDebug` e instala en tu móvil (o descarga el APK de
   [Releases](../../releases)).

### Builds de distribución

`assembleDebug` embeds the keys from `local.properties` into `BuildConfig` —
that APK is **private development only** and must never be shared or uploaded.
For a shareable APK use:

```bash
./gradlew :app:assembleDist   # produces app-dist.apk with NO embedded keys
```

The `dist` variant has keys permanently empty, even when `local.properties`
defines them, and is **not debuggable**. Without a key the assistant is
disabled and shows a clear "missing API key" message instead of calling any
provider. `verifyDistHasNoSecrets` runs automatically after `assembleDist`
and fails the build if an API-key pattern is found inside the APK.

> `app-dist.apk` is still signed with the Android **debug** certificate — it
> is a distributable test build, not a signed production release.

## Permisos

- **Acceso a notificaciones**: necesario para la captura automática; la app lo pide con
  un banner que lleva directo al ajuste del sistema.
- **Fotos** (`READ_MEDIA_IMAGES`): solo para resolver fotos compartidas al escáner y
  poder enviarlas a la papelera tras guardar el gasto.
- **Notificaciones** (Android 13+): avisos de captura, plazos y presupuestos.

## Privacidad

- Toda la base de datos vive en el almacenamiento privado de la app (SQLite vía Room).
- **Nada sale del dispositivo** salvo: preguntas al asistente (movimientos del mes como
  contexto) y análisis de tickets que tú escaneas. Nada automático ni en segundo plano.
- No hay cuentas, no hay analytics, no hay tracking.

## Tests y CI

```bash
./gradlew testDebugUnitTest   # parser, plazos, estadísticas, exportadores
./gradlew lintDebug           # análisis estático (también corre en CI)
./gradlew assembleDist        # APK distribuible sin claves (verificado)
```

GitHub Actions ejecuta tests + lint + `assembleDist` en cada push y PR, y sube
el APK distribuible como artifact.

---

*Side project real en uso diario — las decisiones y el roadmap viven en
[ROADMAP.md](ROADMAP.md) y [ISSUES.md](ISSUES.md).*
