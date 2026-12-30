# ТЗ: Сборка под Linux

## Цель

Настроить сборку EvoDeck на Linux параллельно существующей Windows-сборке, чтобы
разработчики на разных ОС использовали одни и те же настройки и код репозитория.

## Требования

- Windows-сборка и Windows-скрипты сохраняются.
- Общие настройки не содержат абсолютных путей конкретной ОС:
  - JDK 17 выбирается через `JAVA_HOME`;
  - Android SDK — через `ANDROID_HOME` или `client/local.properties`;
  - Android NDK — через `ANDROID_NDK_BIN` / `ANDROID_NDK_HOME`.
- Для Gradle используются оба launcher'а: `client/gradlew.bat` (Windows) и
  `client/gradlew` (Linux).
- Нативные скрипты имеют Linux-аналоги:
  - `native/build-native.sh`;
  - `native/build-inject.sh`;
  - `native/build-carvoice.sh`;
  - `native/build-voice.sh`;
  - `native/build-bardim.sh`.
- Release-сборка и проверка APK доступны через `scripts/release.sh`.
- Манифест `native/evo.dex.src.sha256` считается по тому же алгоритму, что и
  `native/dex-manifest.ps1` / `EvoDexManifestTest`.
- Ассеты (`evo.dex`, `.so`, инжекторы) собираются в те же пути
  `client/app/src/main/assets/evodeck/`.
- Документация обновлена для Windows и Linux.

## Проверка

```bash
cd client
./gradlew :app:testDebugUnitTest :app:testReleaseUnitTest --no-daemon
./gradlew assembleDebug
./gradlew assembleRelease
```

Нативные части:

```bash
./native/build-native.sh
./native/build-inject.sh
./native/build-bardim.sh
./native/build-carvoice.sh
./native/build-voice.sh
```

Релиз:

```bash
./scripts/release.sh
```

## Статус

Выполнено в ветке `build-linux` (один коммит с Linux-сборкой, документацией и
настоящим ТЗ).

Проверено на Linux (Ubuntu 26.04): JDK 17 (OpenJDK), Android SDK 34,
build-tools 34.0.0 и NDK r27c. `./gradlew clean assembleDebug assembleRelease`
для всех модулей (`:app`, `:fogbrake`, `:sleepfix`) — `BUILD SUCCESSFUL`;
release без ключа — `app-release-unsigned.apk` (только для локальной проверки).
Все нативные компоненты пересобраны через `native/build-*.sh`:
`evo.dex`, `evo-inject32/64`, `evo-dialhook32.so`, `evo-coverhook64.so`,
`evo-bardimhook32/64.so`, `evo-carvoicehook64.so`, `evo-voice.dex`,
`evo-avm-voice.dex`.
