# EvoDeck

Неофициальное приложение-тюнер для головного устройства Evolute i-Space / Seres M5
(ROM F515, SoC SA8155, гостевой Android 11 под QNX).

Пакет: `com.evolute.evodeck`. Версия: **1.150** (versionCode 151).

> Приложение бесплатное.

## Архитектура

```
Compose Dashboard (DashboardActivity)
  ├─ Applier ──> AdbShell (ADB loopback 127.0.0.1:5555)
  │                └─ /data/local/tmp/evodeck/apply/*.sh
  │                     ├─ native: evo.dex (EvoCar/ICarProperty, EvoAdapter/SeresPlatformAdapter,
  │                     │          EvoAvas, EvoKeys, EvoHvac, EvoInstall, EvoSelinuxHold, QnxCmd)
  │                     └─ ptrace-инжектор EvoInject + .so-хуки (нативно)
  ├─ PlatformAdapterClient ──> CarProperty (режимы езды, яркость приборки, двери/люк)
  ├─ BinderCmd ──> pm/am/settings/cmd/appops из домена shell под SELinux Enforcing
  ├─ SelinuxHold / EvoSelinuxHold ──> общий реестр окон в /dev/evodeck-hold
  ├─ VehicleGateway ──> EvoCar stream: скорость, SOC, ДВС (RPM 0x2140016c подтверждён),
  │                     климат, сиденья, обогрев руля, двери/люк
  ├─ MediaMonitor / WheelMedia / CallResume ──> активный плеер и продолжение после звонка
  ├─ BootReceiver ──> повторное применение включённых тумблеров
  ├─ EvoApiReceiver ──> внешний API (по токену, выкл по умолчанию)
  ├─ Journal ──> журнал событий + последний краш
  ├─ LogUploader / DiagBundle ──> logsrv /v1/logs (VIN и серийник маскируются)
  └─ Updater ──> logsrv /v1/app/latest (установка только с подтверждением)
```

Внешние JS-инжекторы не используются: все функции реализованы нативно (Java-хелперы в `evo.dex`,
`app_process`, CarProperty/CarService API, AppOps) либо через встроенный
ptrace-инжектор и минимальные `.so`-хуки. ADB включается на устройстве через
DoIP/UDS (`Doip.kt`/`Recipe.kt`), далее команды идут по loopback.

## Функции (по разделам)

- **Программы** — установка APK с флешки и из файлового менеджера через
  `EvoInstall` (PackageInstaller, работает в `Enforcing`, окно SELinux согласовано
  через общий реестр; `EvoInstallSimple` — старый путь), перезапуск сторонних
  приложений, каталог приложений по заданным ссылкам, автозапуск приложений,
  выдача разрешений пакету, «Открывать EvoDeck после загрузки», **«Полный экран
  EvoDeck»**, камеры Навигатора.
- **Обслуживание** — «Сон без перезагрузки» (`evo-camrest.sh`: гасит камеры
  при ACC off и поднимает EVS/регистратор/360° при ACC on), установка APK из
  неизвестных источников (bind-mount конфига установщика), погода: геолокация,
  бэкап APK любого приложения, диагностика, ADB-консоль, безопасность (внешний API
  и токен), **логи с кнопкой «Отправить разработчику»** (пакет `diag`:
  `journal`, `boots`, `keeper`, `hvac`, `rpm-capture`, `call-resume`, `dialplus` и
  др.; VIN и `ro.serialno` маскируются, большие файлы обрезаются до хвоста),
  **фиксы прошивки по логам** (`LogFixBridge`: ограничение размера logd, чистка
  логов Навигатора и Карт, остановка заводского tcpdump/systemlogserver, обрезка
  логов EvoDeck).
- **Звук и голос** — заглушить голос ассистента (AppOps `PLAY_AUDIO=ignore` для
  `<штатный голосовой ассистент>`), «+» в номерах Bluetooth-звонков (ptrace-хук
  `Parcel::writeString16` в `<штатная звонилка>`; сторож не перезаписывает флаг на
  ходу, стартует раньше после загрузки с повторами 3–40 с, в журнале — время
  звонка, состояние хука и число исправленных номеров),
  **продолжение музыки после звонка** (`CallResume`: запоминает игравший плеер,
  после завершения звонка пробует `play()`, затем кнопку/запуск Кинопоиска и
  другие способы до 20 с; ручная пауза и новый звонок отменяют повторы, работает
  без открытого главного экрана; последний игравший плеер хранится 12 ч),
  **«Громкость системных звуков»** в разделе «Звук и голос» (уведомления, звонок
  телефона, звуки интерфейса 1…3, поворотники/предупреждения Chime 0…2, касания и
  замки; недоступные строки с причиной; «Вернуть как было»), карточка «Громкость»
  на главном экране (уведомления — группа `USAGE_NOTIFICATION` в `ICarAudio`,
  поворотники — Chime Volume), диагностика `usage N`/`group ID` в `EvoAudio`,
  голосовой мост Home Assistant, **отключить звук AVAS** (`EvoAvas` + HIDL
  `IAudioControl.setAvasMode`).
