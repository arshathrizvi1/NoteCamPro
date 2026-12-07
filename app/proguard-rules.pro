# Keep custom View subclasses referenced in XML layouts
-keep public class com.notecam.pro.ui.** {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Keep ExifInterface & AndroidX Material components safe
-keep class androidx.exifinterface.** { *; }
-dontwarn androidx.exifinterface.**
