# KeluargaMY-360

Aplikasi Android penjejakan lokasi dan keselamatan keluarga (*Family Tracking*) yang dibina menggunakan **Kotlin**, **Jetpack Compose**, **MapLibre**, dan **Firebase**.

- **Repositori:** https://github.com/MuzRC/KeluargaMY-360
- **ID Aplikasi (`applicationId`):** `com.muzrc.keluargamy360`
- **Platform:** Android 8.0 Oreo ke atas (`minSdk 26`, `targetSdk 35`, `compileSdk 35`)
- **Seni Bina Disokong (`abiFilters`):** `arm64-v8a`, `armeabi-v7a`
- **Bahasa Sumber (`resourceConfigurations`):** Bahasa Melayu (`ms`) & Inggeris (`en`)
- **Versi Kod Sumber (`app/build.gradle.kts`):** `v1.0.0` (`versionCode = 1`) — *Nota: `version.json` pada cabang `main` menyenaraikan `latestVersion: "2.2.0"` (`versionCode: 220`).*

---

## Ciri Utama

### Navigasi 4 Tab (`MainDashboardScreen.kt`)
1. **Peta (`MapScreen.kt`)**
   - Paparan peta keluarga berasaskan **MapLibre Android SDK** tanpa memerlukan kunci API peta.
2. **Zon (`PlacesScreen.kt`)**
   - Pengurusan zon selamat dan pemantauan keluar/masuk kawasan melalui `GeofenceReceiver`.
3. **Aktiviti**
   - Butang pantas **Hantar Status 'Saya Selamat'**.
   - Kad ringkasan **Perjalanan & Jarak Hari Ini** (bilangan perjalanan, minit bergerak, jumlah jarak dalam km, dan kelajuan maksimum dalam km/j).
   - **Log Aktiviti Keluarga** dengan penapis **Zon Sahaja** bagi rekod jenis `GEOFENCE` (masuk/keluar), selain sokongan ikon/log `SOS`, `CHECKIN`, `BATTERY`, `SPEED`, `STOP_ALERT`, dan `RING`.
4. **Tetapan & Keselamatan**
   - Tukar **Nama Paparan Akaun** dan tetapkan **Nama Panggilan Ahli** peribadi (dipaparkan secara tempatan pada telefon sendiri sahaja).
   - Paparan dan salin **Kod Jemputan** kumpulan keluarga.
   - Suis **Perkongsian GPS Masa Nyata**, **Amaran Automatik Bateri Lemah (< 15%)**, **Amaran Berhenti Lama Luar Zon** (pilihan 15 / 20 / 30 / 45 minit), dan **Amaran Had Laju** (80–140 km/j).
   - **Bunyi Notifikasi Tersuai** untuk *Zon Selamat* dan *Amaran Kecemasan SOS* (pilihan nada sistem atau fail audio/MP3).
   - **Diagnostik Sistem**: paparan mod rangkaian, bilangan barisan luar talian, penapis kategori (`SYNC`, `SERVIS`, `GPS`, `TRIP`), eksport log ke folder `Downloads` dalam format `.txt`, dan padam log.
   - **Versi Aplikasi & Semak Kemas Kini** terus di dalam aplikasi melalui GitHub Releases.
   - Pilihan **Keluar Kumpulan Keluarga** dan **Log Keluar Akaun**.

### Perkhidmatan Latar Belakang & Keselamatan (`AndroidManifest.xml`)
- **`LocationTrackingService`** — *Foreground Service* (`foregroundServiceType="location"`) untuk jejak lokasi di latar belakang.
- **`MyFirebaseMessagingService`** — penerimaan notifikasi melalui Firebase Cloud Messaging (`com.google.firebase.MESSAGING_EVENT`).
- **`GeofenceReceiver`** — penerima peristiwa masuk/keluar zon selamat.
- **`BootReceiver`** — menghidupkan semula servis selepas telefon dihidupkan semula atau aplikasi dikemas kini (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `QUICKBOOT_POWERON`).
- **`FileProvider`** — berkongsi fail APK kemas kini secara selamat menggunakan `${applicationId}.fileprovider` (`res/xml/file_paths.xml`).
- Konfigurasi aplikasi menetapkan `android:allowBackup="false"` dan orientasi skrin potret (`portrait`).

### Sistem Kemas Kini Dalam Aplikasi
Terdapat dua utiliti semakan versi dalam kod sumber:
- **`AppUpdateHelper.kt` + `ApkUpdateInstaller.kt` (Aktif pada UI Tetapan):** Menyemak GitHub Releases API (`https://api.github.com/repos/MuzRC/KeluargaMY-360/releases/latest`), membandingkan `BuildConfig.VERSION_NAME`, memuat turun satu fail `.apk` rasmi menggunakan `DownloadManager`, dan melancarkan pemasang aplikasi melalui `FileProvider`.
- **`UpdateChecker.kt` (Belum disambungkan ke `MainDashboardScreen.kt`):** Menyemak `version.json` di `https://raw.githubusercontent.com/MuzRC/KeluargaMY-360/main/version.json` dan membandingkan `BuildConfig.VERSION_CODE`.

---

## Tindanan Teknologi & Pustaka (`app/build.gradle.kts`)

