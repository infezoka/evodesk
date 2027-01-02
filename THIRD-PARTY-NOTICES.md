# Сторонние компоненты и происхождение

EvoDeck включает сторонние компоненты. Ниже — их лицензии и обязательства при
распространении. Это не юридическая консультация; перед публичным релизом
обязательства стоит проверить.

## Бинарники в составе APK

| Компонент | Файлы | Лицензия | Обязательства |
|-----------|-------|----------|---------------|
| **Слой EvoDeck** | `assets/evodeck/evo.dex` | разработка EvoDeck | Скомпилированные классы `EvoAdapter`, `EvoAvas`, `EvoCar`, `EvoHvac`, `EvoHvacDaemon`, `EvoInstall`, `EvoInstallSimple`, `EvoKeys`, `QnxCmd`; исходники — `native/src/`. |
| **Инжектор и хуки EvoDeck** | `native/inject/*`, ассеты `evo-inject*`/`*.so` | разработка EvoDeck | Минимальный ptrace-инжектор и `.so`-хуки без сторонних библиотек. |
| **usb_modeswitch** | `assets/evodeck/evo-modeswitch` | GPL-2.0-or-later | Официальный `usb_modeswitch` 2.6.2 (https://www.draisberghof.de/usb_modeswitch/), собран под Android arm64 скриптом `native/build-usb-modeswitch.sh`; исходники и `COPYING.usb-modeswitch` — в `third_party/usb_modeswitch/`. Статически содержит libusb. |
| **usb_modeswitch-data** | `assets/evodeck/evo-modeswitch-config.bin` | GPL-2.0-or-later | Официальная база конфигураций `usb-modeswitch-data` 20191128 (https://www.draisberghof.de/usb_modeswitch/), упакована из `usb_modeswitch.d/` (gzip-tar); исходники и `COPYING.usb-modeswitch-data` — в `third_party/usb_modeswitch/`. |
| **libusb** | статически в `evo-modeswitch` | LGPL-2.1-or-later | `libusb` 1.0.27 (https://github.com/libusb/libusb), статическая сборка; исходники `libusb-1.0.27.tar.bz2` и `COPYING.libusb` — в `third_party/usb_modeswitch/`, пересборка/замена — скриптом `native/build-usb-modeswitch.sh`. |
| **Модули ядра EvoDeck** (`usbserial`, `usb_wwan`, `option`, `ppp_async`) | `assets/evodeck/evo-usbserial.ko`, `evo-usb_wwan.ko`, `evo-option.ko`, `evo-ppp_async.ko` | GPL-2.0 (исходники ядра; `ppp_async` — GPL-2.0-or-later) | Собраны из исходников ядра Linux 5.4.86 (CodeLinaro `msm-5.4`, тег `LA.AU.1.3.2.r2-03600-sa8155_gvmq.0`, коммит `8d398faabff811cc7e9a4b6fa93f2defe265dcb8`) скриптом `native/build-kmods.sh` под vermagic `5.4.86-qgki-g310fb9b27fcd-dirty`. Исходники драйверов, текст `GPL-2.0` (`COPYING.GPL-2.0`) и `SOURCES.md` — в `third_party/kernel-kmod-5.4.86/`. Конфиг ядра снят с ГУ (`/proc/config.gz`, файл `native/kmod/device.config.gz`); таблица CRCs `native/kmod/oem.symvers` восстановлена из штатных vendor-модулей прошивки ГУ скриптом `native/kmod/extract-symvers.py` (`python3 native/kmod/extract-symvers.py out.symvers /vendor/lib/modules/*.ko`). |

## Данные в составе APK

| Компонент | Файлы | Лицензия | Обязательства |
|-----------|-------|----------|---------------|
| **Профили модемов EvoDeck** | `assets/evodeck/evo-modem-profiles.tsv` | GPL-2.0-or-later (данные правил ModemManager) | Таблица VID:PID, ролей USB-интерфейсов и флагов `ID_MM_*` извлечена скриптом `scripts/gen-modem-profiles.py` (перегенерация: `python3 scripts/gen-modem-profiles.py`) из снимка правил ModemManager в `third_party/modemmanager/rules/` (https://github.com/linux-mobile-broadband/ModemManager, ревизия `2c0ecd7`). Строка `12d1:1001` дополнительно добавлена по локальному наблюдению EvoDeck (Huawei E1550: модемный/PPP-порт — if #0; if #2 отвечает на AT, но PPP по нему не поднимается). Код ModemManager в APK не входит и не исполняется; текст лицензии — `third_party/modemmanager/COPYING`. |

Внешние JS-инжекторы и их компоненты в составе APK и зависимостях
**не используются**.

## Библиотеки клиента (Gradle)

| Библиотека | Лицензия |
|------------|----------|
| AndroidX / Jetpack Compose (Material3, activity-compose, lifecycle) | Apache-2.0 |
| `dev.mobile:dadb` | Apache-2.0 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | Apache-2.0 |
| Kotlin stdlib | Apache-2.0 |
| `com.alphacephei:vosk-android` (`libvosk.so`: Vosk и Kaldi) | Apache-2.0 |
| `net.java.dev.jna:jna` (`libjnidispatch.so`) | Apache-2.0 или LGPL-2.1-or-later, используем по Apache-2.0 |

Модель распознавания `vosk-model-small-ru-0.22` (Apache-2.0) в APK и репозиторий не входит: её скачивает владелец с `alphacephei.com`.

## Код EvoDeck

Все скрипты и хелперы в `client/app/src/main/assets/evodeck/` имеют имена
`evo-*` и написаны для EvoDeck. Сторонние скрипты и модули, кроме указанных выше
`usb_modeswitch`, статически связанного `libusb` и модулей ядра, в состав APK не
входят.