- **Приборка и экран** — слой приборки EvoDeck: единый стиль карточек (в редакторе
  и на приборке), свободное размещение (1280×480) и индивидуальный размер, темы,
  сетка 8 px, направляющие и «Упорядочить»; дефолтная раскладка — два ровных
  столбца 120×88 по бокам; кнопка «Выход»; обложка и трек активного локального
  плеера на **штатной карточке** `<штатный медиасервис>` через нативный хук
  (тумблер «Обложка трека на приборке» — в разделе «Приборка и экран»; во время
  звонка окна слоя EvoDeck скрываются и возвращаются после завершения); **RPM ДВС** —
  подтверждённый `0x2140016c` (текст, цвет и дуга из одного источника, «0?» до
  первого полного цикла 0 → работа → 0, ловля и диагностика в «Диагностике
  сигналов»); **значки карточек** следуют теме (`ClusterPalette`); **«Обслуживание → Затемнение»** —
  одна карточка для экрана ГУ (Extra Dim, пресеты 20…99 %; из «Быстрых тумблеров»
  затемнение убрано) и штатной приборной панели (яркость 0…100 %, `ID_IC_BRIGHTNESS` через
  `PlatformAdapterClient`); **полный экран EvoDeck** — скрытие полос SeresSystemUI
  хуком `evo-bardimhook*.so`/`bar.hide` (страховочный срок 180 с) плюс immersive;
  полосы возвращаются в других приложениях и при выключении тумблера.
- **Машина** — перехват кнопок руля: нативный помощник `EvoKeys` (`evo.dex`,
  вендорский `input_policy`, сцены 507/525), одно/двойное/долгое нажатие, редактор
  назначений; действия: медиа активного потока, заигравшего последним (Яндекс Музыка,
  Кинопоиск, StreamTube; для StreamTube пауза с проверкой и запасными каналами,
  «вперёд/назад» — перемотка ±15 с), голос
  (ассистент/Алиса/Навигатор/стороннее приложение), громкость, климат, экраны
  EvoDeck, режимы езды (ЭКО/Комфорт/Спорт) и электро/приоритет топлива. Также:
  стоп-сигнал из задних ПТФ при рекуперации (FogBrake), калибровка датчика
  климата, **объединённая карточка «Сиденья и руль»** (4 зоны подогрева/вентиляции
  + обогрев руля: 3 ступени + выкл, статус `0x21400423`, команда `0x214002c1`;
  старые карточки `wheel_heat` переносятся в неё), функция сценария `wheel.heat` и
  пресеты подогрева водителя.
- **Климат** — карточка климата, уставка STEP 0,5 °C, AUTO/обдув/вентилятор/A/C/
  рециркуляция/обогрев стёкол, `EvoHvacDaemon` (DAEMON_VERSION 7, TCP + FIFO),
  калибровка датчика по внешнему термометру: замер помнит режим (питание/вентилятор/A/C),
  поправка показа действует 15 минут (иначе «датчик 28°» без поправки, при дрейфе — «≈»),
  компенсация уставки — отдельный тумблер, по умолчанию выключена (свежий замер,
  серия от 40 минут, разброс ≤ 1,5 °C; `T_set + bias + E`, 17…32), «Авто EvoDeck»
  (обдув лицо / лицо+ноги / ноги по фазам с гистерезисом, удержанием 5 мин, паузой
  15 мин при ручном вмешательстве; только при выключенном штатном AUTO; по
  умолчанию выключен), пользовательские пресеты. Опыт 22.12.2026: прямая запись
  уставки сразу читается в `0x216004b5`, AUTO при ней не выключается; обогрев руля
  добавлен в белый список демона.
- **Статистика поездок** — отдельный экран из рейла («Обзор» и другие разделы):
  расход топлива, CSV/.stats (до 100 файлов), загрузка на настраиваемый сервер.
