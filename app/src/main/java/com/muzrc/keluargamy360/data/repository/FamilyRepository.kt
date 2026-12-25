package com.muzrc.keluargamy360.data.repository

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import com.muzrc.keluargamy360.data.local.SecureStorage
import com.muzrc.keluargamy360.data.model.FamilyGroup
import com.muzrc.keluargamy360.util.CryptoHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom

class FamilyRepository(
    private val secureStorage: SecureStorage,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    private fun generateRandomInviteCode(): String {
        return (1..INVITE_CODE_LENGTH)
            .map { INVITE_CHARS[secureRandom.nextInt(INVITE_CHARS.length)] }
            .joinToString("")
    }

    private suspend fun generateUniqueInviteCode(): String {
        repeat(MAX_INVITE_CODE_ATTEMPTS) {
            val candidate = generateRandomInviteCode()
            val existing = try {
                withTimeoutOrNull(SHORT_TIMEOUT_MS) {
                    db.collection("families")
                        .whereEqualTo("inviteCode", candidate)
                        .limit(1)
                        .get(Source.SERVER)
                        .await()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (existing == null || existing.isEmpty) {
                return candidate
            }
        }
        return generateRandomInviteCode()
    }

    private suspend fun fetchCurrentUserFamilyId(uid: String): String? {
        val localId = secureStorage.getFamilyId()?.takeIf { it.isNotBlank() }
        val remoteId = try {
            val doc = withTimeoutOrNull(SHORT_TIMEOUT_MS) {
                db.collection("users").document(uid).get(Source.SERVER).await()
            }
            doc?.getString("familyId")?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return remoteId ?: localId
    }

    suspend fun createFamily(familyName: String, securityPin: String): Result<FamilyGroup> {
        val uid = auth.currentUser?.uid
            ?: return Result.failure(Exception("Sesi log masuk tamat. Sila log masuk semula."))

        val cleanName = familyName.trim()
        val cleanPin = securityPin.trim()
        if (cleanName.isEmpty()) {
            return Result.failure(Exception("Nama kumpulan keluarga tidak boleh kosong."))
        }
        if (cleanName.length > MAX_NAME_LENGTH) {
            return Result.failure(Exception("Nama kumpulan terlalu panjang (maksimum $MAX_NAME_LENGTH aksara)."))
        }
        if (cleanPin.length < MIN_PIN_LENGTH) {
            return Result.failure(Exception("PIN Keselamatan mesti sekurang-kurangnya $MIN_PIN_LENGTH aksara."))
        }

        return try {
            val previousFamilyId = fetchCurrentUserFamilyId(uid)

            val familyRef = db.collection("families").document()
            val inviteCode = generateUniqueInviteCode()
            val cryptoData = withContext(Dispatchers.Default) {
                val masterKey = CryptoHelper.generateFamilyMasterKey()
                val salt = CryptoHelper.generateSalt()
                val wrapped = CryptoHelper.wrapKeyWithPin(masterKey, cleanPin, salt)
                Triple(masterKey, salt, wrapped)
            }
            val (masterKey, salt, wrapped) = cryptoData

            val group = FamilyGroup(
                familyId = familyRef.id,
                familyName = cleanName,
                inviteCode = inviteCode,
                ownerId = uid,
                memberIds = listOf(uid),
                wrappedMasterKey = wrapped.ciphertextBase64,
                keyIv = wrapped.ivBase64,
                keySalt = salt,
                createdAt = System.currentTimeMillis()
            )

            val userRef = db.collection("users").document(uid)
            val batch = db.batch()
            batch.set(familyRef, group)
            batch.set(
                userRef,
                mapOf(
                    "uid" to uid,
                    "familyId" to familyRef.id
                ),
                SetOptions.merge()
            )

            val committed = withTimeoutOrNull(OPERATION_TIMEOUT_MS) {
                batch.commit().await()
                true
            }
            if (committed != true) {
                return Result.failure(Exception("Tamat tempoh sambungan semasa mencipta keluarga. Sila cuba lagi."))
            }

            secureStorage.saveFamilySession(familyRef.id, masterKey)

            // Jika pengguna menukar daripada kumpulan lama, tanggalkan keahlian lama secara selamat
            if (!previousFamilyId.isNullOrBlank() && previousFamilyId != familyRef.id) {
                detachFromPreviousFamily(previousFamilyId, uid)
            }

            Result.success(group)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(Exception("Gagal mencipta keluarga: ${e.localizedMessage ?: "Sila cuba lagi."}"))
        }
    }

    suspend fun joinFamily(inviteCode: String, securityPin: String): Result<FamilyGroup> {
        val uid = auth.currentUser?.uid
            ?: return Result.failure(Exception("Sesi log masuk tamat. Sila log masuk semula."))

        val cleanCode = inviteCode.trim().uppercase()
        val cleanPin = securityPin.trim()
        if (cleanCode.length != INVITE_CODE_LENGTH) {
            return Result.failure(Exception("Kod jemputan mesti tepat $INVITE_CODE_LENGTH aksara."))
        }
        if (cleanPin.length < MIN_PIN_LENGTH) {
            return Result.failure(Exception("PIN Keselamatan mesti sekurang-kurangnya $MIN_PIN_LENGTH aksara."))
        }

        return try {
            val previousFamilyId = fetchCurrentUserFamilyId(uid)

            // Wajib baca daripada Source.SERVER supaya cache basi tidak menipu status keahlian
            val query = withTimeoutOrNull(OPERATION_TIMEOUT_MS) {
                db.collection("families")
                    .whereEqualTo("inviteCode", cleanCode)
                    .limit(1)
                    .get(Source.SERVER)
                    .await()
            } ?: return Result.failure(Exception("Tamat tempoh sambungan. Sila semak internet anda dan cuba lagi."))

            if (query.isEmpty) {
                return Result.failure(Exception("Kod jemputan '$cleanCode' tidak dijumpai."))
            }

            val doc = query.documents.first()
            val rawGroup = doc.toObject(FamilyGroup::class.java)
                ?: return Result.failure(Exception("Data kumpulan keluarga tidak sah."))
            val resolvedFamilyId = rawGroup.familyId.ifBlank { doc.id }
            val group = rawGroup.copy(familyId = resolvedFamilyId)

            val masterKey = withContext(Dispatchers.Default) {
                CryptoHelper.unwrapKeyWithPin(
                    wrappedKeyBase64 = group.wrappedMasterKey,
                    ivBase64 = group.keyIv,
                    pin = cleanPin,
                    saltBase64 = group.keySalt
                )
            } ?: return Result.failure(Exception("PIN Keselamatan salah. Tidak dapat menyahsulit kunci keluarga."))

            val alreadyMember = uid in group.memberIds
            if (!alreadyMember && group.memberIds.size >= MAX_FAMILY_MEMBERS) {
                return Result.failure(Exception("Kumpulan keluarga ini telah mencapai had maksimum $MAX_FAMILY_MEMBERS ahli."))
            }

            val familyRef = db.collection("families").document(resolvedFamilyId)
            val userRef = db.collection("users").document(uid)
            val batch = db.batch()
            if (!alreadyMember) {
                batch.update(familyRef, "memberIds", FieldValue.arrayUnion(uid))
            }
            batch.set(
                userRef,
                mapOf(
                    "uid" to uid,
                    "familyId" to resolvedFamilyId
                ),
                SetOptions.merge()
            )

            val committed = withTimeoutOrNull(OPERATION_TIMEOUT_MS) {
                batch.commit().await()
                true
            }
            if (committed != true) {
                return Result.failure(Exception("Tamat tempoh sambungan semasa menyertai keluarga. Sila cuba lagi."))
            }

            secureStorage.saveFamilySession(resolvedFamilyId, masterKey)

            // Tanggalkan keahlian lama hanya jika kumpulan baharu berbeza daripada kumpulan lama
            if (!previousFamilyId.isNullOrBlank() && previousFamilyId != resolvedFamilyId) {
                detachFromPreviousFamily(previousFamilyId, uid)
            }

            Result.success(group.copy(memberIds = (group.memberIds + uid).distinct()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: FirebaseFirestoreException) {
            val friendly = when (e.code) {
                FirebaseFirestoreException.Code.UNAVAILABLE ->
                    "Tiada sambungan internet. Sila semak rangkaian anda dan cuba lagi."
                FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                    "Akses ditolak semasa menyertai kumpulan. Sila pastikan kod jemputan sah."
                else -> e.localizedMessage ?: "Sila cuba lagi."
            }
            Result.failure(Exception("Gagal menyertai keluarga: $friendly"))
        } catch (e: Exception) {
            Result.failure(Exception("Gagal menyertai keluarga: ${e.localizedMessage ?: "Sila cuba lagi."}"))
        }
    }

    suspend fun unlockFamilyWithPin(familyId: String, securityPin: String): Result<FamilyGroup> {
        val uid = auth.currentUser?.uid
            ?: return Result.failure(Exception("Sesi log masuk tamat. Sila log masuk semula."))

        val cleanFamilyId = familyId.trim()
        val cleanPin = securityPin.trim()
        if (cleanFamilyId.isEmpty()) {
            return Result.failure(Exception("ID kumpulan keluarga tidak sah."))
        }
        if (cleanPin.length < MIN_PIN_LENGTH) {
            return Result.failure(Exception("PIN Keselamatan mesti sekurang-kurangnya $MIN_PIN_LENGTH aksara."))
        }

        return try {
            val doc = withTimeoutOrNull(OPERATION_TIMEOUT_MS) {
                db.collection("families").document(cleanFamilyId).get(Source.SERVER).await()
            } ?: return Result.failure(Exception("Tamat tempoh sambungan. Sila semak internet anda dan cuba lagi."))

            if (!doc.exists()) {
                cleanupRevokedFamilyMembership(uid, cleanFamilyId)
                return Result.failure(Exception("Kumpulan keluarga ini telah dipadam. Sila sertai atau cipta kumpulan baharu."))
            }

            val rawGroup = doc.toObject(FamilyGroup::class.java)
                ?: return Result.failure(Exception("Data kumpulan keluarga tidak sah."))
            val resolvedFamilyId = rawGroup.familyId.ifBlank { doc.id }
            val group = rawGroup.copy(familyId = resolvedFamilyId)

            if (uid !in group.memberIds) {
                cleanupRevokedFamilyMembership(uid, resolvedFamilyId)
                return Result.failure(Exception("Anda tidak lagi menjadi ahli kumpulan keluarga ini. Sila sertai atau cipta kumpulan baharu."))
            }

            val masterKey = withContext(Dispatchers.Default) {
                CryptoHelper.unwrapKeyWithPin(
                    wrappedKeyBase64 = group.wrappedMasterKey,
                    ivBase64 = group.keyIv,
                    pin = cleanPin,
                    saltBase64 = group.keySalt
                )
            } ?: return Result.failure(Exception("PIN Keselamatan salah. Sila cuba lagi."))

            secureStorage.saveFamilySession(resolvedFamilyId, masterKey)
            Result.success(group)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FirebaseFirestoreException) {
            when (e.code) {
                FirebaseFirestoreException.Code.PERMISSION_DENIED -> {
                    // Pelayan mengesahkan pengguna sudah dikeluarkan daripada memberIds
                    cleanupRevokedFamilyMembership(uid, cleanFamilyId)
                    Result.failure(Exception("Anda tidak lagi menjadi ahli kumpulan keluarga ini. Sila sertai atau cipta kumpulan baharu."))
                }
                FirebaseFirestoreException.Code.UNAVAILABLE -> {
                    // Luar talian: JANGAN padam familyId atau sesi tempatan
                    Result.failure(Exception("Tiada sambungan internet untuk mengesahkan keahlian keluarga. Sila cuba lagi apabila dalam talian."))
                }
                else -> Result.failure(Exception("Gagal membuka kunci keluarga: ${e.localizedMessage ?: "Sila cuba lagi."}"))
            }
        } catch (e: Exception) {
            Result.failure(Exception("Gagal membuka kunci keluarga: ${e.localizedMessage ?: "Sila cuba lagi."}"))
        }
    }

    suspend fun getFamilyGroup(familyId: String): FamilyGroup? {
        val cleanFamilyId = familyId.trim()
        if (cleanFamilyId.isEmpty()) return null
        val docRef = db.collection("families").document(cleanFamilyId)

        return try {
            val serverDoc = try {
                withTimeoutOrNull(SHORT_TIMEOUT_MS) {
                    docRef.get(Source.SERVER).await()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

            val doc = serverDoc ?: try {
                docRef.get(Source.CACHE).await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

            if (doc == null || !doc.exists()) return null
            val group = doc.toObject(FamilyGroup::class.java) ?: return null
            group.copy(familyId = group.familyId.ifBlank { doc.id })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun updateDisplayName(newName: String): Result<Unit> {
        val user = auth.currentUser ?: return Result.failure(Exception("Tidak log masuk"))
        val trimmed = newName.trim()
        if (trimmed.isBlank()) return Result.failure(Exception("Nama tidak boleh kosong"))
        if (trimmed.length > MAX_NAME_LENGTH) {
            return Result.failure(Exception("Nama terlalu panjang (maksimum $MAX_NAME_LENGTH aksara)."))
        }

        return try {
            val req = UserProfileChangeRequest.Builder().setDisplayName(trimmed).build()
            withTimeoutOrNull(OPERATION_TIMEOUT_MS) {
                user.updateProfile(req).await()
            } ?: return Result.failure(Exception("Tamat tempoh sambungan semasa mengemas kini nama."))

            val saved = withTimeoutOrNull(OPERATION_TIMEOUT_MS) {
                db.collection("users").document(user.uid)
                    .set(
                        mapOf(
                            "uid" to user.uid,
                            "name" to trimmed
                        ),
                        SetOptions.merge()
                    )
                    .await()
                true
            }
            if (saved != true) {
                return Result.failure(Exception("Tamat tempoh sambungan semasa menyimpan nama ke pelayan."))
            }

            secureStorage.saveCachedUserName(trimmed)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun removeMemberFromFamily(familyId: String, targetUid: String): Result<Unit> {
        return executeMembershipRemoval(
            familyId = familyId,
            targetUid = targetUid,
            detachOnly = false
        )
    }

    suspend fun leaveFamily(familyId: String): Result<Unit> {
        val uid = auth.currentUser?.uid ?: return Result.failure(Exception("Tidak log masuk"))
        return executeMembershipRemoval(
            familyId = familyId,
            targetUid = uid,
            detachOnly = false
        )
    }

    /**
     * Menanggalkan pengguna daripada kumpulan lama selepas berjaya mencipta/menyertai kumpulan baharu.
     * Menyerahkan kuasa ketua atau memadam kumpulan lama yang kosong tanpa menyentuh
     * users/{uid}.familyId atau SecureStorage kumpulan baharu.
     */
    private suspend fun detachFromPreviousFamily(oldFamilyId: String, currentUid: String) {
        runCatching {
            executeMembershipRemoval(
                familyId = oldFamilyId,
                targetUid = currentUid,
                detachOnly = true
            )
        }
    }

    private suspend fun executeMembershipRemoval(
        familyId: String,
        targetUid: String,
        detachOnly: Boolean
    ): Result<Unit> {
        val currentUid = auth.currentUser?.uid
            ?: return Result.failure(Exception("Tidak log masuk"))
        val cleanFamilyId = familyId.trim()
        val cleanTargetUid = targetUid.trim()
        if (cleanFamilyId.isEmpty() || cleanTargetUid.isEmpty()) {
            return Result.failure(Exception("Maklumat kumpulan atau ahli tidak sah."))
        }

        val isSelf = cleanTargetUid == currentUid
        val familyRef = db.collection("families").document(cleanFamilyId)
        val locationRef = familyRef.collection("locations").document(cleanTargetUid)
        val userRef = db.collection("users").document(currentUid)

        return try {
            val completed = withTimeoutOrNull(OPERATION_TIMEOUT_MS) {
                db.runTransaction { transaction ->
                    // 1. WAJIB lakukan semua bacaan terlebih dahulu sebelum sebarang penulisan
                    val famSnap = transaction.get(familyRef)

                    if (!famSnap.exists()) {
                        if (isSelf && !detachOnly) {
                            transaction.set(
                                userRef,
                                mapOf("uid" to currentUid, "familyId" to ""),
                                SetOptions.merge()
                            )
                        }
                        return@runTransaction
                    }

                    val group = famSnap.toObject(FamilyGroup::class.java)
                        ?: throw IllegalStateException("DATA_CORRUPT")
                    val currentMembers = group.memberIds

                    if (cleanTargetUid !in currentMembers) {
                        if (isSelf && !detachOnly) {
                            transaction.set(
                                userRef,
                                mapOf("uid" to currentUid, "familyId" to ""),
                                SetOptions.merge()
                            )
                        }
                        return@runTransaction
                    }

                    val remainingMembers = currentMembers.filterNot { it == cleanTargetUid }

                    if (!isSelf) {
                        if (group.ownerId != currentUid) {
                            throw IllegalStateException("NOT_OWNER")
                        }
                        // 2. Padam lokasi & keluarkan ahli daripada memberIds secara atomik
                        transaction.delete(locationRef)
                        transaction.update(familyRef, "memberIds", remainingMembers)
                    } else {
                        // 2. Ahli atau ketua keluar sendiri secara atomik
                        transaction.delete(locationRef)
                        if (group.ownerId == currentUid) {
                            if (remainingMembers.isEmpty()) {
                                // Ketua ialah ahli terakhir: padam dokumen kumpulan supaya tidak yatim
                                transaction.delete(familyRef)
                            } else {
                                // Serah kuasa ketua kepada ahli berbaki sambil keluar secara atomik
                                val nextOwnerId = remainingMembers.first()
                                transaction.update(
                                    familyRef,
                                    mapOf(
                                        "memberIds" to remainingMembers,
                                        "ownerId" to nextOwnerId
                                    )
                                )
                            }
                        } else {
                            transaction.update(familyRef, "memberIds", remainingMembers)
                        }

                        if (!detachOnly) {
                            transaction.set(
                                userRef,
                                mapOf("uid" to currentUid, "familyId" to ""),
                                SetOptions.merge()
                            )
                        }
                    }
                }.await()
                true
            }

            if (completed != true) {
                return Result.failure(Exception("Tamat tempoh sambungan. Sila semak internet anda dan cuba lagi."))
            }

            if (isSelf && !detachOnly && secureStorage.getFamilyId() == cleanFamilyId) {
                secureStorage.clearSession()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            when (e.message) {
                "NOT_OWNER" -> Result.failure(Exception("Hanya ketua keluarga dibenarkan mengeluarkan ahli lain."))
                else -> Result.failure(Exception("Data kumpulan keluarga tidak sah."))
            }
        } catch (e: FirebaseFirestoreException) {
            if (isSelf && e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                // Pengguna sudah dikeluarkan terlebih dahulu oleh ketua: bersihkan sesi tempatan & profil dengan selamat
                if (!detachOnly) {
                    cleanupRevokedFamilyMembership(currentUid, cleanFamilyId)
                }
                Result.success(Unit)
            } else if (e.code == FirebaseFirestoreException.Code.UNAVAILABLE) {
                Result.failure(Exception("Sambungan internet diperlukan untuk keluar kumpulan dengan selamat."))
            } else {
                Result.failure(Exception("Gagal mengemas kini keahlian keluarga: ${e.localizedMessage ?: "Sila cuba lagi."}"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun cleanupRevokedFamilyMembership(uid: String, revokedFamilyId: String) {
        runCatching {
            withTimeoutOrNull(SHORT_TIMEOUT_MS) {
                db.collection("users").document(uid)
                    .set(
                        mapOf(
                            "uid" to uid,
                            "familyId" to ""
                        ),
                        SetOptions.merge()
                    )
                    .await()
            }
        }
        if (secureStorage.getFamilyId() == revokedFamilyId) {
            secureStorage.clearSession()
        }
    }

    companion object {
        private const val INVITE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private const val INVITE_CODE_LENGTH = 6
        private const val MAX_INVITE_CODE_ATTEMPTS = 5
        private const val MAX_FAMILY_MEMBERS = 30
        private const val MAX_NAME_LENGTH = 50
        private const val MIN_PIN_LENGTH = 4
        private const val OPERATION_TIMEOUT_MS = 10_000L
        private const val SHORT_TIMEOUT_MS = 6_000L

        private val secureRandom = SecureRandom()
    }
}
