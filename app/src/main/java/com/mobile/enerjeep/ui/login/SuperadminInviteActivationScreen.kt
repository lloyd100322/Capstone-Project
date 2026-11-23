package com.mobile.enerjeep.ui.login

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.google.firebase.FirebaseException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.PhoneAuthCredential
import com.google.firebase.auth.PhoneAuthOptions
import com.google.firebase.auth.PhoneAuthProvider
import com.google.firebase.functions.FirebaseFunctions
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltViewModel
class SuperadminInviteActivationViewModel @Inject constructor(
    private val auth: FirebaseAuth
) : ViewModel() {
    private val functions = FirebaseFunctions.getInstance("us-central1")
    private val _message = MutableStateFlow("Enter the phone number that received the invitation.")
    val message = _message.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    private val _otpSent = MutableStateFlow(false)
    val otpSent = _otpSent.asStateFlow()
    private val _autoVerified = MutableStateFlow(false)
    val autoVerified = _autoVerified.asStateFlow()
    private val _complete = MutableStateFlow(false)
    val complete = _complete.asStateFlow()
    private val _canReturnToLogin = MutableStateFlow(false)
    val canReturnToLogin = _canReturnToLogin.asStateFlow()
    private var verificationId: String? = null
    private var resendToken: PhoneAuthProvider.ForceResendingToken? = null
    private var autoVerifiedCredential: PhoneAuthCredential? = null

    fun sendOtp(phoneInput: String, activity: Activity) {
        val phone = normalizePhone(phoneInput)
        if (phone.isBlank()) {
            _message.value = "Enter a valid Philippine mobile number."
            return
        }
        prepareAndBeginPhoneVerification(phone, activity, false)
    }

    fun resendOtp(phoneInput: String, activity: Activity) {
        val phone = normalizePhone(phoneInput)
        if (phone.isBlank()) return
        autoVerifiedCredential = null
        _autoVerified.value = false
        prepareAndBeginPhoneVerification(phone, activity, true)
    }

    private fun prepareAndBeginPhoneVerification(
        phone: String,
        activity: Activity,
        resend: Boolean
    ) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            _message.value = ""
            try {
                val result = functions.getHttpsCallable("prepareSuperadminInviteOtp")
                    .call(mapOf("phoneNumber" to phone)).await()
                val response = result.data as? Map<*, *>
                if (response?.get("ready") != true) {
                    throw IllegalStateException("This number is not eligible for activation.")
                }
                _busy.value = false
                beginPhoneVerification(phone, activity, resend)
            } catch (error: Exception) {
                _busy.value = false
                _message.value = error.localizedMessage
                    ?: "No active invitation is available, or too many verification requests were made."
            }
        }
    }

    private fun beginPhoneVerification(phone: String, activity: Activity, resend: Boolean) {
        if (_busy.value) return
        _busy.value = true
        val callbacks = object : PhoneAuthProvider.OnVerificationStateChangedCallbacks() {
            override fun onVerificationCompleted(credential: PhoneAuthCredential) {
                autoVerifiedCredential = credential
                _autoVerified.value = true
                _otpSent.value = true
                _busy.value = false
                _message.value = "Phone verified automatically. Enter your new password to activate."
            }

            override fun onVerificationFailed(error: FirebaseException) {
                _busy.value = false
                _message.value = error.localizedMessage ?: "Could not send the verification code."
            }

            override fun onCodeSent(id: String, token: PhoneAuthProvider.ForceResendingToken) {
                verificationId = id
                resendToken = token
                _otpSent.value = true
                _busy.value = false
                _message.value = if (_autoVerified.value) {
                    "Phone verified automatically. Enter your new password to activate."
                } else {
                    "SMS code sent. The invitation is valid for seven days."
                }
            }
        }
        val builder = PhoneAuthOptions.newBuilder(auth)
            .setPhoneNumber(phone)
            .setTimeout(60L, TimeUnit.SECONDS)
            .setActivity(activity)
            .setCallbacks(callbacks)
        if (resend) resendToken?.let(builder::setForceResendingToken)
        PhoneAuthProvider.verifyPhoneNumber(builder.build())
    }

    fun activate(phoneInput: String, code: String, password: String) {
        if (_busy.value) return
        val phone = normalizePhone(phoneInput)
        if (password.length !in 6..128) {
            _message.value = "Password must contain 6 to 128 characters."
            return
        }
        val credential = autoVerifiedCredential ?: run {
            val id = verificationId
            if (id.isNullOrBlank() || code.length != 6) {
                _message.value = "Enter the six-digit SMS code."
                return
            }
            PhoneAuthProvider.getCredential(id, code)
        }
        viewModelScope.launch { claim(phone, credential, password) }
    }

    private suspend fun claim(phone: String, credential: PhoneAuthCredential, password: String) {
        _busy.value = true
        try {
            auth.signInWithCredential(credential).await()
            val verifiedPhone = auth.currentUser?.phoneNumber
            if (verifiedPhone != phone) {
                auth.signOut()
                throw IllegalStateException("Verified phone does not match the invitation.")
            }
            val result = functions.getHttpsCallable("claimSuperadminInvite")
                .call(mapOf("password" to password)).await()
            val response = result.data as? Map<*, *>
            if (response?.get("success") != true) {
                throw IllegalStateException("The invitation could not be claimed.")
            }
            auth.signOut()
            verificationId = null
            resendToken = null
            autoVerifiedCredential = null
            _autoVerified.value = false
            _complete.value = true
            _canReturnToLogin.value = true
            _message.value = "Account activated. Sign in using your phone number and new password."
        } catch (error: Exception) {
            auth.signOut()
            _canReturnToLogin.value = true
            _message.value = (error.localizedMessage ?: "Activation failed. Verify the code and invitation, then try again.") +
                " If activation may have completed before a connection error, try signing in with your phone and password."
        } finally {
            _busy.value = false
        }
    }

    private fun normalizePhone(input: String): String {
        val digits = input.filter(Char::isDigit)
        return when {
            input.trim().startsWith("+639") && digits.length == 12 -> "+$digits"
            digits.startsWith("639") && digits.length == 12 -> "+$digits"
            digits.startsWith("09") && digits.length == 11 -> "+63" + digits.drop(1)
            digits.startsWith("9") && digits.length == 10 -> "+63$digits"
            else -> ""
        }
    }
}

