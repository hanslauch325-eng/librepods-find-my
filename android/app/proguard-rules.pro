# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

-keep class me.kavishdevar.librepods.utils.KotlinModule { *; }
-keep class me.kavishdevar.librepods.xposed.** { *; }
-keep class me.kavishdevar.librepods.findmy.macadi.NativeAdi { *; }
-keep class me.kavishdevar.librepods.findmy.FindMyPython { *; }
-keep class com.chaquo.python.** { *; }
-keep class io.github.libxposed.** { *; }
-keepclassmembers class * {
    native <methods>;
}

# Room / Room3 & WorkManager reflection-instantiated *_Impl databases and workers
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep class * extends androidx.room3.RoomDatabase { <init>(); }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keep class **.*_Impl { *; }
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class me.kavishdevar.librepods.database.** { *; }

# Protobuf & Kotlinx Serialization
-keep class * extends com.google.protobuf.GeneratedMessageLite { *; }
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-keep,includedescriptorclasses class me.kavishdevar.librepods.**$$serializer { *; }
-keepclassmembers class me.kavishdevar.librepods.** {
    *** Companion;
}
-keepclasseswithmembers class me.kavishdevar.librepods.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-dontwarn io.github.libxposed.**
-dontwarn org.lsposed.**
-dontwarn com.chaquo.**
-dontwarn javax.annotation.**
-dontwarn org.slf4j.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn androidx.room.**
-dontwarn androidx.room3.**
