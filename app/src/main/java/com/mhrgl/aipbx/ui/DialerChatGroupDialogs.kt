package com.mhrgl.aipbx.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.databinding.DialogGroupInfoBinding
import com.mhrgl.aipbx.model.ChatConversation
import kotlinx.coroutines.launch

/** Group chat info, edit, and member management dialogs extracted from DialerActivity. */
internal fun DialerActivity.showChatRoomGroupInfoDialog() {
    if (!currentChatIsGroup || currentChatConvId <= 0) return
    val convId = currentChatConvId

    lifecycleScope.launch {
        val sUrl = prefs.serverUrl ?: return@launch
        val token = prefs.token ?: return@launch

        val res = apiClient.getGroupDetails(sUrl, token, convId)
        val group = res.getOrNull() ?: currentChatGroupDetails
        if (group == null) {
            Toast.makeText(this@showChatRoomGroupInfoDialog, getString(R.string.err_group_details), Toast.LENGTH_SHORT).show()
            return@launch
        }
        currentChatGroupDetails = group

        val dialogBinding = DialogGroupInfoBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(this@showChatRoomGroupInfoDialog)
            .setView(dialogBinding.root)
            .create()

        val myExt = prefs.extension ?: ""
        val isAdmin = group.myRole.equals("admin", ignoreCase = true)

        dialogBinding.tvGroupInfoAvatar.text = "👥"
        dialogBinding.tvGroupInfoAvatar.backgroundTintList = ColorStateList.valueOf(0xFF4F46E5.toInt())
        dialogBinding.tvGroupInfoTitle.text = group.title ?: getString(R.string.group_chat)
        dialogBinding.tvGroupInfoSubtitle.text = getString(R.string.group_members_online_info, group.memberCount.toString(), group.onlineCount.toString())
        if (!group.description.isNullOrEmpty()) {
            dialogBinding.tvGroupInfoDesc.visibility = View.VISIBLE
            dialogBinding.tvGroupInfoDesc.text = group.description
        } else {
            dialogBinding.tvGroupInfoDesc.visibility = View.GONE
        }

        if (isAdmin) {
            dialogBinding.llAdminActions.visibility = View.VISIBLE
            dialogBinding.btnDeleteGroup.visibility = View.VISIBLE
        } else {
            dialogBinding.llAdminActions.visibility = View.GONE
            dialogBinding.btnDeleteGroup.visibility = View.GONE
        }

        val participantAdapter = GroupParticipantAdapter(
            myExtension = myExt,
            isAdmin = isAdmin,
            onToggleAdminRole = { participant ->
                val newRole = if (participant.role == "admin") "member" else "admin"
                lifecycleScope.launch {
                    val roleRes = apiClient.updateGroupMemberRole(sUrl, token, convId, participant.extension, newRole)
                    roleRes.onSuccess {
                        dialog.dismiss()
                        showChatRoomGroupInfoDialog()
                        loadChatRoomGroupDetails()
                    }.onFailure {
                        Toast.makeText(this@showChatRoomGroupInfoDialog, getString(R.string.err_role_change, it.message), Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onRemoveMember = { participant ->
                AlertDialog.Builder(this@showChatRoomGroupInfoDialog)
                    .setTitle(getString(R.string.remove_member_title))
                    .setMessage(getString(R.string.remove_member_confirm, participant.name ?: participant.extension))
                    .setPositiveButton(getString(R.string.btn_remove)) { _, _ ->
                        lifecycleScope.launch {
                            val remRes = apiClient.removeGroupMember(sUrl, token, convId, participant.extension)
                            remRes.onSuccess {
                                dialog.dismiss()
                                showChatRoomGroupInfoDialog()
                                loadChatRoomGroupDetails()
                            }.onFailure {
                                Toast.makeText(this@showChatRoomGroupInfoDialog, getString(R.string.err_member_remove, it.message), Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    .setNegativeButton(getString(R.string.btn_cancel), null)
                    .show()
            }
        )

        dialogBinding.rvGroupParticipants.layoutManager = LinearLayoutManager(this@showChatRoomGroupInfoDialog)
        dialogBinding.rvGroupParticipants.adapter = participantAdapter
        participantAdapter.submitList(group.participants ?: emptyList())

        dialogBinding.btnEditGroupInfo.setOnClickListener {
            showEditChatGroupInfoDialog(group) {
                dialog.dismiss()
                showChatRoomGroupInfoDialog()
                loadChatRoomGroupDetails()
            }
        }

        dialogBinding.btnAddMember.setOnClickListener {
            showAddChatMembersDialog(group) {
                dialog.dismiss()
                showChatRoomGroupInfoDialog()
                loadChatRoomGroupDetails()
            }
        }

        dialogBinding.btnLeaveGroup.setOnClickListener {
            AlertDialog.Builder(this@showChatRoomGroupInfoDialog)
                .setTitle(getString(R.string.ui_leave_group))
                .setMessage(getString(R.string.leave_group_confirm))
                .setPositiveButton(getString(R.string.btn_leave)) { _, _ ->
                    lifecycleScope.launch {
                        val leaveRes = apiClient.leaveGroup(sUrl, token, convId)
                        leaveRes.onSuccess {
                            Toast.makeText(this@showChatRoomGroupInfoDialog, getString(R.string.msg_left_group), Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                            closeChatRoom()
                        }.onFailure {
                            Toast.makeText(this@showChatRoomGroupInfoDialog, getString(R.string.err_action_failed, it.message), Toast.LENGTH_LONG).show()
                        }
                    }
                }
                .setNegativeButton(getString(R.string.btn_dismiss), null)
                .show()
        }

        dialogBinding.btnDeleteGroup.setOnClickListener {
            AlertDialog.Builder(this@showChatRoomGroupInfoDialog)
                .setTitle(getString(R.string.ui_delete_group))
                .setMessage(getString(R.string.delete_group_confirm))
                .setPositiveButton(getString(R.string.ui_delete)) { _, _ ->
                    lifecycleScope.launch {
                        val delRes = apiClient.deleteGroup(sUrl, token, convId)
                        delRes.onSuccess {
                            Toast.makeText(this@showChatRoomGroupInfoDialog, getString(R.string.msg_group_deleted), Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                            closeChatRoom()
                        }.onFailure {
                            Toast.makeText(this@showChatRoomGroupInfoDialog, getString(R.string.err_delete, it.message), Toast.LENGTH_LONG).show()
                        }
                    }
                }
                .setNegativeButton(getString(R.string.btn_dismiss), null)
                .show()
        }

        dialogBinding.btnCloseGroupInfo.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }
}

internal fun DialerActivity.showEditChatGroupInfoDialog(group: ChatConversation, onUpdated: () -> Unit) {
    val view = LayoutInflater.from(this).inflate(R.layout.dialog_new_group, null)
    val etTitle = view.findViewById<EditText>(R.id.etGroupTitle)
    val etDesc = view.findViewById<EditText>(R.id.etGroupDesc)
    val tvSelected = view.findViewById<TextView>(R.id.tvSelectedCount)
    val etSearch = view.findViewById<EditText>(R.id.etSearchMember)
    val rvMembers = view.findViewById<RecyclerView>(R.id.rvGroupMembers)
    val btnSubmit = view.findViewById<Button>(R.id.btnSubmitNewGroup)
    val btnCancel = view.findViewById<Button>(R.id.btnCancelNewGroup)

    tvSelected.visibility = View.GONE
    etSearch.visibility = View.GONE
    rvMembers.visibility = View.GONE
    btnSubmit.text = getString(R.string.features_btn_save)

    etTitle.setText(group.title ?: "")
    etDesc.setText(group.description ?: "")

    val dialog = AlertDialog.Builder(this)
        .setTitle(getString(R.string.edit_group_title))
        .setView(view)
        .create()

    btnCancel.setOnClickListener { dialog.dismiss() }

    btnSubmit.setOnClickListener {
        val title = etTitle.text.toString().trim()
        val desc = etDesc.text.toString().trim()

        if (title.isEmpty()) {
            Toast.makeText(this, getString(R.string.err_group_title_empty), Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }

        btnSubmit.isEnabled = false
        lifecycleScope.launch {
            val sUrl = prefs.serverUrl ?: return@launch
            val token = prefs.token ?: return@launch

            val updateRes = apiClient.updateGroupInfo(
                baseUrl = sUrl,
                token = token,
                convId = group.id,
                title = title,
                avatarUrl = null,
                description = desc
            )
            updateRes.onSuccess {
                dialog.dismiss()
                onUpdated()
            }.onFailure { err ->
                btnSubmit.isEnabled = true
                Toast.makeText(this@showEditChatGroupInfoDialog, getString(R.string.err_update_err, err.message), Toast.LENGTH_SHORT).show()
            }
        }
    }

    dialog.show()
}

internal fun DialerActivity.showAddChatMembersDialog(group: ChatConversation, onAdded: () -> Unit) {
    lifecycleScope.launch {
        val sUrl = prefs.serverUrl ?: return@launch
        val token = prefs.token ?: return@launch

        val contactsRes = apiClient.getContacts(sUrl, token)
        val allContacts = contactsRes.getOrNull()?.contacts ?: emptyList()

        val existingExts = group.participants?.map { it.extension }?.toSet() ?: emptySet()
        val availableContacts = allContacts.filter { !existingExts.contains(it.extension) }

        if (availableContacts.isEmpty()) {
            Toast.makeText(this@showAddChatMembersDialog, getString(R.string.no_new_extensions), Toast.LENGTH_SHORT).show()
            return@launch
        }

        val view = LayoutInflater.from(this@showAddChatMembersDialog).inflate(R.layout.dialog_new_group, null)
        val etTitle = view.findViewById<EditText>(R.id.etGroupTitle)
        val etDesc = view.findViewById<EditText>(R.id.etGroupDesc)
        val tvSelected = view.findViewById<TextView>(R.id.tvSelectedCount)
        val etSearch = view.findViewById<EditText>(R.id.etSearchMember)
        val rvMembers = view.findViewById<RecyclerView>(R.id.rvGroupMembers)
        val btnSubmit = view.findViewById<Button>(R.id.btnSubmitNewGroup)
        val btnCancel = view.findViewById<Button>(R.id.btnCancelNewGroup)

        etTitle.visibility = View.GONE
        etDesc.visibility = View.GONE
        btnSubmit.text = getString(R.string.btn_add_members)

        val selectionAdapter = ContactSelectionAdapter { selected ->
            tvSelected.text = getString(R.string.select_members_count, selected.size.toString())
        }
        rvMembers.layoutManager = LinearLayoutManager(this@showAddChatMembersDialog)
        rvMembers.adapter = selectionAdapter
        selectionAdapter.submitList(availableContacts)

        etSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                selectionAdapter.filter(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        val dialog = AlertDialog.Builder(this@showAddChatMembersDialog)
            .setTitle(getString(R.string.add_members_title))
            .setView(view)
            .create()

        btnCancel.setOnClickListener { dialog.dismiss() }

        btnSubmit.setOnClickListener {
            val selected = selectionAdapter.getSelectedExtensions().toList()
            if (selected.isEmpty()) {
                Toast.makeText(this@showAddChatMembersDialog, getString(R.string.err_select_member), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            btnSubmit.isEnabled = false
            lifecycleScope.launch {
                val addRes = apiClient.addGroupMembers(sUrl, token, group.id, selected)
                addRes.onSuccess {
                    dialog.dismiss()
                    onAdded()
                }.onFailure {
                    btnSubmit.isEnabled = true
                    Toast.makeText(this@showAddChatMembersDialog, getString(R.string.err_members_add, it.message), Toast.LENGTH_SHORT).show()
                }
            }
        }

        dialog.show()
    }
}