| Komponen | Teknologi / Versi |
| --- | --- |
| UI & Navigasi | Jetpack Compose (`compose-bom:2024.10.01`), Material 3, Material Icons Extended, `navigation-compose:2.8.3` |
| Teras Android | `core-ktx:1.15.0`, `lifecycle-runtime-ktx:2.8.7`, `lifecycle-viewmodel-compose:2.8.7`, `activity-compose:1.9.3` |
| Backend & Notifikasi | Firebase BOM `33.5.1` (`firebase-auth`, `firebase-firestore`, `firebase-messaging`) |
| Log Masuk Google | Credential Manager (`credentials:1.3.0`, `credentials-play-services-auth:1.3.0`, `googleid:1.1.1`) |
| Peta | MapLibre Android SDK (`org.maplibre.gl:android-sdk:11.5.2`) |
| Lokasi & Geofencing | Google Play Services Location (`play-services-location:21.3.0`) |
| Storan Selamat | AndroidX Security Crypto (`security-crypto:1.1.0-alpha06` — `EncryptedSharedPreferences`) |
| Imej Profil | Coil Compose (`io.coil-kt:coil-compose:2.7.0`) |
| Runtime / Kompiler | Java / Kotlin JVM Target `21` |
| Binaan Release | R8 / ProGuard (`isMinifyEnabled = true`, `isShrinkResources = true`) |

---

## Kebenaran Android (`AndroidManifest.xml`)

| Kebenaran | Kegunaan |
| --- | --- |
| `INTERNET`, `ACCESS_NETWORK_STATE` | Sambungan rangkaian, penyegerakan data, dan semakan kemas kini |
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `ACCESS_BACKGROUND_LOCATION` | Penjejakan lokasi masa nyata dan latar belakang |
| `ACTIVITY_RECOGNITION` | Pengecaman aktiviti pergerakan |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION` | Menjalankan `LocationTrackingService` secara berterusan |
| `RECEIVE_BOOT_COMPLETED`, `WAKE_LOCK`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Auto-hidup selepas restart dan kestabilan operasi latar belakang |
| `POST_NOTIFICATIONS`, `VIBRATE` | Paparan notifikasi (Android 13+) dan getaran kecemasan SOS |
| `REQUEST_INSTALL_PACKAGES` | Pemasangan kemas kini APK terus dari dalam aplikasi |

---

## Struktur Projek

```text
KeluargaMY-360/
├── app/
│   ├── build.gradle.kts
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/muzrc/keluargamy360/
│       │   ├── KeluargaApp.kt
│       │   ├── MainActivity.kt
│       │   ├── data/
│       │   │   ├── local/        (SecureStorage.kt)
│       │   │   ├── model/        (ActivityLogItem.kt, FamilyGroup.kt, HistoryPoint.kt, SafePlace.kt, User.kt, UserLocation.kt)
│       │   │   └── repository/   (AuthRepository.kt, FamilyRepository.kt, LocationRepository.kt)
│       │   ├── service/          (BootReceiver.kt, GeofenceReceiver.kt, LocationTrackingService.kt, MyFirebaseMessagingService.kt)
│       │   ├── ui/
│       │   │   ├── auth/         (AuthViewModel.kt, LoginScreen.kt, RegisterScreen.kt)
│       │   │   ├── family/       (FamilyViewModel.kt, JoinCreateScreen.kt, UnlockFamilyScreen.kt)
│       │   │   ├── map/          (MapMarkerHelper.kt, MapScreen.kt, MapViewModel.kt, MemberCard.kt)
│       │   │   ├── navigation/   (AppNavigation.kt, MainDashboardScreen.kt)
│       │   │   ├── places/       (PlacesScreen.kt)
│       │   │   └── theme/        (Color.kt, Theme.kt)
│       │   └── util/             (ApkUpdateInstaller.kt, AppDiagnosticLogHelper.kt, AppUpdateHelper.kt,
│       │                          BatteryHelper.kt, CrashAlertBus.kt, CryptoHelper.kt, DeviceRingerHelper.kt,
│       │                          NotificationSoundHelper.kt, OfflineRouteQueueHelper.kt, PermissionHelper.kt,
│       │                          RoadDistanceHelper.kt, UpdateChecker.kt)
│       └── res/
│           ├── drawable/
│           ├── mipmap-anydpi-v26/
│           ├── values/           (strings.xml, themes.xml)
│           └── xml/              (file_paths.xml)
├── firestore.rules
├── gradle/wrapper/gradle-wrapper.properties
├── gradle.properties
├── settings.gradle.kts
├── version.json
├── PANDUAN_HANDOFF_AI.txt
└── README.md
```

---

## Panduan Persediaan Binaan Tempatan

1. Klon repositori:
   ```bash
   git clone https://github.com/MuzRC/KeluargaMY-360.git
   cd KeluargaMY-360
   ```
2. Sediakan fail konfigurasi Firebase **`app/google-services.json`** daripada projek Firebase anda sendiri (diperlukan oleh plugin `com.google.gms.google-services` dalam `app/build.gradle.kts`, dan tidak disimpan di dalam repositori).
3. Pastikan projek menggunakan **JDK 21** dan Android SDK **API 35** sebelum membuka serta menyegerakkan projek di Android Studio (atau membina APK melalui konfigurasi Gradle/CI projek).
4. Untuk menggunakan kemas kini dalam aplikasi, pastikan repositori mempunyai **GitHub Release** awam yang melampirkan satu fail `.apk` *release* yang ditandatangani (selari dengan `AppUpdateHelper.kt`). Jika mahu menyelaraskan penggunaan `version.json`, pastikan nilai `latestVersion` dan `versionCode` sepadan dengan `app/build.gradle.kts` serta tag GitHub Release.
