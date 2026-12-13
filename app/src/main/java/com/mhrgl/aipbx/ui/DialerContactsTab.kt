package com.mhrgl.aipbx.ui

import android.Manifest
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.view.View
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.model.ContactItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Corporate & device contacts tab helpers extracted from DialerActivity. */
internal fun DialerActivity.setupContactsTab() {
    contactsAdapter = ContactsAdapter(
        onCallClick = { targetExt, contactName -> initiateCall(targetExt, contactName) },
        onVideoCallClick = { targetExt, contactName -> initiateCall(targetExt, contactName, withVideo = true) },
        onChatClick = { targetExt, contactName ->
            if (targetExt != (prefs.extension ?: "")) {
                switchTab(DialerActivity.Tab.CHAT)
                openChatRoom(0, targetExt, contactName, false)
            }
        }
    )
    binding.rvContacts.layoutManager = LinearLayoutManager(this)
    binding.rvContacts.adapter = contactsAdapter

    binding.btnContactsCorporate.setOnClickListener { selectContactsSource(false) }
    binding.btnContactsDevice.setOnClickListener { selectContactsSource(true) }

    binding.btnRefreshContacts.setOnClickListener {
        if (isDeviceContactsSelected) {
            loadDeviceContacts()
        } else {
            loadCorporateContacts()
        }
    }

    binding.etContactSearch.doAfterTextChanged { text ->
        filterContacts(text?.toString() ?: "")
    }

    // With READ_CONTACTS granted, preload the device contacts in the background,
    // so phone contacts are found instantly too when searching on the organisation tab (§5.6)
    if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
        loadDeviceContacts()
    }
}

internal fun DialerActivity.filterContacts(query: String) {
    contactsAdapter.filterUnified(query, corporateContactsList, deviceContactsList, isDeviceContactsSelected)
    val count = contactsAdapter.itemCount
    if (count == 0) {
        binding.tvEmptyContacts.text = if (query.trim().isNotEmpty()) {
            getString(R.string.contacts_no_match, query)
        } else if (isDeviceContactsSelected) {
            getString(R.string.contacts_phone_empty)
        } else {
            getString(R.string.contacts_company_empty)
        }
        binding.tvEmptyContacts.visibility = View.VISIBLE
    } else {
        binding.tvEmptyContacts.visibility = View.GONE
    }
}

internal fun DialerActivity.selectContactsSource(useDevice: Boolean) {
    isDeviceContactsSelected = useDevice

    val colorWhite = ContextCompat.getColor(this, R.color.card_bg)
    val colorSecondaryText = ContextCompat.getColor(this, R.color.text_secondary)

    if (useDevice) {
        binding.btnContactsCorporate.backgroundTintList = ContextCompat.getColorStateList(this, R.color.dialpad_btn_bg)
        binding.btnContactsCorporate.setTextColor(colorSecondaryText)
        binding.btnContactsDevice.backgroundTintList = ContextCompat.getColorStateList(this, R.color.primary)
        binding.btnContactsDevice.setTextColor(colorWhite)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissionLauncher.launch(arrayOf(Manifest.permission.READ_CONTACTS))
        } else {
            loadDeviceContacts()
        }
    } else {
        binding.btnContactsCorporate.backgroundTintList = ContextCompat.getColorStateList(this, R.color.primary)
        binding.btnContactsCorporate.setTextColor(colorWhite)
        binding.btnContactsDevice.backgroundTintList = ContextCompat.getColorStateList(this, R.color.dialpad_btn_bg)
        binding.btnContactsDevice.setTextColor(colorSecondaryText)

        loadCorporateContacts()
    }
    filterContacts(binding.etContactSearch.text?.toString() ?: "")
}

internal fun DialerActivity.loadCorporateContacts() {
    val token = prefs.token ?: return
    val baseUrl = prefs.serverUrl

    binding.pbContacts.visibility = View.VISIBLE
    binding.tvEmptyContacts.visibility = View.GONE

    lifecycleScope.launch {
        val result = apiClient.getContacts(baseUrl, token)
        binding.pbContacts.visibility = View.GONE

        result.onSuccess { response ->
            corporateContactsList = response.contacts ?: emptyList()
            if (isHistoryAdapterReady()) updateHistoryChatExtensions()
            filterContacts(binding.etContactSearch.text?.toString() ?: "")
        }.onFailure { err ->
            Toast.makeText(this@loadCorporateContacts, getString(R.string.err_contacts_load, err.message), Toast.LENGTH_SHORT).show()
            filterContacts(binding.etContactSearch.text?.toString() ?: "")
        }
    }
}

internal fun DialerActivity.loadDeviceContacts() {
    binding.pbContacts.visibility = View.VISIBLE
    binding.tvEmptyContacts.visibility = View.GONE

    lifecycleScope.launch {
        val list = withContext(Dispatchers.IO) {
            val contactsList = mutableListOf<ContactItem>()
            val seenNumbers = HashSet<String>()
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            try {
                val cursor = contentResolver.query(
                    uri,
                    projection,
                    null,
                    null,
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
                )

                cursor?.use { c ->
                    val nameIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                    val numIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    while (c.moveToNext()) {
                        val name = if (nameIdx >= 0) c.getString(nameIdx) ?: getString(R.string.contact_unnamed) else getString(R.string.contact_unnamed)
                        val rawNum = if (numIdx >= 0) c.getString(numIdx) ?: "" else ""
                        val cleanNum = rawNum.replace(Regex("[^0-9+]"), "")
                        if (cleanNum.isNotEmpty() && !seenNumbers.contains(cleanNum)) {
                            seenNumbers.add(cleanNum)
                            contactsList.add(
                                ContactItem(
                                    extension = cleanNum,
                                    name = name,
                                    role = getString(R.string.contact_role_device),
                                    status = "offline",
                                    sipStatus = null,
                                    webrtcStatus = null
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                // Fallback on permission error
            }
            contactsList
        }

        binding.pbContacts.visibility = View.GONE
        deviceContactsList = list
        filterContacts(binding.etContactSearch.text?.toString() ?: "")
    }
}
