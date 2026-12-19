# MorphStage release keep rules.
#
# Main-stage WebView bridge: methods annotated with @JavascriptInterface are invoked by
# name through WebView's reflection path, and the class is looked up as window.MorphStageBridge.
# Keep the bridge and its JS-visible members even when minifyEnabled is turned on for release.
-keep class io.github.morphstage.app.browser.MorphStageBridge { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Compose runtime / Compose compiler metadata compatibility.
-keep class androidx.compose.** { *; }
-dontwarn androidx.compose.**

# Gson models used by the kernel client and diagnostics payloads (reflection-based).
-keep class io.github.morphstage.app.runtime.** { *; }
-keep class io.github.morphstage.app.automation.** { *; }
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-dontwarn com.google.gson.**

# WebView callback classes and JS bridge names must not be stripped.
-keepclassmembers class * extends android.webkit.WebViewClient { *; }
-keepclassmembers class * extends android.webkit.WebChromeClient { *; }

# Keep entry points referenced from the manifest.
-keep class io.github.morphstage.app.MorphStageApplication { *; }
-keep class io.github.morphstage.app.MainActivity { *; }
