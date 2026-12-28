# Add only rules that are proven necessary after R8 testing.

# In-app messages: the page calls AppsOnAirIamNative.postMessage() by name through
# addJavascriptInterface. R8 would otherwise rename or strip the method in a minified host app.
-keepclassmembers class com.appsonair.apppush.iam.render.IamWebView$JsBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# OkHttp 4.9.1 refers to these optional TLS providers, which Android apps don't ship. Without
# these lines R8 stops a minified host app's build with "Missing classes".
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
