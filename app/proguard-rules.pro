# JNA & Mozilla UniFFI (FFI-Brücke zum Rust-Core)
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class de.schichtwecker.app.uniffi.** { *; }
-dontwarn java.awt.**

# Android-Einstiegspunkte
-keep class de.schichtwecker.app.AlarmReceiver { *; }
-keep class de.schichtwecker.app.BootReceiver { *; }
-keep class de.schichtwecker.app.AlarmService { *; }
-keep class de.schichtwecker.app.AlarmActivity { *; }
-keep class de.schichtwecker.app.MainActivity { *; }
-keep class de.schichtwecker.app.ShiftWidget { *; }

# Zeilennummern für saubere Stacktraces behalten
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
