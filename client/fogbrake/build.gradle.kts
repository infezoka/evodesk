import java.security.KeyStore
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Same keystore lookup as :app. The release signing key is never stored in git.
// FogBrake pins its own certificate: EXPECTED_CERT_SHA256 is derived from the
// keystore that actually signs the APK, so a mismatched key fails fast.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun signingValue(prop: String, env: String): String? =
    keystoreProps.getProperty(prop) ?: System.getenv(env)?.takeIf { it.isNotBlank() }

val releaseStore = signingValue("storeFile", "EVODECK_KEYSTORE")?.let { rootProject.file(it) }
val releaseKeystoreReady = releaseStore?.isFile == true

fun certSha256(store: java.io.File, password: String?, alias: String?): String? = runCatching {
    val ks = runCatching {
        KeyStore.getInstance("JKS").apply { store.inputStream().use { load(it, (password ?: "").toCharArray()) } }
    }.getOrElse {
        KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, (password ?: "").toCharArray()) } }
    }
    val name = alias ?: ks.aliases().toList().firstOrNull() ?: return@runCatching null
    val cert = ks.getCertificate(name) ?: return@runCatching null
    MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
}.getOrNull()

// Fallback keeps the current published FogBrake certificate (1.4.x line).
val releaseCertSha = if (releaseKeystoreReady) {
    certSha256(
        releaseStore!!,
        signingValue("storePassword", "EVODECK_KEYSTORE_PASSWORD"),
        signingValue("keyAlias", "EVODECK_KEY_ALIAS")
    ) ?: throw GradleException(
        "FogBrake: keystore найден, но сертификат не читается " +
            "(проверьте storePassword/keyAlias/тип хранилища). " +
            "Сборка release остановлена, чтобы не зашить чужой EXPECTED_CERT_SHA256."
    )
} else {
    // Текущий опубликованный отпечаток линии 1.4.x; нужен только для сборки без ключа.
    "56f2040cbb35a5b34072e1536dcc13bf628fd59a15bd92301f77757c85d7ebf8"
}

if (!releaseKeystoreReady) {
    logger.lifecycle(
        "FogBrake: release-ключ не найден; release останется неподписанным " +
            "(подпись — на машине с ключом, EXPECTED_CERT_SHA256 = $releaseCertSha)."
    )
}

// Динамический бюджет форков от числа ядер; :app и :sleepfix делят те же ядра.
val testForks = (Runtime.getRuntime().availableProcessors() / 4).coerceAtLeast(1)

android {
    namespace = "com.evolute.fogbrake"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.evolute.fogbrake"
        minSdk = 26
        targetSdk = 34
        versionCode = 17
        versionName = "1.4.3"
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
            isMinifyEnabled = false
            buildConfigField("String", "EXPECTED_CERT_SHA256", "\"\"")
            buildConfigField("String", "UPDATE_CHANNEL", "\"fogbrake-test\"")
        }
        release {
            // Р—Р°С‰РёС‚Р° РєРѕРґР°: СѓРґР°Р»РµРЅРёРµ РЅРµРёСЃРїРѕР»СЊР·СѓРµРјРѕРіРѕ Рё РїРµСЂРµРёРјРµРЅРѕРІР°РЅРёРµ РєР»Р°СЃСЃРѕРІ.
            isMinifyEnabled = true
            isShrinkResources = true
            if (releaseKeystoreReady) {
                signingConfig = signingConfigs.getByName("release")
            }
            buildConfigField(
                "String",
                "EXPECTED_CERT_SHA256",
                "\"$releaseCertSha\""
            )
            buildConfigField("String", "UPDATE_CHANNEL", "\"fogbrake\"")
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
    buildFeatures { buildConfig = true }

    androidResources {
        noCompress += "evo.dex"
    }
    testOptions {
        unitTests.all {
            it.maxParallelForks = testForks
        }
    }
}

dependencies {
    implementation("dev.mobile:dadb:1.2.10")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
}





