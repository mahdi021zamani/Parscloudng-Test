package com.v2ray.ang.core

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.contracts.IDialerService
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.OutboundTrafficStat
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.BrowserDialerMode
import com.v2ray.ang.extension.delay
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SubscriptionLicenseRepository
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.service.DialerNativeService
import com.v2ray.ang.service.DialerWebviewService
import com.v2ray.ang.service.NetworkMonitor
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.ProcessFinder
import java.lang.ref.SoftReference
import java.net.InetSocketAddress

object CoreServiceManager {

    private const val AETHER_WARM_UP_MS = 30_000L

    private val coreController: CoreController = CoreNativeManager.newCoreController(CoreCallback())
    private val mMsgReceive = ReceiveMessageHandler()
    @Volatile private var receiverService: Service? = null
    private val stopMutex = Mutex()
    private var currentConfig: ProfileItem? = null
    private var processFinder: XrayProcessFinder? = null
    private var browserDialer: IDialerService? = null
    private var networkMonitor: NetworkMonitor? = null

    /** Owns the Aether readiness wait; a stale wait must not report after a stop or reload. */
    private val aetherScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var aetherWarmUpJob: kotlinx.coroutines.Job? = null

    @Volatile
    private var aetherExitHandled = false

    @Volatile
    private var isReloading = false

    /** Tun descriptor the core was started with, null in the proxy only and root run modes. */
    private var currentVpnInterface: ParcelFileDescriptor? = null

    var serviceControl: SoftReference<ServiceControl>? = null
        set(value) {
            field = value
            val service = value?.get()?.getService()
            CoreNativeManager.initCoreEnv(service)
            if (service != null && processFinder == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                processFinder = XrayProcessFinder(service)
                coreController.registerProcessFinder(processFinder)
            }
        }

    /**
     * Checks if the V2Ray service is running.
     * @return True if the service is running, false otherwise.
     */
    fun isRunning() = coreController.isRunning

    private fun sendSessionStatus(service: Service, what: Int, content: String) {
        val sessionId = serviceControl?.get()?.serviceSessionId?.takeIf { it > 0L }
        MessageHelper.sendMsg2UI(service, what, content, sessionId)
    }

    fun reportCurrentStateToUi() {
        val service = getService() ?: return
        val serviceState = serviceControl?.get()
        val state = when {
            serviceState?.isServiceConnecting == true -> AppConfig.MSG_STATE_CONNECTING
            serviceState?.isServiceRunning == true -> AppConfig.MSG_STATE_RUNNING
            !isRunning() -> AppConfig.MSG_STATE_NOT_RUNNING
            aetherWarmUpJob?.isActive == true -> AppConfig.MSG_STATE_CONNECTING
            else -> AppConfig.MSG_STATE_RUNNING
        }
        sendSessionStatus(service, state, "")
    }

    /**
     * Keep the command receiver registered for the entire service lifetime, not only
     * while the native core is running. STOP must still be delivered during teardown
     * so it can cancel a queued Always-on recovery.
     */
    fun registerServiceReceiver(service: Service) {
        if (receiverService === service) return
        receiverService?.let { previous ->
            runCatching { previous.unregisterReceiver(mMsgReceive) }
        }
        val filter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(service, mMsgReceive, filter, Utils.receiverFlags())
        receiverService = service
    }

    fun unregisterServiceReceiver(service: Service) {
        if (receiverService !== service) return
        try {
            service.unregisterReceiver(mMsgReceive)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to unregister service receiver", e)
        } finally {
            receiverService = null
        }
    }

    /**
     * Stops the active daemon service directly when a subscription is definitively revoked.
     * Called by a manifest receiver running in this same daemon process.
     */
    fun stopActiveServiceForRevokedLicense(): Boolean {
        AetherCoreManager.stop()
        val controller = serviceControl?.get()
        if (controller == null) {
            LogUtil.w(AppConfig.TAG, "Subscription monitor: no active service controller to stop")
            return false
        }
        return try {
            controller.stopService()
            true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Subscription monitor: failed to stop revoked session", e)
            false
        }
    }

    /**
     * Gets the name of the currently running server.
     * @return The name of the running server.
     */
    fun getRunningServerName() = currentConfig?.remarks.orEmpty()

