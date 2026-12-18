package com.teilen.app.ui.dialogs

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.CountDownTimer
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.teilen.app.R
import com.teilen.app.ble.BlePairingManager
import com.teilen.app.core.Server
import com.teilen.app.core.Session
import com.teilen.app.crypto.PairingCrypto
import com.teilen.app.crypto.SecureKeyManager
import com.teilen.app.data.model.LanPeer
import com.teilen.app.data.model.TrustedPeer
import com.teilen.app.data.storage.TrustedLanPeers
import com.teilen.app.lan.LanPeerManager
import com.teilen.app.network.NetworkBoundClient
import com.teilen.app.network.TeilenApi
import com.teilen.app.service.PairingSessionService
import com.teilen.app.service.TransportRouterService
import com.teilen.app.ui.main.MainActivity
import com.teilen.app.ui.pair.PairActivity
import org.json.JSONObject

/**
 * Controller for the Universal Pairing Dialog.
 * Supports:
 * 1. Live nearby mDNS peer discovery & offline 1-tap LAN pairing.
 * 2. 8-character OTP entry & manual pairing code submission.
 * 3. My device pairing code generation & background settlement polling.
 * 4. Connected device management & device revocation.
 */
object UniversalPairDialog {

    private var currentActivePairingCode: String? = null

