package com.teilen.app.ui.dialogs

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.view.Gravity
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.teilen.app.R
import com.teilen.app.core.Server
import com.teilen.app.core.Session
import com.teilen.app.crypto.SecureKeyManager
import com.teilen.app.network.TeilenApi
import com.teilen.app.ui.main.MainActivity

/**
 * Controller for Multi-Session Spaces and Rooms.
 * Handles room creation, invite code generation/sharing, room deletion/leaving,
 * and deep link parsing for `teilen://session/join`.
 */
object SessionSelectorDialog {

    fun showSelector(
        activity: MainActivity,
        currentSessions: List<TeilenApi.SessionInfo>,
        onSessionSelected: (String?) -> Unit,
        onRefreshNeeded: () -> Unit
    ) {
        val options = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        val personal = currentSessions.firstOrNull { it.isPersonal }
        options.add("🔒 " + activity.getString(R.string.personal_vault))
        actions.add {
            Session.setActiveSessionId(activity, personal?.id)
            onSessionSelected(personal?.id)
        }

        val activeId = Session.activeSessionId(activity)
        val activeSession = currentSessions.firstOrNull { it.id == activeId }
            ?: currentSessions.firstOrNull { it.isPersonal }

        currentSessions.filter { !it.isPersonal }.forEach { s ->
            options.add("👥 ${s.name} (${s.memberCount})")
            actions.add {
                Session.setActiveSessionId(activity, s.id)
                onSessionSelected(s.id)
            }
        }

        if (activeSession != null && !activeSession.isPersonal) {
            options.add("🔗 " + activity.getString(R.string.share_room) + " '${activeSession.name}'")
            actions.add {
                showShareRoomDialog(activity, activeSession)
            }
            val deleteLabel = if (activeSession.role == "OWNER") {
                "🗑 " + activity.getString(R.string.delete_room) + " '${activeSession.name}'"
            } else {
                "🚪 " + activity.getString(R.string.leave_room) + " '${activeSession.name}'"
            }
            options.add(deleteLabel)
            actions.add {
                confirmDeleteOrLeaveRoom(activity, activeSession, onRefreshNeeded)
            }
        }

        options.add("➕ " + activity.getString(R.string.join_room) + "…")
        actions.add {
            showJoinRoomDialog(activity, onRefreshNeeded)
        }

        AlertDialog.Builder(activity)
            .setTitle("Switch Session / Room")
            .setItems(options.toTypedArray()) { _, which ->
                actions[which].invoke()
            }
            .create().apply {
                setCanceledOnTouchOutside(true)
            }
            .show()
    }

