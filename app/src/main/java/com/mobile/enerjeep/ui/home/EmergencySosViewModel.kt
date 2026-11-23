package com.mobile.enerjeep.ui.home

import android.location.Location
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.functions.FirebaseFunctions
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class EmergencySosViewModel @Inject constructor() : ViewModel() {
    private val functions = FirebaseFunctions.getInstance("us-central1")
    private val _sending = MutableStateFlow(false)
    val sending = _sending.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message = _message.asStateFlow()
    private var retryRequestId: String? = null

    fun send(location: Location?, manualLocation: String) {
        if (_sending.value) return
        val manual = manualLocation.trim().take(200)
        if (location == null && manual.length < 4) {
            _message.value = "Location unavailable. Enter a nearby landmark, road, or barangay."
            return
        }
        val requestId = retryRequestId ?: UUID.randomUUID().toString().also { retryRequestId = it }
        val payload = mutableMapOf<String, Any>(
            "requestId" to requestId,
            "manualLocation" to manual
        )
        location?.let {
            payload["latitude"] = it.latitude
            payload["longitude"] = it.longitude
            payload["capturedAtMillis"] = it.time
            payload["accuracyMeters"] = it.accuracy.toDouble()
        }
        viewModelScope.launch {
            _sending.value = true
            _message.value = null
            try {
                val result = functions.getHttpsCallable("sendEmergencyAlert").call(payload).await()
                val response = result.data as? Map<*, *>
                if (response?.get("success") != true) throw IllegalStateException("SOS was not confirmed.")
                retryRequestId = null
                _message.value = "SOS sent to cooperative responders and nearby active drivers."
            } catch (error: Exception) {
                _message.value = error.localizedMessage ?: "SOS could not be sent. Check your connection and retry."
            } finally {
                _sending.value = false
            }
        }
    }
}
