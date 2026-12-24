-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Kekalkan semua kelas model data untuk deserialisasi Firestore (toObject / set)
-keep class com.muzrc.keluargamy360.data.model.** { *; }

-keepclassmembers class * {
    @com.google.firebase.firestore.PropertyName <fields>;
    @com.google.firebase.firestore.PropertyName <methods>;
    @com.google.firebase.firestore.Exclude <fields>;
    @com.google.firebase.firestore.Exclude <methods>;
    @com.google.firebase.firestore.DocumentId <fields>;
    @com.google.firebase.firestore.ServerTimestamp <fields>;
}

# Buang log nyahpepijat verbose/debug/info pada binaan release (tidak menjejaskan AppDiagnosticLogHelper)
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Elak amaran R8 pada kebergantungan pilihan SDK luaran
-dontwarn org.maplibre.**
-dontwarn com.google.crypto.tink.**
-dontwarn javax.annotation.**
