# UniFFI bindings are reached from native code through JNA; keep them intact.
-keep class io.github.davidldawes.pairline.core.** { *; }
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-dontwarn java.awt.**