    fun showJoinRoomDialog(activity: MainActivity, onJoined: () -> Unit) {
        val input = EditText(activity).apply {
            hint = "Invite Code (XXXX-XXXX)"
            isAllCaps = true
            setSingleLine(true)
        }
        val container = FrameLayout(activity).apply {
            setPadding(48, 24, 48, 12)
            addView(input)
        }
        AlertDialog.Builder(activity)
            .setTitle("Join Space / Room")
            .setView(container)
            .setPositiveButton("Join") { _, _ ->
                val code = input.text.toString().trim().uppercase()
                if (code.isNotBlank()) {
                    val url = Server.get(activity)
                    val token = Session.token(activity)
                    TeilenApi.joinSession(url, token, code) { session, err ->
                        if (session != null) {
                            Session.setActiveSessionId(activity, session.id)
                            Toast.makeText(activity, "Joined '${session.name}'", Toast.LENGTH_LONG).show()
                            onJoined()
                        } else {
                            Toast.makeText(activity, err ?: "Failed to join room", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create().apply {
                setCanceledOnTouchOutside(true)
            }
            .show()
    }

    fun showCreateRoomDialog(activity: MainActivity, onCreated: () -> Unit) {
        val input = EditText(activity).apply {
            hint = "Room Name (e.g. Study Group, Project Team)"
            setSingleLine(true)
        }
        val container = FrameLayout(activity).apply {
            setPadding(48, 24, 48, 12)
            addView(input)
        }
        AlertDialog.Builder(activity)
            .setTitle("Create Space / Room")
            .setView(container)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotBlank()) {
                    val url = Server.get(activity)
                    val token = Session.token(activity)
                    TeilenApi.createSession(url, token, name) { created, err ->
                        if (created != null) {
                            SecureKeyManager.ensureSessionKey(activity, created.id)
                            Session.setActiveSessionId(activity, created.id)
                            Toast.makeText(activity, "Room '${created.name}' created", Toast.LENGTH_SHORT).show()
                            onCreated()
                        } else {
                            Toast.makeText(activity, err ?: "Failed to create room", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create().apply {
                setCanceledOnTouchOutside(true)
            }
            .show()
    }

    fun showShareRoomDialog(activity: MainActivity, session: TeilenApi.SessionInfo) {
        val url = Server.get(activity)
        val token = Session.token(activity)
        TeilenApi.generateSessionInvite(url, token, session.id) { code, err ->
            if (code != null) {
                val key = SecureKeyManager.ensureSessionKey(activity, session.id)
                val keyB64Url = android.util.Base64.encodeToString(
                    key,
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
                )
                val inviteUri = "teilen://session/join?code=$code#key=$keyB64Url"

                val textCode = TextView(activity).apply {
                    text = "Room Code: $code\n\nShare this 8-character code or invite link to let others join '${session.name}'."
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setPadding(0, 16, 0, 0)
                }

                val layout = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(32, 24, 32, 16)
                    addView(textCode)
                }

                AlertDialog.Builder(activity)
                    .setTitle("Share Room: ${session.name}")
                    .setView(layout)
                    .setPositiveButton("Copy Link") { _, _ ->
                        val cm = activity.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("Teilen Room Invite", inviteUri))
                        Toast.makeText(activity, "Invite link copied to clipboard", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Close", null)
                    .create().apply {
                        setCanceledOnTouchOutside(true)
                    }
                    .show()
            } else {
                Toast.makeText(activity, err ?: "Could not generate invite code", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun confirmDeleteOrLeaveRoom(
        activity: MainActivity,
        session: TeilenApi.SessionInfo,
        onDone: () -> Unit
    ) {
        val isOwner = session.role == "OWNER"
        val title = if (isOwner) activity.getString(R.string.delete_room) else activity.getString(R.string.leave_room)
        val message = if (isOwner) {
            activity.getString(R.string.confirm_delete_room, session.name)
        } else {
            activity.getString(R.string.confirm_leave_room, session.name)
        }
        val buttonText = if (isOwner) activity.getString(R.string.btn_delete) else activity.getString(R.string.leave_room)

        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(buttonText) { _, _ ->
                val url = Server.get(activity)
                val token = Session.token(activity)
                TeilenApi.deleteSession(url, token, session.id) { ok, msg ->
                    Session.setActiveSessionId(activity, null)
                    val statusText = if (ok) {
                        if (isOwner) "Room '${session.name}' deleted" else "Left room '${session.name}'"
                    } else msg
                    Toast.makeText(activity, statusText, Toast.LENGTH_SHORT).show()
                    onDone()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create().apply {
                setCanceledOnTouchOutside(true)
            }
            .show()
    }

    fun handleSessionJoinUri(activity: MainActivity, uri: Uri, onJoined: () -> Unit) {
        val code = uri.getQueryParameter("code")
        if (code.isNullOrBlank()) {
            Toast.makeText(activity, "Invalid session invite code", Toast.LENGTH_SHORT).show()
            return
        }
        val fragment = uri.fragment
        var keyBytes: ByteArray? = null
        if (!fragment.isNullOrBlank() && fragment.startsWith("key=")) {
            val keyStr = fragment.removePrefix("key=")
            keyBytes = runCatching {
                android.util.Base64.decode(
                    keyStr,
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
                )
            }.getOrNull()
        }

        AlertDialog.Builder(activity)
            .setTitle("Join Space / Room")
            .setMessage("Do you want to join this shared space with code: $code?")
            .setPositiveButton("Join") { _, _ ->
                val url = Server.get(activity)
                val token = Session.token(activity)
                TeilenApi.joinSession(url, token, code) { session, err ->
                    if (session != null) {
                        if (keyBytes != null) {
                            SecureKeyManager.setSessionKey(activity, session.id, keyBytes)
                        }
                        Session.setActiveSessionId(activity, session.id)
                        Toast.makeText(activity, "Joined '${session.name}'", Toast.LENGTH_LONG).show()
                        onJoined()
                    } else {
                        Toast.makeText(activity, err ?: "Failed to join room", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create().apply { setCanceledOnTouchOutside(true) }
            .show()
    }
}