    fun show(activity: MainActivity) {
        val dialogView = LayoutInflater.from(activity).inflate(R.layout.dialog_universal_pair, null)
        val dialog = AlertDialog.Builder(activity)
            .setView(dialogView)
            .create()

        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCanceledOnTouchOutside(true)

        val btnClose = dialogView.findViewById<View>(R.id.dialog_pair_close)
        val pairSpinner = dialogView.findViewById<View>(R.id.dialog_pair_spinner)
        val pairCode = dialogView.findViewById<TextView>(R.id.dialog_pair_code)
        val btnCopyCode = dialogView.findViewById<View>(R.id.dialog_btn_copy_code)
        val btnRefreshCode = dialogView.findViewById<View>(R.id.dialog_btn_refresh_code)
        val pairStatus = dialogView.findViewById<TextView>(R.id.dialog_pair_status)

        val box1 = dialogView.findViewById<EditText>(R.id.otp_box_1)
        val box2 = dialogView.findViewById<EditText>(R.id.otp_box_2)
        val box3 = dialogView.findViewById<EditText>(R.id.otp_box_3)
        val box4 = dialogView.findViewById<EditText>(R.id.otp_box_4)
        val box5 = dialogView.findViewById<EditText>(R.id.otp_box_5)
        val box6 = dialogView.findViewById<EditText>(R.id.otp_box_6)
        val box7 = dialogView.findViewById<EditText>(R.id.otp_box_7)
        val box8 = dialogView.findViewById<EditText>(R.id.otp_box_8)
        val btnPaste = dialogView.findViewById<Button>(R.id.btn_pair_paste)
        val btnSubmitCode = dialogView.findViewById<View>(R.id.btn_submit_manual_code)
        val statusManual = dialogView.findViewById<TextView>(R.id.status_manual_pair)
        val otpBoxes = arrayOf(box1, box2, box3, box4, box5, box6, box7, box8)

        fun getEnteredOtpCode(): String {
            return otpBoxes.joinToString("") { it.text.toString().trim() }.uppercase()
        }

        fun populateOtpCode(raw: String) {
            val clean = raw.filter { it.isLetterOrDigit() }.uppercase().take(8)
            otpBoxes.forEachIndexed { idx, box ->
                box.setText(if (idx < clean.length) clean[idx].toString() else "")
            }
            if (clean.length == 8) {
                otpBoxes.last().requestFocus()
                btnSubmitCode.performClick()
            } else if (clean.isNotEmpty()) {
                val next = clean.length.coerceAtMost(7)
                otpBoxes[next].requestFocus()
            }
        }

        btnPaste.setOnClickListener {
            activity.performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            val cm = activity.getSystemService(ClipboardManager::class.java)
            val clipText = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
            if (!clipText.isNullOrBlank()) {
                populateOtpCode(clipText)
            } else {
                Toast.makeText(activity, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        otpBoxes.forEachIndexed { index, box ->
            box.addTextChangedListener(object : TextWatcher {
                private var selfChange = false
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (selfChange) return
                    val text = s?.toString() ?: ""
                    if (text.length > 1) {
                        selfChange = true
                        populateOtpCode(text)
                        selfChange = false
                        return
                    }
                    val clean = text.filter { it.isLetterOrDigit() }.uppercase()
                    if (clean != text) {
                        selfChange = true
                        box.setText(clean)
                        box.setSelection(clean.length)
                        selfChange = false
                    }
                    if (clean.isNotEmpty()) {
                        if (index < 7) {
                            otpBoxes[index + 1].requestFocus()
                            otpBoxes[index + 1].selectAll()
                        } else if (index == 7 && getEnteredOtpCode().length == 8) {
                            btnSubmitCode.performClick()
                        }
                    }
                }
            })

            box.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DEL) {
                    if (box.text.isNullOrEmpty() && index > 0) {
                        otpBoxes[index - 1].setText("")
                        otpBoxes[index - 1].requestFocus()
                        return@setOnKeyListener true
                    }
                }
                false
            }

            box.setOnClickListener {
                box.selectAll()
            }
        }

        btnClose.setOnClickListener { dialog.dismiss() }

        var isPollingActive = true
        currentActivePairingCode = null
        val offlineLinkBanner = dialogView.findViewById<LinearLayout>(R.id.dialog_offline_link_banner)
        val offlineLinkText = dialogView.findViewById<TextView>(R.id.dialog_offline_link_text)
        val btnDisconnectOffline = dialogView.findViewById<Button>(R.id.btn_disconnect_offline_link)
        val btnRoutingTargetMode = dialogView.findViewById<Button>(R.id.btn_routing_target_mode)
        val nearbySection = dialogView.findViewById<LinearLayout>(R.id.dialog_nearby_section)
        val nearbyList = dialogView.findViewById<LinearLayout>(R.id.dialog_nearby_list)

        fun refreshOfflineAndRoutingUi() {
            val linkState = PairingSessionService.getState()
            val primaryOffline = TransportRouterService.getPrimaryOfflinePeer()
            if (linkState.active) {
                val peerLabel = linkState.peerDeviceName ?: primaryOffline?.deviceName ?: "Peer"
                val suffix = if (linkState.mode == PairingSessionService.LinkMode.HOTSPOT && !linkState.ssid.isNullOrBlank()) {
                    " (${linkState.ssid})"
                } else ""
                offlineLinkBanner?.visibility = View.VISIBLE
                offlineLinkText?.text = "Offline LAN active with $peerLabel$suffix"
            } else if (primaryOffline != null) {
                offlineLinkBanner?.visibility = View.VISIBLE
                offlineLinkText?.text = "Offline LAN active with ${primaryOffline.deviceName}"
            } else {
                offlineLinkBanner?.visibility = View.GONE
            }

            val mode = TransportRouterService.getRoutingTargetMode(activity)
            btnRoutingTargetMode?.text = if (mode == TransportRouterService.RoutingTargetMode.ACTIVE_DEVICE_ONLY) {
                "Active Device Only"
            } else {
                "All Connected Devices"
            }
        }

        refreshOfflineAndRoutingUi()

        btnDisconnectOffline?.setOnClickListener {
            activity.performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            PairingSessionService.disconnectOfflineLink(activity)
            TransportRouterService.onOfflineEndpointLost(activity, null)
            refreshOfflineAndRoutingUi()
            activity.updateRouteBadge()
            Toast.makeText(activity, "Offline LAN link disconnected", Toast.LENGTH_SHORT).show()
        }

        btnRoutingTargetMode?.setOnClickListener {
            activity.performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            val current = TransportRouterService.getRoutingTargetMode(activity)
            val next = if (current == TransportRouterService.RoutingTargetMode.ALL_CONNECTED_DEVICES) {
                TransportRouterService.RoutingTargetMode.ACTIVE_DEVICE_ONLY
            } else {
                TransportRouterService.RoutingTargetMode.ALL_CONNECTED_DEVICES
            }
            TransportRouterService.setRoutingTargetMode(activity, next)
            refreshOfflineAndRoutingUi()
        }

        var currentLanPeers: List<LanPeer> = LanPeerManager.peersFlow.value
        var currentBlePeers: List<BlePairingManager.BleNearbyPeer> = emptyList()

        data class UnifiedNearbyPeer(
            val id: String,
            val name: String,
            val subtitle: String,
            val badge: String,
            val lanPeer: LanPeer?,
            val blePeer: BlePairingManager.BleNearbyPeer?
        )

        fun updateNearbyList() {
            val items = mutableListOf<UnifiedNearbyPeer>()
            val matchedBleAddresses = mutableSetOf<String>()

            // 1. Add LAN peers (with BLE indicator if co-discovered)
            for (lp in currentLanPeers) {
                val matchingBle = currentBlePeers.firstOrNull { bp ->
                    bp.deviceName.equals(lp.deviceName, ignoreCase = true)
                }
                if (matchingBle != null) {
                    matchedBleAddresses.add(matchingBle.address)
                    items.add(
                        UnifiedNearbyPeer(
                            id = lp.nodeId,
                            name = lp.deviceName,
                            subtitle = "${lp.hostAddress}:${lp.port} · ${lp.platform}",
                            badge = "⚡ LAN + BLE",
                            lanPeer = lp,
                            blePeer = matchingBle
                        )
                    )
                } else {
                    items.add(
                        UnifiedNearbyPeer(
                            id = lp.nodeId,
                            name = lp.deviceName,
                            subtitle = "${lp.hostAddress}:${lp.port} · ${lp.platform}",
                            badge = "⚡ LAN",
                            lanPeer = lp,
                            blePeer = null
                        )
                    )
                }
            }

            // 2. Add remaining BLE peers
            for (bp in currentBlePeers) {
                if (bp.address !in matchedBleAddresses) {
                    items.add(
                        UnifiedNearbyPeer(
                            id = "ble-${bp.address}",
                            name = bp.deviceName,
                            subtitle = "${bp.platform} · RSSI ${bp.rssi} dBm",
                            badge = "ᛒ Nearby (BLE)",
                            lanPeer = null,
                            blePeer = bp
                        )
                    )
                }
            }

            if (items.isEmpty()) {
                nearbySection?.visibility = View.GONE
                nearbyList?.removeAllViews()
                return
            }

            nearbySection?.visibility = View.VISIBLE
            nearbyList?.removeAllViews()

            for (item in items) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 0, 0, 16)
                    }
                    setPadding(16, 12, 16, 12)
                    setBackgroundResource(R.drawable.bg_input)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }

                val icon = TextView(activity).apply {
                    text = if (item.blePeer != null && item.lanPeer == null) "📱" else "💻"
                    textSize = 20f
                    setPadding(0, 0, 16, 0)
                }

                val infoLayout = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val nameLayout = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }

                val nameText = TextView(activity).apply {
                    text = item.name
                    setTextColor(Color.WHITE)
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                }

                val badgeText = TextView(activity).apply {
                    text = item.badge
                    textSize = 10f
                    setTextColor(activity.getColor(R.color.accent))
                    setBackgroundResource(R.drawable.bg_status_lan)
                    setPadding(12, 4, 12, 4)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = 12
                    }
                    layoutParams = lp
                }

                nameLayout.addView(nameText)
                nameLayout.addView(badgeText)

                val subText = TextView(activity).apply {
                    text = item.subtitle
                    setTextColor(activity.getColor(R.color.text_secondary))
                    textSize = 11f
                }

                infoLayout.addView(nameLayout)
                infoLayout.addView(subText)

                val pairBtn = Button(activity).apply {
                    text = activity.getString(R.string.pair_offline)
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    setBackgroundResource(R.drawable.bg_button)
                    setPadding(24, 8, 24, 8)
                    setOnClickListener {
                        activity.performHaptic(it, HapticFeedbackConstants.VIRTUAL_KEY)
                        statusManual.visibility = View.VISIBLE
                        statusManual.text = "Waiting for approval on ${item.name}…"
                        statusManual.setTextColor(activity.getColor(R.color.text_secondary))
                        isEnabled = false

                        if (item.blePeer != null) {
                            BlePairingManager.initiatePairing(
                                context = activity,
                                peer = item.blePeer,
                                onStatus = { statusStr ->
                                    activity.runOnUiThread {
                                        statusManual.text = statusStr
                                    }
                                },
                                onComplete = { ok, msg ->
                                    activity.runOnUiThread {
                                        if (ok) {
                                            isPollingActive = false
                                            statusManual.text = msg ?: "Paired successfully!"
                                            dialog.dismiss()
                                            Toast.makeText(activity, msg ?: "Paired successfully!", Toast.LENGTH_SHORT).show()
                                            activity.onPairingStateChanged()
                                        } else {
                                            isEnabled = true
                                            statusManual.text = msg ?: "Pairing failed"
                                            statusManual.setTextColor(activity.getColor(R.color.danger))
                                        }
                                    }
                                }
                            )
                        } else if (item.lanPeer != null) {
                            val peer = item.lanPeer
                            val devName = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifBlank { "Android Device" }
                            val mk = SecureKeyManager.getMasterKey(activity)
                            val mkB64 = if (mk != null) PairingCrypto.b64(mk) else null
                            val fp = Session.clientFingerprint(activity)
                            val currentToken = Session.token(activity)

                            TeilenApi.pairWithLanPeer(
                                activity,
                                peer.hostAddress,
                                peer.port,
                                currentToken,
                                null,
                                mkB64,
                                devName,
                                fp
                            ) { result ->
                                result.onSuccess { pairResult ->
                                    isPollingActive = false
                                    statusManual.text = "Connected via LAN!"
                                    Session.save(activity, pairResult.token, Session.phone(activity), devName, pairResult.userId)
                                    if (!pairResult.masterKey.isNullOrBlank()) {
                                        val incoming = PairingCrypto.unb64(pairResult.masterKey)
                                        val current = SecureKeyManager.getMasterKey(activity)
                                        if (current != null && !current.contentEquals(incoming)) {
                                            SecureKeyManager.addLegacyKey(activity, current)
                                        }
                                        SecureKeyManager.setMasterKey(activity, incoming)
                                    }

                                    val trusted = TrustedPeer(
                                        nodeId = peer.nodeId,
                                        desktopName = peer.deviceName,
                                        lanToken = pairResult.token,
                                        masterKey = pairResult.masterKey,
                                        userId = pairResult.userId,
                                        lastKnownIp = peer.hostAddress,
                                        port = peer.port
                                    )
                                    TrustedLanPeers.save(activity, trusted)
                                    LanPeerManager.markPeerPaired(peer.nodeId)
                                    TransportRouterService.onLanPeerDiscovered(
                                        activity,
                                        peer,
                                        NetworkBoundClient.getWifiNetwork()
                                    )
                                    PairingSessionService.activateSameLanSession(
                                        activity,
                                        peer.nodeId,
                                        peer.deviceName,
                                        peer.hostAddress,
                                        peer.port
                                    )

                                    activity.connectLanWebSocket(peer)

                                    dialog.dismiss()
                                    Toast.makeText(activity, activity.getString(R.string.toast_paired_success), Toast.LENGTH_SHORT).show()
                                    activity.onPairingStateChanged()
                                }.onFailure { err ->
                                    isEnabled = true
                                    statusManual.text = err.message ?: "LAN Pairing failed"
                                    statusManual.setTextColor(activity.getColor(R.color.danger))
                                }
                            }
                        }
                    }
                }

                card.addView(icon)
                card.addView(infoLayout)
                card.addView(pairBtn)
                nearbyList?.addView(card)
            }
        }

        updateNearbyList()
        LanPeerManager.onPeersUpdated = { list ->
            currentLanPeers = list
            if (dialog.isShowing) {
                updateNearbyList()
            }
        }

        // Simultaneously start BLE Advertising + Scanning and mDNS/LAN discovery via PairingSessionService
        PairingSessionService.onPairModalOpened(
            context = activity,
            onBlePeersUpdated = { list ->
                currentBlePeers = list
                if (dialog.isShowing) {
                    updateNearbyList()
                    refreshOfflineAndRoutingUi()
                }
            },
            onIncomingBleRequest = { req, cb ->
                showIncomingApprovalDialog(activity, req, cb)
            }
        )

        dialog.setOnDismissListener {
            isPollingActive = false
            LanPeerManager.onPeersUpdated = null
            PairingSessionService.onPairModalClosed(activity)
        }

        fun doLoadMyPairingCode() {
            loadMyPairingCode(
                activity = activity,
                pairSpinner = pairSpinner,
                pairCode = pairCode,
                btnCopyCode = btnCopyCode,
                pairStatus = pairStatus,
                dialog = dialog,
                isActive = { isPollingActive && dialog.isShowing }
            )
        }

        btnRefreshCode.setOnClickListener {
            activity.performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            doLoadMyPairingCode()
        }

        btnSubmitCode.setOnClickListener {
            activity.performHaptic(it, HapticFeedbackConstants.VIRTUAL_KEY)
            val code = PairActivity.cleanCode(getEnteredOtpCode())
            if (code == null) {
                statusManual.visibility = View.VISIBLE
                statusManual.text = activity.getString(R.string.pair_no_code)
                statusManual.setTextColor(activity.getColor(R.color.danger))
                return@setOnClickListener
            }
            statusManual.visibility = View.VISIBLE
            statusManual.text = "Connecting…"
            statusManual.setTextColor(activity.getColor(R.color.text_secondary))

            val devName = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifBlank { "Android Device" }
            val mk = SecureKeyManager.getMasterKey(activity)
            val mkB64 = if (mk != null) PairingCrypto.b64(mk) else null
            val fp = Session.clientFingerprint(activity)

            val primaryUrl = Server.get(activity)
            val cloudUrl = Server.getCloudUrl(activity)

            fun applyPairSuccess(pairResult: TeilenApi.DevicePairResult, matchedUrl: String) {
                isPollingActive = false
                statusManual.text = "Connected!"
                Session.save(activity, pairResult.token, Session.phone(activity), devName, pairResult.userId)
                if (!pairResult.masterKey.isNullOrBlank()) {
                    val incoming = PairingCrypto.unb64(pairResult.masterKey)
                    val current = SecureKeyManager.getMasterKey(activity)
                    if (current != null && !current.contentEquals(incoming)) {
                        SecureKeyManager.addLegacyKey(activity, current)
                    }
                    SecureKeyManager.setMasterKey(activity, incoming)
                }
                if (!Server.isPrivateLan(matchedUrl)) {
                    Server.set(activity, matchedUrl)
                    activity.runOnUiThread {
                        activity.server.setText(matchedUrl)
                    }
                }
                dialog.dismiss()
                Toast.makeText(activity, activity.getString(R.string.toast_paired_success), Toast.LENGTH_SHORT).show()
                activity.onPairingStateChanged()
            }

            fun executePair(targetUrl: String, onFail: (Throwable) -> Unit) {
                activity.ensureAuthenticated(onSuccess = { effectiveToken ->
                    TeilenApi.pairWithCode(targetUrl, effectiveToken, code, mkB64, devName, fp) { result ->
                        result.onSuccess { pairResult ->
                            applyPairSuccess(pairResult, targetUrl)
                        }.onFailure { err ->
                            val msg = err.message.orEmpty()
                            if (msg.contains("401") || msg.contains("not paired", ignoreCase = true)) {
                                Session.reprovision(activity, onSuccess = { freshToken ->
                                    TeilenApi.pairWithCode(targetUrl, freshToken, code, mkB64, devName, fp) { retryResult ->
                                        retryResult.onSuccess { pairResult ->
                                            applyPairSuccess(pairResult, targetUrl)
                                        }.onFailure { retryErr ->
                                            onFail(retryErr)
                                        }
                                    }
                                }, onError = { onFail(err) })
                            } else {
                                onFail(err)
                            }
                        }
                    }
                }, onError = { err ->
                    onFail(Exception(err))
                })
            }

            executePair(primaryUrl) { firstErr ->
                val fallbackUrl = if (Server.normalize(primaryUrl) != Server.normalize(cloudUrl)) {
                    cloudUrl
                } else {
                    val lanPeer = LanPeerManager.getActivePairedPeer(activity)
                        ?: LanPeerManager.peersFlow.value.firstOrNull()
                    if (lanPeer != null && lanPeer.hostAddress.isNotBlank() && lanPeer.port > 0) {
                        "http://${lanPeer.hostAddress}:${lanPeer.port}"
                    } else null
                }

                if (fallbackUrl != null && Server.normalize(fallbackUrl) != Server.normalize(primaryUrl)) {
                    executePair(fallbackUrl) { secondErr ->
                        statusManual.text = "Pairing failed: ${secondErr.message ?: firstErr.message}"
                        statusManual.setTextColor(activity.getColor(R.color.danger))
                    }
                } else {
                    statusManual.text = "Pairing failed: ${firstErr.message}"
                    statusManual.setTextColor(activity.getColor(R.color.danger))
                }
            }
        }

        // Bottom Section: Connected Devices
        val devicesTitle = dialogView.findViewById<TextView>(R.id.dialog_devices_title)
        val btnDisconnectOthers = dialogView.findViewById<Button>(R.id.dialog_btn_disconnect_others)
        val devicesContainer = dialogView.findViewById<LinearLayout>(R.id.dialog_devices_container)

        fun loadDevicesList() {
            val token = Session.token(activity) ?: return
            val cloudUrl = Server.getCloudUrl(activity)
            TeilenApi.getDevices(cloudUrl, token) { devs ->
                val list = devs ?: emptyList()
                devicesTitle?.text = activity.getString(R.string.connected_devices_title, list.size)
                btnDisconnectOthers?.visibility = if (list.size > 1) View.VISIBLE else View.GONE
                devicesContainer?.removeAllViews()

                for (dev in list) {
                    val row = LayoutInflater.from(activity).inflate(R.layout.item_device_row, devicesContainer, false)
                    val nameText = row.findViewById<TextView>(R.id.device_item_name)
                    val currentBadge = row.findViewById<TextView>(R.id.device_item_current_badge)
                    val typeText = row.findViewById<TextView>(R.id.device_item_type)
                    val btnDisconnect = row.findViewById<Button>(R.id.btn_device_disconnect)

                    nameText.text = dev.name
                    typeText.text = dev.deviceType
                    if (dev.current) {
                        currentBadge.visibility = View.VISIBLE
                        btnDisconnect.visibility = View.GONE
                    } else {
                        currentBadge.visibility = View.GONE
                        btnDisconnect.visibility = View.VISIBLE
                        btnDisconnect.setOnClickListener {
                            activity.performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
                            btnDisconnect.isEnabled = false
                            TeilenApi.revokeDevice(cloudUrl, token, dev.id) { ok, msg ->
                                if (ok) {
                                    Toast.makeText(activity, "Device disconnected", Toast.LENGTH_SHORT).show()
                                    loadDevicesList()
                                } else {
                                    btnDisconnect.isEnabled = true
                                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                    devicesContainer?.addView(row)
                }
            }
        }

        btnDisconnectOthers?.setOnClickListener {
            val token = Session.token(activity) ?: return@setOnClickListener
            val cloudUrl = Server.getCloudUrl(activity)
            activity.performHaptic(it, HapticFeedbackConstants.VIRTUAL_KEY)
            AlertDialog.Builder(activity)
                .setTitle("Disconnect Other Devices")
                .setMessage("Are you sure you want to disconnect all other devices?")
                .setPositiveButton("Disconnect") { _, _ ->
                    TeilenApi.revokeOtherDevices(cloudUrl, token) { ok, msg ->
                        if (ok) {
                            Toast.makeText(activity, "All other devices disconnected", Toast.LENGTH_SHORT).show()
                            loadDevicesList()
                        } else {
                            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .create().apply { setCanceledOnTouchOutside(true) }
                .show()
        }

        loadDevicesList()
        doLoadMyPairingCode()
        dialog.show()
    }

    private fun loadMyPairingCode(
        activity: MainActivity,
        pairSpinner: View,
        pairCode: TextView,
        btnCopyCode: View,
        pairStatus: TextView,
        dialog: AlertDialog,
        isActive: () -> Boolean
    ) {
        val targetUrl = Server.getCloudUrl(activity)
        val devName = listOfNotNull(Build.MANUFACTURER, Build.MODEL)
            .joinToString(" ")
            .ifBlank { "Android Device" }

        pairSpinner.visibility = View.VISIBLE
        pairCode.text = "····-····"

        val mk = SecureKeyManager.getMasterKey(activity)
        val mkB64 = if (mk != null) PairingCrypto.b64(mk) else null
        val fp = Session.clientFingerprint(activity)

        fun generateOn(url: String, fallbackToLan: Boolean = true) {
            activity.ensureAuthenticated(onSuccess = { token ->
                TeilenApi.generateDeviceCode(
                    baseUrl = url,
                    token = token,
                    deviceName = devName,
                    clientFingerprint = fp,
                    masterKeyPackage = mkB64
                ) { result ->
                    if (!isActive()) return@generateDeviceCode
                    result.onSuccess { offer ->
                        pairSpinner.visibility = View.GONE
                        val code = offer.userCode
                        currentActivePairingCode = code
                        pairCode.text = code
                        pairStatus.text = if (Server.isPrivateLan(url)) {
                            "Enter this 8-character code on your phone or computer (LAN)"
                        } else {
                            "Enter this 8-character code on your phone or computer"
                        }

                        btnCopyCode.setOnClickListener {
                            val cm = activity.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("Teilen Pairing Code", code))
                            activity.performHaptic(it, HapticFeedbackConstants.KEYBOARD_TAP)
                            Toast.makeText(activity, R.string.code_copied, Toast.LENGTH_SHORT).show()
                        }

                        val devCode = offer.deviceCode
                        if (!devCode.isNullOrBlank()) {
                            TeilenApi.pollForSettlement(url, devCode, 2500L) { settleResult ->
                                if (!isActive()) return@pollForSettlement
                                if (settleResult.settled) {
                                    val finalToken = settleResult.token ?: token
                                    val finalUserId = settleResult.userId
                                    val finalMasterKey = settleResult.masterKey
                                    Session.save(activity, finalToken, Session.phone(activity), devName, finalUserId)
                                    if (!finalMasterKey.isNullOrBlank()) {
                                        val incoming = PairingCrypto.unb64(finalMasterKey)
                                        val current = SecureKeyManager.getMasterKey(activity)
                                        if (current != null && !current.contentEquals(incoming)) {
                                            SecureKeyManager.addLegacyKey(activity, current)
                                        }
                                        SecureKeyManager.setMasterKey(activity, incoming)
                                    }
                                    dialog.dismiss()
                                    Toast.makeText(activity, "Device paired successfully!", Toast.LENGTH_SHORT).show()
                                    activity.onPairingStateChanged()
                                }
                            }
                        }
                    }.onFailure { err ->
                        val msg = err.message.orEmpty()
                        if (msg.contains("401") || msg.contains("not paired", ignoreCase = true)) {
                            Session.reprovision(activity, onSuccess = {
                                generateOn(url, fallbackToLan)
                            }, onError = { repErr ->
                                pairSpinner.visibility = View.GONE
                                pairStatus.text = "Failed to generate code: $repErr"
                            })
                            return@onFailure
                        }

                        val lanUrl = Server.get(activity)
                        if (fallbackToLan && Server.isPrivateLan(lanUrl) && Server.normalize(lanUrl) != Server.normalize(url)) {
                            generateOn(lanUrl, fallbackToLan = false)
                        } else {
                            pairSpinner.visibility = View.GONE
                            pairStatus.text = "Failed to generate code: ${err.message}"
                        }
                    }
                }
            }, onError = { err ->
                if (isActive()) {
                    pairSpinner.visibility = View.GONE
                    pairStatus.text = err
                }
            })
        }

        generateOn(targetUrl)
    }

    private fun showIncomingApprovalDialog(
        activity: MainActivity,
        req: BlePairingManager.IncomingBlePairRequest,
        callback: (Boolean, JSONObject?) -> Unit
    ) {
        val fpPreview = if (req.clientFingerprint.length > 8) req.clientFingerprint.substring(0, 8) else req.clientFingerprint
        val devName = req.deviceName
        val plat = req.platform
        val baseMsg = "$devName ($plat) wants to pair with your device.\n\nFingerprint: $fpPreview"

        var timer: CountDownTimer? = null
        val builder = AlertDialog.Builder(activity)
            .setTitle("Incoming Pairing Request")
            .setMessage("$baseMsg\n\nAuto-rejecting in 45s")
            .setPositiveButton("Accept") { _, _ ->
                timer?.cancel()
                prepareAcceptancePayload(activity) { payload ->
                    PairingSessionService.negotiateAcceptanceResponse(activity, req, payload) { negotiated ->
                        callback(true, negotiated)
                    }
                }
            }
            .setNegativeButton("Reject") { _, _ ->
                timer?.cancel()
                callback(false, null)
            }
            .setOnCancelListener {
                timer?.cancel()
                callback(false, null)
            }

        val alertDialog = builder.create()
        alertDialog.setCanceledOnTouchOutside(false)

        timer = object : CountDownTimer(45_000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                if (alertDialog.isShowing) {
                    val sec = (millisUntilFinished / 1000).toInt()
                    alertDialog.setMessage("$baseMsg\n\nAuto-rejecting in ${sec}s")
                }
            }

            override fun onFinish() {
                if (alertDialog.isShowing) {
                    alertDialog.dismiss()
                    callback(false, null)
                }
            }
        }.start()

        alertDialog.show()
    }

    private fun prepareAcceptancePayload(activity: MainActivity, onReady: (JSONObject) -> Unit) {
        val out = JSONObject()
        val token = Session.token(activity)
        if (!token.isNullOrBlank()) {
            out.put("token", token)
        }
        val userId = Session.userId(activity)
        if (!userId.isNullOrBlank()) {
            out.put("userId", userId)
        }
        val mk = SecureKeyManager.getMasterKey(activity)
        if (mk != null) {
            out.put("masterKey", PairingCrypto.b64(mk))
        }

        val activeCode = currentActivePairingCode
        if (!activeCode.isNullOrBlank()) {
            out.put("pairingCode", activeCode)
            onReady(out)
        } else {
            val cloudUrl = Server.getCloudUrl(activity)
            val devName = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifBlank { "Android Device" }
            val fp = Session.clientFingerprint(activity)
            val mkB64 = if (mk != null) PairingCrypto.b64(mk) else null

            activity.ensureAuthenticated(onSuccess = { effectiveToken ->
                TeilenApi.generateDeviceCode(
                    baseUrl = cloudUrl,
                    token = effectiveToken,
                    deviceName = devName,
                    clientFingerprint = fp,
                    masterKeyPackage = mkB64
                ) { res ->
                    res.onSuccess { offer ->
                        out.put("pairingCode", offer.userCode)
                    }
                    onReady(out)
                }
            }, onError = {
                onReady(out)
            })
        }
    }
}
