# Preserve generic signatures, annotations, and nested classes for Gson & Retrofit
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
-keepattributes *Annotation*

# Keep Gson models and update DTOs intact under R8
-keep class com.google.weatherapp.data.** { *; }
-keep class com.google.weatherapp.update.** { *; }
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Retrofit2 & OkHttp3
-dontwarn okio.**
-dontwarn okhttp3.**
-dontwarn retrofit2.**
-keepclasseswithmembers interface * {
    @retrofit2.http.* <methods>;
}

# MapLibre GL Native SDK
-keep class org.maplibre.** { *; }
-dontwarn org.maplibre.**

# WorkManager workers invoked reflectively
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# AppWidgets, Notification receivers & FileProvider
-keep class com.google.weatherapp.widget.** { *; }
-keep class com.google.weatherapp.notification.** { *; }
