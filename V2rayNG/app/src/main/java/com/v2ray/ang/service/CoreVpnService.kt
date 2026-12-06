package com.v2ray.ang.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.StrictMode
import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.LOOPBACK
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.contracts.Tun2SocksControl
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.core.ServiceSessionContract
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SubscriptionLicenseRepository
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.root.RootLanSharing
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.lang.ref.SoftReference
import java.util.concurrent.atomic.AtomicBoolean
import com.v2ray.ang.service.lantern.VpnEngineMode
import com.v2ray.ang.service.lantern.VpnEngineModeResolver
import com.v2ray.ang.service.lantern.AndroidLanternTunFactory
import com.v2ray.ang.service.lantern.LanternLocaleResolver
import com.v2ray.ang.service.lantern.LanternSessionController
import com.v2ray.ang.service.lantern.LanternSidecarRuntime

@SuppressLint("VpnServicePolicy")
class CoreVpnService : VpnService(), ServiceControl {
    companion object {
        private const val SUBSCRIPTION_VALIDATION_INTERVAL_MILLIS = 60_000L
    }

    private lateinit var mInterface: ParcelFileDescriptor
    @Volatile private var isRunning = false
    @Volatile private var isConnecting = false
    @Volatile private var lanternSessionController: LanternSessionController? = null
    private var tun2SocksService: Tun2SocksControl? = null
    private val isStartingLock = AtomicBoolean(false)
    private val isStoppingLock = AtomicBoolean(false)
    private val isInterfaceClosed = AtomicBoolean(false)
    private val sessionGate = VpnServiceSessionGate()
    @Volatile private var latestStartId = 0
    @Volatile private var activeSessionId = 0L
    @Volatile private var activeEngineMode = VpnEngineMode.STANDARD_CORE
    @Volatile private var userDisconnectRequested = false
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var subscriptionMonitorJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service created")
        val policy = StrictMode.ThreadPolicy.Builder().permitAll().build()
        StrictMode.setThreadPolicy(policy)
        CoreServiceManager.serviceControl = SoftReference(this)
        CoreServiceManager.registerServiceReceiver(this)
        registerSubscriptionNetworkCallback()
    }

    /**
     * Keep monitoring network changes while the VPN foreground service is alive.
     * This allows a revoked subscription to be detected after connectivity returns,
     * without requiring the user to reopen the launcher activity.
     */
    private fun registerSubscriptionNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                LogUtil.i(AppConfig.TAG, "Subscription monitor: network available; queueing validation")
                SubscriptionLicenseWorker.checkAfterNetworkAvailable(applicationContext)
            }
        }
        try {
            val request = NetworkRequest.Builder()
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            manager.registerNetworkCallback(request, callback)
            connectivityManager = manager
            networkCallback = callback
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Subscription monitor: unable to register network callback", e)
        }
    }

    private fun unregisterSubscriptionNetworkCallback() {
        val manager = connectivityManager
        val callback = networkCallback
        if (manager != null && callback != null) {
            runCatching { manager.unregisterNetworkCallback(callback) }
        }
        connectivityManager = null
        networkCallback = null
    }

    /**
     * Revalidates the entitlement while this VPN session remains active, even when
     * the launcher Activity is in the background. WorkManager remains a fallback.
     */
    private fun startSubscriptionMonitor(sessionId: Long) {
        subscriptionMonitorJob?.cancel()
        subscriptionMonitorJob = CoroutineScope(Dispatchers.IO).launch {
            LogUtil.i(AppConfig.TAG, "Subscription monitor: background session loop started for session=${sessionId}")
            while (isActive) {
                delay(SUBSCRIPTION_VALIDATION_INTERVAL_MILLIS)
                if (!isCurrentSubscriptionSession(sessionId)) break

                when (val storedResult = SubscriptionLicenseRepository.readStoredLicense()) {
                    is SubscriptionLicenseRepository.StoredLicenseReadResult.Missing -> {
                        requestSubscriptionSessionStop(sessionId, "stored license missing")
                        break
                    }

                    is SubscriptionLicenseRepository.StoredLicenseReadResult.Unreadable -> {
                        // Storage/Keystore failures are not proof that the server revoked
                        // the entitlement. Keep the tunnel up and retry on the next cycle.
                        LogUtil.e(AppConfig.TAG, "Subscription monitor: stored license unreadable; keeping current session (${storedResult.reason})")
                        continue
                    }

                    is SubscriptionLicenseRepository.StoredLicenseReadResult.Found -> {
                        val license = storedResult.license
                        when (val result = SubscriptionLicenseRepository.validate(license.key)) {
                            is SubscriptionLicenseRepository.ValidationResult.Active -> {
                                val saved = SubscriptionLicenseRepository.saveActiveLicense(
                                    license.key,
                                    result.expiresAtMillis,
                                    result.serverTimeMillis,
                                )
                                LogUtil.i(AppConfig.TAG, "Subscription monitor: background validation ACTIVE; saved=${saved}")
                            }

                            is SubscriptionLicenseRepository.ValidationResult.Rejected -> {
                                LogUtil.w(AppConfig.TAG, "Subscription monitor: background validation rejected status=${result.status}")
                                requestSubscriptionSessionStop(sessionId, "server rejected license: ${result.status}")
                                break
                            }

                            SubscriptionLicenseRepository.ValidationResult.NetworkError -> {
                                val offlineAccess = SubscriptionLicenseRepository.hasOfflineAccess(license)
                                LogUtil.w(AppConfig.TAG, "Subscription monitor: background validation NETWORK_ERROR; offlineAccess=${offlineAccess}")
                                if (!offlineAccess) {
                                    requestSubscriptionSessionStop(sessionId, "offline grace expired without successful validation")
                                    break
                                }
                            }
                        }
                    }
                }
            }
            LogUtil.i(AppConfig.TAG, "Subscription monitor: background session loop ended for session=${sessionId}")
        }
    }

    private fun isCurrentSubscriptionSession(sessionId: Long): Boolean =
        isRunning && activeSessionId == sessionId &&
            MmkvManager.getActiveServiceSession() == sessionId &&
            !MmkvManager.isServiceSessionRetired(sessionId)

    /** Stop only the session that was validated; never stop a newer replacement session. */
    private fun requestSubscriptionSessionStop(sessionId: Long, reason: String) {
        ContextCompat.getMainExecutor(this).execute {
            if (!isCurrentSubscriptionSession(sessionId)) {
                LogUtil.i(AppConfig.TAG, "Subscription monitor: ignoring stale stop for session=${sessionId}")
                return@execute
            }
            LogUtil.w(AppConfig.TAG, "Subscription monitor: stopping VPN session=${sessionId} because ${reason}")
            MmkvManager.retireServiceSession(sessionId)
            stopAllService(true, VpnServiceSessionGate.TeardownCause.INTERNAL)
        }
    }

    private fun stopSubscriptionMonitor() {
        subscriptionMonitorJob?.cancel()
        subscriptionMonitorJob = null
    }

    override fun onRevoke() {
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: Permission revoked")
        stopService()
    }

