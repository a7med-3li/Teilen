package com.teilen.app.ui.main

import android.Manifest
import com.teilen.app.BuildConfig
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.FileProvider
import com.teilen.app.ble.BlePairingManager
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.teilen.app.R
import com.teilen.app.core.AppContextHolder
import com.teilen.app.core.Server
import com.teilen.app.core.Session
import com.teilen.app.crypto.CipherStreamEngine
import com.teilen.app.crypto.PairingCrypto
import com.teilen.app.crypto.SecureKeyManager
import com.teilen.app.data.model.BlobPreview
import com.teilen.app.data.model.EphemeralVaultItem
import com.teilen.app.data.model.FeedItem
import com.teilen.app.data.model.LanPeer
import com.teilen.app.data.model.PendingOutboxItem
import com.teilen.app.data.model.PendingTransferHolder
import com.teilen.app.data.model.TrustedPeer
import com.teilen.app.data.storage.LocalEphemeralReaper
import com.teilen.app.data.storage.OfflineOutbox
import com.teilen.app.data.storage.TrustedLanPeers
import com.teilen.app.lan.LanPeerManager
import com.teilen.app.lan.LanTransferEngine
import com.teilen.app.network.NetworkBoundClient
import com.teilen.app.network.TeilenApi
import com.teilen.app.service.ClipboardWatchService
import com.teilen.app.service.PairingSessionService
import com.teilen.app.service.TransferService
import com.teilen.app.service.TransportRouterService
import com.teilen.app.ui.components.AccountCard
import com.teilen.app.ui.components.CountdownRingView
import com.teilen.app.ui.dialogs.SessionSelectorDialog
import com.teilen.app.ui.dialogs.UniversalPairDialog
import com.teilen.app.ui.feed.FeedActivity
import com.teilen.app.ui.feed.InlineFeedAdapter
import com.teilen.app.ui.pair.PairActivity
import com.teilen.app.ui.share.ClipboardCaptureActivity
import com.teilen.app.ui.share.ImageViewActivity
import com.teilen.app.ui.util.AppUpdateHelper
import com.teilen.app.ui.util.TeilenNotifications
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.HttpURLConnection
import java.net.URL

/**
 * Modern 3-tab interface: Send, Feed, and Account.
 * Features an integrated multimodal composer (Text, Files, Photos, Audio),
 * tactile haptics, tabular counters, pre-flight size checks, live route badges,
 * 1-tap blob downloads to public MediaStore.Downloads, in-app ZXing QR scanner,
 * Android 10+ clipboard watcher support, and a sleek 1,400 ms brand launch screen.
 */
class MainActivity : Activity() {

    enum class Tab { SEND, FEED, ACCOUNT }
    enum class SendMode { TEXT, FILES, PHOTOS, AUDIO }

    // TTL values in seconds
    private val ttls = listOf(600L, 1800L, 3600L, 14400L, 86400L)
    private var selectedTtlSeconds = 3600L

    private val main = Handler(Looper.getMainLooper())
    private var currentTab = Tab.SEND
    private var currentSendMode = SendMode.TEXT

    // Selected files for upload
    private val selectedFiles = ArrayList<Uri>()

    // WebSocket Real-Time Sync (Part 3)
    private val okHttpClient = OkHttpClient.Builder().build()
    private var feedWebSocket: WebSocket? = null
    private var lastWsToken: String? = null
    private var lastWsSessionId: String? = null
    private val wsReconnectHandler = Handler(Looper.getMainLooper())

    // Dual-WebSocket: Local LAN WebSocket for offline Wi-Fi sync
    private var lanWebSocket: WebSocket? = null
    private var activeLanPeer: LanPeer? = null
    private var lastLanWsToken: String? = null
    private val lanWsReconnectHandler = Handler(Looper.getMainLooper())

    // Splash overlay
    private lateinit var splashOverlay: View
    private lateinit var splashLogo: ImageView
    private lateinit var splashTitle: TextView
    private lateinit var splashStatus: TextView

    // Header & Route Badges
    private lateinit var headerRouteBadge: TextView

    // Tab 1: Unified Send Composer (4 Modes: Text, Files, Photos, Audio)
    private lateinit var modePillText: TextView
    private lateinit var modePillFiles: TextView
    private lateinit var modePillPhotos: TextView
    private lateinit var modePillAudio: TextView

    private lateinit var composerTextLayout: View
    private lateinit var content: EditText
    private lateinit var btnPasteSend: TextView

    private lateinit var composerFileLayout: View
    private lateinit var filePickerPrompt: View
    private lateinit var pickFile: Button

    private lateinit var fileSelectedCard: View
    private lateinit var filePreviewIcon: ImageView
    private lateinit var filePreviewName: TextView
    private lateinit var filePreviewSize: TextView
    private lateinit var btnChangeFile: Button
    private lateinit var btnRemoveFile: Button

    private lateinit var fileErrorBox: LinearLayout
    private lateinit var fileErrorText: TextView
    private lateinit var fileProgress: ProgressBar
    private lateinit var fileStatus: TextView

    private lateinit var ttlPill10m: TextView
    private lateinit var ttlPill30m: TextView
    private lateinit var ttlPill1h: TextView
    private lateinit var ttlPill4h: TextView
    private lateinit var ttlPill24h: TextView
    private lateinit var ttlPillCustom: TextView
    private lateinit var spinner: Spinner
    private lateinit var send: Button
    private lateinit var status: TextView

    // Multi-Session Spaces
    private val currentSessions = ArrayList<TeilenApi.SessionInfo>()

