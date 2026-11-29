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

# ---- QuickNovel fork: R8 rules ----
# Keep the app's own code (Jackson/reflection-heavy data classes, providers)
-keep class com.lagradost.quicknovel.** { *; }
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations

# Jackson + Kotlin
-keep class com.fasterxml.jackson.** { *; }
-keep class kotlin.Metadata { *; }
-keepclassmembers class * { @com.fasterxml.jackson.annotation.* <fields>; @com.fasterxml.jackson.annotation.* <methods>; }
-dontwarn com.fasterxml.jackson.databind.**
-dontwarn java.beans.**
-dontwarn javax.xml.**
-dontwarn org.w3c.dom.**

# NiceHttp / OkHttp / jsoup / slf4j / pdfbox / mlkit
-keep class com.lagradost.nicehttp.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.slf4j.**
-dontwarn org.jsoup.**
-keep class com.tom_roush.** { *; }
-dontwarn com.tom_roush.**
-dontwarn org.bouncycastle.**
-dontwarn com.gemalto.jp2.**
-keep class com.google.mlkit.** { *; }
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**

# Markwon / CommonMark optional classes
-dontwarn org.commonmark.**
-dontwarn io.noties.markwon.**
