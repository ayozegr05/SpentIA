# SpentIA

[![Android CI](https://github.com/ayozegr05/SpentIA/actions/workflows/android-ci.yml/badge.svg)](https://github.com/ayozegr05/SpentIA/actions/workflows/android-ci.yml)

App Android nativa que **registra tus gastos automáticamente** leyendo las notificaciones de pago
(Trade Republic, Google Wallet…) y te deja analizarlos en lenguaje natural con un asistente IA
(Google Gemini). Sin introducir datos a mano.

## El problema

Los pequeños gastos recurrentes (el café de la gasolinera, la cuota del crossfit, la cena del
viernes) se acumulan sin que te des cuenta. Las apps de banca te muestran el cargo, pero no te
responden a *"¿cuánto gasto al mes en gasolina?"* ni te avisan de patrones.

SpentIA lo resuelve en dos pasos:

1. **Captura automática**: un `NotificationListenerService` escucha las notificaciones de tus apps
   de pago. Si el texto coincide con una regla de comercio que tú definiste (`REPSOL` → Gasolina),
   extrae el importe con regex y lo guarda en la base de datos local.
2. **Análisis con IA**: un chat envía tus movimientos del mes como contexto a `gemini-2.5-flash` y
   te responde en español natural: totales, medias, patrones y sugerencias.

## Arquitectura

MVVM + Clean Architecture ligera:

```
NotificationListenerService ──┐
                              ├──> PaymentCapture ──> Room (SQLite, 100% local)
Simulador (notif. / directo) ─┘        │
                                       ▼
Dashboard / Reglas / Chat (Compose) <─ ViewModel (StateFlow) <─ Repository
                                                              │
                                                              └─> Gemini API (solo al preguntar)
```

- **UI**: Jetpack Compose (Material 3), Navigation Compose, `StateFlow`
- **Datos**: Room (`ExpenseEntity`, `MerchantRuleEntity`, `CategoryEntity`), Coroutines + Flow
- **Captura**: `NotificationListenerService` nativo + pipeline compartida `PaymentCapture`
- **IA**: Retrofit → `generateContent` de Gemini; contexto = movimientos del mes formateados
- **Tests**: JUnit sobre el parser de importes

## Privacidad

- Toda la base de datos vive en el almacenamiento privado de la app (SQLite vía Room).
- **Nada sale del dispositivo** salvo cuando preguntas en el chat: ahí se envían los movimientos
  del mes como contexto a Gemini. No se envía nada automáticamente ni en segundo plano.
- No hay cuentas, no hay analytics, no hay tracking.

## Setup

1. Clona el repo y abre el proyecto en Android Studio.
2. Saca una API key gratuita en [Google AI Studio](https://aistudio.google.com/app/apikey).
3. Añádela a `local.properties` (ya está en `.gitignore`):

   ```properties
   sdk.dir=C:\\Users\\<tu-usuario>\\AppData\\Local\\Android\\Sdk
   GEMINI_API_KEY=tu_api_key_aqui
   ```

4. `./gradlew assembleDebug` e instala en el emulador o tu móvil.

## Permisos

Al abrir la app verás un banner si falta el **acceso a notificaciones**:

- Pulsa "Conceder permiso" → te lleva a *Ajustes → Acceso a notificaciones* → activa SpentIA.
- Para el simulador en modo "notificación real" también hace falta el permiso POST_NOTIFICATIONS
  (Android 13+); la app lo pide al usarlo.

## Cómo probarla

1. Abre la pestaña **Reglas** → añade una regla: clave `REPSOL`, comercio "Repsol", categoría
   "Gasolina" (o Café, lo que quieras).
2. En el **Dashboard**, pulsa el botón **+** → elige una notificación de ejemplo:
   - *Insertar directo*: ejecuta la pipeline de captura sin notificación (siempre funciona).
   - *Notificación real*: publica una notificación que el propio listener captura (test
     end-to-end con el permiso concedido).
3. Verás el gasto aparecer al instante en el resumen, los desgloses y la lista.
4. Ve a **Asistente** y pregunta: *"¿cuánto llevo gastado este mes?"*

## Stack

Kotlin 2.0 · AGP 8.9 · Gradle 8.11 · Jetpack Compose (BOM 2024.12) · Room 2.6 (KSP) ·
Retrofit 2.11 · Gemini API (`gemini-2.5-flash`) · JUnit 4

## Roadmap

Ver [ROADMAP.md](ROADMAP.md) — Fase 1 (MVP) completada; siguientes fases: analítica y CSV,
presupuestos y alertas, Material You + CI/CD.
