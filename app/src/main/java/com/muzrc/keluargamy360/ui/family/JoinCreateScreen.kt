package com.muzrc.keluargamy360.ui.family

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GroupAdd
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.muzrc.keluargamy360.data.model.FamilyGroup
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JoinCreateScreen(
    viewModel: FamilyViewModel,
    onFamilyReady: (FamilyGroup) -> Unit,
    onSignOut: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val focusManager = LocalFocusManager.current

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var inviteCode by rememberSaveable { mutableStateOf("") }
    var familyName by rememberSaveable { mutableStateOf("") }

    // PIN E2EE kekal dalam RAM sahaja (tidak ditulis ke Bundle sistem)
    var joinPin by remember { mutableStateOf("") }
    var joinPinVisible by remember { mutableStateOf(false) }

    var createPin by remember { mutableStateOf("") }
    var confirmCreatePin by remember { mutableStateOf("") }
    var createPinVisible by remember { mutableStateOf(false) }
    var confirmCreatePinVisible by remember { mutableStateOf(false) }

    LaunchedEffect(uiState.joinedFamily) {
        uiState.joinedFamily?.let { group ->
            viewModel.consumeJoinedFamily()
            onFamilyReady(group)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Kumpulan Keluarga") },
                actions = {
                    TextButton(
                        enabled = !uiState.isLoading,
                        onClick = {
                            viewModel.clearError()
                            onSignOut()
                        }
                    ) {
                        Text("Log Keluar", color = MaterialTheme.colorScheme.error)
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp)
        ) {
            TabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    enabled = !uiState.isLoading,
                    onClick = {
                        selectedTab = 0
                        viewModel.clearError()
                    },
                    text = { Text("Sertai Keluarga") }
                )
                Tab(
                    selected = selectedTab == 1,
                    enabled = !uiState.isLoading,
                    onClick = {
                        selectedTab = 1
                        viewModel.clearError()
                    },
                    text = { Text("Cipta Baharu") }
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            if (selectedTab == 0) {
                Text(
                    text = "Masukkan Kod Jemputan",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Dapatkan kod 6-aksara dan PIN keselamatan daripada ketua keluarga anda.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 16.dp)
                )

                OutlinedTextField(
                    value = inviteCode,
                    onValueChange = { raw ->
                        inviteCode = raw.uppercase(Locale.US).filter { it.isLetterOrDigit() }.take(6)
                        viewModel.clearError()
                    },
                    enabled = !uiState.isLoading,
                    label = { Text("Kod Jemputan (6 Aksara)") },
                    leadingIcon = { Icon(Icons.Default.GroupAdd, contentDescription = null) },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Characters,
                        imeAction = ImeAction.Next
                    ),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) }
                    ),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = joinPin,
                    onValueChange = { raw ->
                        joinPin = raw.filter { it.isDigit() }.take(6)
                        viewModel.clearError()
                    },
                    enabled = !uiState.isLoading,
                    label = { Text("PIN Keselamatan Kumpulan (6 Digit)") },
                    leadingIcon = { Icon(Icons.Default.Key, contentDescription = null) },
                    trailingIcon = {
                        IconButton(onClick = { joinPinVisible = !joinPinVisible }) {
                            Icon(
                                imageVector = if (joinPinVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = "Tunjuk atau sembunyi PIN"
                            )
                        }
                    },
                    visualTransformation = if (joinPinVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            focusManager.clearFocus()
                            viewModel.joinFamily(inviteCode, joinPin)
                        }
                    ),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                uiState.errorMessage?.let { error ->
                    Text(
                        text = error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }

                Spacer(modifier = Modifier.height(20.dp))

                Button(
                    onClick = {
                        focusManager.clearFocus()
                        viewModel.joinFamily(inviteCode, joinPin)
                    },
                    enabled = !uiState.isLoading,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    if (uiState.isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 2.dp
                        )
                    } else {
                        Text("Sertai Keluarga Sekarang", fontWeight = FontWeight.SemiBold)
                    }
                }
            } else {
                Text(
                    text = "Cipta Kumpulan Keluarga",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "PIN 6-digit digunakan untuk menyulitkan kunci peta keluarga anda secara hujung-ke-hujung.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 16.dp)
                )

                OutlinedTextField(
                    value = familyName,
                    onValueChange = {
                        familyName = it.take(50)
                        viewModel.clearError()
                    },
                    enabled = !uiState.isLoading,
                    label = { Text("Nama Keluarga (cth: Keluarga Muz)") },
                    leadingIcon = { Icon(Icons.Default.Shield, contentDescription = null) },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Next
                    ),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) }
                    ),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = createPin,
                    onValueChange = { raw ->
                        createPin = raw.filter { it.isDigit() }.take(6)
                        viewModel.clearError()
                    },
                    enabled = !uiState.isLoading,
                    label = { Text("Tetapkan PIN Keselamatan (6 Digit)") },
                    leadingIcon = { Icon(Icons.Default.Key, contentDescription = null) },
                    trailingIcon = {
                        IconButton(onClick = { createPinVisible = !createPinVisible }) {
                            Icon(
                                imageVector = if (createPinVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = "Tunjuk atau sembunyi PIN"
                            )
                        }
                    },
                    visualTransformation = if (createPinVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        imeAction = ImeAction.Next
                    ),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) }
                    ),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = confirmCreatePin,
                    onValueChange = { raw ->
                        confirmCreatePin = raw.filter { it.isDigit() }.take(6)
                        viewModel.clearError()
                    },
                    enabled = !uiState.isLoading,
                    label = { Text("Sahkan PIN Keselamatan (6 Digit)") },
                    leadingIcon = { Icon(Icons.Default.Key, contentDescription = null) },
                    trailingIcon = {
                        IconButton(onClick = { confirmCreatePinVisible = !confirmCreatePinVisible }) {
                            Icon(
                                imageVector = if (confirmCreatePinVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = "Tunjuk atau sembunyi pengesahan PIN"
                            )
                        }
                    },
                    visualTransformation = if (confirmCreatePinVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            focusManager.clearFocus()
                            viewModel.createFamily(familyName, createPin, confirmCreatePin)
                        }
                    ),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                uiState.errorMessage?.let { error ->
                    Text(
                        text = error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }

                Spacer(modifier = Modifier.height(20.dp))

                Button(
                    onClick = {
                        focusManager.clearFocus()
                        viewModel.createFamily(familyName, createPin, confirmCreatePin)
                    },
                    enabled = !uiState.isLoading,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    if (uiState.isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 2.dp
                        )
                    } else {
                        Text("Cipta Keluarga & Jana Kod", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
