-keepattributes JavascriptInterface,*Annotation*,InnerClasses,EnclosingMethod
-keep public class com.najm.screens.MainActivity {
    *;
}
-keep public class com.najm.screens.MainActivity$AndroidPlayerBridge {
    *;
}
-keepclassmembers class com.najm.screens.MainActivity$AndroidPlayerBridge {
    @android.webkit.JavascriptInterface <methods>;
    *;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn androidx.media3.**
-dontwarn okhttp3.**
-dontwarn okio.**
