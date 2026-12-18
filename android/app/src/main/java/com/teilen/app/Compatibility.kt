package com.teilen.app

import android.content.Context
import android.util.AttributeSet

// Core Typealiases
typealias Server = com.teilen.app.core.Server
typealias Session = com.teilen.app.core.Session
typealias AppContextHolder = com.teilen.app.core.AppContextHolder

// Crypto Typealiases
typealias CipherStreamEngine = com.teilen.app.crypto.CipherStreamEngine
typealias SecureKeyManager = com.teilen.app.crypto.SecureKeyManager
typealias PairingCrypto = com.teilen.app.crypto.PairingCrypto

// Data Model Typealiases
typealias FeedItem = com.teilen.app.data.model.FeedItem
typealias BlobPreview = com.teilen.app.data.model.BlobPreview
typealias LanPeer = com.teilen.app.data.model.LanPeer
typealias TrustedPeer = com.teilen.app.data.model.TrustedPeer
typealias EphemeralVaultItem = com.teilen.app.data.model.EphemeralVaultItem
typealias PendingOutboxItem = com.teilen.app.data.model.PendingOutboxItem
typealias PendingTransferHolder = com.teilen.app.data.model.PendingTransferHolder

// Storage Typealiases
typealias OfflineOutbox = com.teilen.app.data.storage.OfflineOutbox
typealias LocalEphemeralReaper = com.teilen.app.data.storage.LocalEphemeralReaper
typealias TrustedLanPeers = com.teilen.app.data.storage.TrustedLanPeers

// Network Typealiases
typealias NetworkBoundClient = com.teilen.app.network.NetworkBoundClient
typealias TeilenApi = com.teilen.app.network.TeilenApi

// LAN Typealiases
typealias LanPeerManager = com.teilen.app.lan.LanPeerManager
typealias LanTransferEngine = com.teilen.app.lan.LanTransferEngine

// Service Typealiases
typealias TransferService = com.teilen.app.service.TransferService
typealias ClipboardWatchService = com.teilen.app.service.ClipboardWatchService
typealias EphemeralCleanupWorker = com.teilen.app.service.EphemeralCleanupWorker

// UI Typealiases
typealias MainActivity = com.teilen.app.ui.main.MainActivity
typealias FeedActivity = com.teilen.app.ui.feed.FeedActivity
typealias PairActivity = com.teilen.app.ui.pair.PairActivity
typealias ShareReceiverActivity = com.teilen.app.ui.share.ShareReceiverActivity
typealias ShareActivity = com.teilen.app.ui.share.ShareActivity
typealias ProcessTextActivity = com.teilen.app.ui.share.ProcessTextActivity
typealias SendClipboardActivity = com.teilen.app.ui.share.SendClipboardActivity
typealias ClipboardCaptureActivity = com.teilen.app.ui.share.ClipboardCaptureActivity
typealias ImageViewActivity = com.teilen.app.ui.share.ImageViewActivity
typealias AccountCard = com.teilen.app.ui.components.AccountCard
typealias AppUpdateHelper = com.teilen.app.ui.util.AppUpdateHelper
typealias TeilenNotifications = com.teilen.app.ui.util.TeilenNotifications

/**
 * Backward-compatible custom view wrapper so XML layouts referencing
 * `com.teilen.app.CountdownRingView` continue to inflate flawlessly.
 */
open class CountdownRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : com.teilen.app.ui.components.CountdownRingView(context, attrs, defStyleAttr)
