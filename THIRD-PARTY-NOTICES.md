# Сторонние компоненты и происхождение

EvoDeck включает сторонние компоненты. Ниже — их лицензии и обязательства при
распространении. Это не юридическая консультация; перед публичным релизом
обязательства стоит проверить.

## Бинарники в составе APK

| Компонент | Файлы | Лицензия | Обязательства |
|-----------|-------|----------|---------------|
| **Слой EvoDeck** | `assets/evodeck/evo.dex` | разработка EvoDeck | Скомпилированные классы `EvoAdapter`, `EvoAvas`, `EvoCar`, `EvoHvac`, `EvoHvacDaemon`, `EvoInstall`, `EvoInstallSimple`, `EvoKeys`, `QnxCmd`; исходники — `native/src/`. |
| **Инжектор и хуки EvoDeck** | `native/inject/*`, ассеты `evo-inject*`/`*.so` | разработка EvoDeck | Минимальный ptrace-инжектор и `.so`-хуки без сторонних библиотек. |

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
`evo-*` и написаны для EvoDeck. Сторонние скрипты и модули в состав APK не входят.