- **Автоматизация** — редактор сценариев: триггеры по сигналам, порогам и событиям,
  условия, действия, проверка правил, поиск циклов и сухой прогон; сценарии хранятся
  отдельно у каждого профиля; рантайм живёт в процессе и стартует при загрузке ГУ.
  Пресеты подогрева водителя включают обогрев руля.
- **Профили водителей** — у каждого отдельный главный экран, сценарии и раскладка
  приборки; переключение по нажатию на имя в статус-строке.
- **Редактор приборки** — превью 1280×480, единый рендер карточек с живым слоем,
  свободное размещение и индивидуальный размер, сетка 8 px, линии выравнивания,
  «Упорядочить» с возвратом, минимальный читаемый размер; кнопка «Выход» не
  вытесняется при длинной теме.
- **Обновление и ADB** — OTA с прогресс-баром скачивания/проверки/установки,
  обязательные sha256/size/подпись; автовключение ADB после ребута
  (`AdbAutoEnable`, `WRITE_SECURE_SETTINGS`), быстрое чтение `adb_enabled`,
  self-heal, OTA/установка в `Enforcing`; `BinderCmd` запускает `pm/am/settings/
  cmd/appops` через `runcon u:r:shell:s0`, чтобы они не зависали; SelfGrant не
  тратит 10-минутный интервал без ADB.
- **SELinux** — режим по умолчанию `Enforcing`; `EvoInstall`, `EvoHvacDaemon`,
  `SelinuxWindow` и shell-скрипты используют общий межпроцессный реестр hold в
  `/dev/evodeck-hold` (`owed`/`done`/`deferred`, владелец = pid + starttime,
  возраст по uptime): последний живой владелец возвращает `Enforcing`, долг
  погибшего подхватывает следующий. Метка heartbeat-файлов хуков
  (`bardim.alive`, `cover.alive`) ставится временно и возвращается, если удара
  нет 10 с.
- **Совместимость с ускорителем карт** — `SpeedupKeep`/`evo-speedup-keep.sh` для
  приложения ускорителя карт: после ребута
  восстанавливает `speedup_active_boot`, watchdog и сервисы без `settings` из
  root-домена (до 3 подъёмов за загрузку, запасной `boot_count`, причина пропуска
  в `speedup-keep.log`).
- **Производительность** — нативные хелперы/скрипты, QNX и display 1,
  `LifecycleFlow` (подписки и анимации только на видимом экране), оптимизация
  Compose/приборки и замеры; быстрый старт: главный экран через ~5 с после
  `BOOT_COMPLETED`, профили/раскладка/настройки/затемнение/руль/хранитель в фоне,
  `evo-keys-apply.sh` ждёт EvoKeys до 25 с и не гасит его, повторы 3/5/10 с,
  автозапуск приложений через 12 с после `BOOT_COMPLETED` и поверх EvoDeck,
  логфикс без подсчёта гигабайтных папок на старте.
- **Ассеты** — все скрипты и хелперы EvoDeck с именами `evo-*` в
  `client/app/src/main/assets/evodeck/`.
- **Холодный ребут при ACC off/on** — диагностика QNX/12 В/фреймворка.

## Каналы

`test` (бета) и `release`. Канал зашит в `BuildConfig.CHANNEL`.

## Безопасность

- Сервер: в публичной версии адрес logsrv — плейсхолдер `https://logs.example.com`,
  ключ пуст (`LogConfig`, FogBrake `UpdateChecker`) — логи и OTA не работают, пока не
  указан адрес. Голосовой мост и загрузка статистики поездок по умолчанию выключены,
  пользователь настраивает их на внешний сервер; адреса и ключи авторов не публикуются.
- Внешний API — **выключен по умолчанию**, требует совпадения токена (токен
  генерируется на устройстве, `SecureRandom`).
- Обновление — на старте только уведомление, установка только с подтверждением;
  проверка размера + sha256, подпись сверяет Android при переустановке.
- Опасные действия (root-команда, вкл API) — с подтверждением.
- SELinux после коротких окон и операций всегда возвращается в `Enforcing`; общий
  реестр hold не даёт одному владельцу вернуть режим посреди чужой операции.

## Сборка

### Общие требования

- JDK 17; путь задаётся через `JAVA_HOME` (или `EVODECK_JAVA_HOME`). Обёртки
  `gradlew.bat`/`gradlew` дополнительно ищут JDK 17 в типовых местах установки;
  в `gradle.properties` абсолютных путей ОС нет.
