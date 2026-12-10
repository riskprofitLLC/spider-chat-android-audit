# F7: правила R8 для release-варианта (minify + shrink resources включены).
# uniffi-биндинги дергают нативные методы через JNA по имени класса — R8 не должен
# переименовывать или вырезать эти классы, иначе UnsatisfiedLinkError/NoSuchMethodError
# на старте ядра в релизном APK.

# Сгенерированные uniffi-классы spider-core (CoreGateway, события, записи, исключения).
-keep class uniffi.spider_core.** { *; }

# JNA runtime: direct mapping и native-вызовы. JNA читает поле Pointer.peer через
# JNI GetFieldID по имени — R8 обязан сохранить и класс, и имена членов (иначе
# UnsatisfiedLinkError "Can't obtain peer field ID" в release, поймано на эмуляторе).
-keep class com.sun.jna.** { *; }
-keepclassmembers class com.sun.jna.** { *; }
-keepnames class com.sun.jna.** { *; }
-keep class com.sun.jna.Pointer { *; }
-keepclassmembers class com.sun.jna.Pointer { long peer; }
-keep class com.sun.jna.Pointer { long peer; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn com.sun.jna.**

# Код приложения и общего домена: рефлексии нет, но держим имена целиком —
# приложение, а не библиотека, размер не критичен, а отладка релиза читаемее.
-keep class spider.chat.** { *; }

# Читаемые stack trace в релизных крешах (имена файлов/строки сохраняются).
-keepattributes SourceFile,LineNumberTable

# Опциональные зависимости, которых нет в classpath: не ронять R8 варнингами.
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn org.ietf.**
# F-26: JDBC-драйвер SQLDelight (org.sqlite.jdbc3) исключён из зависимостей Android —
# его классы на устройстве не нужны, ссылки на java.sql/slf4j не должны ронять R8.
-dontwarn java.sql.**
-dontwarn org.slf4j.**
-dontwarn org.sqlite.**
