package com.muzrc.keluargamy360.data.repository

import android.content.Context
import android.content.res.Resources
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseTooManyRequestsException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import com.muzrc.keluargamy360.R
import com.muzrc.keluargamy360.data.model.User
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

class AuthRepository(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    val currentUser: FirebaseUser?
        get() = auth.currentUser

    suspend fun signInWithEmail(email: String, password: String): Result<User> {
        val cleanEmail = email.trim()
        if (cleanEmail.isEmpty() || password.isEmpty()) {
            return Result.failure(Exception("Sila masukkan emel dan kata laluan."))
        }

        return try {
            val result = withTimeoutOrNull(AUTH_TIMEOUT_MS) {
                auth.signInWithEmailAndPassword(cleanEmail, password).await()
            } ?: return Result.failure(Exception("Tamat tempoh sambungan. Sila semak internet anda dan cuba lagi."))

            val firebaseUser = result.user
                ?: return Result.failure(Exception("Gagal mendapatkan maklumat pengguna."))

            val userProfile = syncUserProfile(firebaseUser)
                ?: return Result.failure(Exception("Gagal menyegerakkan profil daripada pelayan. Sila cuba lagi apabila sambungan stabil."))

            Result.success(userProfile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(Exception(mapFirebaseError(e)))
        }
    }

    suspend fun registerWithEmail(name: String, email: String, password: String): Result<User> {
        val cleanName = name.trim()
        val cleanEmail = email.trim()
        if (cleanName.isEmpty()) {
            return Result.failure(Exception("Sila masukkan nama anda."))
        }
        if (cleanName.length > MAX_NAME_LENGTH) {
            return Result.failure(Exception("Nama terlalu panjang (maksimum $MAX_NAME_LENGTH aksara)."))
        }
        if (cleanEmail.isEmpty()) {
            return Result.failure(Exception("Sila masukkan alamat emel."))
        }
        if (password.length < MIN_PASSWORD_LENGTH) {
            return Result.failure(Exception("Kata laluan mesti sekurang-kurangnya $MIN_PASSWORD_LENGTH aksara."))
        }

        return try {
            val result = withTimeoutOrNull(AUTH_TIMEOUT_MS) {
                auth.createUserWithEmailAndPassword(cleanEmail, password).await()
            } ?: return Result.failure(Exception("Tamat tempoh sambungan semasa mendaftar. Sila cuba lagi."))

            val firebaseUser = result.user
                ?: return Result.failure(Exception("Pendaftaran gagal."))

            // Balut updateProfile dengan selamat supaya sambungan perlahan tidak meninggalkan akaun Auth yatim
            runCatching {
                val profileUpdates = UserProfileChangeRequest.Builder()
                    .setDisplayName(cleanName)
                    .build()
                withTimeoutOrNull(PROFILE_WRITE_TIMEOUT_MS) {
                    firebaseUser.updateProfile(profileUpdates).await()
                }
            }

            val now = System.currentTimeMillis()
            val newUser = User(
                uid = firebaseUser.uid,
                name = cleanName,
                email = cleanEmail,
                photoUrl = "",
                familyId = "",
                fcmToken = "",
                batteryLevel = 100,
                isCharging = false,
                lastSeen = now
            )

            // Gunakan SetOptions.merge(); jika pelayan lambat menjawab, cache tempatan Firestore
            // akan menyegerakkan profil secara automatik tanpa memerangkap pengguna.
            runCatching {
                withTimeoutOrNull(PROFILE_WRITE_TIMEOUT_MS) {
                    db.collection("users").document(firebaseUser.uid)
                        .set(
                            mapOf(
                                "uid" to newUser.uid,
                                "name" to newUser.name,
                                "email" to newUser.email,
                                "photoUrl" to newUser.photoUrl,
                                "familyId" to "",
                                "fcmToken" to "",
                                "batteryLevel" to 100,
                                "isCharging" to false,
                                "lastSeen" to now
                            ),
                            SetOptions.merge()
                        )
                        .await()
                }
            }

            Result.success(newUser)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(Exception(mapFirebaseError(e)))
        }
    }

    suspend fun signInWithGoogle(activityContext: Context): Result<User> {
        return try {
            val webClientId = try {
                activityContext.getString(R.string.default_web_client_id).trim()
            } catch (_: Resources.NotFoundException) {
                ""
            }
            if (webClientId.isEmpty()) {
                return Result.failure(Exception("Konfigurasi Google Sign-In tidak lengkap. Sila hubungi pentadbir."))
            }

            val credentialManager = CredentialManager.create(activityContext)
            val googleIdOption = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(false)
                .setServerClientId(webClientId)
                .setAutoSelectEnabled(false)
                .build()

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()

            val response = credentialManager.getCredential(
                request = request,
                context = activityContext
            )

            val credential = response.credential
            if (credential is CustomCredential &&
                credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                val googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
                val firebaseCredential = GoogleAuthProvider.getCredential(googleIdTokenCredential.idToken, null)
                val authResult = withTimeoutOrNull(AUTH_TIMEOUT_MS) {
                    auth.signInWithCredential(firebaseCredential).await()
                } ?: return Result.failure(Exception("Tamat tempoh pengesahan Google. Sila cuba lagi."))

                val firebaseUser = authResult.user
                    ?: return Result.failure(Exception("Pengesahan Google gagal."))

                val userProfile = syncUserProfile(firebaseUser)
                    ?: return Result.failure(Exception("Gagal menyegerakkan profil daripada pelayan. Sila cuba lagi apabila sambungan stabil."))

                Result.success(userProfile)
            } else {
                Result.failure(Exception("Jenis kelayakan Google tidak sah."))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: GetCredentialCancellationException) {
            Result.failure(Exception("Log masuk Google dibatalkan."))
        } catch (_: NoCredentialException) {
            Result.failure(Exception("Tiada akaun Google tersedia pada peranti ini. Sila tambah akaun Google dalam Tetapan peranti."))
        } catch (_: GetCredentialUnsupportedException) {
            Result.failure(Exception("Peranti ini tidak menyokong perkhidmatan log masuk Google."))
        } catch (e: Exception) {
            Result.failure(Exception(mapFirebaseError(e)))
        }
    }

    suspend fun getCurrentUserProfile(): User? {
        val firebaseUser = auth.currentUser ?: return null
        val uid = firebaseUser.uid
        val docRef = db.collection("users").document(uid)

        return try {
            // Cuba baca daripada pelayan dahulu dengan had masa
            val serverDoc = try {
                withTimeoutOrNull(PROFILE_READ_TIMEOUT_MS) {
                    docRef.get(Source.SERVER).await()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

            if (serverDoc != null) {
                if (serverDoc.exists()) {
                    normalizeUser(serverDoc.toObject(User::class.java), firebaseUser)
                } else {
                    syncUserProfile(firebaseUser)
                }
            } else {
                // Sandaran cache tempatan supaya pengguna di kawasan talian lemah/luar talian
                // tidak ditendang keluar ke skrin lobi keluarga secara salah
                val cachedDoc = try {
                    docRef.get(Source.CACHE).await()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (cachedDoc != null && cachedDoc.exists()) {
                    normalizeUser(cachedDoc.toObject(User::class.java), firebaseUser)
                } else {
                    null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Mengosongkan token FCM pengguna di Firestore sebelum log keluar (sedia untuk aliran Fasa 4).
     */
    suspend fun clearFcmToken() {
        val uid = auth.currentUser?.uid ?: return
        try {
            withTimeoutOrNull(PROFILE_WRITE_TIMEOUT_MS) {
                db.collection("users").document(uid)
                    .set(
                        mapOf(
                            "uid" to uid,
                            "fcmToken" to ""
                        ),
                        SetOptions.merge()
                    )
                    .await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun syncUserProfile(firebaseUser: FirebaseUser): User? {
        val docRef = db.collection("users").document(firebaseUser.uid)
        val now = System.currentTimeMillis()

        // Wajib semak pelayan dahulu supaya peranti baharu tidak menindih familyId dengan rentetan kosong
        val serverSnapshot = try {
            withTimeoutOrNull(PROFILE_READ_TIMEOUT_MS) {
                docRef.get(Source.SERVER).await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

        val snapshot = if (serverSnapshot != null) {
            serverSnapshot
        } else {
            val cached = try {
                docRef.get(Source.CACHE).await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            // Jika pelayan tidak dapat dihubungi DAN cache juga kosong, pulangkan null supaya
            // pengguna lama pada peranti baharu tidak tersilap masuk ke lobi tanpa familyId
            if (cached == null || !cached.exists()) return null
            cached
        }

        return if (snapshot.exists()) {
            val existing = snapshot.toObject(User::class.java) ?: User(uid = firebaseUser.uid)
            val resolvedName = existing.name.takeIf { it.isNotBlank() }
                ?: firebaseUser.displayName?.takeIf { it.isNotBlank() }
                ?: "Ahli Keluarga"
            val resolvedEmail = firebaseUser.email?.takeIf { it.isNotBlank() }
                ?: existing.email
            val resolvedPhoto = firebaseUser.photoUrl?.toString()?.takeIf { it.isNotBlank() }
                ?: existing.photoUrl

            // Kemas kini medan profil asas sahaja tanpa menyentuh familyId, fcmToken, batteryLevel atau isCharging
            val profilePatch = mapOf(
                "uid" to firebaseUser.uid,
                "name" to resolvedName,
                "email" to resolvedEmail,
                "photoUrl" to resolvedPhoto,
                "lastSeen" to now
            )
            runCatching {
                withTimeoutOrNull(PROFILE_WRITE_TIMEOUT_MS) {
                    docRef.set(profilePatch, SetOptions.merge()).await()
                }
            }

            existing.copy(
                uid = firebaseUser.uid,
                name = resolvedName,
                email = resolvedEmail,
                photoUrl = resolvedPhoto,
                lastSeen = now
            )
        } else {
            // Pelayan mengesahkan dokumen pengguna belum wujud (akaun baharu)
            val resolvedName = firebaseUser.displayName?.takeIf { it.isNotBlank() } ?: "Ahli Keluarga"
            val resolvedEmail = firebaseUser.email?.takeIf { it.isNotBlank() } ?: ""
            val resolvedPhoto = firebaseUser.photoUrl?.toString()?.takeIf { it.isNotBlank() } ?: ""

            val freshUser = User(
                uid = firebaseUser.uid,
                name = resolvedName,
                email = resolvedEmail,
                photoUrl = resolvedPhoto,
                familyId = "",
                fcmToken = "",
                batteryLevel = 100,
                isCharging = false,
                lastSeen = now
            )

            runCatching {
                withTimeoutOrNull(PROFILE_WRITE_TIMEOUT_MS) {
                    docRef.set(
                        mapOf(
                            "uid" to freshUser.uid,
                            "name" to freshUser.name,
                            "email" to freshUser.email,
                            "photoUrl" to freshUser.photoUrl,
                            "familyId" to "",
                            "fcmToken" to "",
                            "batteryLevel" to 100,
                            "isCharging" to false,
                            "lastSeen" to now
                        ),
                        SetOptions.merge()
                    ).await()
                }
            }
            freshUser
        }
    }

    private fun normalizeUser(raw: User?, firebaseUser: FirebaseUser): User {
        val base = raw ?: User(uid = firebaseUser.uid)
        val safeName = base.name.takeIf { it.isNotBlank() }
            ?: firebaseUser.displayName?.takeIf { it.isNotBlank() }
            ?: "Ahli Keluarga"
        val safeEmail = base.email.takeIf { it.isNotBlank() }
            ?: firebaseUser.email?.takeIf { it.isNotBlank() }
            ?: ""
        val safePhoto = base.photoUrl.takeIf { it.isNotBlank() }
            ?: firebaseUser.photoUrl?.toString()?.takeIf { it.isNotBlank() }
            ?: ""
        return base.copy(
            uid = base.uid.ifBlank { firebaseUser.uid },
            name = safeName,
            email = safeEmail,
            photoUrl = safePhoto
        )
    }

    fun signOut() {
        auth.signOut()
    }

    private fun mapFirebaseError(error: Throwable): String {
        if (error is FirebaseNetworkException) {
            return "Tiada sambungan internet. Sila semak rangkaian anda."
        }
        if (error is FirebaseTooManyRequestsException) {
            return "Terlalu banyak cubaan log masuk. Sila tunggu beberapa minit dan cuba lagi."
        }
        if (error is FirebaseAuthException) {
            when (error.errorCode) {
                "ERROR_INVALID_CREDENTIAL",
                "ERROR_WRONG_PASSWORD",
                "ERROR_INVALID_LOGIN_CREDENTIALS" ->
                    return "Emel atau kata laluan tidak tepat."
                "ERROR_USER_NOT_FOUND" ->
                    return "Akaun tidak dijumpai. Sila daftar akaun baharu."
                "ERROR_EMAIL_ALREADY_IN_USE" ->
                    return "Alamat emel ini telah didaftarkan."
                "ERROR_INVALID_EMAIL" ->
                    return "Format alamat emel tidak sah."
                "ERROR_WEAK_PASSWORD" ->
                    return "Kata laluan terlalu lemah. Gunakan sekurang-kurangnya $MIN_PASSWORD_LENGTH aksara."
                "ERROR_USER_DISABLED" ->
                    return "Akaun ini telah dinyahaktifkan."
                "ERROR_TOO_MANY_REQUESTS" ->
                    return "Terlalu banyak cubaan. Sila tunggu beberapa minit sebelum mencuba semula."
                "ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL" ->
                    return "Emel ini telah didaftarkan dengan kaedah log masuk lain."
                "ERROR_NETWORK_REQUEST_FAILED" ->
                    return "Tiada sambungan internet. Sila semak rangkaian anda."
            }
        }

        val msg = error.message.orEmpty()
        return when {
            msg.contains("password is invalid", ignoreCase = true) ||
                msg.contains("INVALID_LOGIN_CREDENTIALS", ignoreCase = true) ||
                msg.contains("INVALID_CREDENTIAL", ignoreCase = true) ->
                "Emel atau kata laluan tidak tepat."
            msg.contains("no user record", ignoreCase = true) ->
                "Akaun tidak dijumpai. Sila daftar akaun baharu."
            msg.contains("already in use", ignoreCase = true) ->
                "Alamat emel ini telah didaftarkan."
            msg.contains("badly formatted", ignoreCase = true) ->
                "Format alamat emel tidak sah."
            msg.contains("at least 6 characters", ignoreCase = true) ->
                "Kata laluan mesti sekurang-kurangnya $MIN_PASSWORD_LENGTH aksara."
            msg.contains("too many requests", ignoreCase = true) ||
                msg.contains("blocked all requests", ignoreCase = true) ->
                "Terlalu banyak cubaan. Sila tunggu beberapa minit sebelum mencuba semula."
            msg.contains("network error", ignoreCase = true) ||
                msg.contains("unable to resolve host", ignoreCase = true) ->
                "Tiada sambungan internet. Sila semak rangkaian anda."
            else -> "Ralat pengesahan: ${msg.ifBlank { "Sila cuba lagi." }}"
        }
    }

    companion object {
        private const val AUTH_TIMEOUT_MS = 12_000L
        private const val PROFILE_READ_TIMEOUT_MS = 6_000L
        private const val PROFILE_WRITE_TIMEOUT_MS = 6_000L
        private const val MAX_NAME_LENGTH = 50
        private const val MIN_PASSWORD_LENGTH = 6
    }
}