    private val headlessShareReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == TransferService.ACTION_ITEM_SHARED_HEADLESS) {
                val ok = intent.getBooleanExtra("ok", true)
                if (ok) {
                    main.post { refreshFeed(silent = true) }
                }
            }
        }
    }

    // Tab 2: Feed
    private lateinit var feedList: ListView
    private lateinit var feedEmpty: View
    private lateinit var feedSpinner: ProgressBar
    private lateinit var feedCount: TextView
    private lateinit var feedRefresh: TextView
    private lateinit var feedAdapter: InlineFeedAdapter
    private var feedLoading = false

    private lateinit var ttlSelector: TtlSelector
    private val onboardingWizard by lazy { OnboardingWizard(this) }

    // Tab 3: Account
    private lateinit var account: AccountCard
    private lateinit var switchClipboard: Switch
    internal lateinit var server: EditText
    private lateinit var saveServer: Button
    private lateinit var btnPrivacyPolicy: Button
    private lateinit var btnAccountDelete: Button
    private lateinit var accountVersionInfo: TextView
    private lateinit var btnCheckUpdates: Button

    // In-App Updates & Versioning
    private lateinit var appUpdateHelper: AppUpdateHelper
    private lateinit var updateBanner: View
    private lateinit var btnRestartUpdate: Button
    private lateinit var cardUpdateRequired: View
    private lateinit var btnUpdateNow: Button

    // Containers & Gating Banners
    private lateinit var pageSend: View
    private lateinit var pageFeed: View
    private lateinit var pageAccount: View

    private lateinit var cardText: View
    private lateinit var cardFeed: View
    private lateinit var cardClipboard: View

    // Bottom Navigation Bar
    private lateinit var navTabSend: LinearLayout
    private lateinit var navTabFeed: LinearLayout
    private lateinit var navTabAccount: LinearLayout

    private lateinit var navIconSend: ImageView
    private lateinit var navIconFeed: ImageView
    private lateinit var navIconAccount: ImageView

    private lateinit var navLabelSend: TextView
    private lateinit var navLabelFeed: TextView
    private lateinit var navLabelAccount: TextView

    // Connectivity monitoring
    private var connectivityManager: ConnectivityManager? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            main.post {
                updateRouteBadge()
                ensureAuthenticated(onSuccess = {
                    fetchDevicesAndUpdateBanners()
                })
            }
        }
        override fun onLost(network: Network) {
            main.post { updateRouteBadge() }
        }
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            main.post { updateRouteBadge() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        setupWindowInsets()
        bindViews()
        setupTtlPills()
        setupNavigation()
        setupSendTab()
        setupFeedTab()
        setupAccountTab()
        setupUpdateComponents()
        setupUniversalPairing()

        connectivityManager = getSystemService(ConnectivityManager::class.java)

        AppContextHolder.set(this)
        NetworkBoundClient.init(this)
        TransportRouterService.init(this)
        LocalEphemeralReaper.sweepExpired(this)
        OfflineOutbox.flushIfPossible(this)

        LanPeerManager.onPairedPeerDiscovered = { peer ->
            TransportRouterService.onLanPeerDiscovered(this, peer, NetworkBoundClient.getWifiNetwork())
            main.post {
                if (!isDestroyed && !isFinishing) {
                    connectLanWebSocket(peer)
                    updateRouteBadge()
                }
            }
        }
        LanPeerManager.startDiscovery(this)

        account = AccountCard(
            this,
            onScanQr = {},
            onReplayGuide = { showOnboardingWizard(isReplay = true) },
            onDevicesCountChanged = { count -> updateCompanionBanners(count) }
        ) { applyGating() }
        account.render()

        ensureAuthenticated(onSuccess = {
            fetchDevicesAndUpdateBanners()
            refreshFeed(silent = true)
        })

        handleIncomingIntent(intent)
        checkDeepLink(intent)

        val headlessFilter = IntentFilter(TransferService.ACTION_ITEM_SHARED_HEADLESS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(headlessShareReceiver, headlessFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(headlessShareReceiver, headlessFilter)
        }

        if (savedInstanceState == null) {
            startLaunchAnimation()
        } else {
            splashOverlay.visibility = View.GONE
        }
    }

    private fun startLaunchAnimation() {
        splashOverlay.visibility = View.VISIBLE
        splashLogo.alpha = 0f
        splashLogo.scaleX = 0.85f
        splashLogo.scaleY = 0.85f
        splashTitle.alpha = 0f
        splashStatus.alpha = 0f
        splashStatus.text = getString(R.string.launch_status_vault)

        // Phase 1 (0-500ms): Entrance scale and fade-in
        splashLogo.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(450).start()
        splashTitle.animate().alpha(1f).setDuration(450).start()
        splashStatus.animate().alpha(1f).setDuration(450).start()

        // Phase 3 (650ms): Micro-status transition to Feed Sync
        main.postDelayed({
            splashStatus.animate().alpha(0f).setDuration(120).withEndAction {
                splashStatus.text = getString(R.string.launch_status_feed)
                splashStatus.animate().alpha(1f).setDuration(120).start()
            }.start()
        }, 650)

        // Phase 4 (1200ms - 1400ms): Cross-fade to main dashboard
        main.postDelayed({
            splashOverlay.animate().alpha(0f).setDuration(200).withEndAction {
                splashOverlay.visibility = View.GONE
                checkFirstLaunchOnboarding()
            }.start()
        }, 1200)
    }

    private fun setupWindowInsets() {
        val rootView = findViewById<View>(R.id.main_root)
        val topBarView = findViewById<View>(R.id.header_bar)
        val contentContainer = findViewById<View>(R.id.page_container)
        val bottomTabContainer = findViewById<View>(R.id.nav_bar)

        val initialTopBarTop = topBarView.paddingTop
        val initialTopBarBottom = topBarView.paddingBottom
        val initialTopBarLeft = topBarView.paddingLeft
        val initialTopBarRight = topBarView.paddingRight

        val initialBottomTabTop = bottomTabContainer.paddingTop
        val initialBottomTabBottom = bottomTabContainer.paddingBottom
        val initialBottomTabLeft = bottomTabContainer.paddingLeft
        val initialBottomTabRight = bottomTabContainer.paddingRight

        val initialContentBottom = contentContainer.paddingBottom
        val initialContentLeft = contentContainer.paddingLeft
        val initialContentRight = contentContainer.paddingRight
        val initialContentTop = contentContainer.paddingTop

        ViewCompat.setOnApplyWindowInsetsListener(rootView) { _, windowInsets ->
            val systemBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())

            // 1. Pad top header by status bar
            topBarView.updatePadding(
                top = initialTopBarTop + systemBars.top,
                left = initialTopBarLeft + systemBars.left,
                right = initialTopBarRight + systemBars.right,
                bottom = initialTopBarBottom
            )

            // 2. Dynamically pad bottom tabs so 3-button nav never covers them
            bottomTabContainer.updatePadding(
                bottom = initialBottomTabBottom + systemBars.bottom,
                left = initialBottomTabLeft + systemBars.left,
                right = initialBottomTabRight + systemBars.right,
                top = initialBottomTabTop
            )

            // 3. Scrollable content adjustments for IME keyboard
            val imeOffset = maxOf(0, imeInsets.bottom - systemBars.bottom)
            contentContainer.updatePadding(
                bottom = initialContentBottom + imeOffset,
                left = initialContentLeft + systemBars.left,
                right = initialContentRight + systemBars.right,
                top = initialContentTop
            )

            windowInsets
        }
    }

    override fun onResume() {
        super.onResume()
        appUpdateHelper.onResumeCheck()
        checkMinimumVersionGate()
        LocalEphemeralReaper.sweepExpired(this)
        LanPeerManager.startDiscovery(this)
        val pairedPeer = LanPeerManager.getActivePairedPeer(this)
        if (pairedPeer != null && lanWebSocket == null) {
            connectLanWebSocket(pairedPeer)
        }
        OfflineOutbox.flushIfPossible(this)
        updateRouteBadge()
        registerNetworkCallback()
        updatePasteButtonPreview()
        if (Session.isPaired(this)) {
            fetchDevicesAndUpdateBanners()
            connectFeedWebSocket()
        }
        if (currentTab == Tab.FEED && Session.isPaired(this)) {
            refreshFeed(silent = true)
        }
        main.post(feedTicker)
    }

    override fun onPause() {
        super.onPause()
        unregisterNetworkCallback()
        main.removeCallbacks(feedTicker)
        disconnectFeedWebSocket()
        disconnectLanWebSocket()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(headlessShareReceiver) }
        appUpdateHelper.stop()
        main.removeCallbacks(feedTicker)
        disconnectFeedWebSocket()
        disconnectLanWebSocket()
        LanPeerManager.stopDiscovery()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            updatePasteButtonPreview()
        }
    }

    private fun updatePasteButtonPreview() {
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        val clip = runCatching { cm.primaryClip }.getOrNull()
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim()
        if (!text.isNullOrBlank()) {
            val preview = text.replace('\n', ' ').replace('\r', ' ').take(16)
            btnPasteSend.text = getString(
                R.string.quick_paste_with_preview,
                preview + (if (text.length > 16) "…" else "")
            )
        } else {
            btnPasteSend.text = getString(R.string.paste_and_send)
        }
    }

    private fun bindViews() {
        splashOverlay = findViewById(R.id.splash_overlay)
        splashLogo = findViewById(R.id.splash_logo)
        splashTitle = findViewById(R.id.splash_title)
        splashStatus = findViewById(R.id.splash_status)

        headerRouteBadge = findViewById(R.id.header_route_badge)

        modePillText = findViewById(R.id.mode_pill_text)
        modePillFiles = findViewById(R.id.mode_pill_files)
        modePillPhotos = findViewById(R.id.mode_pill_photos)
        modePillAudio = findViewById(R.id.mode_pill_audio)

        composerTextLayout = findViewById(R.id.composer_text_layout)
        content = findViewById(R.id.content)
        btnPasteSend = findViewById(R.id.btn_paste_send)

        composerFileLayout = findViewById(R.id.composer_file_layout)
        filePickerPrompt = findViewById(R.id.file_picker_prompt)
        pickFile = findViewById(R.id.pick_file)

        fileSelectedCard = findViewById(R.id.file_selected_card)
        filePreviewIcon = findViewById(R.id.file_preview_icon)
        filePreviewName = findViewById(R.id.file_preview_name)
        filePreviewSize = findViewById(R.id.file_preview_size)
        btnChangeFile = findViewById(R.id.btn_change_file)
        btnRemoveFile = findViewById(R.id.btn_remove_file)

        fileErrorBox = findViewById(R.id.file_error_box)
        fileErrorText = findViewById(R.id.file_error_text)
        fileProgress = findViewById(R.id.file_progress)
        fileStatus = findViewById(R.id.file_status)

        ttlPill10m = findViewById(R.id.ttl_pill_10m)
        ttlPill30m = findViewById(R.id.ttl_pill_30m)
        ttlPill1h = findViewById(R.id.ttl_pill_1h)
        ttlPill4h = findViewById(R.id.ttl_pill_4h)
        ttlPill24h = findViewById(R.id.ttl_pill_24h)
        ttlPillCustom = findViewById(R.id.ttl_pill_custom)
        spinner = findViewById(R.id.ttl)
        send = findViewById(R.id.send)
        status = findViewById(R.id.status)

        feedList = findViewById(R.id.feed_tab_list)
        feedEmpty = findViewById(R.id.feed_tab_empty)
        feedSpinner = findViewById(R.id.feed_tab_spinner)
        feedCount = findViewById(R.id.feed_tab_count)
        feedRefresh = findViewById(R.id.feed_tab_refresh)

        switchClipboard = findViewById(R.id.switch_clipboard)
        server = findViewById(R.id.server)
        saveServer = findViewById(R.id.save_server)
        btnPrivacyPolicy = findViewById(R.id.btn_privacy_policy)
        btnAccountDelete = findViewById(R.id.btn_account_delete)
        accountVersionInfo = findViewById(R.id.account_version_info)
        btnCheckUpdates = findViewById(R.id.btn_check_updates)

        updateBanner = findViewById(R.id.update_banner)
        btnRestartUpdate = findViewById(R.id.btn_restart_update)
        cardUpdateRequired = findViewById(R.id.card_update_required)
        btnUpdateNow = findViewById(R.id.btn_update_now)

        pageSend = findViewById(R.id.page_send)
        pageFeed = findViewById(R.id.page_feed)
        pageAccount = findViewById(R.id.page_account)

        cardText = findViewById(R.id.card_text)
        cardFeed = findViewById(R.id.card_feed)
        cardClipboard = findViewById(R.id.card_clipboard)

        navTabSend = findViewById(R.id.nav_tab_send)
        navTabFeed = findViewById(R.id.nav_tab_feed)
        navTabAccount = findViewById(R.id.nav_tab_account)

        navIconSend = findViewById(R.id.nav_icon_send)
        navIconFeed = findViewById(R.id.nav_icon_feed)
        navIconAccount = findViewById(R.id.nav_icon_account)

        navLabelSend = findViewById(R.id.nav_label_send)
        navLabelFeed = findViewById(R.id.nav_label_feed)
        navLabelAccount = findViewById(R.id.nav_label_account)
    }

    // ------------------------------------------------------------- Navigation

    private fun setupNavigation() {
        navTabSend.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            selectTab(Tab.SEND)
        }
        navTabFeed.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            selectTab(Tab.FEED)
        }
        navTabAccount.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            selectTab(Tab.ACCOUNT)
        }

        findViewById<Button>(R.id.open_feed).setOnClickListener {
            startActivity(Intent(this, FeedActivity::class.java))
        }

        selectTab(Tab.SEND)
    }

    fun selectTab(tab: Tab) {
        currentTab = tab
        pageSend.visibility = if (tab == Tab.SEND) View.VISIBLE else View.GONE
        pageFeed.visibility = if (tab == Tab.FEED) View.VISIBLE else View.GONE
        pageAccount.visibility = if (tab == Tab.ACCOUNT) View.VISIBLE else View.GONE

        updateTabItem(navTabSend, navIconSend, navLabelSend, tab == Tab.SEND)
        updateTabItem(navTabFeed, navIconFeed, navLabelFeed, tab == Tab.FEED)
        updateTabItem(navTabAccount, navIconAccount, navLabelAccount, tab == Tab.ACCOUNT)

        if (tab == Tab.FEED && Session.isPaired(this)) {
            refreshFeed()
        }
    }

    private fun updateTabItem(container: LinearLayout, icon: ImageView, label: TextView, active: Boolean) {
        val color = getColor(if (active) R.color.nav_item_selected else R.color.nav_item_unselected)
        label.setTextColor(color)
        label.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        icon.imageTintList = ColorStateList.valueOf(color)
    }

    // ------------------------------------------------------------- Route Indicator

    fun updateRouteBadge() {
        val offlineState = PairingSessionService.getState()
        val routerOfflinePeer = TransportRouterService.getPrimaryOfflinePeer()
        val lanPeer = activeLanPeer ?: LanPeerManager.getActivePairedPeer(this)
        val wifi = NetworkBoundClient.getWifiNetwork() ?: offlineState.boundNetwork

        if (offlineState.active) {
            val name = offlineState.peerDeviceName ?: routerOfflinePeer?.deviceName ?: lanPeer?.deviceName ?: "Peer"
            headerRouteBadge.visibility = View.VISIBLE
            headerRouteBadge.text = getString(R.string.status_lan_prefix, name)
            headerRouteBadge.setBackgroundResource(R.drawable.bg_status_lan)
            headerRouteBadge.setTextColor(getColor(R.color.lan_active))
            return
        }

        if (routerOfflinePeer?.offlineEndpoint != null || (lanPeer != null && wifi != null)) {
            val name = routerOfflinePeer?.deviceName?.takeIf { it.isNotBlank() }
                ?: lanPeer?.deviceName?.ifBlank { "Desktop" }
                ?: "Desktop"
            headerRouteBadge.visibility = View.VISIBLE
            headerRouteBadge.text = getString(R.string.status_lan_prefix, name)
            headerRouteBadge.setBackgroundResource(R.drawable.bg_status_lan)
            headerRouteBadge.setTextColor(getColor(R.color.lan_active))
            return
        }

        val cm = connectivityManager ?: return
        val network = cm.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }

        if (caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                             caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                             caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))) {
            headerRouteBadge.visibility = View.VISIBLE
            headerRouteBadge.text = getString(R.string.status_encrypted_relay)
            headerRouteBadge.setBackgroundResource(R.drawable.bg_status_relay)
            headerRouteBadge.setTextColor(getColor(R.color.accent))
        } else {
            headerRouteBadge.visibility = View.GONE
        }
    }

    private fun registerNetworkCallback() {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivityManager?.registerNetworkCallback(request, networkCallback)
    }

    private fun unregisterNetworkCallback() {
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (e: Exception) {
            // Ignored if not registered
        }
    }

    // ------------------------------------------------------------- TTL Segmented Selector

    private fun setupTtlPills() {
        ttlSelector = TtlSelector(
            activity = this,
            spinner = spinner,
            ttlPill10m = ttlPill10m,
            ttlPill30m = ttlPill30m,
            ttlPill1h = ttlPill1h,
            ttlPill4h = ttlPill4h,
            ttlPill24h = ttlPill24h,
            ttlPillCustom = ttlPillCustom,
            onTtlChanged = { selectedTtlSeconds = it }
        )
        ttlSelector.setup()
    }

    // ------------------------------------------------------------- Tab 1: Send Composer

    private fun setupSendTab() {
        content.movementMethod = android.text.method.ScrollingMovementMethod.getInstance()
        content.setOnTouchListener { v, event ->
            if (v.id == R.id.content) {
                when (event.action and android.view.MotionEvent.ACTION_MASK) {
                    android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_MOVE -> {
                        v.parent.requestDisallowInterceptTouchEvent(true)
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        v.parent.requestDisallowInterceptTouchEvent(false)
                    }
                }
            }
            false
        }

        modePillText.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            setSendMode(SendMode.TEXT)
        }
        modePillFiles.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            setSendMode(SendMode.FILES)
            launchPicker("*/*")
        }
        modePillPhotos.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            setSendMode(SendMode.PHOTOS)
            launchPicker("image/*")
        }
        modePillAudio.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            setSendMode(SendMode.AUDIO)
            launchPicker("audio/*")
        }

        btnPasteSend.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.KEYBOARD_TAP)
            setSendMode(SendMode.TEXT)
            val cm = getSystemService(ClipboardManager::class.java)
            val clip = cm?.primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
            if (!text.isNullOrBlank()) {
                content.setText(text)
                content.setSelection(text.length)
                content.requestFocus()
                Toast.makeText(this, "Pasted from clipboard", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        pickFile.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.VIRTUAL_KEY)
            launchCurrentPicker()
        }

        btnChangeFile.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.VIRTUAL_KEY)
            launchCurrentPicker()
        }

        btnRemoveFile.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            clearSelectedFiles()
        }

        send.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.VIRTUAL_KEY)
            if (currentSendMode == SendMode.TEXT) {
                submitText()
            } else {
                submitFiles()
            }
        }

        setSendMode(SendMode.TEXT)
    }

    private fun launchCurrentPicker() {
        when (currentSendMode) {
            SendMode.PHOTOS -> launchPicker("image/*")
            SendMode.AUDIO -> launchPicker("audio/*")
            else -> launchPicker("*/*")
        }
    }

    private fun setSendMode(mode: SendMode) {
        currentSendMode = mode
        val modes = listOf(
            modePillText to SendMode.TEXT,
            modePillFiles to SendMode.FILES,
            modePillPhotos to SendMode.PHOTOS,
            modePillAudio to SendMode.AUDIO
        )
        for ((pill, m) in modes) {
            val selected = m == mode
            pill.setBackgroundResource(
                if (selected) R.drawable.bg_segmented_selected else android.R.color.transparent
            )
            pill.setTextColor(
                getColor(if (selected) R.color.accent else R.color.pill_unselected_text)
            )
            pill.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }

        if (mode == SendMode.TEXT) {
            composerTextLayout.visibility = View.VISIBLE
            composerFileLayout.visibility = View.GONE
        } else {
            composerTextLayout.visibility = View.GONE
            composerFileLayout.visibility = View.VISIBLE
        }
    }

    private fun launchPicker(mimeType: String) {
        val open = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(open, REQ_OPEN_DOCUMENT)
    }

    @Deprecated("platform activities only; there is no AndroidX result API here")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == AppUpdateHelper.REQ_APP_UPDATE) {
            if (resultCode != RESULT_OK) {
                Log.w("MainActivity", "Update flow failed or canceled by user: $resultCode")
            }
            return
        }
        if (requestCode != REQ_OPEN_DOCUMENT || resultCode != RESULT_OK || data == null) {
            return
        }
        val picked = pickedUris(data)
        if (picked.isEmpty()) return
        populateSelectedFiles(picked)
    }

    private fun populateSelectedFiles(picked: List<Uri>) {
        if (picked.isEmpty()) return

        // Tiered Size Policy: files <= 30 MB dual-path; files > 30 MB Direct LAN Only
        val oversized = picked.mapNotNull { uri ->
            val size = TeilenApi.declaredSize(this, uri)
            val name = TeilenApi.displayName(this, uri)
            if (size != null && size > TeilenApi.MAX_UPLOAD_BYTES) {
                name to size
            } else null
        }

        if (oversized.isNotEmpty()) {
            val (name, size) = oversized.first()
            fileErrorBox.visibility = View.VISIBLE
            fileErrorText.text = "⚡ Direct LAN Only · $name (${TeilenApi.humanSize(size)}) will stream peer-to-peer without server storage."
            fileErrorText.setTextColor(getColor(R.color.lan_active))
        } else {
            fileErrorBox.visibility = View.GONE
        }

        picked.forEach { uri ->
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        selectedFiles.clear()
        selectedFiles.addAll(picked)

        // Show file selected card
        filePickerPrompt.visibility = View.GONE
        fileSelectedCard.visibility = View.VISIBLE

        val firstUri = picked.first()
        val firstName = TeilenApi.displayName(this, firstUri)
        val totalSize = picked.sumOf { TeilenApi.declaredSize(this, it) ?: 0L }
        filePreviewName.text = if (picked.size > 1) {
            getString(R.string.share_files_sent, picked.size) + " · $firstName"
        } else {
            firstName
        }
        filePreviewSize.text = if (totalSize > 0) TeilenApi.humanSize(totalSize) else "Ready"
        fileStatus.visibility = View.GONE
        fileProgress.visibility = View.GONE

        // Theme-matched vector icon based on current send mode and MIME type
        val mime = firstUri.let { contentResolver.getType(it) } ?: ""
        when {
            currentSendMode == SendMode.PHOTOS || mime.startsWith("image/") -> {
                filePreviewIcon.setImageResource(R.drawable.ic_image)
            }
            currentSendMode == SendMode.AUDIO || mime.startsWith("audio/") -> {
                filePreviewIcon.setImageResource(R.drawable.ic_audio)
            }
            else -> {
                filePreviewIcon.setImageResource(R.drawable.ic_file)
            }
        }
        filePreviewIcon.imageTintList = ColorStateList.valueOf(getColor(R.color.accent))
    }

    private fun clearSelectedFiles() {
        selectedFiles.clear()
        fileSelectedCard.visibility = View.GONE
        filePickerPrompt.visibility = View.VISIBLE
        fileErrorBox.visibility = View.GONE
        fileProgress.visibility = View.GONE
        fileStatus.visibility = View.GONE
        setSendMode(SendMode.TEXT)
    }

    private fun pickedUris(data: Intent): List<Uri> {
        val single = data.data
        val many = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            data.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            data.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
        }
        return many?.filterNotNull() ?: listOfNotNull(single)
    }

    private fun submitText() {
        val text = content.text.toString().trim()
        if (text.isEmpty()) {
            status.text = getString(R.string.nothing_to_send)
            return
        }

        val activeSession = Session.activeSessionId(this)
        val hasOfflinePeer = TransportRouterService.getActiveOfflinePeers().isNotEmpty() ||
                (LanPeerManager.getActivePairedPeer(this) != null &&
                        (NetworkBoundClient.getWifiNetwork() != null || PairingSessionService.getState().active))

        setBusy(true)
        status.text = if (hasOfflinePeer) "⚡ Routing via Direct LAN…" else "Sending…"

        fun executeRoute() {
            TransportRouterService.routeTextAsync(
                context = this,
                text = text,
                ttlSeconds = selectedTtlSeconds,
                sessionId = activeSession
            ) { outcome ->
                setBusy(false)
                updateRouteBadge()
                when {
                    outcome.delivered -> {
                        content.setText("")
                        status.text = getString(R.string.sent, outcome.channelSummary) + " (${outcome.channelSummary})"
                        Toast.makeText(this, "Sent via ${outcome.channelSummary}", Toast.LENGTH_SHORT).show()
                        if (currentTab == Tab.FEED) refreshFeed()
                    }
                    outcome.error == TeilenApi.UNPAIRED_MESSAGE -> {
                        Session.clear(this)
                        account.render()
                        applyGating()
                        Toast.makeText(this, outcome.error, Toast.LENGTH_LONG).show()
                    }
                    outcome.queuedToOutbox -> {
                        content.setText("")
                        status.text = "Saved to Offline Outbox — will send when reconnected"
                        Toast.makeText(this, "Offline: saved to Outbox", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        val isUrl = text.startsWith("http://", ignoreCase = true) ||
                                text.startsWith("https://", ignoreCase = true)
                        OfflineOutbox.enqueue(
                            this,
                            text,
                            if (isUrl) "LINK" else "TEXT",
                            selectedTtlSeconds,
                            messageId = outcome.messageId,
                            sessionId = activeSession
                        )
                        status.text = "Saved to Offline Outbox — will send when reconnected"
                        Toast.makeText(this, "Saved to Outbox", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        if (hasOfflinePeer || !Session.token(this).isNullOrBlank()) {
            executeRoute()
        } else {
            ensureAuthenticated(onSuccess = {
                executeRoute()
            }, onError = { _ ->
                executeRoute()
            })
        }
    }

    private fun submitFiles() {
        if (selectedFiles.isEmpty()) {
            Toast.makeText(this, R.string.select_file_first, Toast.LENGTH_SHORT).show()
            launchCurrentPicker()
            return
        }

        val activeSession = Session.activeSessionId(this)
        val urisToSend = ArrayList(selectedFiles)
        val hasOfflinePeer = TransportRouterService.getActiveOfflinePeers().isNotEmpty() ||
                (LanPeerManager.getActivePairedPeer(this) != null &&
                        (NetworkBoundClient.getWifiNetwork() != null || PairingSessionService.getState().active))
        val hasLargeFile = urisToSend.any { (TeilenApi.declaredSize(this, it) ?: 0L) > TeilenApi.MAX_UPLOAD_BYTES }

        setBusy(true)
        fileProgress.visibility = View.VISIBLE
        fileProgress.progress = 0
        showFileStatus(if (hasOfflinePeer) "⚡ Routing files via Direct LAN..." else "Preparing upload...", false)

        fun executeFileRoute() {
            TransportRouterService.routeUrisAsync(
                context = this,
                uris = urisToSend,
                ttlSeconds = selectedTtlSeconds,
                sessionId = activeSession,
                onProgress = { index, count, written, total, routeLabel ->
                    if (total != null && total > 0) {
                        fileProgress.progress = ((written * 100) / total).toInt()
                        val prefix = if (routeLabel.isNotBlank()) "$routeLabel · " else ""
                        val itemPart = if (count > 1) "$index/$count · " else ""
                        showFileStatus(
                            "$prefix$itemPart${TeilenApi.humanSize(written)} / ${TeilenApi.humanSize(total)}",
                            false
                        )
                    } else if (written > 0) {
                        showFileStatus("$routeLabel · ${TeilenApi.humanSize(written)}", false)
                    }
                },
                onDone = { outcome ->
                    setBusy(false)
                    fileProgress.visibility = View.GONE
                    updateRouteBadge()

                    if (outcome.errorMessage == TeilenApi.UNPAIRED_MESSAGE) {
                        Session.clear(this)
                        account.render()
                        applyGating()
                    }

                    when {
                        outcome.pausedLargeTransfer -> {
                            AlertDialog.Builder(this)
                                .setTitle("Offline link lost — reconnect to resume")
                                .setMessage(
                                    outcome.errorMessage
                                        ?: "Offline link lost — reconnect to resume. Your byte offset has been preserved and will automatically resume when the offline link returns."
                                )
                                .setPositiveButton(android.R.string.ok, null)
                                .create().apply { setCanceledOnTouchOutside(true) }
                                .show()
                            showFileStatus("Offline link lost — reconnect to resume", true)
                            performErrorHaptic(fileStatus)
                        }
                        outcome.ok -> {
                            val msg = if (outcome.sentCount == 1) {
                                getString(R.string.file_sent, TeilenApi.displayName(this, urisToSend.first()))
                            } else {
                                getString(R.string.files_sent, outcome.sentCount)
                            }
                            val suffix = if (outcome.routeLabel.isNotBlank()) " (${outcome.routeLabel})" else ""
                            showFileStatus(msg + suffix, false)
                            Toast.makeText(this, "Transferred via ${outcome.routeLabel.ifBlank { "Teilen" }}", Toast.LENGTH_SHORT).show()
                            clearSelectedFiles()
                            if (currentTab == Tab.FEED) refreshFeed()
                        }
                        else -> {
                            val err = outcome.errorMessage ?: "Transfer failed"
                            showFileStatus(getString(R.string.file_failed, err), true)
                            performErrorHaptic(fileStatus)
                        }
                    }
                }
            )
        }

        if (hasOfflinePeer || hasLargeFile || !Session.token(this).isNullOrBlank()) {
            executeFileRoute()
        } else {
            ensureAuthenticated(onSuccess = {
                executeFileRoute()
            }, onError = { err ->
                setBusy(false)
                fileProgress.visibility = View.GONE
                showFileStatus("Upload failed: $err", true)
                performErrorHaptic(fileStatus)
            })
        }
    }

    private fun showFileStatus(text: String, isError: Boolean) {
        fileStatus.visibility = View.VISIBLE
        fileStatus.text = text
        fileStatus.setTextColor(
            getColor(if (isError) R.color.danger else R.color.text_secondary)
        )
    }

    // ------------------------------------------------------------- Tab 2: Feed

    private fun setupFeedTab() {
        feedAdapter = InlineFeedAdapter(this)
        feedList.adapter = feedAdapter
        feedList.setOnItemClickListener { _, _, position, _ ->
            openItem(feedAdapter.at(position))
        }

        feedRefresh.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            refreshFeed()
        }
    }

    private val feedTicker = object : Runnable {
        override fun run() {
            // Layer 1 Ephemeral Reaper: sweep expired items every tick
            val swept = LocalEphemeralReaper.sweepExpired(this@MainActivity)
            if (currentTab == Tab.FEED && Session.isPaired(this@MainActivity)) {
                refreshFeed(silent = true)
            } else if (swept > 0 && currentTab == Tab.FEED) {
                refreshFeed(silent = true)
            }
            main.postDelayed(this, FEED_POLL_MS)
        }
    }

    fun refreshFeed(silent: Boolean = false) {
        if (feedLoading || !Session.isPaired(this)) return
        feedLoading = true
        if (!silent && feedAdapter.count == 0) {
            feedSpinner.visibility = View.VISIBLE
        }
        val activeSession = Session.activeSessionId(this)
        val cloudUrl = Server.getCloudUrl(this)
        val url = Server.get(this)

        fun fetchCloudFallback() {
            TeilenApi.fetchItems(cloudUrl, Session.token(this), sessionId = activeSession) { cloudItems, cloudError ->
                feedLoading = false
                feedSpinner.visibility = View.GONE
                val localItems = LocalEphemeralReaper.getLocalFeedItems(this)
                if (cloudError != null) {
                    if (localItems.isNotEmpty()) {
                        val existing = feedAdapter.getAll()
                        val combined = (localItems + existing).distinctBy { it.id }.sortedByDescending { it.createdAt?.toEpochMilli() ?: 0L }
                        feedAdapter.replace(combined)
                        feedEmpty.visibility = View.GONE
                        feedCount.text = getString(R.string.feed_count, combined.size)
                        return@fetchItems
                    }
                    if (cloudError == TeilenApi.UNPAIRED_MESSAGE) {
                        Session.clear(this)
                        account.render()
                        applyGating()
                    } else if (!silent) {
                        Toast.makeText(this, cloudError, Toast.LENGTH_SHORT).show()
                    }
                    return@fetchItems
                }
                val rows = cloudItems ?: emptyList()
                val existing = feedAdapter.getAll()
                val now = java.time.Instant.now()
                val validExisting = existing.filter { it.expiresAt == null || it.expiresAt.isAfter(now) }
                val combined = TransportRouterService.deduplicateFeedItems(localItems + rows + validExisting)
                    .sortedByDescending { it.createdAt?.toEpochMilli() ?: 0L }
                feedAdapter.replace(combined)
                feedEmpty.visibility = if (combined.isEmpty()) View.VISIBLE else View.GONE
                feedCount.text = getString(R.string.feed_count, combined.size)
            }
        }

        val pairedPeer = LanPeerManager.getActivePairedPeer(this)
        val tokenToUse = if (Server.isPrivateLan(url)) {
            val trusted = pairedPeer?.let { TrustedLanPeers.get(this, it.nodeId) }
            trusted?.lanToken?.takeIf { it.isNotBlank() } ?: Session.token(this)
        } else {
            Session.token(this)
        }

        TeilenApi.fetchItems(url, tokenToUse, sessionId = activeSession) { items, error ->
            Log.i("MainActivity", "refreshFeed from $url: items=${items?.size}, error=$error")
            if (error != null && Server.isPrivateLan(url)) {
                if (error == TeilenApi.UNPAIRED_MESSAGE) {
                    pairedPeer?.let { TrustedLanPeers.remove(this, it.nodeId) }
                }
                LanPeerManager.markPeerUnreachable(url)
                updateRouteBadge()
                fetchCloudFallback()
                return@fetchItems
            }
            feedLoading = false
            feedSpinner.visibility = View.GONE
            val localItems = LocalEphemeralReaper.getLocalFeedItems(this)
            if (error != null) {
                if (localItems.isNotEmpty()) {
                    val existing = feedAdapter.getAll()
                    val combined = TransportRouterService.deduplicateFeedItems(localItems + existing)
                        .sortedByDescending { it.createdAt?.toEpochMilli() ?: 0L }
                    feedAdapter.replace(combined)
                    feedEmpty.visibility = View.GONE
                    feedCount.text = getString(R.string.feed_count, combined.size)
                    return@fetchItems
                }
                if (error == TeilenApi.UNPAIRED_MESSAGE) {
                    Session.clear(this)
                    account.render()
                    applyGating()
                } else if (!silent) {
                    Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
                }
                return@fetchItems
            }
            val rows = items ?: emptyList()
            val existing = feedAdapter.getAll()
            val now = java.time.Instant.now()
            val validExisting = existing.filter { it.expiresAt == null || it.expiresAt.isAfter(now) }
            val combined = TransportRouterService.deduplicateFeedItems(localItems + rows + validExisting)
                .sortedByDescending { it.createdAt?.toEpochMilli() ?: 0L }
            feedAdapter.replace(combined)
            feedEmpty.visibility = if (combined.isEmpty()) View.VISIBLE else View.GONE
            feedCount.text = getString(R.string.feed_count, combined.size)
        }
    }

    internal fun openItem(item: FeedItem) {
        val localMatch = LocalEphemeralReaper.getAllItems(this).firstOrNull { it.id == item.id }
        if (localMatch != null) {
            val localFile = java.io.File(localMatch.localFilePath)
            if (localFile.exists()) {
                val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", localFile)
                val mime = item.mimeType ?: "application/octet-stream"
                handToViewer(uri.toString(), mime, item.content)
                return
            }
        }

        val url = item.blobUrl(Server.get(this))
        when {
            url != null && item.isImage -> startActivity(
                Intent(this, ImageViewActivity::class.java)
                    .putExtra(ImageViewActivity.EXTRA_URL, url)
                    .putExtra(ImageViewActivity.EXTRA_TITLE, item.content)
            )
            url != null -> handToViewer(url, item.mimeType ?: "*/*", item.content)
            item.type == "LINK" -> handToViewer(item.content.trim(), "*/*", item.content)
            else -> showText(item)
        }
    }

    private fun handToViewer(url: String, mimeType: String, label: String) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(url), mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.feed_no_viewer, label), Toast.LENGTH_LONG).show()
        }
    }

    private fun showText(item: FeedItem) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(item.title)
            .setMessage(item.content)
            .setPositiveButton(android.R.string.ok, null)
        if (item.type == "LINK") {
            dialog.setNeutralButton(R.string.feed_open_link) { _, _ ->
                handToViewer(item.content.trim(), "*/*", item.content)
            }
        }
        dialog.create().apply { setCanceledOnTouchOutside(true) }.show()
    }

    // ------------------------------------------------------------- Tab 3: Account & Compliance

    private fun setupAccountTab() {
        server.setText(Server.get(this))
        saveServer.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            val url = Server.normalize(server.text.toString())
            if (url.isBlank()) {
                status.text = getString(R.string.server_blank)
            } else {
                Server.set(this, url)
                server.setText(url)
                status.text = getString(R.string.server_saved, url)
                Toast.makeText(this, getString(R.string.server_saved, url), Toast.LENGTH_SHORT).show()
            }
        }

        switchClipboard.isChecked = ClipboardWatchService.isWatching(this)
        switchClipboard.setOnCheckedChangeListener { button, checked ->
            if (!button.isPressed) return@setOnCheckedChangeListener
            performHaptic(button, HapticFeedbackConstants.CLOCK_TICK)
            if (checked) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
                } else {
                    setWatching(true)
                    ClipboardWatchService.start(this)
                    Toast.makeText(this, R.string.watching_on, Toast.LENGTH_SHORT).show()
                }
            } else {
                setWatching(false)
                ClipboardWatchService.stop(this)
                Toast.makeText(this, R.string.watching_off, Toast.LENGTH_SHORT).show()
            }
        }

        setupOfflineRoutingSettings()

        btnPrivacyPolicy.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            AlertDialog.Builder(this)
                .setTitle(R.string.privacy_policy)
                .setMessage(
                    "Teilen is designed for private, ephemeral, end-to-end encrypted sharing.\n\n" +
                    "• Zero Tracking: No advertising IDs, no third-party telemetry, no analytics SDKs.\n" +
                    "• End-to-End Encryption: Files and texts are encrypted on-device with libsodium (XChaCha20-Poly1305) before transmission.\n" +
                    "• Ephemeral Storage: All transferred items automatically expire and are wiped after the chosen TTL.\n" +
                    "• Direct LAN: Transfers prioritize local peer-to-peer data channels when available."
                )
                .setPositiveButton(android.R.string.ok, null)
                .create().apply { setCanceledOnTouchOutside(true) }
                .show()
        }

        btnAccountDelete.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            AlertDialog.Builder(this)
                .setTitle(R.string.account_delete)
                .setMessage("Do you want to sign out and wipe all local keys, credentials, and cached tokens from this device?")
                .setPositiveButton("Wipe & Sign Out") { _, _ ->
                    Session.clear(this)
                    account.render()
                    applyGating()
                    Toast.makeText(this, "Local session and keys wiped", Toast.LENGTH_LONG).show()
                }
                .setNegativeButton(R.string.cancel, null)
                .create().apply { setCanceledOnTouchOutside(true) }
                .show()
        }

        accountVersionInfo.text = getString(
            R.string.app_version_format,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE
        )
        btnCheckUpdates.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            Toast.makeText(this, R.string.checking_for_updates, Toast.LENGTH_SHORT).show()
            appUpdateHelper.checkForUpdates(isManual = true) { isLatest ->
                if (isLatest) {
                    Toast.makeText(this, R.string.app_up_to_date, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // ------------------------------------------------------------- In-App Updates & Versioning

    private fun setupUpdateComponents() {
        appUpdateHelper = AppUpdateHelper(this) {
            runOnUiThread {
                updateBanner.visibility = View.VISIBLE
            }
        }
        appUpdateHelper.start()

        btnRestartUpdate.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.VIRTUAL_KEY)
            appUpdateHelper.completeUpdate()
        }

        btnUpdateNow.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.VIRTUAL_KEY)
            appUpdateHelper.triggerImmediateUpdate {
                openPlayStore()
            }
        }

        // Silent in-app update check on launch
        appUpdateHelper.checkForUpdates(isManual = false)

        // Backend minimum version check
        checkMinimumVersionGate()
    }

    private fun checkMinimumVersionGate() {
        TeilenApi.fetchVersion(Server.get(this)) { info ->
            if (info != null && BuildConfig.VERSION_CODE < info.minAndroidVersionCode) {
                cardUpdateRequired.visibility = View.VISIBLE
            }
        }
    }

    private fun openPlayStore() {
        val pkg = packageName
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
    }

    internal fun setWatching(watching: Boolean) {
        ClipboardWatchService.setWatching(this, watching)
        switchClipboard.isChecked = watching
        if (!watching) {
            ClipboardWatchService.stop(this)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_NOTIFICATIONS -> {
                val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    setWatching(true)
                    ClipboardWatchService.start(this)
                    Toast.makeText(this, R.string.watching_on, Toast.LENGTH_SHORT).show()
                } else {
                    setWatching(false)
                    Toast.makeText(this, R.string.notifications_needed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_STOP_WATCHING, false)) {
            setWatching(false)
        }
        handleIncomingIntent(intent)
        checkDeepLink(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        val action = intent.action
        val isSend = action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE
        if (!isSend && !intent.hasExtra(EXTRA_TEXT)) {
            return
        }

        // Step 1 & 2: Strictly prioritize EXTRA_STREAM & clipData over EXTRA_TEXT
        val uris = if (action == Intent.ACTION_SEND_MULTIPLE) {
            val list = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.filterNotNull().orEmpty()
            if (list.isNotEmpty()) list
            else (0 until (intent.clipData?.itemCount ?: 0)).mapNotNull { intent.clipData?.getItemAt(it)?.uri }
        } else if (action == Intent.ACTION_SEND) {
            val single = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?: (if (intent.type != "text/plain") intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri else null)
            single?.let { listOf(it) }.orEmpty()
        } else {
            emptyList()
        }

        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }

            // Map MIME type accurately
            val firstUri = uris.first()
            val mime = contentResolver.getType(firstUri) ?: "application/octet-stream"
            when {
                mime.startsWith("image/") -> setSendMode(SendMode.PHOTOS)
                mime.startsWith("audio/") -> setSendMode(SendMode.AUDIO)
                else -> setSendMode(SendMode.FILES)
            }

            // Populate selected files & update UI
            populateSelectedFiles(uris)
            selectTab(Tab.SEND)

            // Prevent duplicate sends on screen rotation
            intent.removeExtra(Intent.EXTRA_STREAM)
            intent.removeExtra(Intent.EXTRA_TEXT)
            intent.removeExtra(EXTRA_TEXT)
            setIntent(Intent())

            // Immediately encrypt and upload/send the actual file
            if (Session.isPaired(this)) {
                submitFiles()
            } else {
                status.text = getString(R.string.pair_then_send)
            }
            return
        }

        // Step 3: EXTRA_TEXT Fallback Only When No File URI Exists
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: intent.getStringExtra(EXTRA_TEXT)
        if (!text.isNullOrBlank()) {
            setSendMode(SendMode.TEXT)
            content.setText(text)
            selectTab(Tab.SEND)
            if (!Session.isPaired(this)) {
                status.text = getString(R.string.pair_then_send)
            }
        }

        // Prevent duplicate sends on screen rotation
        intent.removeExtra(Intent.EXTRA_STREAM)
        intent.removeExtra(Intent.EXTRA_TEXT)
        intent.removeExtra(EXTRA_TEXT)
        setIntent(Intent())
    }

    private fun setBusy(busy: Boolean) {
        send.isEnabled = !busy
        send.text = getString(if (busy) R.string.sending else R.string.encrypt_and_send)
        pickFile.isEnabled = !busy
        btnChangeFile.isEnabled = !busy
        btnRemoveFile.isEnabled = !busy
    }

    private fun applyGating() {
        val paired = Session.isPaired(this)

        cardText.visibility = View.VISIBLE
        cardFeed.visibility = View.VISIBLE
        cardClipboard.visibility = View.VISIBLE

        if (paired) {
            loadSessions()
        }

        val encryptedUser = findViewById<TextView>(R.id.header_encrypted_username)
        if (encryptedUser != null) {
            val username = Session.phone(this) ?: getString(R.string.signed_in)
            encryptedUser.text = "Encrypted · " + username
            encryptedUser.isSingleLine = true
            encryptedUser.ellipsize = android.text.TextUtils.TruncateAt.END
        }

        if (paired) {
            status.text = if (content.text.isNullOrBlank()) {
                getString(R.string.ready, Server.get(this))
            } else {
                getString(R.string.sent_when_paired)
            }
            fetchDevicesAndUpdateBanners()
        }
    }

    fun performHaptic(view: View, constant: Int) {
        view.performHapticFeedback(constant)
    }

    private fun performErrorHaptic(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.performHapticFeedback(HapticFeedbackConstants.REJECT)
        } else {
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    // ------------------------------------------------------------- Zero-Auth Provisioning & Onboarding

    fun ensureAuthenticated(onSuccess: (String) -> Unit, onError: ((String) -> Unit)? = null) {
        Session.ensureAuthenticated(this, onSuccess = { token ->
            main.post {
                account.render()
                applyGating()
                fetchDevicesAndUpdateBanners()
                connectFeedWebSocket()
                onSuccess(token)
            }
        }, onError = { err ->
            main.post {
                onError?.invoke(err)
            }
        })
    }

    private fun checkFirstLaunchOnboarding() {
        onboardingWizard.checkFirstLaunch()
    }

    fun showOnboardingWizard(isReplay: Boolean = false) {
        onboardingWizard.show(isReplay)
    }

    private fun setupUniversalPairing() {
        findViewById<View>(R.id.header_btn_pair)?.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.VIRTUAL_KEY)
            showUniversalPairingDialog()
        }
        findViewById<View>(R.id.header_session_selector_pill)?.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            showSessionSelectorDialog()
        }
        findViewById<View>(R.id.header_btn_share_room)?.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            val activeId = Session.activeSessionId(this)
            val activeSession = currentSessions.firstOrNull { it.id == activeId }
            if (activeSession != null && !activeSession.isPersonal) {
                showShareRoomDialog(activeSession)
            }
        }
        findViewById<View>(R.id.header_btn_delete_room)?.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            val activeId = Session.activeSessionId(this)
            val activeSession = currentSessions.firstOrNull { it.id == activeId }
            if (activeSession != null && !activeSession.isPersonal) {
                confirmDeleteOrLeaveRoom(activeSession)
            }
        }
        findViewById<View>(R.id.header_btn_add_room)?.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.VIRTUAL_KEY)
            showCreateRoomDialog()
        }
    }

    private fun updateCompanionBanners(deviceCount: Int) {
        // Strict requirement: Never display device count on main screen or inside the Pair button
        findViewById<TextView>(R.id.header_device_count)?.visibility = View.GONE
    }

    fun fetchDevicesAndUpdateBanners() {
        val token = Session.token(this) ?: return
        TeilenApi.getDevices(Server.getCloudUrl(this), token) { devices ->
            TransportRouterService.onOnlineDevicesRefreshed(this, devices ?: emptyList())
            val count = devices?.size ?: 1
            main.post {
                updateCompanionBanners(count)
            }
        }
    }

    private fun setupOfflineRoutingSettings() {
        val btnRouting = findViewById<Button?>(R.id.btn_acct_routing_mode)
        val btnTimeout = findViewById<Button?>(R.id.btn_acct_idle_timeout)
        val btnDisconnect = findViewById<Button?>(R.id.btn_acct_disconnect_offline)

        fun renderSettings() {
            val mode = TransportRouterService.getRoutingTargetMode(this)
            btnRouting?.text = if (mode == TransportRouterService.RoutingTargetMode.ACTIVE_DEVICE_ONLY) {
                "Active Device Only"
            } else {
                "All Connected Devices"
            }
            val mins = PairingSessionService.getIdleTimeoutMinutes(this)
            btnTimeout?.text = if (mins <= 0) "Never" else "$mins min"
            val activeLink = PairingSessionService.getState().active ||
                TransportRouterService.getActiveOfflinePeers().isNotEmpty()
            btnDisconnect?.visibility = if (activeLink) View.VISIBLE else View.GONE
        }

        renderSettings()

        btnRouting?.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            val curr = TransportRouterService.getRoutingTargetMode(this)
            val next = if (curr == TransportRouterService.RoutingTargetMode.ALL_CONNECTED_DEVICES) {
                TransportRouterService.RoutingTargetMode.ACTIVE_DEVICE_ONLY
            } else {
                TransportRouterService.RoutingTargetMode.ALL_CONNECTED_DEVICES
            }
            TransportRouterService.setRoutingTargetMode(this, next)
            renderSettings()
        }

        btnTimeout?.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            val options = arrayOf("15 min", "30 min", "60 min", "Never")
            val values = intArrayOf(15, 30, 60, 0)
            AlertDialog.Builder(this)
                .setTitle("Hotspot Idle Timeout")
                .setItems(options) { _, which ->
                    PairingSessionService.setIdleTimeoutMinutes(this, values[which])
                    renderSettings()
                }
                .show()
        }

        btnDisconnect?.setOnClickListener {
            performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            PairingSessionService.disconnectOfflineLink(this)
            TransportRouterService.onOfflineEndpointLost(this, null)
            disconnectLanWebSocket()
            updateRouteBadge()
            renderSettings()
            Toast.makeText(this, "Offline LAN link disconnected", Toast.LENGTH_SHORT).show()
        }
    }

    fun showUniversalPairingDialog() {
        if (!PairingSessionService.hasRequiredPermissions(this)) {
            ActivityCompat.requestPermissions(
                this,
                PairingSessionService.getRequiredPermissions(),
                1001
            )
        }
        UniversalPairDialog.show(this)
    }

    fun onPairingStateChanged() {
        account.render()
        applyGating()
        fetchDevicesAndUpdateBanners()
        refreshFeed()
        disconnectFeedWebSocket()
        connectFeedWebSocket()
        updateRouteBadge()
    }

    fun pairWithScannedCode(code: String) {
        val devName = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifBlank { "Android Device" }
        val mk = SecureKeyManager.getMasterKey(this)
        val mkB64 = if (mk != null) PairingCrypto.b64(mk) else null
        val fp = Session.clientFingerprint(this)

        Toast.makeText(this, "Pairing with $code…", Toast.LENGTH_SHORT).show()

        val primaryUrl = Server.get(this)
        val cloudUrl = Server.getCloudUrl(this)

        fun applyPairSuccess(pairResult: TeilenApi.DevicePairResult, matchedUrl: String) {
            Session.save(this, pairResult.token, Session.phone(this), devName, pairResult.userId)
            if (!pairResult.masterKey.isNullOrBlank()) {
                val incoming = PairingCrypto.unb64(pairResult.masterKey)
                val current = SecureKeyManager.getMasterKey(this)
                if (current != null && !current.contentEquals(incoming)) {
                    SecureKeyManager.addLegacyKey(this, current)
                }
                SecureKeyManager.setMasterKey(this, incoming)
            }
            if (!Server.isPrivateLan(matchedUrl)) {
                Server.set(this, matchedUrl)
                server.setText(matchedUrl)
            }
            Toast.makeText(this, "Device paired successfully!", Toast.LENGTH_SHORT).show()
            account.render()
            applyGating()
            fetchDevicesAndUpdateBanners()
            refreshFeed()
            disconnectFeedWebSocket()
            connectFeedWebSocket()
        }

        fun executePair(targetUrl: String, onFail: (Throwable) -> Unit) {
            ensureAuthenticated(onSuccess = { effectiveToken ->
                TeilenApi.pairWithCode(targetUrl, effectiveToken, code, mkB64, devName, fp) { result ->
                    result.onSuccess { pairResult ->
                        applyPairSuccess(pairResult, targetUrl)
                    }.onFailure { err ->
                        val msg = err.message.orEmpty()
                        if (msg.contains("401") || msg.contains("not paired", ignoreCase = true)) {
                            Session.reprovision(this, onSuccess = { freshToken ->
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
                val lanPeer = LanPeerManager.getActivePairedPeer(this)
                    ?: LanPeerManager.peersFlow.value.firstOrNull()
                if (lanPeer != null && lanPeer.hostAddress.isNotBlank() && lanPeer.port > 0) {
                    "http://${lanPeer.hostAddress}:${lanPeer.port}"
                } else null
            }

            if (fallbackUrl != null && Server.normalize(fallbackUrl) != Server.normalize(primaryUrl)) {
                executePair(fallbackUrl) { secondErr ->
                    Toast.makeText(this, "Pairing failed: ${secondErr.message ?: firstErr.message}", Toast.LENGTH_LONG).show()
                }
            } else {
                Toast.makeText(this, "Pairing failed: ${firstErr.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ------------------------------------------------------------- Real-Time WebSocket Sync (Part 3)

    fun connectFeedWebSocket() {
        val token = Session.token(this) ?: return
        val activeSession = Session.activeSessionId(this)

        if (feedWebSocket != null && lastWsToken == token && lastWsSessionId == activeSession) {
            return
        }

        disconnectFeedWebSocket()
        lastWsToken = token
        lastWsSessionId = activeSession

        val baseUrl = Server.getCloudUrl(this)
        val wsScheme = if (baseUrl.startsWith("https://", ignoreCase = true)) "wss://" else "ws://"
        val hostAndPort = baseUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
        var wsUrl = "$wsScheme$hostAndPort/ws?token=${android.net.Uri.encode(token)}"
        if (!activeSession.isNullOrBlank()) {
            wsUrl += "&sessionId=${android.net.Uri.encode(activeSession)}"
        }

        try {
            val client = okHttpClient
            val request = Request.Builder().url(wsUrl).build()
            val socket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    TransportRouterService.onCloudWebSocketStateChanged(this@MainActivity, true)
                    main.post {
                        refreshFeed(silent = true)
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    main.post {
                        handleFeedWebSocketMessage(text)
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (feedWebSocket == webSocket) {
                        feedWebSocket = null
                        TransportRouterService.onCloudWebSocketStateChanged(this@MainActivity, false)
                        scheduleWebSocketReconnect()
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.d("MainActivity", "Feed WebSocket failure: ${t.message}")
                    if (feedWebSocket == webSocket) {
                        feedWebSocket = null
                        TransportRouterService.onCloudWebSocketStateChanged(this@MainActivity, false)
                        scheduleWebSocketReconnect()
                    }
                }
            })
            feedWebSocket = socket
        } catch (e: Exception) {
            Log.w("MainActivity", "WebSocket connect error", e)
            feedWebSocket = null
            scheduleWebSocketReconnect()
        }
    }

    fun disconnectFeedWebSocket() {
        wsReconnectHandler.removeCallbacksAndMessages(null)
        val ws = feedWebSocket
        feedWebSocket = null
        lastWsToken = null
        lastWsSessionId = null
        try {
            ws?.close(1000, "Normal Closure")
        } catch (_: Exception) {}
    }

    private fun scheduleWebSocketReconnect() {
        wsReconnectHandler.removeCallbacksAndMessages(null)
        wsReconnectHandler.postDelayed({
            if (!isDestroyed && !isFinishing && Session.isPaired(this)) {
                connectFeedWebSocket()
            }
        }, 2000L)
    }

    fun connectLanWebSocket(peer: LanPeer) {
        val trusted = TrustedLanPeers.get(this, peer.nodeId)
        val token = trusted?.lanToken?.takeIf { it.isNotBlank() } ?: Session.token(this) ?: return
        if (lanWebSocket != null && activeLanPeer?.nodeId == peer.nodeId && lastLanWsToken == token) {
            return
        }
        disconnectLanWebSocket()
        activeLanPeer = peer
        lastLanWsToken = token

        val wsUrl = "ws://${peer.hostAddress}:${peer.port}/ws?token=${android.net.Uri.encode(token)}"
        try {
            val client = NetworkBoundClient.getLanClient(this)
            val request = Request.Builder().url(wsUrl).build()
            val socket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    Log.i("MainActivity", "LAN WebSocket connected to ${peer.deviceName} (${peer.hostAddress})")
                    TransportRouterService.onLanPeerDiscovered(this@MainActivity, peer, NetworkBoundClient.getWifiNetwork())
                    main.post {
                        activeLanPeer = peer
                        updateRouteBadge()
                        refreshFeed(silent = true)
                        OfflineOutbox.flushIfPossible(this@MainActivity)
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    main.post {
                        handleFeedWebSocketMessage(text)
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (lanWebSocket == webSocket) {
                        lanWebSocket = null
                        activeLanPeer = null
                        TransportRouterService.onOfflineEndpointLost(this@MainActivity, peer.nodeId)
                        main.post { updateRouteBadge() }
                        scheduleLanWebSocketReconnect(peer)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.d("MainActivity", "LAN WebSocket failure: ${t.message}")
                    if (lanWebSocket == webSocket) {
                        lanWebSocket = null
                        activeLanPeer = null
                        TransportRouterService.onOfflineEndpointLost(this@MainActivity, peer.nodeId)
                        main.post { updateRouteBadge() }
                        scheduleLanWebSocketReconnect(peer)
                    }
                }
            })
            lanWebSocket = socket
        } catch (e: Exception) {
            Log.w("MainActivity", "LAN WebSocket connect error", e)
            lanWebSocket = null
            activeLanPeer = null
            scheduleLanWebSocketReconnect(peer)
        }
    }

    fun disconnectLanWebSocket() {
        lanWsReconnectHandler.removeCallbacksAndMessages(null)
        val ws = lanWebSocket
        lanWebSocket = null
        lastLanWsToken = null
        activeLanPeer = null
        try {
            ws?.close(1000, "Normal Closure")
        } catch (_: Exception) {}
    }

    private fun scheduleLanWebSocketReconnect(peer: LanPeer) {
        lanWsReconnectHandler.removeCallbacksAndMessages(null)
        lanWsReconnectHandler.postDelayed({
            if (!isDestroyed && !isFinishing && TrustedLanPeers.isTrusted(this, peer.nodeId)) {
                connectLanWebSocket(peer)
            }
        }, 3000L)
    }

    private fun handleFeedWebSocketMessage(jsonStr: String) {
        try {
            val json = org.json.JSONObject(jsonStr)
            val event = json.optString("event")
            Log.i("MainActivity", "handleFeedWebSocketMessage: event=$event")
            when (event) {
                "created" -> {
                    val itemObj = json.optJSONObject("item")
                    if (itemObj != null) {
                        val item = FeedItem.parse(itemObj)
                        if (item != null) {
                            val dedupKey = item.messageId?.takeIf { it.isNotBlank() } ?: item.id
                            val alreadyInAdapter = feedAdapter.getAll().any { existing ->
                                existing.id == item.id ||
                                    (!item.messageId.isNullOrBlank() && existing.messageId == item.messageId)
                            }
                            if (!TransportRouterService.hasSeenMessageId(dedupKey) && !alreadyInAdapter) {
                                TransportRouterService.markMessageIdSeen(dedupKey)
                                val activeSession = Session.activeSessionId(this)
                                if (activeSession == null || item.sessionId == activeSession) {
                                    feedAdapter.insert(item, 0)
                                    feedEmpty.visibility = View.GONE
                                    feedCount.text = getString(R.string.feed_count, feedAdapter.count)
                                }
                            }
                        } else {
                            refreshFeed(silent = true)
                        }
                    } else {
                        refreshFeed(silent = true)
                    }
                }
                "extended" -> {
                    val itemObj = json.optJSONObject("item")
                    if (itemObj != null) {
                        val item = FeedItem.parse(itemObj)
                        if (item != null) {
                            feedAdapter.update(item)
                        } else {
                            refreshFeed(silent = true)
                        }
                    } else {
                        refreshFeed(silent = true)
                    }
                }
                "deleted" -> {
                    val id = json.optString("id")
                    if (id.isNotBlank()) {
                        feedAdapter.remove(id)
                        feedEmpty.visibility = if (feedAdapter.count == 0) View.VISIBLE else View.GONE
                        feedCount.text = getString(R.string.feed_count, feedAdapter.count)
                    }
                }
                "sync_all", "vault_merged" -> {
                    refreshFeed(silent = true)
                    fetchDevicesAndUpdateBanners()
                    loadSessions()
                }
                "kicked" -> {
                    Session.clear(this)
                    disconnectFeedWebSocket()
                    applyGating()
                    Toast.makeText(this, "This device was disconnected", Toast.LENGTH_LONG).show()
                }
            }
        } catch (e: Exception) {
            Log.w("MainActivity", "WebSocket message parse error", e)
        }
    }

    fun promptManualPairCode() {
        val input = EditText(this).apply {
            hint = getString(R.string.pair_enter_code_hint)
            typeface = android.graphics.Typeface.MONOSPACE
            isAllCaps = true
            letterSpacing = 0.15f
            gravity = android.view.Gravity.CENTER
            setPadding(36, 36, 36, 36)
            filters = arrayOf(android.text.InputFilter.LengthFilter(9))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.scanner_enter_manual_code)
            .setMessage(R.string.pair_manual_code_desc)
            .setView(input)
            .setPositiveButton(R.string.pair_device_button) { _, _ ->
                val code = PairActivity.cleanCode(input.text.toString())
                if (code != null) {
                    pairWithScannedCode(code)
                } else {
                    account.handleApproveCode(input.text.toString().trim())
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create().apply { setCanceledOnTouchOutside(true) }
            .show()
    }

    // ------------------------------------------------------------- Image Clipboard Copy

    internal fun copyImageToClipboard(item: FeedItem, onSuccess: (() -> Unit)? = null) {
        val url = item.blobUrl(Server.get(this)) ?: return
        val rawExt = item.content.substringAfterLast('.', "png").lowercase()
        val ext = if (rawExt in listOf("png", "jpg", "jpeg", "webp", "gif")) rawExt else "png"
        val fileName = "teilen_${item.id}.$ext"

        Thread {
            try {
                val imagesDir = java.io.File(cacheDir, "shared_images").apply { mkdirs() }
                val targetFile = java.io.File(imagesDir, fileName)

                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                }
                if (connection.responseCode in 200..299) {
                    targetFile.outputStream().use { out ->
                        connection.inputStream.use { input ->
                            input.copyTo(out)
                        }
                    }
                }
                connection.disconnect()

                if (targetFile.exists() && targetFile.length() > 0) {
                    val contentUri = FileProvider.getUriForFile(
                        this,
                        "${packageName}.fileprovider",
                        targetFile
                    )
                    main.post {
                        val cm = getSystemService(ClipboardManager::class.java)
                        val clip = ClipData.newUri(contentResolver, "Image", contentUri)
                        cm?.setPrimaryClip(clip)
                        performHaptic(window.decorView, HapticFeedbackConstants.CONFIRM)
                        Toast.makeText(this, "Image copied to clipboard", Toast.LENGTH_SHORT).show()
                        onSuccess?.invoke()
                    }
                } else {
                    main.post {
                        Toast.makeText(this, "Failed to copy image", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                main.post {
                    Toast.makeText(this, "Error copying image: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.apply { name = "teilen-copy-image" }.start()
    }

    internal fun extendItem(item: FeedItem) {
        val token = Session.token(this) ?: return
        TeilenApi.extendItem(Server.get(this), token, item.id) { ok, msg ->
            if (ok) {
                Toast.makeText(this, "Extended +1 hour", Toast.LENGTH_SHORT).show()
                refreshFeed()
            } else {
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    internal fun deleteItem(item: FeedItem) {
        AlertDialog.Builder(this)
            .setTitle("Delete item?")
            .setMessage("This item will be deleted immediately.")
            .setPositiveButton("Delete") { _, _ ->
                val token = Session.token(this) ?: return@setPositiveButton
                TeilenApi.deleteItem(Server.get(this), token, item.id) { ok, msg ->
                    if (ok) {
                        Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
                        feedAdapter.remove(item.id)
                    } else {
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .create().apply { setCanceledOnTouchOutside(true) }
            .show()
    }



    // ------------------------------------------------------------- Multi-Session Spaces

    private fun loadSessions() {
        if (!Session.isPaired(this)) return
        val url = Server.get(this)
        val token = Session.token(this)
        TeilenApi.fetchSessions(url, token) { sessions, _ ->
            if (sessions != null) {
                currentSessions.clear()
                currentSessions.addAll(sessions)
                renderSessionPills()
            }
        }
    }

    private fun showSessionSelectorDialog() {
        if (currentSessions.isEmpty()) {
            loadSessions()
        }
        SessionSelectorDialog.showSelector(
            activity = this,
            currentSessions = currentSessions,
            onSessionSelected = {
                renderSessionPills()
                refreshFeed()
                connectFeedWebSocket()
            },
            onRefreshNeeded = {
                loadSessions()
                renderSessionPills()
                refreshFeed()
                connectFeedWebSocket()
            }
        )
    }

    private fun showJoinRoomDialog() {
        SessionSelectorDialog.showJoinRoomDialog(this) {
            loadSessions()
            refreshFeed()
            connectFeedWebSocket()
        }
    }

    private fun renderSessionPills() {
        val activeId = Session.activeSessionId(this)

        val activeSession = currentSessions.firstOrNull { it.id == activeId }
            ?: currentSessions.firstOrNull { it.isPersonal }
        findViewById<TextView>(R.id.header_active_session_name)?.text = if (activeSession == null || activeSession.isPersonal) getString(R.string.personal_vault) else activeSession.name

        val isCustomRoom = activeSession != null && !activeSession.isPersonal
        findViewById<View>(R.id.header_btn_share_room)?.visibility = if (isCustomRoom) View.VISIBLE else View.GONE
        findViewById<View>(R.id.header_btn_delete_room)?.visibility = if (isCustomRoom) View.VISIBLE else View.GONE

        val encryptedUser = findViewById<TextView>(R.id.header_encrypted_username)
        if (encryptedUser != null) {
            val username = Session.phone(this) ?: getString(R.string.signed_in)
            encryptedUser.text = getString(R.string.status_encrypted_short) + " · " + username
            encryptedUser.isSingleLine = true
            encryptedUser.ellipsize = android.text.TextUtils.TruncateAt.END
        }
    }

    private fun createPillView(label: String, active: Boolean, onClick: () -> Unit): View {
        return TextView(this).apply {
            text = label
            textSize = 11f
            setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(getColor(if (active) R.color.accent else R.color.pill_unselected_text))
            setBackgroundResource(if (active) R.drawable.bg_segmented_selected else R.drawable.bg_segmented_container)
            setPadding(24, 10, 24, 10)
            val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = 16
            }
            layoutParams = params
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHaptic(this, HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
        }
    }

    private fun createActionPillView(label: String, onClick: () -> Unit): View {
        return TextView(this).apply {
            text = label
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.accent))
            setBackgroundResource(R.drawable.bg_input)
            setPadding(20, 10, 20, 10)
            val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = 16
            }
            layoutParams = params
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHaptic(this, HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
        }
    }

    private fun showCreateRoomDialog() {
        SessionSelectorDialog.showCreateRoomDialog(this) {
            loadSessions()
            refreshFeed()
        }
    }

    private fun showShareRoomDialog(session: TeilenApi.SessionInfo) {
        SessionSelectorDialog.showShareRoomDialog(this, session)
    }

    private fun confirmDeleteOrLeaveRoom(session: TeilenApi.SessionInfo) {
        SessionSelectorDialog.confirmDeleteOrLeaveRoom(this, session) {
            loadSessions()
            renderSessionPills()
            refreshFeed()
            connectFeedWebSocket()
        }
    }

    private fun checkDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme.equals("teilen", ignoreCase = true) && data.host.equals("session", ignoreCase = true)) {
            handleSessionJoinUri(data)
        }
    }

    private fun handleSessionJoinUri(uri: Uri) {
        SessionSelectorDialog.handleSessionJoinUri(this, uri) {
            loadSessions()
            refreshFeed()
        }
    }

    internal fun showItemCustomTtlDialog(item: FeedItem) {
        val input = EditText(this).apply {
            hint = "Minutes (e.g. 120)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("60")
        }
        val container = FrameLayout(this).apply {
            setPadding(48, 24, 48, 12)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Edit Expiration (TTL)")
            .setMessage("Set new expiration time in minutes from now for this item:")
            .setView(container)
            .setPositiveButton("Update") { _, _ ->
                val minutes = input.text.toString().toLongOrNull() ?: 60L
                val ttlSec = (minutes * 60L).coerceIn(60L, 30L * 86400L)
                TeilenApi.updateItemTtl(Server.get(this), Session.token(this), item.id, ttlSec) { ok, msg ->
                    if (ok) {
                        Toast.makeText(this, "Expiration updated", Toast.LENGTH_SHORT).show()
                        refreshFeed()
                    } else {
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create().apply { setCanceledOnTouchOutside(true) }
            .show()
    }

    internal fun downloadItem(item: FeedItem) {
        val url = item.blobUrl(Server.get(this)) ?: return
        val fileName = item.content.ifBlank { "downloaded-file" }
        val mimeType = item.mimeType ?: "*/*"

        Toast.makeText(this, getString(R.string.downloading_file, fileName), Toast.LENGTH_SHORT).show()

        Thread {
            var downloadedUri: Uri? = null
            try {
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                }
                if (connection.responseCode in 200..299) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val contentValues = android.content.ContentValues().apply {
                            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mimeType)
                            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/Teilen")
                            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                        }
                        val resolver = contentResolver
                        val insertedUri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                        if (insertedUri != null) {
                            resolver.openOutputStream(insertedUri)?.use { out ->
                                connection.inputStream.use { input ->
                                    input.copyTo(out)
                                }
                            }
                            contentValues.clear()
                            contentValues.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
                            resolver.update(insertedUri, contentValues, null, null)
                            downloadedUri = insertedUri
                        }
                    } else {
                        val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                        val targetDir = java.io.File(downloadsDir, "Teilen").apply { mkdirs() }
                        val targetFile = java.io.File(targetDir, fileName)
                        targetFile.outputStream().use { out ->
                            connection.inputStream.use { input ->
                                input.copyTo(out)
                            }
                        }
                        downloadedUri = Uri.fromFile(targetFile)
                    }
                }
                connection.disconnect()
            } catch (e: Exception) {
                downloadedUri = null
            }

            main.post {
                if (downloadedUri != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        window.decorView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    } else {
                        window.decorView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    }
                    Toast.makeText(this, getString(R.string.saved_to_downloads, fileName), Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "Download failed for $fileName", Toast.LENGTH_SHORT).show()
                }
            }
        }.apply { name = "teilen-download" }.start()
    }

    companion object {
        const val EXTRA_TEXT = "teilen.extra.text"
        const val EXTRA_STOP_WATCHING = "teilen.extra.stop_watching"
        const val REQ_NOTIFICATIONS = 41
        private const val REQ_OPEN_DOCUMENT = 42
        private const val FEED_POLL_MS = 5000L
    }
}