@Composable
fun SuperadminInviteActivationScreen(
    activity: Activity,
    onComplete: () -> Unit,
    viewModel: SuperadminInviteActivationViewModel = hiltViewModel()
) {
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val message by viewModel.message.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val otpSent by viewModel.otpSent.collectAsStateWithLifecycle()
    val autoVerified by viewModel.autoVerified.collectAsStateWithLifecycle()
    val complete by viewModel.complete.collectAsStateWithLifecycle()
    val canReturnToLogin by viewModel.canReturnToLogin.collectAsStateWithLifecycle()

    LaunchedEffect(complete) {
        if (complete) password = ""
    }

    Scaffold { insets ->
        Column(
            modifier = Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Activate Superadmin invitation")
            Text("Use the invited phone number. You must verify it by SMS before setting a password.")
            OutlinedTextField(phone, { phone = it.take(16) }, label = { Text("Phone number (+639...)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
            if (!otpSent) {
                Button(onClick = { viewModel.sendOtp(phone, activity) }, enabled = phone.isNotBlank() && !busy) {
                    if (busy) CircularProgressIndicator() else Text("Send verification code")
                }
            } else if (!complete) {
                if (!autoVerified) {
                    OutlinedTextField(code, { code = it.filter(Char::isDigit).take(6) }, label = { Text("SMS verification code") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
                }
                OutlinedTextField(password, { password = it }, label = { Text("Create password (6–128 characters)") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
                if (!autoVerified) {
                    TextButton(onClick = { code = ""; viewModel.resendOtp(phone, activity) }, enabled = !busy) { Text("Resend code") }
                }
                Button(
                    onClick = { viewModel.activate(phone, code, password) },
                    enabled = !busy && (autoVerified || code.length == 6) && password.length in 6..128,
                    modifier = Modifier.fillMaxWidth()
                ) { if (busy) CircularProgressIndicator() else Text("Activate account") }
            }
            Text(message)
            if (canReturnToLogin) Button(onClick = onComplete, modifier = Modifier.fillMaxWidth()) { Text("Go to sign in") }
            Spacer(Modifier.height(16.dp))
        }
    }
}
