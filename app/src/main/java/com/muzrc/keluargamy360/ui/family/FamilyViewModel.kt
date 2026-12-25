package com.muzrc.keluargamy360.ui.family

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.muzrc.keluargamy360.data.model.FamilyGroup
import com.muzrc.keluargamy360.data.repository.FamilyRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

data class FamilyUiState(
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val joinedFamily: FamilyGroup? = null,
    val existingFamily: FamilyGroup? = null
)

class FamilyViewModel(
    private val repository: FamilyRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(FamilyUiState())
    val uiState: StateFlow<FamilyUiState> = _uiState.asStateFlow()

    private var loadFamilyJob: Job? = null

    fun loadExistingFamily(familyId: String) {
        val cleanId = familyId.trim()
        if (cleanId.isBlank()) return
        loadFamilyJob?.cancel()
        loadFamilyJob = viewModelScope.launch {
            val group = runCatching { repository.getFamilyGroup(cleanId) }.getOrNull()
            _uiState.update { it.copy(existingFamily = group) }
        }
    }

    fun unlockExistingFamily(familyId: String, pin: String) {
        if (_uiState.value.isLoading) return
        val cleanId = familyId.trim()
        val cleanPin = pin.trim()
        when {
            cleanId.isBlank() -> {
                _uiState.update { it.copy(errorMessage = "ID kumpulan keluarga tidak sah.") }
                return
            }
            cleanPin.length != 6 || !cleanPin.all { it.isDigit() } -> {
                _uiState.update { it.copy(errorMessage = "PIN Keselamatan mesti tepat 6 digit nombor.") }
                return
            }
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            repository.unlockFamilyWithPin(cleanId, cleanPin).fold(
                onSuccess = { group ->
                    _uiState.update { it.copy(isLoading = false, joinedFamily = group) }
                },
                onFailure = { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() }
                        ?: "PIN salah atau gagal menyahsulit kunci kumpulan keluarga."
                    _uiState.update { it.copy(isLoading = false, errorMessage = msg) }
                }
            )
        }
    }

    fun createFamily(familyName: String, pin: String, confirmPin: String? = null) {
        if (_uiState.value.isLoading) return
        val cleanName = familyName.trim().take(MAX_FAMILY_NAME_LENGTH)
        val cleanPin = pin.trim()
        val cleanConfirm = confirmPin?.trim()

        when {
            cleanName.isBlank() -> {
                _uiState.update { it.copy(errorMessage = "Sila masukkan nama keluarga (cth: Keluarga Hj. Ahmad).") }
                return
            }
            cleanPin.length != 6 || !cleanPin.all { it.isDigit() } -> {
                _uiState.update { it.copy(errorMessage = "PIN Keselamatan mesti tepat 6 digit nombor.") }
                return
            }
            cleanConfirm != null && cleanPin != cleanConfirm -> {
                _uiState.update { it.copy(errorMessage = "Pengesahan PIN keselamatan tidak sepadan.") }
                return
            }
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            repository.createFamily(cleanName, cleanPin).fold(
                onSuccess = { group ->
                    _uiState.update { it.copy(isLoading = false, joinedFamily = group) }
                },
                onFailure = { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() }
                        ?: "Gagal mencipta kumpulan keluarga. Sila cuba lagi."
                    _uiState.update { it.copy(isLoading = false, errorMessage = msg) }
                }
            )
        }
    }

    fun joinFamily(inviteCode: String, pin: String) {
        if (_uiState.value.isLoading) return
        val cleanCode = inviteCode.trim().uppercase(Locale.US)
        val cleanPin = pin.trim()

        when {
            cleanCode.length != 6 || !cleanCode.all { it.isLetterOrDigit() } -> {
                _uiState.update { it.copy(errorMessage = "Kod jemputan mesti tepat 6 aksara huruf atau nombor.") }
                return
            }
            cleanPin.length != 6 || !cleanPin.all { it.isDigit() } -> {
                _uiState.update { it.copy(errorMessage = "PIN Keselamatan mesti tepat 6 digit nombor.") }
                return
            }
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            repository.joinFamily(cleanCode, cleanPin).fold(
                onSuccess = { group ->
                    _uiState.update { it.copy(isLoading = false, joinedFamily = group) }
                },
                onFailure = { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() }
                        ?: "Gagal menyertai keluarga. Semak kod jemputan dan PIN keselamatan."
                    _uiState.update { it.copy(isLoading = false, errorMessage = msg) }
                }
            )
        }
    }

    fun consumeJoinedFamily() {
        _uiState.update { it.copy(joinedFamily = null) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    companion object {
        private const val MAX_FAMILY_NAME_LENGTH = 50
    }
}
