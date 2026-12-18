# Teilen Android Application

Native Android client for Teilen — an encrypted, zero-friction local-network and cloud file/text sharing platform.

---

## 1. Architectural Overview

The Teilen Android codebase is organized into a clean, layered domain-driven architecture under `com.teilen.app`:

```
android/app/src/main/java/com/teilen/app/
├── Compatibility.kt               # Type aliases ensuring 100% backward compatibility
├── core/                         # Core runtime context, server address, and session state
│   ├── AppContextHolder.kt       # Application-level context provider for background workers
│   ├── Server.kt                 # Backend address discovery, normalization, and persistence
│   └── Session.kt                # Active session ID, authentication tokens, and user credentials
├── crypto/                       # Cryptographic primitives and zero-knowledge encryption
│   ├── CipherStreamEngine.kt     # Streaming chunked encryption/decryption with Libsodium
│   ├── PairingCrypto.kt          # X25519 ephemeral key exchange, HKDF-SHA256, and sealed envelopes
│   └── SecureKeyManager.kt       # Master key generation, derivation, and encrypted Keystore persistence
├── data/
│   ├── model/                    # Immutable domain models and data transfer objects
│   │   ├── BlobPreview.kt        # Async thumbnail caching and image loading
│   │   ├── EphemeralVaultItem.kt # Local disk metadata descriptor for expiring files
│   │   ├── FeedItem.kt           # Shared text, link, and file feed item definition
│   │   ├── LanPeer.kt            # Discovered mDNS local network node descriptor
│   │   ├── PendingOutboxItem.kt  # Queued offline transfer payload
│   │   ├── PendingTransferHolder.kt # Thread-safe in-memory cache for incoming File Descriptors
│   │   └── TrustedPeer.kt        # Stored cryptographic identity for automatic LAN pairing
│   └── storage/                  # Local persistence, caches, and storage managers
│       ├── LocalEphemeralReaper.kt# 3-Layer TTL self-destruction local vault manager
│       ├── OfflineOutbox.kt      # Resilient offline transmission queue
│       └── TrustedLanPeers.kt    # SharedPreferences-backed trusted peer manager
├── lan/                          # Local Area Network fast-path engines
│   ├── LanPeerManager.kt         # mDNS / NSD discovery service
│   └── LanTransferEngine.kt      # Direct WebRTC DataChannel transfer engine with fallback
├── network/                      # Network communication & API clients
│   ├── NetworkBoundClient.kt     # Network state listener and connectivity binder
│   └── TeilenApi.kt              # REST and WebSocket client for backend API communication
├── service/                      # Background services and WorkManager tasks
│   ├── ClipboardWatchService.kt  # Foreground service monitoring clipboard changes
│   ├── EphemeralCleanupWorker.kt # Scheduled WorkManager task for local vault cleanup
│   └── TransferService.kt        # Foreground service managing file streaming & notifications
└── ui/                           # User Interface presentation layer
    ├── components/               # Custom UI widgets and compound views
    │   ├── AccountCard.kt        # Self-contained account card controller
    │   └── CountdownRingView.kt  # Dynamic circular TTL countdown ring
    ├── dialogs/                  # Modular dialog controllers
    │   ├── SessionSelectorDialog.kt # Session switcher and creator dialog
    │   └── UniversalPairDialog.kt   # Dual-mode universal pairing dialog
    ├── feed/                     # Feed screen and inline list adapters
    │   ├── FeedActivity.kt       # Dedicated feed activity
    │   └── InlineFeedAdapter.kt  # Modular ListView adapter for feed rows
    ├── main/                     # Main launcher activity and wizards
    │   ├── MainActivity.kt       # Central activity coordinator
    │   ├── OnboardingWizard.kt   # First-launch step-by-step introduction wizard
    │   └── TtlSelector.kt        # Quick TTL duration picker dialog
    ├── pair/                     # Dedicated pairing screens
    │   └── PairActivity.kt       # Fullscreen QR display and manual code entry
    ├── share/                    # System share sheet integration
    │   ├── ClipboardCaptureActivity.kt # Activity to capture clipboard content
    │   ├── ImageViewActivity.kt  # Fullscreen authenticated image viewer
    │   ├── ProcessTextActivity.kt# Direct ACTION_PROCESS_TEXT selection handler
    │   ├── SendClipboardActivity.kt    # Instant clipboard sender activity
    │   ├── ShareActivity.kt      # Traditional interactive share receiver
    │   └── ShareReceiverActivity.kt    # Zero-friction headless share sheet receiver
    └── util/                     # UI utilities and helpers
        ├── AppUpdateHelper.kt    # Google Play in-app update manager
        └── TeilenNotifications.kt# Centralized notification channels and dispatchers
```

---

## 2. Dependency Management: Gradle Version Catalog

Dependencies and plugins are centralized in `android/gradle/libs.versions.toml`:

- **Android Gradle Plugin (AGP):** `8.13.1`
- **Kotlin:** `2.2.20`
- **Core Libraries:**
  - `androidx.core:core-ktx:1.15.0`
  - `androidx.work:work-runtime-ktx:2.10.0`
  - `com.goterl:lazysodium-android:5.1.0` & `net.java.dev.jna:jna:5.14.0@aar` (Cryptography)
  - `io.getstream:stream-webrtc-android:1.2.2` (LAN Fast-Path)
  - `com.squareup.okhttp3:okhttp:4.12.0` (HTTP & WebSockets)
  - `com.google.android.play:app-update:2.1.0` (In-App Updates)
  - `junit:junit:4.13.2` (Unit Testing)

Both root `android/build.gradle.kts` and `android/app/build.gradle.kts` reference plugins and libraries using type-safe version catalog aliases (`libs.plugins.*` and `libs.*`).

---

## 3. Backward Compatibility & System Manifest

To prevent breaking external intents, launcher shortcuts, and reflection:
1. **Compatibility Aliases (`Compatibility.kt`):**
   Exposes Kotlin `typealias` declarations so that any legacy code referencing `com.teilen.app.MainActivity`, `com.teilen.app.FeedItem`, `com.teilen.app.TransferService`, etc., resolves seamlessly.
2. **Activity Aliases (`AndroidManifest.xml`):**
   Declares `<activity-alias>` tags for `.MainActivity` and `.ShareReceiverActivity` pointing to `.ui.main.MainActivity` and `.ui.share.ShareReceiverActivity` respectively, ensuring external launcher widgets, OS intents, and deep links continue to function without migration hitches.

---

## 4. Build & Test Instructions

### Prerequisites
- **JDK:** Java Development Kit 17 (e.g. Eclipse Adoptium Temurin 17).
  Ensure `JAVA_HOME` is set:
  ```bash
  export JAVA_HOME="/path/to/jdk-17"
  export PATH="$JAVA_HOME/bin:$PATH"
  ```

### Build Debug APK
```bash
cd android
./gradlew assembleDebug
```
The resulting APK is generated at `android/app/build/outputs/apk/debug/app-debug.apk`.

### Run Unit Tests
```bash
cd android
./gradlew test
```

### Compile Kotlin Code Check
```bash
cd android
./gradlew compileDebugKotlin
```