    /**
     * Refer to the official documentation for [registerReceiver](https://developer.android.com/reference/androidx/core/content/ContextCompat#registerReceiver(android.content.Context,android.content.BroadcastReceiver,android.content.IntentFilter,int):
     * `registerReceiver(Context, BroadcastReceiver, IntentFilter, int)`.
     * Starts the V2Ray core service.
     */
    fun startCoreLoop(vpnInterface: ParcelFileDescriptor?): Boolean {
        if (isRunning()) {
            LogUtil.w(AppConfig.TAG, "StartCore-Manager: Core already running")
            return false
        }

        val service = getService()
        if (service == null) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Service is null")
            return false
        }

        // Final daemon-side guard: Android Always-on VPN and other direct service
        // restarts must not bypass the PARSCLOUD entitlement check in LauncherManager.
        if (!SubscriptionLicenseRepository.hasActiveLocalLicense()) {
            val message = service.getString(R.string.simple_license_required)
            LogUtil.w(AppConfig.TAG, "StartCore-Manager: refusing to start without an active local license")
            sendSessionStatus(service, AppConfig.MSG_STATE_START_FAILURE, message)
            NotificationManager.cancelNotification()
            return false
        }

        try {
            doStartCoreLoop(service, vpnInterface)
            return true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: $message", e)
            sendSessionStatus(service, AppConfig.MSG_STATE_START_FAILURE, message)
            NotificationManager.cancelNotification()
            return false
        }
    }

    @Throws(Exception::class)
    private fun doStartCoreLoop(service: Service, vpnInterface: ParcelFileDescriptor?) {
        currentVpnInterface = vpnInterface
        launchCore(service, vpnInterface)
        startNetworkMonitor(service)
    }

    @Throws(Exception::class)
    private fun launchCore(service: Service, vpnInterface: ParcelFileDescriptor?, isReload: Boolean = false) {
        val guid = MmkvManager.getSelectServer() ?: error("No server selected")
        val config = MmkvManager.decodeServerConfig(guid) ?: error("Failed to decode server config")

        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Starting core loop for ${config.remarks}")
        val result = CoreConfigManager.getV2rayConfig(service, guid)
        LogUtil.d(AppConfig.TAG, result.content)
        if (!result.status) {
            error(result.errorMessage.ifBlank { "Failed to get V2Ray config" })
        }

        val aetherCore = result.aetherCore
        if (aetherCore != null) {
            if (!AetherCoreManager.isSupported(service)) {
                error(service.getString(R.string.aether_unsupported_abi))
            }
            AetherCoreManager.refusalOf(aetherCore, result.content)?.let { refusal ->
                LogUtil.w(AppConfig.TAG, "StartCore-Manager: Aether start refused: ${refusal.reason}, guid=$guid")
                error(service.getString(refusal.message, refusal.argument))
            }
        }

        // End any previous Aether session and its warm-up before checking ports or starting Xray.
        cancelAetherWarmUp()
        AetherCoreManager.stop()
        if (aetherCore != null) {
            checkAetherPorts(service, guid, aetherCore, result.content, isReload)
        }

        currentConfig = config
        var tunFd = vpnInterface?.fd ?: 0
        val dialerMode = BrowserDialerMode.from(config.browserDialerMode)
        val dialerAddr = if (dialerMode != null) {
            "127.0.0.1:${Utils.findRandomFreePort()}"
        } else {
            ""
        }
        if (SettingsManager.isUsingHevTun()) {
            tunFd = 0
        }

        NotificationManager.showNotification(currentConfig)
        if (dialerAddr.isNotNullEmpty()) {
            CoreNativeManager.reconcileBrowserDialer(dialerAddr)
        }

        try {
            // Aether dials an inbound owned by Xray. Start Xray first so that inbound is
            // already listening when Aether makes its first outbound connection.
            coreController.startLoop(result.content, tunFd)
            if (!isRunning()) error("Core failed to start")

            if (aetherCore != null) {
                aetherExitHandled = false
                AetherCoreManager.start(service, aetherCore, afterProbes = !isReload) {
                    onAetherExit(guid)
                }
            }
        } catch (e: Exception) {
            if (aetherCore != null) AetherCoreManager.stop()
            throw e
        }

        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }
        when (dialerMode) {
            BrowserDialerMode.OKHTTP -> {
                browserDialer = DialerNativeService()
                browserDialer!!.start(service, dialerAddr)
            }

            BrowserDialerMode.WEBVIEW -> {
                browserDialer = DialerWebviewService()
                browserDialer!!.start(service, dialerAddr)
            }

            else -> {}
        }

        if (aetherCore != null) {
            announceAetherWarmUp(service, guid, isReload)
        } else if (!isReload) {
            sendSessionStatus(service, AppConfig.MSG_STATE_START_SUCCESS, "")
        }
        NotificationManager.startSpeedNotification()
        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core started successfully")
    }

    private fun checkAetherPorts(
        service: Service,
        guid: String,
        aether: AetherCore,
        content: String,
        isReload: Boolean,
    ) {
        val ports = AetherCoreManager.sessionPorts(aether, content)
        val check = AetherCoreManager.checkSessionPorts(
            service,
            aether,
            ports,
            afterProbes = !isReload,
            timeoutMs = AetherCoreManager.PORT_CHECK_WAIT_MS,
        )
        when (check) {
            AetherCoreManager.PortCheck.Free -> Unit
            is AetherCoreManager.PortCheck.Taken -> {
                LogUtil.w(AppConfig.TAG, "StartCore-Manager: Aether port ${check.port} is already in use, guid=$guid")
                error(service.getString(AetherCoreManager.takenMessage(check), check.port))
            }
            is AetherCoreManager.PortCheck.Unchecked -> {
                check.cause?.let {
                    LogUtil.w(AppConfig.TAG, "StartCore-Manager: Aether session port check could not complete, guid=$guid", it)
                } ?: LogUtil.w(AppConfig.TAG, "StartCore-Manager: Aether session port check could not complete without a cause, guid=$guid")
                throw IllegalStateException("The ports of the Aether session could not be checked", check.cause)
            }
        }
    }

    private fun announceAetherWarmUp(service: Service, guid: String, isReload: Boolean) {
        // A network handover reload keeps the VPN service and TUN interface alive.
        // Do not downgrade an already-connected UI to CONNECTING during this internal
        // recovery; report RUNNING again once Aether is listening on the new network.
        if (!isReload) {
            sendSessionStatus(service, AppConfig.MSG_STATE_CONNECTING, "")
        }
        aetherWarmUpJob = aetherScope.launch {
            var listening = false
            while (isActive && !listening && AetherCoreManager.isRunning) {
                listening = AetherCoreManager.awaitListening(AETHER_WARM_UP_MS)
            }
            when (AetherCoreManager.warmUpOutcome(listening, isActive, isRunning())) {
                AetherCoreManager.WarmUpOutcome.ABANDONED -> Unit
                AetherCoreManager.WarmUpOutcome.CORE_EXITED -> onAetherExit(guid)
                AetherCoreManager.WarmUpOutcome.LISTENING -> {
                    sendSessionStatus(
                        service,
                        if (isReload) AppConfig.MSG_STATE_RUNNING else AppConfig.MSG_STATE_START_SUCCESS,
                        "",
                    )
                }
            }
        }
    }

    private fun cancelAetherWarmUp() {
        aetherWarmUpJob?.cancel()
        aetherWarmUpJob = null
    }

    private fun onAetherExit(guid: String) {
        val control = serviceControl?.get() ?: return
        val service = control.getService()
        ContextCompat.getMainExecutor(service).execute {
            if (aetherExitHandled || AetherCoreManager.isRunning || !isRunning() ||
                serviceControl?.get() !== control
            ) return@execute
            aetherExitHandled = true
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Aether core exited while running, guid=$guid")
            sendSessionStatus(
                service,
                AppConfig.MSG_STATE_START_FAILURE,
                AetherCoreManager.stoppedMessage(service),
            )
            control.stopService()
        }
    }

    /**
     * Stops Aether and Xray in order, and reports completion only after both native
     * cores have returned. Callers that own the VPN descriptor can therefore close it
     * after this function completes instead of relying on a fixed sleep.
     */
    suspend fun stopCoreLoopAndAwait(notifyUi: Boolean = true): Boolean = stopMutex.withLock {
        val service = getService()
        cancelAetherWarmUp()

        val aetherStopped = runCatching {
            withContext(Dispatchers.IO) { AetherCoreManager.stopAndWait() }
        }.getOrElse {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Aether shutdown failed", it)
            false
        }
        if (!aetherStopped) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Aether shutdown did not complete within its deadline")
        }

        runCatching { networkMonitor?.unregister() }
            .onFailure { LogUtil.w(AppConfig.TAG, "StartCore-Manager: Failed to unregister network monitor", it) }
        networkMonitor = null
        currentVpnInterface = null

        var xrayStopped = true
        if (isRunning()) {
            try {
                withContext(Dispatchers.IO) {
                    coreController.stopLoop()
                }
            } catch (e: Exception) {
                xrayStopped = false
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to stop V2Ray loop", e)
            }
        }

        CoreNativeManager.reconcileBrowserDialer("")
        if (browserDialer != null) {
            runCatching { browserDialer!!.stop() }
                .onFailure { LogUtil.w(AppConfig.TAG, "StartCore-Manager: Failed to stop browser dialer", it) }
            browserDialer = null
        }

        // VPN mode reports STOP_SUCCESS from onDestroy, after its TUN descriptor
        // has also been closed. Other run modes report it here after core shutdown.
        if (notifyUi && service != null) {
            sendSessionStatus(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        }
        NotificationManager.cancelNotification()

        aetherStopped && xrayStopped
    }

    /** Backwards-compatible asynchronous entry point for proxy-only and root services. */
    fun stopCoreLoop(): Boolean {
        if (getService() == null) return false
        CoroutineScope(Dispatchers.IO).launch {
            stopCoreLoopAndAwait()
        }
        return true
    }

    /**
     * Subscribes to upstream network changes for whichever run mode is active.
     * All three services share this manager, so the tunnel recovers from a handover in proxy only
     * and root mode as well, not just behind the VPN interface.
     */
    private fun startNetworkMonitor(service: Service) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (networkMonitor != null) return

        val connectivity = service.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkMonitor = NetworkMonitor(
            connectivity = connectivity,
            onUnderlyingNetworksChanged = { networks -> serviceControl?.get()?.setUnderlyingNetworks(networks) },
            onHandover = { reloadCore() },
        ).also { it.register() }
    }

    /**
     * Restarts the core in place after the upstream network changed: the service, the notification
     * and the VPN interface all stay up, so nothing of this is visible.
     *
     * The config is rebuilt on purpose, outbound server domains are resolved while building it and
     * an address resolved on a network that is gone can be unusable on the new one.
     *
     * @return True if the core is running again.
     */
    private fun reloadCore(): Boolean {
        if (isReloading) return false
        val service = getService() ?: return false
        if (!isRunning()) return false

        return try {
            val tunFd = currentVpnInterface

            isReloading = true
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload start...")

            AetherCoreManager.stop()
            coreController.stopLoop()
            launchCore(service, tunFd, isReload = true)

            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload finished")
            true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to reload core: $message", e)
            sendSessionStatus(service, AppConfig.MSG_STATE_START_FAILURE, message)
            false
        } finally {
            isReloading = false
        }
    }

    /**
     * Queries and resets all outbound traffic counters in one core call.
     * Go side format: tag,direction,value;tag,direction,value;
     */
    fun queryAllOutboundTrafficStats(): List<OutboundTrafficStat> {
        // The stats manager is gone once the core stops, querying it then reaches into freed state.
        if (!isRunning()) return emptyList()

        val payload = coreController.queryAllOutboundTrafficStats()

        val result = ArrayList<OutboundTrafficStat>()

        payload.split(';').forEach { entry ->
            if (entry.isBlank()) return@forEach

            val parts = entry.split(',', limit = 3)
            if (parts.size != 3) return@forEach

            val value = parts[2].toLongOrNull() ?: return@forEach

            result.add(
                OutboundTrafficStat(
                    tag = parts[0],
                    direction = parts[1],
                    value = value,
                )
            )
        }
//        LogUtil.d(AppConfig.TAG, "Queried outbound traffic stats: $result")
        return result
    }

    /**
     * Measures the connection delay for the current V2Ray configuration.
     * Tests with primary URL first, then falls back to alternative URL if needed.
     * Also fetches remote IP information if the delay test was successful.
     */
    private fun measureV2rayDelay() {
        if (!isRunning()) {
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            val service = getService() ?: return@launch
            var time = -1L
            var errorStr = ""

            try {
                time = coreController.measureDelay(SettingsManager.getDelayTestUrl())
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                errorStr = e.message?.substringAfter("\":").orEmpty()
            }
            if (time == -1L) {
                try {
                    time = coreController.measureDelay(SettingsManager.getDelayTestUrl(true))
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                    errorStr = e.message?.substringAfter("\":").orEmpty()
                }
            }

            val endpoint = if (time >= 0) SpeedtestManager.getRemoteIPInfo() else null
            val result = ConnectionTestResult(
                delayMillis = time,
                errorMessage = errorStr,
                country = endpoint?.country,
                ipAddress = endpoint?.ipAddress,
            )
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, result)
        }
    }

    /**
     * Gets the current service instance.
     * @return The current service instance, or null if not available.
     */
    private fun getService(): Service? {
        return serviceControl?.get()?.getService()
    }

    /**
     * Core callback handler implementation for handling V2Ray core events.
     * Handles startup, shutdown, socket protection, and status emission.
     */
    private class CoreCallback : CoreCallbackHandler {
        /**
         * Called when V2Ray core starts up.
         * @return 0 for success, any other value for failure.
         */
        override fun startup(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback startup")
            return 0
        }

        /**
         * Called when V2Ray core shuts down.
         * @return 0 for success, any other value for failure.
         */
        override fun shutdown(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback shutdown")
            return 0
        }

        /**
         * Called when V2Ray core emits status information.
         * @param l Status code.
         * @param s Status message.
         * @return Always returns 0.
         */
        override fun onEmitStatus(l: Long, s: String?): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback onEmitStatus $s")
            return 0
        }
    }

    /**
     * Process finder implementation for Xray core.
     * Uses ConnectivityManager to find the owning UID of a connection based on network parameters.
     */
    private class XrayProcessFinder(context: Context) : ProcessFinder {
        private val cm: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)

        override fun findProcessByConnection(network: String, srcIP: String, srcPort: Long, destIP: String, destPort: Long): Long {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1L
            if (cm == null) return -1L
            val proto = when (network) {
                "tcp" -> OsConstants.IPPROTO_TCP
                "udp" -> OsConstants.IPPROTO_UDP
                else -> return -1L
            }

            if (destIP.isBlank() || destPort == 0L) {
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to :$destPort, (no dest)")
                return -1L
            }

            return try {
                val uid = cm.getConnectionOwnerUid(
                    proto,
                    InetSocketAddress(srcIP, srcPort.toInt()),
                    InetSocketAddress(destIP, destPort.toInt())
                ).toLong()
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid")
                //LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid,${PackageUidResolver.uidToPackageName(uid.toString())}")

                uid
            } catch (_: Exception) {
                -1L
            }
        }
    }

    /**
     * Broadcast receiver for handling messages sent to the service.
     * Handles registration, service control, and screen events.
     */
    private class ReceiveMessageHandler : BroadcastReceiver() {
        /**
         * Handles received broadcast messages.
         * Processes service control messages and screen state changes.
         * @param ctx The context in which the receiver is running.
         * @param intent The intent being received.
         */
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val serviceControl = serviceControl?.get() ?: return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> {
                    val serviceState = serviceControl
                    val state = when {
                        serviceState.isServiceConnecting -> AppConfig.MSG_STATE_CONNECTING
                        serviceState.isServiceRunning -> AppConfig.MSG_STATE_RUNNING
                        isRunning() && aetherWarmUpJob?.isActive == true -> AppConfig.MSG_STATE_CONNECTING
                        isRunning() -> AppConfig.MSG_STATE_RUNNING
                        else -> AppConfig.MSG_STATE_NOT_RUNNING
                    }
                    sendSessionStatus(serviceControl.getService(), state, "")
                }

                AppConfig.MSG_UNREGISTER_CLIENT -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_START -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_STOP -> {
                    val stopSessionId = intent?.getLongExtra(ServiceSessionContract.EXTRA_STOP_SESSION_ID, 0L) ?: 0L
                    if (stopSessionId > 0L) {
                        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Stop requested for session=$stopSessionId")
                        serviceControl.stopService(stopSessionId)
                    } else {
                        LogUtil.w(AppConfig.TAG, "StartCore-Manager: Ignoring unscoped STOP request")
                    }
                }

                AppConfig.MSG_STATE_RESTART -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Restart service")
                    // The UI and daemon run in separate processes, so acknowledge the active
                    // daemon before stopping it instead of relying on possibly stale UI state.
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK

                    val pendingResult = goAsync()
                    CoroutineScope(Dispatchers.Default).launch {
                        try {
                            serviceControl.stopService()
                            delay(500L)
                            LauncherManager.startService(serviceControl.getService())
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }

                AppConfig.MSG_MEASURE_DELAY -> {
                    measureV2rayDelay()
                }
            }

            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen off")
                    NotificationManager.stopSpeedNotification()
                }

                Intent.ACTION_SCREEN_ON -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen on")
                    NotificationManager.startSpeedNotification()
                }
            }
        }
    }
}