//    override fun onLowMemory() {
//        stopV2Ray()
//        super.onLowMemory()
//    }

    override fun onDestroy() {
        val stopMessage = if (userDisconnectRequested && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isAlwaysOn()) {
            getString(
                if (isLockdownEnabled()) R.string.simple_always_on_lockdown_notice
                else R.string.simple_always_on_remains_enabled
            )
        } else {
            ""
        }
        stopSubscriptionMonitor()
        isRunning = false
        isConnecting = false
        unregisterSubscriptionNetworkCallback()
        CoreServiceManager.unregisterServiceReceiver(this)
        super.onDestroy()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service destroyed")

        // A normal stop reaches onDestroy only after its engine owner has exited.
        // If Android destroys the service unexpectedly, still reap the isolated
        // sidecar before allowing its TUN descriptors to outlive the service.
        closeVpnInterface()
        unlockStart()

        val orphanedLantern = lanternSessionController
        if (orphanedLantern != null) {
            CoroutineScope(Dispatchers.IO).launch {
                var shutdown = orphanedLantern.stop()
                while (shutdown != null && !shutdown.resourcesClosed) {
                    delay(1_000L)
                    shutdown = orphanedLantern.stop()
                }
                if (lanternSessionController === orphanedLantern) {
                    lanternSessionController = null
                }
                ContextCompat.getMainExecutor(this@CoreVpnService).execute {
                    MessageHelper.sendMsg2UI(
                        this@CoreVpnService,
                        AppConfig.MSG_STATE_STOP_SUCCESS,
                        stopMessage,
                        activeSessionId,
                    )
                    NotificationManager.cancelNotification()
                }
            }
        } else {
            MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_STOP_SUCCESS, stopMessage, activeSessionId)
            NotificationManager.cancelNotification()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationManager.ensureForeground()
        latestStartId = maxOf(latestStartId, startId)

        val hasInternalMarker = intent?.hasExtra(ServiceSessionContract.EXTRA_INTERNAL_START) == true
        val internalStart = intent?.getBooleanExtra(ServiceSessionContract.EXTRA_INTERNAL_START, false) == true
        val systemVpnStart = !hasInternalMarker && intent?.action == SERVICE_INTERFACE
        val alwaysOnEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isAlwaysOn()

        val request = try {
            when {
                internalStart -> {
                    val sessionId = intent?.getLongExtra(ServiceSessionContract.EXTRA_SESSION_ID, 0L) ?: 0L
                    if (sessionId <= 0L || MmkvManager.isServiceSessionRetired(sessionId)) {
                        LogUtil.w(AppConfig.TAG, "StartCore-VPN: rejecting invalid or retired app session=${sessionId}")
                        if (sessionGate.owner == null && sessionGate.pending == null && !isStoppingLock.get()) stopSelf(startId)
                        return restartModeForCurrentState()
                    }
                    val engineMode = VpnEngineModeResolver.resolveInternal(
                        intent?.getStringExtra(ServiceSessionContract.EXTRA_ENGINE_MODE),
                        MmkvManager.getServiceSessionEngineMode(sessionId),
                    )
                    VpnServiceSessionGate.Start(
                        sessionId,
                        startId,
                        VpnServiceSessionGate.Origin.USER,
                        engineMode = engineMode,
                    )
                }

                systemVpnStart -> {
                    if (!alwaysOnEnabled) {
                        LogUtil.w(AppConfig.TAG, "StartCore-VPN: ignoring SERVICE_INTERFACE while Always-on is disabled")
                        if (sessionGate.owner == null && sessionGate.pending == null && !isStoppingLock.get()) stopSelf(startId)
                        return restartModeForCurrentState()
                    }
                    val engineMode = VpnEngineModeResolver.resolveSystem(MmkvManager.getSelectedVpnEngineMode())
                    val sessionId = MmkvManager.beginServiceSession(engineMode = engineMode.wireValue)
                    VpnServiceSessionGate.Start(
                        sessionId,
                        startId,
                        VpnServiceSessionGate.Origin.SYSTEM,
                        engineMode = engineMode,
                    )
                }

                intent == null -> {
                    // START_STICKY may redeliver a null Intent. It resumes only the persisted
                    // session and its captured engine mode; null is never an Always-on request.
                    val sessionId = MmkvManager.getActiveServiceSession()
                    if (sessionId <= 0L || MmkvManager.isServiceSessionRetired(sessionId)) {
                        LogUtil.i(AppConfig.TAG, "StartCore-VPN: no live session to recover from null sticky Intent")
                        if (sessionGate.owner == null && sessionGate.pending == null && !isStoppingLock.get()) stopSelf(startId)
                        return restartModeForCurrentState()
                    }
                    val engineMode = VpnEngineModeResolver.resolveSticky(
                        MmkvManager.getServiceSessionEngineMode(sessionId),
                    )
                    VpnServiceSessionGate.Start(
                        sessionId,
                        startId,
                        VpnServiceSessionGate.Origin.USER,
                        stickyRecovery = true,
                        engineMode = engineMode,
                    )
                }

                else -> {
                    LogUtil.w(AppConfig.TAG, "StartCore-VPN: rejecting unmarked non-system start")
                    if (sessionGate.owner == null && sessionGate.pending == null && !isStoppingLock.get()) stopSelf(startId)
                    return restartModeForCurrentState()
                }
            }
        } catch (error: IllegalArgumentException) {
            val invalidSessionId = when {
                internalStart -> intent?.getLongExtra(ServiceSessionContract.EXTRA_SESSION_ID, 0L) ?: 0L
                intent == null -> MmkvManager.getActiveServiceSession()
                else -> 0L
            }
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: rejecting invalid engine-mode contract", error)
            if (invalidSessionId > 0L) MmkvManager.retireServiceSession(invalidSessionId)
            if (sessionGate.owner == null && sessionGate.pending == null && !isStoppingLock.get()) {
                stopSelf(startId)
            }
            return restartModeForCurrentState()
        }

        // A STOP is persisted in MMKV before its broadcast reaches this service.
        // If a fresh user start wins that race, retire the old owner into teardown
        // first so the new request is queued instead of being discarded as a duplicate.
        val currentOwnerBeforeStart = sessionGate.owner
        if (sessionGate.hasRetiredOwnerSession(MmkvManager::isServiceSessionRetired) &&
            !isStoppingLock.get()
        ) {
            LogUtil.i(
                AppConfig.TAG,
                "StartCore-VPN: replacing owner with retired session identity=${currentOwnerBeforeStart?.sessionId}, recoveryTarget=${currentOwnerBeforeStart?.recoversSession}, queued start=${request.sessionId}"
            )
            stopAllService(true, VpnServiceSessionGate.TeardownCause.INTERNAL)
        }

        if (systemVpnStart) unlockStart()
        val pendingBeforeStart = sessionGate.pending
        val decision = sessionGate.requestStart(request, alwaysOnEnabled)
        if (decision == VpnServiceSessionGate.StartDecision.QUEUED &&
            pendingBeforeStart != null &&
            pendingBeforeStart.sessionId != request.sessionId
        ) {
            MmkvManager.retireServiceSession(pendingBeforeStart.sessionId)
        }
        LogUtil.i(
            AppConfig.TAG,
            "StartCore-VPN: start session=${request.sessionId}, engine=${request.engineMode.wireValue}, origin=${request.origin}, decision=$decision, alwaysOn=$alwaysOnEnabled"
        )
        when (decision) {
            VpnServiceSessionGate.StartDecision.START_NOW -> startSession(request)
            VpnServiceSessionGate.StartDecision.QUEUED -> Unit
            VpnServiceSessionGate.StartDecision.IGNORED -> {
                if (sessionGate.teardownCause == VpnServiceSessionGate.TeardownCause.USER_STOP) {
                    MmkvManager.retireServiceSession(request.sessionId)
                } else {
                    val currentOwner = sessionGate.owner
                    val pendingRecoveryTarget = sessionGate.pending
                        ?.takeIf { it.origin == VpnServiceSessionGate.Origin.SYSTEM }
                        ?.recoversSession
                    val isTargetOfPendingRecovery = request.stickyRecovery &&
                        pendingRecoveryTarget == request.sessionId
                    if (!isTargetOfPendingRecovery && currentOwner?.sessionId != request.sessionId) {
                        MmkvManager.retireServiceSession(request.sessionId)
                    }
                    currentOwner?.sessionId?.let {
                        MmkvManager.setActiveServiceSession(it)
                        CoreServiceManager.reportCurrentStateToUi()
                    }
                }
            }
        }
        return restartModeForCurrentState()
    }

    // A sticky restart is safe only when the standard daemon core and its VPN
    // interface are live and reconstructible. Lantern deliberately stays
    // NOT_STICKY until its process + handoff + TUN recovery contract is persisted.
    private fun restartModeForCurrentState(): Int {
        val shouldRestartSticky = VpnServiceRestartPolicy.shouldReturnSticky(
            ownerMode = sessionGate.owner?.engineMode,
            serviceRunning = isRunning,
            interfaceInitialized = ::mInterface.isInitialized,
            interfaceClosed = isInterfaceClosed.get(),
            coreRunning = CoreServiceManager.isRunning(),
            stopping = isStoppingLock.get(),
        )
        return if (shouldRestartSticky) START_STICKY else START_NOT_STICKY
    }

    private fun isStartStillValid(request: VpnServiceSessionGate.Start): Boolean {
        if (MmkvManager.isServiceSessionRetired(request.sessionId)) return false
        if (request.origin == VpnServiceSessionGate.Origin.SYSTEM) {
            val recoveredSession = request.recoversSession ?: return true
            if (MmkvManager.isServiceSessionRetired(recoveredSession)) return false
        }
        return true
    }

    private fun startSession(request: VpnServiceSessionGate.Start) {
        if (!isStartStillValid(request) ||
            sessionGate.owner?.sessionId != request.sessionId
        ) {
            MmkvManager.retireServiceSession(request.sessionId)
            if (sessionGate.owner?.sessionId == request.sessionId) sessionGate.clearOwner()
            if (sessionGate.owner == null && sessionGate.pending == null && !isStoppingLock.get()) {
                stopSelf(latestStartId)
            }
            return
        }
        if (request.engineMode == VpnEngineMode.LANTERN) {
            startLanternSession(request)
            return
        }
        if (!request.engineMode.hasRuntimeImplementation) {
            LogUtil.e(
                AppConfig.TAG,
                "StartCore-VPN: refusing engine=${request.engineMode.wireValue}; its isolated runtime is not integrated yet",
            )
            MmkvManager.retireServiceSession(request.sessionId)
            sessionGate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
            val promoted = sessionGate.finishTeardown()
            if (promoted != null) {
                startSession(promoted)
            } else if (sessionGate.finishServiceIfIdle()) {
                stopSelf(latestStartId)
            }
            return
        }
        if (!MmkvManager.setActiveServiceSession(request.sessionId)) {
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: session was retired before ownership could be acquired")
            sessionGate.clearOwner()
            if (sessionGate.owner == null && sessionGate.pending == null && !isStoppingLock.get()) {
                stopSelf(latestStartId)
            }
            return
        }
        activeSessionId = request.sessionId
        activeEngineMode = request.engineMode
        userDisconnectRequested = false
        NotificationManager.ensureForeground()
        if (!tryLockStart()) {
            if (isStoppingLock.get()) return
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: start lock unavailable for session=${request.sessionId}")
            sessionGate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
            sessionGate.finishTeardown()
            MmkvManager.clearActiveServiceSession(request.sessionId)
            stopSelf(latestStartId)
            return
        }
        if (!setupVpnService()) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: VPN setup failed for session=${request.sessionId}")
            stopAllService(true, VpnServiceSessionGate.TeardownCause.INTERNAL)
            return
        }
        if (!isStartStillValid(request)) {
            LogUtil.i(AppConfig.TAG, "StartCore-VPN: cancelling session whose source was retired during setup")
            stopAllService(true, VpnServiceSessionGate.TeardownCause.USER_STOP)
            return
        }
        startService()
        if (!isStartStillValid(request)) {
            LogUtil.i(AppConfig.TAG, "StartCore-VPN: stopping session retired while core startup was in progress")
            stopAllService(true, VpnServiceSessionGate.TeardownCause.USER_STOP)
        }
    }


    /**
     * Starts Radiance as a separate engine. It owns its own process and TUN
     * handoff; the standard HEV/Xray/Aether startup path is never entered.
     */
    private fun startLanternSession(request: VpnServiceSessionGate.Start) {
        // The standard core has its own daemon-side entitlement guard. Lantern
        // bypasses CoreServiceManager.startCoreLoop, so enforce the same rule here
        // for app starts, Always-on VPN and direct system restarts.
        if (!SubscriptionLicenseRepository.hasActiveLocalLicense()) {
            val message = getString(R.string.simple_license_required)
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: refusing Lantern without an active local license")
            MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_START_FAILURE, message, request.sessionId)
            MmkvManager.retireServiceSession(request.sessionId)
            sessionGate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
            val promoted = sessionGate.finishTeardown()
            if (promoted != null) {
                startSession(promoted)
            } else if (sessionGate.finishServiceIfIdle()) {
                stopSelf(latestStartId)
            }
            return
        }

        if (!SettingsManager.isVpnMode() || SettingsManager.isRootMode()) {
            val message = "Lantern requires VPN mode and cannot run in root mode"
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: refusing Lantern outside VPN mode")
            MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_START_FAILURE, message, request.sessionId)
            MmkvManager.retireServiceSession(request.sessionId)
            sessionGate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
            val promoted = sessionGate.finishTeardown()
            if (promoted != null) {
                startSession(promoted)
            } else if (sessionGate.finishServiceIfIdle()) {
                stopSelf(latestStartId)
            }
            return
        }

        if (!MmkvManager.setActiveServiceSession(request.sessionId)) {
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: Lantern session was retired before ownership")
            sessionGate.clearOwner()
            if (sessionGate.owner == null && sessionGate.pending == null && !isStoppingLock.get()) {
                stopSelf(latestStartId)
            }
            return
        }

        activeSessionId = request.sessionId
        activeEngineMode = VpnEngineMode.LANTERN
        userDisconnectRequested = false
        isRunning = false
        isConnecting = true
        NotificationManager.ensureForeground()

        if (!tryLockStart()) {
            isConnecting = false
            if (isStoppingLock.get()) return
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: Lantern start lock unavailable")
            sessionGate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
            sessionGate.finishTeardown()
            MmkvManager.clearActiveServiceSession(request.sessionId)
            stopSelf(latestStartId)
            return
        }

        if (prepare(this) != null) {
            isConnecting = false
            MessageHelper.sendMsg2UI(
                this,
                AppConfig.MSG_STATE_START_FAILURE,
                "VPN permission is not granted",
                request.sessionId,
            )
            stopAllService(true, VpnServiceSessionGate.TeardownCause.INTERNAL)
            return
        }

        MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_CONNECTING, "", request.sessionId)
        CoreServiceManager.reportCurrentStateToUi()

        val controller = LanternSessionController(
            runtime = LanternSidecarRuntime(
                logLine = { line -> LogUtil.i(AppConfig.TAG, "Lantern: $line") },
            ),
            tunFactory = AndroidLanternTunFactory(
                service = this,
                configurePolicy = { builder, _ ->
                    // Radiance supplies its own addresses, DNS and route plan.
                    // Keep PARSCLOUD's package-routing and Android proxy policy,
                    // but do not add the standard Xray/HEV network routes here.
                    configurePerAppProxy(builder)
                    configureLanternPlatformFeatures(builder)
                },
            ),
            onRejected = { rejected ->
                val message = "Lantern TUN handoff rejected: ${rejected.code}"
                rejected.cause?.let { LogUtil.w(AppConfig.TAG, message, it) }
                    ?: LogUtil.w(AppConfig.TAG, message)
            },
            onTerminalHandoffFailure = { rejected ->
                ContextCompat.getMainExecutor(this).execute {
                    if (activeSessionId != request.sessionId ||
                        activeEngineMode != VpnEngineMode.LANTERN ||
                        isStoppingLock.get() ||
                        MmkvManager.isServiceSessionRetired(request.sessionId)
                    ) return@execute
                    val message = "Lantern TUN handoff stopped: ${rejected.code}"
                    rejected.cause?.let { LogUtil.e(AppConfig.TAG, message, it) }
                        ?: LogUtil.e(AppConfig.TAG, message)
                    MmkvManager.retireServiceSession(request.sessionId)
                    stopAllService(true, VpnServiceSessionGate.TeardownCause.INTERNAL)
                }
            },
        )
        lanternSessionController = controller

        CoroutineScope(Dispatchers.IO).launch {
            try {
                controller.start(
                    filesDirectory = filesDir,
                    nativeLibraryDirectory = File(applicationInfo.nativeLibraryDir),
                    locale = LanternLocaleResolver.resolve(this@CoreVpnService),
                    isSessionCurrent = {
                        activeSessionId == request.sessionId &&
                            activeEngineMode == VpnEngineMode.LANTERN &&
                            !isStoppingLock.get() &&
                            isStartStillValid(request)
                    },
                )

                ContextCompat.getMainExecutor(this@CoreVpnService).execute {
                    if (lanternSessionController !== controller ||
                        activeSessionId != request.sessionId ||
                        isStoppingLock.get() ||
                        !isStartStillValid(request)
                    ) return@execute

                    isConnecting = false
                    isRunning = true
                    startSubscriptionMonitor(request.sessionId)
                    RootLanSharing.startClientSharing(this@CoreVpnService)
                    MessageHelper.sendMsg2UI(
                        this@CoreVpnService,
                        AppConfig.MSG_STATE_START_SUCCESS,
                        "",
                        request.sessionId,
                    )
                    unlockStart()
                    CoreServiceManager.reportCurrentStateToUi()
                    LogUtil.i(AppConfig.TAG, "Lantern session connected successfully: ${request.sessionId}")
                }
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Lantern session startup failed", error)
                ContextCompat.getMainExecutor(this@CoreVpnService).execute {
                    if (lanternSessionController !== controller) return@execute
                    isConnecting = false
                    if (!isStoppingLock.get()) {
                        MessageHelper.sendMsg2UI(
                            this@CoreVpnService,
                            AppConfig.MSG_STATE_START_FAILURE,
                            error.message?.takeIf { it.isNotBlank() } ?: "Lantern connection failed",
                            request.sessionId,
                        )
                        stopAllService(true, VpnServiceSessionGate.TeardownCause.INTERNAL)
                    }
                }
            }
        }
    }

    override val serviceSessionId: Long
        get() = activeSessionId

    override val isServiceRunning: Boolean
        get() = activeEngineMode == VpnEngineMode.LANTERN && isRunning

    override val isServiceConnecting: Boolean
        get() = activeEngineMode == VpnEngineMode.LANTERN && isConnecting

    override fun getService(): Service {
        return this
    }

    override fun startService() {
        if (!::mInterface.isInitialized) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Interface not initialized")
            stopAllService(true, VpnServiceSessionGate.TeardownCause.INTERNAL)
            return
        }
        if (!CoreServiceManager.startCoreLoop(mInterface)) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to start core loop")
            stopAllService(true, VpnServiceSessionGate.TeardownCause.INTERNAL)
            return
        }

        startSubscriptionMonitor(activeSessionId)

        // Start LAN sharing if enabled in settings
        RootLanSharing.startClientSharing(this)
    }

    override fun stopService() {
        val owner = sessionGate.owner
        val pending = sessionGate.pending
        val targetSessionId = owner?.sessionId
            ?: pending?.recoversSession
            ?: pending?.sessionId
        if (targetSessionId != null) {
            stopService(targetSessionId)
        } else {
            stopAllService(true, VpnServiceSessionGate.TeardownCause.USER_STOP)
        }
    }

    override fun stopService(sessionId: Long?) {
        if (sessionId == null || sessionId <= 0L) return
        // Persist the exact STOP even if the broadcast arrives after a pending start
        // has been promoted or the command receiver is racing teardown completion.
        MmkvManager.retireServiceSession(sessionId)
        val ownerBeforeStop = sessionGate.owner
        val pendingBeforeStop = sessionGate.pending
        when (sessionGate.requestStop(sessionId)) {
            VpnServiceSessionGate.StopDecision.CANCEL_PENDING -> {
                userDisconnectRequested = true
                pendingBeforeStop?.let {
                    MmkvManager.retireServiceSession(it.sessionId)
                    it.recoversSession?.let(MmkvManager::retireServiceSession)
                }
                sessionGate.teardownSession?.let(MmkvManager::retireServiceSession)
                LogUtil.i(AppConfig.TAG, "StartCore-VPN: cancelled pending start for session=$sessionId")
            }

            VpnServiceSessionGate.StopDecision.CANCEL_TEARDOWN_RECOVERY -> {
                userDisconnectRequested = true
                MmkvManager.retireServiceSession(sessionId)
                ownerBeforeStop
                    ?.takeIf { it.origin == VpnServiceSessionGate.Origin.SYSTEM && it.recoversSession == sessionId }
                    ?.let {
                        MmkvManager.retireServiceSession(it.sessionId)
                        MmkvManager.retireServiceSession(activeSessionId)
                    }
                LogUtil.i(AppConfig.TAG, "StartCore-VPN: user STOP marked completed teardown session=$sessionId")
            }

            VpnServiceSessionGate.StopDecision.STOP_OWNER -> {
                userDisconnectRequested = true
                ownerBeforeStop?.let {
                    MmkvManager.retireServiceSession(it.sessionId)
                    it.recoversSession?.let(MmkvManager::retireServiceSession)
                }
                MmkvManager.retireServiceSession(activeSessionId)
                stopAllService(true, VpnServiceSessionGate.TeardownCause.USER_STOP)
            }

            VpnServiceSessionGate.StopDecision.IGNORED -> {
                LogUtil.i(AppConfig.TAG, "StartCore-VPN: ignored stale STOP for session=$sessionId")
            }
        }
    }

    override fun vpnProtect(socket: Int): Boolean {
        return protect(socket)
    }

    override fun setUnderlyingNetworks(networks: Array<Network>?): Boolean {
        return super<VpnService>.setUnderlyingNetworks(networks)
    }

    override fun attachBaseContext(newBase: Context?) {
        val context = newBase?.let(AppLocaleManager::localizedContext)
        super.attachBaseContext(context)
    }

    /**
     * Sets up the VPN service.
     * Prepares the VPN and configures it if preparation is successful.
     */
    private fun setupVpnService(): Boolean {
        val prepare = prepare(this)
        if (prepare != null) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Permission not granted")
            return false
        }

        if (configureVpnService() != true) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Configuration failed")
            return false
        }

        runTun2socks()
        return true
    }

    /**
     * Configures the VPN service.
     * @return True if the VPN service was configured successfully, false otherwise.
     */
    private fun configureVpnService(): Boolean {
        val builder = Builder()

        // Configure network settings (addresses, routing and DNS)
        configureNetworkSettings(builder)

        // Configure app-specific settings (session name and per-app proxy)
        configurePerAppProxy(builder)

        // Close the old interface since the parameters have been changed.
        closeVpnInterface()

        // Configure platform-specific features
        configurePlatformFeatures(builder)

        // Create a new interface using the builder and save the parameters
        try {
            mInterface = builder.establish()!!
            isInterfaceClosed.set(false)
            isRunning = true
            return true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to establish VPN interface", e)
            stopAllService()
        }
        return false
    }

    /**
     * Configures the basic network settings for the VPN.
     * This includes IP addresses, routing rules, and DNS servers.
     *
     * @param builder The VPN Builder to configure
     */
    private fun configureNetworkSettings(builder: Builder) {
        val vpnConfig = SettingsManager.getCurrentVpnInterfaceAddressConfig()
        val bypassLan = SettingsManager.routingRulesetsBypassLan()

        // Configure IPv4 settings
        builder.setMtu(SettingsManager.getVpnMtu())
        builder.addAddress(vpnConfig.ipv4Client, 30)

        // Configure routing rules
        if (bypassLan) {
            AppConfig.ROUTED_IP_LIST.forEach {
                val addr = it.split('/')
                builder.addRoute(addr[0], addr[1].toInt())
            }
        } else {
            builder.addRoute("0.0.0.0", 0)
        }

        // Configure IPv6 if enabled
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_IPV6_ENABLED) == true) {
            builder.addAddress(vpnConfig.ipv6Client, 126)
            if (bypassLan) {
                builder.addRoute("2000::", 3) // Currently only 1/8 of total IPv6 is in use
                builder.addRoute("fc00::", 18) // Xray-core default FakeIPv6 Pool
            } else {
                builder.addRoute("::", 0)
            }
        }

        // Configure DNS servers
        //if (MmkvManager.decodeSettingsBool(AppConfig.PREF_LOCAL_DNS_ENABLED) == true) {
        //  builder.addDnsServer(PRIVATE_VLAN4_ROUTER)
        //} else {
        SettingsManager.getVpnDnsServers().forEach {
            if (Utils.isPureIpAddress(it)) {
                builder.addDnsServer(it)
            }
        }

        //builder.setSession(V2RayServiceManager.getRunningServerName())
    }

    /**
     * Configures platform-specific VPN features for different Android versions.
     *
     * @param builder The VPN Builder to configure
     */
    private fun configurePlatformFeatures(builder: Builder) {
        // Android Q (API 29) and above: Configure metering and HTTP proxy
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_APPEND_HTTP_PROXY)) {
                builder.setHttpProxy(ProxyInfo.buildDirectProxy(LOOPBACK, SettingsManager.getHttpPort()))
            }
        }
    }

    /**
     * Lantern has no PARSCLOUD local HTTP proxy on the standard Xray port.
     * Preserve the unmetered VPN hint without publishing a dead HTTP proxy
     * from the standard-core configuration.
     */
    private fun configureLanternPlatformFeatures(builder: Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
    }

    /**
     * Configures per-app proxy rules for the VPN builder.
     *
     * - If per-app proxy is not enabled, disallow the VPN service's own package.
     * - If no apps are selected, disallow the VPN service's own package.
     * - If bypass mode is enabled, disallow all selected apps (including self).
     * - If proxy mode is enabled, only allow the selected apps (excluding self).
     *
     * @param builder The VPN Builder to configure.
     */
    private fun configurePerAppProxy(builder: Builder) {
        val selfPackageName = BuildConfig.APPLICATION_ID

        // If per-app proxy is not enabled, disallow the VPN service's own package and return
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY) == false) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }

        // If no apps are selected, disallow the VPN service's own package and return
        val apps = MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PER_APP_PROXY_SET)
        if (apps.isNullOrEmpty()) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }

        val bypassApps = MmkvManager.decodeSettingsBool(AppConfig.PREF_BYPASS_APPS)
        // Handle the VPN service's own package according to the mode
        if (bypassApps) apps.add(selfPackageName) else apps.remove(selfPackageName)

        apps.forEach {
            try {
                if (bypassApps) {
                    // In bypass mode, disallow the selected apps
                    builder.addDisallowedApplication(it)
                } else {
                    // In proxy mode, only allow the selected apps
                    builder.addAllowedApplication(it)
                }
            } catch (e: PackageManager.NameNotFoundException) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to configure app", e)
            }
        }
    }

    /**
     * Runs the tun2socks process.
     * Starts the tun2socks process with the appropriate parameters.
     */
    private fun runTun2socks() {
        if (SettingsManager.isUsingHevTun()) {
            tun2SocksService = TProxyService(
                context = applicationContext,
                vpnInterface = mInterface,
                isRunningProvider = { isRunning },
                restartCallback = { runTun2socks() }
            )
        } else {
            tun2SocksService = null
        }

        tun2SocksService?.startTun2Socks()
    }

    private fun stopAllService(
        isForced: Boolean = true,
        cause: VpnServiceSessionGate.TeardownCause = VpnServiceSessionGate.TeardownCause.INTERNAL,
    ) {
        if (cause == VpnServiceSessionGate.TeardownCause.USER_STOP) userDisconnectRequested = true
        if (!isStoppingLock.compareAndSet(false, true)) {
            if (cause == VpnServiceSessionGate.TeardownCause.USER_STOP) {
                sessionGate.beginTeardown(VpnServiceSessionGate.TeardownCause.USER_STOP)
            }
            return
        }

        sessionGate.beginTeardown(cause)
        stopSubscriptionMonitor()
        unlockStart()
        isRunning = false
        isConnecting = false

        val tunnel = tun2SocksService
        tun2SocksService = null
        val lantern = if (activeEngineMode == VpnEngineMode.LANTERN) lanternSessionController else null

        // HEV and Xray/Aether belong only to STANDARD_CORE. Lantern has its
        // own sidecar owner and must exit before its handoff channel or TUN
        // descriptors can be released.
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { tunnel?.stopTun2Socks() }
                .onFailure { LogUtil.e(AppConfig.TAG, "StartCore-VPN: HEV shutdown failed", it) }
            runCatching { RootLanSharing.stopClientSharing(this@CoreVpnService) }
                .onFailure { LogUtil.e(AppConfig.TAG, "StartCore-VPN: LAN sharing shutdown failed", it) }

            if (activeEngineMode == VpnEngineMode.LANTERN) {
                if (lantern != null) {
                    var shutdown = lantern.stop()
                    while (shutdown != null && !shutdown.resourcesClosed) {
                        LogUtil.w(
                            AppConfig.TAG,
                            "StartCore-VPN: Lantern sidecar has not confirmed exit; keeping TUN resources open",
                        )
                        delay(1_000L)
                        shutdown = lantern.stop()
                    }
                    if (lanternSessionController === lantern) lanternSessionController = null
                }
            } else {
                runCatching { CoreServiceManager.stopCoreLoopAndAwait(notifyUi = false) }
                    .onSuccess { stopped ->
                        if (!stopped) LogUtil.w(AppConfig.TAG, "StartCore-VPN: one or more native components did not confirm shutdown")
                    }
                    .onFailure { LogUtil.e(AppConfig.TAG, "StartCore-VPN: core shutdown failed", it) }
            }

            if (isForced) {
                closeVpnInterface()
                // Finalize the Gate and promote its pending owner on the main thread.
                // This makes finishTeardown() + validation + startSession() one
                // serialized operation with respect to onStartCommand().
                ContextCompat.getMainExecutor(this@CoreVpnService).execute {
                    if (!isStoppingLock.get()) return@execute
                    val pendingBeforeFinish = sessionGate.pending
                    val next = sessionGate.finishTeardown()
                    isStoppingLock.set(false)

                    if (next != null && isStartStillValid(next)) {
                        LogUtil.i(AppConfig.TAG, "StartCore-VPN: promoting pending session=${next.sessionId}, origin=${next.origin}, recovers=${next.recoversSession}")
                        startSession(next)
                    } else {
                        pendingBeforeFinish?.takeIf { it.sessionId != next?.sessionId }?.let {
                            MmkvManager.retireServiceSession(it.sessionId)
                        }
                        next?.let { MmkvManager.retireServiceSession(it.sessionId) }
                        sessionGate.clearOwner()
                        if (!sessionGate.finishServiceIfIdle()) return@execute
                        MmkvManager.clearActiveServiceSession(activeSessionId)
                        stopSelf(latestStartId)
                    }
                }
            } else {
                isStoppingLock.set(false)
            }
        }
    }

    @Synchronized
    private fun closeVpnInterface() {
        if (!::mInterface.isInitialized || isInterfaceClosed.get()) return
        try {
            mInterface.close()
            isInterfaceClosed.set(true)
            LogUtil.i(AppConfig.TAG, "StartCore-VPN: VPN interface closed")
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to close interface", e)
        }
    }

    fun tryLockStart(): Boolean {
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: tryLockStart: ${isStartingLock.get()}")
        if (isStoppingLock.get()) return false
        return isStartingLock.compareAndSet(false, true)
    }

    fun unlockStart() {
        isStartingLock.set(false)
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: unlockStart")
    }
}
