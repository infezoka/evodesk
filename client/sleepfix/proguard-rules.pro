# SleepFix: dadb работает с ADB-протоколом и использует рефлексию — не трогаем.

-keep class dadb.** { *; }
-dontwarn org.slf4j.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
