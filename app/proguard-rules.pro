# JS-мост WebView: НЕ обфусцировать и не удалять @JavascriptInterface-методы,
# иначе window.AronaNative.* перестанет находиться из static/index.html.
-keepclasseswithmembernames class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.shittim.arona.MainActivity$AronaBridge { *; }
