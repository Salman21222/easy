# Keep JS bridge methods for Android WebView
-keepclassmembers class com.salmanstudio.igquickcopy.MainActivity$AndroidBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class com.salmanstudio.igquickcopy.FloatingPopupService$PopupBridge {
    @android.webkit.JavascriptInterface <methods>;
}
