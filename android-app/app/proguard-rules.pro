-keepattributes *Annotation*, InnerClasses
-keep class com.personal.notisync.model.** { *; }
-keepclassmembers class com.personal.notisync.model.** { *; }
-keep class com.personal.notisync.network.** { *; }
-keepclassmembers class com.personal.notisync.network.** { *; }
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}
-keepclassmembers class kotlinx.serialization.json.** { *; }
-dontwarn kotlinx.serialization.**
-dontwarn okio.**
-dontwarn okhttp3.**
