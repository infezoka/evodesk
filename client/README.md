# EvoDeck — клиент (Android)

Kotlin + Jetpack Compose (Material3). Один экран `DashboardActivity`, список
функций — `feature/FeatureCatalog.kt`, применение — `core/Applier.kt` → `core/AdbShell.kt`.

Пакет: `com.evolute.evodeck`.

## Требования

- JDK 17 (Temurin). Выбирается через `JAVA_HOME` (или `EVODECK_JAVA_HOME`);
  обёртки `gradlew.bat`/`gradlew` также ищут JDK 17 в типовых местах установки.
- Android SDK (compileSdk 34, minSdk 26, targetSdk 34), `ANDROID_HOME` /
  `ANDROID_SDK_ROOT` или `client/local.properties` (`sdk.dir=...`).
- Launcher в репозитории: `gradlew.bat` (Windows), `./gradlew` (Linux).
- Для нативных ассетов — NDK r27c+ (`ANDROID_NDK_BIN` / `ANDROID_NDK_HOME`).
- `compileSdk 34` требует `platforms;android-34` и `build-tools` 34.x.

## Сборка

Windows:
```
gradlew.bat :app:testDebugUnitTest :app:testReleaseUnitTest --no-daemon
gradlew.bat assembleDebug      # CHANNEL=test
gradlew.bat assembleRelease    # без ключа — unsigned APK
```

Linux:
```
./gradlew :app:testDebugUnitTest :app:testReleaseUnitTest --no-daemon
./gradlew assembleDebug
./gradlew assembleRelease
```

APK: `app/build/outputs/apk/<debug|release>/`. Без `client/keystore.properties`
release остаётся неподписанным (`app-release-unsigned.apk`) — годится только для
локальной проверки.

Нативные скрипты: Windows — `native/build-*.ps1`, Linux — `native/build-*.sh`
(подробности и команды в корневом `README.md`).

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

Нативный `evo.dex` собирается `native/build-native.ps1` (Windows) или
`native/build-native.sh` (Linux) — javac + d8; уже лежит в
`assets/evodeck/evo.dex`. Ptrace-инжектор и `.so`-хуки собираются NDK
(`native/inject/`) через `native/build-*.ps1` / `native/build-*.sh`.
Внешние JS-инжекторы не используются.

Release на Windows: `scripts/release.ps1`; на Linux: `scripts/release.sh`.
