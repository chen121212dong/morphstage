# ui-browser consumer keep rules: applied to any module or app consuming ui-browser.
#
# The main-stage bridge is exposed to JavaScript through @JavascriptInterface and
# window.MorphStageBridge; both the class name and the annotated method names must survive
# R8/ProGuard shrinking and obfuscation.
-keep class io.github.morphstage.app.browser.MorphStageBridge { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Bridge boundary / policy classes are referenced by name in diagnostics and tests.
-keep class io.github.morphstage.app.browser.BrowserBoundary { *; }
-keep class io.github.morphstage.app.browser.MainStageBridgeBoundary { *; }
-keep class io.github.morphstage.app.browser.IsolatedBrowserBridgeBoundary { *; }
-keep class io.github.morphstage.app.browser.WebViewBridgePolicy { *; }
