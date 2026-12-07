# Add only rules that are proven necessary after R8 testing.

# In-app messages: the page calls AppsOnAirIamNative.postMessage() by name through
# addJavascriptInterface. R8 would otherwise rename or strip the method in a minified host app.
-keepclassmembers class com.appsonair.apppush.iam.render.IamWebView$JsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
