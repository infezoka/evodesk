# FogBrake: защита кода.
# R8 оставляет публичные компоненты Android и библиотеку ADB, остальное переименовывает.

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
# dadb работает с ADB-протоколом и использует рефлексию/сериализацию — не трогаем.
-keep class dadb.** { *; }
-dontwarn org.slf4j.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Манифест-компоненты сохраняются автоматически, но фиксируем явно.
-keep class com.evolute.fogbrake.MainActivity { *; }
-keep class com.evolute.fogbrake.FogBrakeService { *; }
