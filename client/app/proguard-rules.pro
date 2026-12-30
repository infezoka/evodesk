# EvoDeck: защита кода release-сборки.
# R8 удаляет неиспользуемое, переименовывает классы и методы.
# Публичные компоненты Android и библиотека ADB сохраняются.

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-allowaccessmodification
-optimizationpasses 5

# ADB/Okio используют reflection и Kotlin-метаданные.
-keep class dadb.** { *; }
-keep class okio.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class kotlin.Metadata { *; }

# Android-компоненты из манифеста.
-keep class com.evolute.evodeck.DashboardActivity { *; }
-keep class com.evolute.evodeck.ui.home.HomeActivity { *; }
-keep class com.evolute.evodeck.ui.cluster.ClusterActivity { *; }
-keep class com.evolute.evodeck.ui.cluster.ClusterOverlayService { *; }
-keep class com.evolute.evodeck.ui.cluster.ClusterGuardService { *; }
-keep class com.evolute.evodeck.core.MediaListenerService { *; }
-keep class com.evolute.evodeck.api.EvoApiReceiver { *; }
-keep class com.evolute.evodeck.api.BootReceiver { *; }

# Compose и lifecycle поставляют consumer-правила, но фиксируем базу.
-keep class androidx.compose.** { *; }
-dontwarn androidx.compose.**

-dontwarn org.slf4j.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Vosk зовёт libvosk через JNA: имена классов, полей и методов нужны нативному коду.
-keep class com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-dontwarn java.awt.**
