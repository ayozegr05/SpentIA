import java.util.Properties
import java.util.zip.ZipFile

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

android {
    namespace = "com.spentia.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.spentia.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 16
        versionName = "2.5"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Defaults are empty; the debug build type injects real keys from
        // local.properties, so `dist`/`release` artifacts never embed them.
        buildConfigField("String", "GEMINI_API_KEY", "\"\"")
        buildConfigField("String", "GOOGLE_SERVER_CLIENT_ID", "\"\"")
    }

    buildTypes {
        debug {
            buildConfigField(
                "String",
                "GEMINI_API_KEY",
                "\"${localProperties.getProperty("GEMINI_API_KEY", "")}\""
            )
            buildConfigField(
                "String",
                "GOOGLE_SERVER_CLIENT_ID",
                "\"${localProperties.getProperty("GOOGLE_SERVER_CLIENT_ID", "")}\""
            )
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        // Distributable variant: API keys are always empty, even when
        // local.properties defines them. Not debuggable. Still signed with
        // the debug certificate for now — this is a TEST build, not a
        // production release.
        create("dist") {
            initWith(getByName("debug"))
            isDebuggable = false
            buildConfigField("String", "GEMINI_API_KEY", "\"\"")
            buildConfigField("String", "GOOGLE_SERVER_CLIENT_ID", "\"\"")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.7.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    ksp("com.google.dagger:hilt-android-compiler:2.51.1")
    implementation("com.google.dagger:hilt-android:2.51.1")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("com.squareup.retrofit2:converter-gson:2.11.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")

    implementation("androidx.glance:glance-appwidget:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")

    // GMAIL-01a: OAuth identity + incremental gmail.readonly consent,
    // all handled inside Google Play Services (no deprecated APIs).
    implementation("com.google.android.gms:play-services-auth:21.6.0")
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")

    // On-device OCR for the local ticket scanner (S1+S2).
    implementation("com.google.mlkit:text-recognition:16.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    // Local scanner bench (F1-05e PoC): debug-only, never shipped in
    // dist/release builds.
    debugImplementation("com.google.mlkit:genai-prompt:1.0.0")
}

// Fails the build if the distributable APK embeds an API key pattern.
// Scans every decompressed APK entry; patterns cover the providers this app
// has integrated or integrated before (OpenRouter, Google AI) plus common formats.
tasks.register("verifyDistHasNoSecrets") {
    description = "Scans the dist APK for embedded API key patterns"
    val apk = layout.buildDirectory.file("outputs/apk/dist/app-dist.apk")
    inputs.file(apk)
    doLast {
        val patterns = listOf(
            Regex("sk-or-[A-Za-z0-9_-]{16,}"),
            Regex("AIza[0-9A-Za-z_-]{20,}"),
            Regex("sk-ant-[A-Za-z0-9_-]{16,}"),
            Regex("sk-proj-[A-Za-z0-9_-]{16,}")
        )
        ZipFile(apk.get().asFile).use { zip ->
            for (entry in zip.entries()) {
                if (entry.isDirectory || entry.size > 50_000_000) continue
                val text = String(zip.getInputStream(entry).readBytes(), Charsets.ISO_8859_1)
                for (p in patterns) {
                    require(!p.containsMatchIn(text)) {
                        "API key pattern found in ${entry.name} inside app-dist.apk"
                    }
                }
            }
        }
        println("verifyDistHasNoSecrets: app-dist.apk is clean")
    }
}
tasks.configureEach {
    if (name == "assembleDist") finalizedBy("verifyDistHasNoSecrets")
}
