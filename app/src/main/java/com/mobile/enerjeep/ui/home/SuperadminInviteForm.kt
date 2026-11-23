package com.mobile.enerjeep.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.google.firebase.functions.FirebaseFunctions
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import javax.inject.Inject

@HiltViewModel
class SuperadminInviteViewModel @Inject constructor() : ViewModel() {
    private val functions = FirebaseFunctions.getInstance("us-central1")
    private val _message = MutableStateFlow<String?>(null)
    val message = _message.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    fun invite(firstName: String, lastName: String, phone: String) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            _message.value = null
            try {
                functions.getHttpsCallable("createSuperadminInvite")
                    .call(mapOf(
                        "firstName" to firstName.trim(),
                        "lastName" to lastName.trim(),
                        "phoneNumber" to phone.trim()
                    )).await()
                _message.value = "Invitation created. The invitee must verify this phone by SMS within 7 days."
            } catch (error: Exception) {
                _message.value = error.localizedMessage ?: "Could not create invitation. Check your connection and try again."
            } finally {
                _busy.value = false
            }
        }
    }
}

@Composable
fun SuperadminInviteForm(viewModel: SuperadminInviteViewModel = hiltViewModel()) {
    var firstName by remember { mutableStateOf("") }
    var lastName by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    val message by viewModel.message.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        Text("Invite a Superadmin")
        Text("The invited person creates their own password after proving control of the invited phone number by SMS.")
        OutlinedTextField(firstName, { firstName = it.take(80) }, label = { Text("First name") }, singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !busy)
        OutlinedTextField(lastName, { lastName = it.take(80) }, label = { Text("Last name") }, singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !busy)
        OutlinedTextField(phone, { phone = it.take(16) }, label = { Text("Phone number (+639...)") }, singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !busy)
        message?.let { Text(it) }
        Button(
            onClick = { viewModel.invite(firstName, lastName, phone) },
            enabled = !busy && firstName.isNotBlank() && lastName.isNotBlank() && phone.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) {
            if (busy) CircularProgressIndicator()
            else Text("Create invitation")
        }
        Spacer(Modifier.height(8.dp))
    }
}
