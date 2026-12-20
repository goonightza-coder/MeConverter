# Only for the emulator test build (-PrelTest): the test APK calls app and library classes directly, so they keep their names.
-keep class com.goonightza.meconverter.** { *; }
-keep class androidx.** { *; }
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class org.junit.** { *; }
-dontwarn org.junit.**
-keep class com.google.common.** { *; }
-dontwarn com.google.common.**
