package com.mhrgl.aipbx.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.View
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.model.ConnectionStatus

/** Dialpad tab input and outbound SIP/video call launch helpers extracted from DialerActivity. */
internal fun DialerActivity.setupDialpad() {
    val digitButtons = mapOf(
        binding.btnDigit1 to "1",
        binding.btnDigit2 to "2",
        binding.btnDigit3 to "3",
        binding.btnDigit4 to "4",
        binding.btnDigit5 to "5",
        binding.btnDigit6 to "6",
        binding.btnDigit7 to "7",
        binding.btnDigit8 to "8",
        binding.btnDigit9 to "9",
        binding.btnDigit0 to "0",
        binding.btnDigitStar to "*",
        binding.btnDigitPound to "#"
    )

    digitButtons.forEach { (layout, digit) ->
        layout.setOnClickListener {
            appendDigit(digit)
        }
    }

    binding.btnDigit0.setOnLongClickListener {
        appendDigit("+")
        true
    }

    // Deletes the selection, else the character before the cursor.
    binding.btnBackspace.setOnClickListener {
        val field = binding.tvDigits
        val text = field.text ?: return@setOnClickListener
        val start = minOf(field.selectionStart, field.selectionEnd).coerceAtLeast(0)
        val end = maxOf(field.selectionStart, field.selectionEnd).coerceAtLeast(0)
        when {
            start != end -> text.delete(start, end)
            start > 0 -> text.delete(start - 1, start)
        }
        updateBackspaceVisibility()
    }

    binding.btnBackspace.setOnLongClickListener {
        setDialNumber("")
        true
    }

    // The keypad types; tapping the field only places the cursor (no system keyboard).
    binding.tvDigits.showSoftInputOnFocus = false
    // Typed or pasted text keeps only what can be dialled ("+49 (170) 123-45-67" -> +491701234567).
    binding.tvDigits.filters = arrayOf(android.text.InputFilter { source, start, end, _, _, _ ->
        val kept = source.subSequence(start, end).filter { it.isDigit() || it in "*#+" }
        if (kept.length == end - start) null else kept
    })
    binding.tvDigits.doAfterTextChanged { updateBackspaceVisibility() }
    binding.tvDigits.setOnEditorActionListener { _, _, _ ->
        binding.btnCall.performClick()
        true
    }

    binding.btnCall.setOnClickListener {
        val target = binding.tvDigits.text.toString().trim()
        if (target.isEmpty()) {
            Toast.makeText(this, getString(R.string.err_enter_number), Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        initiateCall(target)
    }

    binding.btnVideoCall.setOnClickListener {
        val target = binding.tvDigits.text.toString().trim()
        if (target.isEmpty()) {
            Toast.makeText(this, getString(R.string.err_enter_number), Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        initiateCall(target, withVideo = true)
    }
}

/** Types at the cursor (replacing a selection), like a phone app's keypad. */
internal fun DialerActivity.appendDigit(digit: String) {
    val field = binding.tvDigits
    val text = field.text ?: return
    if (!field.hasFocus() && field.selectionStart <= 0) field.setSelection(text.length)
    val start = minOf(field.selectionStart, field.selectionEnd).coerceAtLeast(0)
    val end = maxOf(field.selectionStart, field.selectionEnd).coerceAtLeast(0)
    text.replace(start, end, digit)
    updateBackspaceVisibility()
}

internal fun DialerActivity.setDialNumber(number: String) {
    binding.tvDigits.setText(number)
    binding.tvDigits.setSelection(binding.tvDigits.text?.length ?: 0)
    updateBackspaceVisibility()
}

internal fun DialerActivity.updateBackspaceVisibility() {
    binding.btnBackspace.visibility = if (binding.tvDigits.text.isNotEmpty()) View.VISIBLE else View.INVISIBLE
}

internal fun DialerActivity.applyVideoEnabled() {
    val on = prefs.videoLimits != null
    binding.btnVideoCall.visibility = if (on) View.VISIBLE else View.GONE
    if (isContactsAdapterReady()) contactsAdapter.videoEnabled = on
    if (isHistoryAdapterReady()) historyAdapter.videoEnabled = on
}

internal fun DialerActivity.initiateCall(targetNumber: String, displayName: String? = null, withVideo: Boolean = false) {
    var cleanNumber = targetNumber.replace(Regex("[^0-9*#+]"), "")
    if (cleanNumber.startsWith("+") && !prefs.sendPlusPrefix) {
        cleanNumber = "00" + cleanNumber.substring(1)
    }

    if (cleanNumber.isEmpty()) {
        Toast.makeText(this, getString(R.string.err_enter_valid_number), Toast.LENGTH_SHORT).show()
        return
    }

    if (!launchSipCall(cleanNumber, displayName, withVideo, isChatCall = false)) return
    setDialNumber(cleanNumber)
}

internal fun DialerActivity.initiateChatCall(dialTarget: String, displayName: String, withVideo: Boolean) {
    if (dialTarget.isBlank()) {
        Toast.makeText(this, getString(R.string.err_enter_valid_number), Toast.LENGTH_SHORT).show()
        return
    }
    launchSipCall(dialTarget, displayName.ifBlank { dialTarget }, withVideo, isChatCall = true)
}

internal fun DialerActivity.launchSipCall(
    dialTarget: String,
    displayName: String?,
    withVideo: Boolean,
    isChatCall: Boolean
): Boolean {
    if (withVideo && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
        pendingVideoCall = dialTarget to displayName
        pendingVideoIsChatCall = isChatCall
        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        return false
    }
    if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
        Toast.makeText(this, getString(R.string.err_mic_permission_call), Toast.LENGTH_LONG).show()
        requestPermissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        return false
    }

    val service = pbxService
    if (service == null || service.engine.currentConnectionStatus != ConnectionStatus.CONNECTED) {
        Toast.makeText(this, getString(R.string.err_not_connected), Toast.LENGTH_SHORT).show()
        return false
    }

    val domain = prefs.domain?.ifEmpty { null } ?: try {
        Uri.parse(prefs.serverUrl).host?.ifEmpty { null } ?: ""
    } catch (e: Exception) { "" }
    service.engine.makeCall(
        targetNumber = dialTarget,
        domain = domain,
        turnUrl = prefs.turnUrl,
        turnUser = prefs.turnUsername,
        turnPass = prefs.turnCredential,
        displayName = displayName,
        video = if (withVideo) prefs.videoLimits else null
    )

    val callIntent = Intent(this, CallActivity::class.java)
    startActivity(callIntent)
    return true
}
