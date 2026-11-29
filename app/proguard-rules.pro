-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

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

# Elak amaran R8 pada kebergantungan pilihan SDK luaran
-dontwarn org.maplibre.**
-dontwarn com.google.crypto.tink.**
-dontwarn javax.annotation.**
