import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// SleepFix — отдельное приложение-утилита (docs/SLEEP-FIX.md, «Отдельное приложение
// SleepFix»): отменяет системное задание 808 (FITRIM на ACC off) через локальный root-ADB.
// Кода с :app не делит: нужный минимум скопирован в пакет adb.

// Release-ключ — тот же порядок, что у :app и :fogbrake: client/keystore.properties →
// EVODECK_KEYSTORE_*. Без ключа release не подписывается (unsigned).
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun signingValue(prop: String, env: String): String? =
    keystoreProps.getProperty(prop) ?: System.getenv(env)?.takeIf { it.isNotBlank() }

val releaseStore = signingValue("storeFile", "EVODECK_KEYSTORE")?.let { rootProject.file(it) }

// Динамический бюджет форков от числа ядер; :app и :fogbrake делят те же ядра.
val testForks = (Runtime.getRuntime().availableProcessors() / 8).coerceAtLeast(1)

android {
    namespace = "com.evolute.sleepfix"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.evolute.sleepfix"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    signingConfigs {
        if (releaseStore?.isFile == true) {
            create("release") {
                storeFile = releaseStore
                storePassword = signingValue("storePassword", "EVODECK_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "EVODECK_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "EVODECK_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
    testOptions {
        unitTests.all {
            it.maxParallelForks = testForks
        }
    }
}

dependencies {
    // Версии — те же, что у :app, включая две последние (coroutines, lifecycle): они
    // поднимают транзитивные зависимости до версий, уже лежащих в общем кэше, иначе
    // офлайн-сборка не находит более старые версии.
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")

    implementation("dev.mobile:dadb:1.2.10")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    testImplementation("junit:junit:4.13.2")
}
