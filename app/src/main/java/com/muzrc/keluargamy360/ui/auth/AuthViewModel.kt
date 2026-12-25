package com.muzrc.keluargamy360.ui.auth

import android.content.Context
import android.util.Patterns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.muzrc.keluargamy360.data.model.User
import com.muzrc.keluargamy360.data.repository.AuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AuthUiState(
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val authenticatedUser: User? = null
)

class AuthViewModel(
    private val repository: AuthRepository = AuthRepository()
) : ViewModel() {

    private val _uiState = MutableStateFlow(AuthUiState())
    val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()

    fun loginWithEmail(email: String, password: String) {
        if (_uiState.value.isLoading) return
        val cleanEmail = email.trim()
        when {
            cleanEmail.isBlank() || password.isBlank() -> {
                _uiState.update { it.copy(errorMessage = "Sila isi emel dan kata laluan anda.") }
                return
            }
            !Patterns.EMAIL_ADDRESS.matcher(cleanEmail).matches() -> {
                _uiState.update { it.copy(errorMessage = "Format alamat emel tidak sah.") }
                return
            }
            password.length > MAX_PASSWORD_LENGTH -> {
                _uiState.update { it.copy(errorMessage = "Kata laluan terlalu panjang.") }
                return
            }
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            val result = repository.signInWithEmail(cleanEmail, password)
            result.fold(
                onSuccess = { user ->
                    _uiState.update { it.copy(isLoading = false, authenticatedUser = user) }
                },
                onFailure = { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() }
                        ?: "Log masuk gagal. Sila semak emel, kata laluan dan sambungan internet anda."
                    _uiState.update { it.copy(isLoading = false, errorMessage = msg) }
                }
            )
        }
    }

    fun registerWithEmail(name: String, email: String, password: String, confirmPassword: String) {
        if (_uiState.value.isLoading) return
        val cleanName = name.trim().take(MAX_NAME_LENGTH)
        val cleanEmail = email.trim()

        when {
            cleanName.isBlank() -> {
                _uiState.update { it.copy(errorMessage = "Sila masukkan nama paparan anda.") }
                return
            }
            cleanEmail.isBlank() -> {
                _uiState.update { it.copy(errorMessage = "Sila masukkan alamat emel.") }
                return
            }
            !Patterns.EMAIL_ADDRESS.matcher(cleanEmail).matches() -> {
                _uiState.update { it.copy(errorMessage = "Format alamat emel tidak sah.") }
                return
            }
            password.length < 6 -> {
                _uiState.update { it.copy(errorMessage = "Kata laluan mesti sekurang-kurangnya 6 aksara.") }
                return
            }
            password.length > MAX_PASSWORD_LENGTH -> {
                _uiState.update { it.copy(errorMessage = "Kata laluan terlalu panjang (maksimum $MAX_PASSWORD_LENGTH aksara).") }
                return
            }
            password != confirmPassword -> {
                _uiState.update { it.copy(errorMessage = "Pengesahan kata laluan tidak sepadan.") }
                return
            }
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            val result = repository.registerWithEmail(cleanName, cleanEmail, password)
            result.fold(
                onSuccess = { user ->
                    _uiState.update { it.copy(isLoading = false, authenticatedUser = user) }
                },
                onFailure = { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() }
                        ?: "Pendaftaran akaun gagal. Sila cuba lagi."
                    _uiState.update { it.copy(isLoading = false, errorMessage = msg) }
                }
            )
        }
    }

    fun loginWithGoogle(activityContext: Context) {
        if (_uiState.value.isLoading) return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            val result = repository.signInWithGoogle(activityContext)
            result.fold(
                onSuccess = { user ->
                    _uiState.update { it.copy(isLoading = false, authenticatedUser = user) }
                },
                onFailure = { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() }
                        ?: "Log masuk Google tidak dapat dilengkapkan."
                    _uiState.update { it.copy(isLoading = false, errorMessage = msg) }
                }
            )
        }
    }

    fun consumeAuthenticatedUser() {
        _uiState.update { it.copy(authenticatedUser = null) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    companion object {
        private const val MAX_NAME_LENGTH = 50
        private const val MAX_PASSWORD_LENGTH = 128
    }
}
