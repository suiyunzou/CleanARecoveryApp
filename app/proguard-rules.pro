# Keep the application's existing APIs, names and data models intact.
# Only remove unreachable library code. Public device tests also call app APIs.
-dontobfuscate
-dontoptimize
-keep class com.example.cleanrecovery.** { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Only the instrumented Release APK calls these library methods. The test APK
# shares the app's libraries and R8 does not see its calls when shrinking the app.
-keep class kotlin.LazyKt** {
    public static *** lazy(...);
}
-keep class androidx.concurrent.futures.** { public *; }
-keepclassmembers class androidx.recyclerview.widget.ItemTouchHelper { *** mCallback; }
-keepclassmembers class androidx.recyclerview.widget.RecyclerView {
    public *** findViewHolderForAdapterPosition(int);
}
-keepclassmembers class androidx.core.graphics.ColorUtils {
    public static double calculateContrast(int,int);
}
-keepclassmembers class androidx.core.view.WindowInsetsControllerCompat {
    public boolean isAppearanceLight*();
}
-keepclassmembers class androidx.webkit.WebSettingsCompat {
    public static boolean isAlgorithmicDarkeningAllowed(android.webkit.WebSettings);
}
-keepclassmembers class com.google.android.gms.tasks.Tasks {
    public static *** await(...);
}
-keepclassmembers class com.google.mlkit.vision.common.InputImage {
    public static *** fromBitmap(android.graphics.Bitmap,int);
}
-keepclassmembers class com.google.zxing.qrcode.QRCodeWriter {
    public <init>();
    public *** encode(java.lang.String,com.google.zxing.BarcodeFormat,int,int);
}
-keepclassmembers class com.yausername.youtubedl_android.YoutubeDLRequest {
    public <init>(java.util.List);
}
