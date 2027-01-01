import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release-ключ не хранится в git (см. .gitignore: *.jks, *.keystore, .keys/).
// Порядок: client/keystore.properties → переменные окружения EVODECK_KEYSTORE_*.
// Без ключа release НЕ подписывается (unsigned) — публиковать нечего. Для
// локальной проверки R8/установки можно явно разрешить debug-подпись:
//   -Pevodeck.allowDebugRelease=true  (или EVODECK_ALLOW_DEBUG_RELEASE=1)
// keystore.properties:
//   storeFile=../.keys/evodeck-release.jks
//   storePassword=...
//   keyAlias=evodeck
//   keyPassword=...
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun signingValue(prop: String, env: String): String? =
    keystoreProps.getProperty(prop) ?: System.getenv(env)?.takeIf { it.isNotBlank() }

// Сервер логов/OTA/extras (logsrv). Реальные значения — только локально:
// client/keystore.properties (logBaseUrl=..., logApiKey=...) или env
// EVODECK_LOG_BASE_URL / EVODECK_LOG_API_KEY. Дефолты — заглушки (сеть выключена).
fun buildConfigString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val logBaseUrl = signingValue("logBaseUrl", "EVODECK_LOG_BASE_URL") ?: "https://logs.example.com"
val logApiKey = signingValue("logApiKey", "EVODECK_LOG_API_KEY") ?: ""

val releaseStore = signingValue("storeFile", "EVODECK_KEYSTORE")?.let { rootProject.file(it) }
val releaseKeystoreReady = releaseStore?.isFile == true
val allowDebugRelease =
    project.findProperty("evodeck.allowDebugRelease") == "true" ||
        System.getenv("EVODECK_ALLOW_DEBUG_RELEASE") == "1"

if (!releaseKeystoreReady) {
    logger.lifecycle(
        if (allowDebugRelease) {
            "EvoDeck: release-ключ не найден; release будет подписан DEBUG-ключом " +
                "(явно разрешено, публиковать нельзя)."
        } else {
            "EvoDeck: release-ключ не найден (client/keystore.properties или EVODECK_KEYSTORE); " +
                "release останется неподписанным (unsigned)."
        }
    )
}

// Форки считаются от текущего железа. Вес модулей: :app — основной объём тестов,
// :fogbrake и :sleepfix — заметно меньше; сумма (2/3 + 1/4 + 1/8) укладывается в ядра
// при org.gradle.parallel=true, а на 1–2 ядрах остаётся минимум по одному.
val testForks = (Runtime.getRuntime().availableProcessors() * 2 / 3).coerceAtLeast(1)

android {
    namespace = "com.evolute.evodeck"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.evolute.evodeck"
        minSdk = 26
        targetSdk = 34
        versionCode = 150
        versionName = "1.149"
        buildConfigField("String", "CHANNEL", "\"test\"")
        buildConfigField("String", "LOG_BASE_URL", buildConfigString(logBaseUrl))
        buildConfigField("String", "LOG_API_KEY", buildConfigString(logApiKey))
    }

    signingConfigs {
        if (releaseKeystoreReady) {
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
            buildConfigField("String", "CHANNEL", "\"test\"")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = when {
                releaseKeystoreReady -> signingConfigs.getByName("release")
                allowDebugRelease -> signingConfigs.getByName("debug")
                else -> null
            }
            // Ветка test: release-сборка обновляется с тестового канала,
            // чтобы не получать OTA из основного канала release.
            buildConfigField("String", "CHANNEL", "\"test\"")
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
    buildFeatures {
        buildConfig = true
        compose = true
        // Клиент штатного сервиса кластера (AIDL): переключение «сцена ↔ карта».
        aidl = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
    packaging {
        jniLibs {
            // Сжатые .so: libvosk — 10 МБ, в APK так остаётся 3,3 МБ.
            useLegacyPackaging = true
            // ГУ — arm64. Прочие варианты прибавили бы ещё десяток мегабайт.
            for (abi in listOf("armeabi", "armeabi-v7a", "x86", "x86_64", "mips", "mips64")) {
                excludes += "lib/$abi/libvosk.so"
                excludes += "lib/$abi/libjnidispatch.so"
            }
        }
    }
    androidResources {
        noCompress += "evo-inject"
        noCompress += "evo-inject32"
    }
    testOptions {
        unitTests.all {
            it.maxParallelForks = testForks
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")

    // Протокол Android for Cars: карта и манёвры Навигатора (core/navi/car).
    implementation("androidx.car.app:app:1.4.0")

    implementation("dev.mobile:dadb:1.2.10")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Распознавание речи без интернета (core/voice/asr), Apache 2.0. Модель в APK не входит: AsrModel скачивает её по кнопке.
    implementation("com.alphacephei:vosk-android:0.3.75")

    testImplementation("junit:junit:4.13.2")
}
