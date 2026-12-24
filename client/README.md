# EvoDeck — клиент (Android)

Kotlin + Jetpack Compose (Material3). Один экран `DashboardActivity`, список
функций — `feature/FeatureCatalog.kt`, применение — `core/Applier.kt` → `core/AdbShell.kt`.

Пакет: `com.evolute.evodeck`.

## Требования

- JDK 17 (Temurin). Путь задан в `gradle.properties` → `org.gradle.java.home`.
- Android SDK (compileSdk 34, minSdk 26, targetSdk 34).
- Сборка только через `gradlew.bat` (wrapper в репозитории).

## Сборка

```
gradlew.bat assembleDebug      # CHANNEL=test
gradlew.bat assembleRelease    # CHANNEL=release (без подписи — добавить signingConfig)
```

APK: `app/build/outputs/apk/<debug|release>/`.

## Структура

```
app/src/main/java/com/evolute/evodeck/
  DashboardActivity.kt      — Compose UI, обработчики ACTION, диалоги
  feature/FeatureCatalog.kt — каталог функций + statusMap
  core/
    AdbShell.kt   — раскладка ассетов в /data/local/tmp/evodeck, apply-скрипты, installApk
    Applier.kt    — применение фичи (общий AdbShell)
    Updater.kt    — самообновление (установка с подтверждением)
    LogUploader.kt, Journal.kt, Adb.kt, Doip.kt, Recipe.kt, Hex.kt
  api/
    EvoApiReceiver.kt — внешний API (по токену, выкл по умолчанию)
    BootReceiver.kt   — повторное применение при загрузке
assets/evodeck/ — apply-скрипты (*.sh), evo.dex, нативные инжекторы/хуки
```

## Ассеты

`AdbShell.stage()` раскладывает в `/data/local/tmp/evodeck/` файлы с расширениями
`.sh/.dex/.json` (а также нативные бинарники/`.so`, если они есть в `assets/evodeck`).
Файлы без расширения (`status-*`, `.last-*`, `last-kill`, `killed`) не раскладываются
и в APK не нужны; при смене версии `stage()` удаляет только файлы ассетов прошлых
версий, статусы и флаги сохраняются.

Нативный `evo.dex` собирается `native/build-native.ps1` (javac + d8) и уже лежит
в `assets/evodeck/evo.dex`. Ptrace-инжектор и `.so`-хуки собираются NDK
(`native/inject/`). Внешние JS-инжекторы не используются.