- Android SDK: `platforms;android-34`, `build-tools` 34.x, `platform-tools`.
  Путь — `ANDROID_HOME`/`ANDROID_SDK_ROOT` или `client/local.properties`
  (`sdk.dir=...`, файл не коммитится).
- Android NDK r27c+ — только для пересборки нативных `.so`/инжекторов.
  Путь — `ANDROID_NDK_BIN` (каталог `toolchains/llvm/prebuilt/<host>/bin`) или
  `ANDROID_NDK_HOME`; на Linux также ищется в `$ANDROID_HOME/ndk/*`.
- Gradle-обёртка в репозитории: `client/gradlew.bat` (Windows),
  `client/gradlew` (Linux). Версия Gradle — 8.7, скачивается wrapper'ом.
- Ключ подписи `client/keystore.properties` / `.jks` в git не хранится.

### Windows

Если JDK 17 установлен в типовое место (Eclipse Adoptium, Microsoft, Zulu,
Corretto и др.), `gradlew.bat` найдёт его сам. Явно задать путь можно через
`JAVA_HOME` или `EVODECK_JAVA_HOME`.

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17..."
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
cd client
.\gradlew.bat :app:testDebugUnitTest :app:testReleaseUnitTest --no-daemon
.\gradlew.bat assembleDebug
.\gradlew.bat assembleRelease
```

Нативные части (`.ps1` подбирают `javac`, `d8.bat`, NDK `*.cmd`):

```powershell
.\native\build-native.ps1
.\native\build-inject.ps1
.\native\build-bardim.ps1
.\native\build-carvoice.ps1
.\native\build-voice.ps1
```

Релиз с проверками: `.\scripts\release.ps1` (при необходимости сам пересобирает
`evo.dex`, проверяет подпись и `sha256`).

### Linux

Установить JDK 17 и Android SDK (`platforms;android-34`, `build-tools;34.0.0`,
`platform-tools`), например:

```bash
sudo apt install openjdk-17-jdk-headless
# Android SDK 34 / build-tools 34.0.0 / NDK r27c — через sdkmanager либо пакеты:
# google-android-platform-34-installer
# google-android-build-tools-34.0.0-installer
# google-android-ndk-r27c-installer   # нужен только для native/build-*.sh
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export ANDROID_HOME=/usr/lib/android-sdk
export PATH="$JAVA_HOME/bin:$PATH"
# или: echo 'sdk.dir=/usr/lib/android-sdk' > client/local.properties
```

Сборка:

```bash
cd client
./gradlew :app:testDebugUnitTest :app:testReleaseUnitTest --no-daemon
./gradlew assembleDebug      # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease    # без ключа: app/build/outputs/apk/release/app-release-unsigned.apk
```

Нативные части (Linux-аналоги: `d8`, `aapt2`, `apksigner` без расширений;
NDK clang без `.cmd`):

```bash
./native/build-native.sh
./native/build-inject.sh
./native/build-bardim.sh
./native/build-carvoice.sh
./native/build-voice.sh
```

Релиз с проверками: `./scripts/release.sh`; для локальной debug-подписи —
`./scripts/release.sh --allow-debug`. Без ключа `assembleRelease` даёт
неподписанный APK, который подходит только для локальной проверки.

### Нативные ассеты и подпись

Нативный `evo.dex` собирается отдельно (`native/build-native.ps1` /
`native/build-native.sh`) и лежит в `client/app/src/main/assets/evodeck/evo.dex`.
`native/dex-manifest.ps1` / `native/lib.sh` считают одинаковый SHA-256
(`native/evo.dex.src.sha256`), скрипт релиза не даст собрать APK со старым dex.
Нативные инжектор и хуки собираются NDK (см. `native/inject/`) через
`native/build-*.ps1` (Windows) или `native/build-*.sh` (Linux).

APK: `client/app/build/outputs/apk/<debug|release>/`.

## Сервер логов (logsrv)

FastAPI + Docker за Traefik (file-provider, порт 443). Аутентификация
fail-closed: пустые ключи → 503, пока не задан `LOG_ALLOW_NO_AUTH=1`.
См. `logsrv/README.md` и `logsrv/.env.example`.

## Лицензии и происхождение

См. [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md). Внешние JS-инжекторы в составе и зависимостях не используются. Код EvoDeck распространяется под лицензией MIT
(см. [LICENSE](LICENSE)).
