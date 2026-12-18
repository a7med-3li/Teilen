package com.teilen.app.ui.share

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.teilen.app.R
import com.teilen.app.core.Server
import com.teilen.app.core.Session
import com.teilen.app.network.TeilenApi

/**
 * "Copy to Teilen" in the text-selection toolbar that Android shows inside every app
 * (WhatsApp, Chrome, Notes, whatever you are reading in).
 *
 * PROCESS_TEXT normally means "replace the selection with something", so the very same
 * text is handed straight back: the source app is left untouched and the user only sees
 * a toast. That makes it a copy, not a transformation.
 */
class ProcessTextActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
        if (selected.isBlank()) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        setResult(RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, selected))

        val pairedPeer = com.teilen.app.lan.LanPeerManager.getActivePairedPeer(this)
        val wifi = com.teilen.app.network.NetworkBoundClient.getWifiNetwork()
        val cloudUrl = Server.getCloudUrl(this)

        if (pairedPeer != null && wifi != null) {
            val lanUrl = "http://${pairedPeer.hostAddress}:${pairedPeer.port}"
            val trusted = com.teilen.app.data.storage.TrustedLanPeers.get(this, pairedPeer.nodeId)
            val lanToken = trusted?.lanToken ?: Session.token(this)
            TeilenApi.send(lanUrl, lanToken, selected, DEFAULT_TTL_SECONDS) { ok, message ->
                if (ok) {
                    Toast.makeText(applicationContext, R.string.copied_toast, Toast.LENGTH_SHORT).show()
                } else {
                    com.teilen.app.lan.LanPeerManager.markPeerUnreachable(pairedPeer.hostAddress)
                    TeilenApi.send(cloudUrl, Session.token(applicationContext), selected, DEFAULT_TTL_SECONDS) { cOk, cMsg ->
                        if (cOk) {
                            Toast.makeText(applicationContext, R.string.copied_toast, Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(applicationContext, cMsg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        } else {
            TeilenApi.send(cloudUrl, Session.token(this), selected, DEFAULT_TTL_SECONDS) { ok, message ->
                if (ok) {
                    Toast.makeText(applicationContext, R.string.copied_toast, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
                }
            }
        }
        finish()
    }

    private companion object {
        const val DEFAULT_TTL_SECONDS = 3600L
    }
}
