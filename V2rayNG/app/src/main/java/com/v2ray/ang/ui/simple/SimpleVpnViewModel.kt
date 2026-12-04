package com.v2ray.ang.ui.simple

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.core.ServiceSessionContract
import com.v2ray.ang.dto.RealPingEvent
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SimpleVpnRepository
import com.v2ray.ang.handler.SimpleVpnRepository.SimpleServerUiModel
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SubscriptionLicenseRepository
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.service.RealPingWorkerService
import com.v2ray.ang.service.SubscriptionLicenseWorker
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

enum class SimpleConnectionStatus { DISCONNECTED, CONNECTING, CONNECTED }

enum class SimpleVpnProfileTab { WIREGUARD, V2RAY, COMBINED, SERVICES_FOR_IRAN, PERSONAL }

internal fun shouldAcceptSimpleVpnSessionEvent(
    expectedSessionId: Long?,
    activeSessionId: Long,
    eventSessionId: Long,
): Boolean {
    if (eventSessionId <= 0L) return expectedSessionId == null && activeSessionId <= 0L
    return if (activeSessionId > 0L) {
        eventSessionId == activeSessionId
    } else {
        expectedSessionId == null || eventSessionId == expectedSessionId
    }
}

data class SimpleVpnUiState(
    val servers: List<SimpleServerUiModel> = emptyList(),
    val testingGuids: Set<String> = emptySet(),
    val selectedGuid: String? = null,
    /** The actual feed currently shown; V2Ray has two independently cached subtabs. */
    val selectedSourceId: String = SimpleVpnRepository.AETHER_SUB_ID,
    val selectedV2RaySourceId: String = SimpleVpnRepository.SIMPLE_SUB_ID,
    val status: SimpleConnectionStatus = SimpleConnectionStatus.DISCONNECTED,
    val isRefreshing: Boolean = false,
    val refreshingPersonalSubscriptionIds: Set<String> = emptySet(),
    val canConnect: Boolean = false,
    val message: String? = null,
    val licenseDialogVisible: Boolean = false,
    val licenseKeyInput: String = "",
    val isValidatingLicense: Boolean = false,
    val licenseValid: Boolean = false,
    val licenseExpiresAtMillis: Long? = null,
    val personalSubscriptionUsage: SimpleVpnRepository.PersonalSubscriptionUsage? = null,
)

internal fun selectSimpleVpnSourceTab(
    current: SimpleVpnUiState,
    sourceId: String,
    servers: List<SimpleServerUiModel>,
    selectedGuid: String?,
    canConnect: Boolean,
): SimpleVpnUiState? {
    if (sourceId !in setOf(
            SimpleVpnRepository.SIMPLE_SUB_ID,
            SimpleVpnRepository.HAMRAH_SUB_ID,
            SimpleVpnRepository.AETHER_SUB_ID,
            SimpleVpnRepository.COMBINED_SUB_ID,
            SimpleVpnRepository.SERVICES_SUB_ID,
            SimpleVpnRepository.PERSONAL_SUB_ID,
        ) && !sourceId.startsWith("personal_sub_")
    ) return null

    val validSelection = selectedGuid?.takeIf { guid -> servers.any { it.guid == guid } }
    return current.copy(
        selectedSourceId = sourceId,
        selectedV2RaySourceId = if (sourceId == SimpleVpnRepository.SIMPLE_SUB_ID ||
            sourceId == SimpleVpnRepository.HAMRAH_SUB_ID
        ) sourceId else current.selectedV2RaySourceId,
        servers = servers,
        selectedGuid = validSelection,
        canConnect = canConnect && validSelection != null,
        // Keep in-flight ping state for profiles on other tabs; their rows are hidden
        // until the user returns to the owning source.
        testingGuids = current.testingGuids,
        isRefreshing = false,
        message = null,
    )
}

class SimpleVpnViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(SimpleVpnUiState())
    val uiState: StateFlow<SimpleVpnUiState> = _uiState.asStateFlow()

    private val pingWorkers = ConcurrentHashMap<String, RealPingWorkerService>()
    private val pingBatchGuids = ConcurrentHashMap<String, Set<String>>()
    private var refreshJob: Job? = null
    private val personalSubscriptionRefreshJobs = mutableMapOf<String, Job>()
    private var connectValidationJob: Job? = null
    private var expectedServiceSessionId: Long? = null

    private fun stopCurrentService(context: Context) {
        LauncherManager.stopService(context, expectedServiceSessionId)
    }

    private fun canConnectForSource(sourceId: String): Boolean =
        if (sourceId == SimpleVpnRepository.PERSONAL_SUB_ID || sourceId.startsWith("personal_sub_")) {
            SimpleVpnRepository.getPersonalServers(sourceId).isNotEmpty()
        } else {
            SimpleVpnRepository.canConnect(sourceId)
        }

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val safeIntent = intent ?: return
            val key = safeIntent.getIntExtra("key", 0)
            val eventSessionId = safeIntent.getLongExtra(ServiceSessionContract.EXTRA_SESSION_ID, 0L)
            val activeSessionId = MmkvManager.getActiveServiceSession()
            val expectedSessionId = expectedServiceSessionId

            // Accept only the expected request or the session that is still the actual
            // owner. This lets a pending user start coexist with its old tearing-down
            // owner, while rejecting late status from a retired, unrelated session.
            if (!shouldAcceptSimpleVpnSessionEvent(expectedSessionId, activeSessionId, eventSessionId)) return
            if (eventSessionId > 0L &&
                (expectedSessionId == null ||
                    (eventSessionId == activeSessionId &&
                        (expectedSessionId == null ||
                            eventSessionId > expectedSessionId ||
                            MmkvManager.isServiceSessionRetired(expectedSessionId)))
                )
            ) {
                this@SimpleVpnViewModel.expectedServiceSessionId = eventSessionId
            }

            when (key) {
                AppConfig.MSG_STATE_CONNECTING ->
                    _uiState.update { it.copy(status = SimpleConnectionStatus.CONNECTING, message = null) }

                AppConfig.MSG_STATE_RUNNING ->
                    _uiState.update { it.copy(status = SimpleConnectionStatus.CONNECTED) }

                AppConfig.MSG_STATE_START_SUCCESS ->
                    _uiState.update {
                        it.copy(status = SimpleConnectionStatus.CONNECTED, message = null)
                    }

                AppConfig.MSG_STATE_NOT_RUNNING ->
                    _uiState.update { state ->
                        state.selectedGuid?.takeIf { MmkvManager.decodeServerConfig(it) != null }?.let(MmkvManager::setSelectServer)
                        if (eventSessionId == 0L || expectedServiceSessionId == eventSessionId) {
                            this@SimpleVpnViewModel.expectedServiceSessionId = null
                        }
                        state.copy(status = SimpleConnectionStatus.DISCONNECTED, message = null)
                    }

                AppConfig.MSG_STATE_STOP_SUCCESS -> {
                    val stopNotice = safeIntent.getStringExtra("content")?.takeIf { it.isNotBlank() }
                    _uiState.update { state ->
                        state.selectedGuid?.takeIf { MmkvManager.decodeServerConfig(it) != null }?.let(MmkvManager::setSelectServer)
                        if (eventSessionId == 0L || expectedServiceSessionId == eventSessionId) {
                            this@SimpleVpnViewModel.expectedServiceSessionId = null
                        }
                        state.copy(status = SimpleConnectionStatus.DISCONNECTED, message = stopNotice)
                    }
                }

                AppConfig.MSG_STATE_START_FAILURE ->
                    _uiState.update { state ->
                        state.selectedGuid?.takeIf { MmkvManager.decodeServerConfig(it) != null }?.let(MmkvManager::setSelectServer)
                        if (eventSessionId == 0L || expectedServiceSessionId == eventSessionId) {
                            this@SimpleVpnViewModel.expectedServiceSessionId = null
                        }
                        state.copy(
                            status = SimpleConnectionStatus.DISCONNECTED,
                            message = getApplication<Application>().getString(R.string.simple_connect_failed),
                        )
                    }
            }
        }
    }

    init {
        ContextCompat.registerReceiver(
            application,
            serviceReceiver,
            IntentFilter(AppConfig.BROADCAST_ACTION_ACTIVITY),
            Utils.receiverFlags()
        )
        MessageHelper.sendMsg2Service(application, AppConfig.MSG_REGISTER_CLIENT, "")

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                SettingsManager.initAssets(application, application.assets)
            }
            loadLocalState()

            when (val storedResult = withContext(Dispatchers.IO) {
                SubscriptionLicenseRepository.readStoredLicense()
            }) {
                is SubscriptionLicenseRepository.StoredLicenseReadResult.Found -> {
                    val storedLicense = storedResult.license
                    _uiState.update { it.copy(licenseExpiresAtMillis = storedLicense.expiresAtMillis) }
                    SubscriptionLicenseWorker.schedule(application)
                    // Restore entitlement state only. Do not refresh feeds or run ping
                    // tests on app launch/resume; users explicitly control refresh.
                    validateStoredLicense(storedLicense.key, showDialogOnFailure = false)
                }
                is SubscriptionLicenseRepository.StoredLicenseReadResult.Missing -> {
                    // Do not start feed refresh before the first license is entered.
                    _uiState.update { it.copy(licenseDialogVisible = true) }
                }
                is SubscriptionLicenseRepository.StoredLicenseReadResult.Unreadable -> {
                    LogUtil.e(AppConfig.TAG, "Subscription monitor: saved license unreadable during startup; preserving current entitlement state (${storedResult.reason})")
                    _uiState.update {
                        it.copy(message = application.getString(R.string.simple_license_network_error))
                    }
                }
            }
        }

        // Enforce the offline window using boot-scoped monotonic time.
        // When it expires, keep retrying the server validation while the app is
        // alive so restored connectivity can unlock the UI without an app resume.
        // A wall-clock change cannot extend the local grant.
        viewModelScope.launch {
            while (isActive) {
                delay(30_000)
                val state = _uiState.value
                when (val storedResult = withContext(Dispatchers.IO) {
                    SubscriptionLicenseRepository.readStoredLicense()
                }) {
                    is SubscriptionLicenseRepository.StoredLicenseReadResult.Found -> {
                        val stored = storedResult.license
                        val offlineAccess = withContext(Dispatchers.IO) {
                            SubscriptionLicenseRepository.hasOfflineAccess(stored)
                        }
                        if (state.licenseValid && !offlineAccess) {
                            LogUtil.w(AppConfig.TAG, "Subscription monitor: offline entitlement unavailable; locking app UI")
                            _uiState.update {
                                it.copy(
                                    licenseValid = false,
                                    canConnect = false,
                                    licenseDialogVisible = true,
                                    message = getApplication<Application>().getString(R.string.simple_license_network_error),
                                )
                            }
                        } else if (!state.licenseValid && !offlineAccess &&
                            !_uiState.value.isValidatingLicense
                        ) {
                            // A successful online validation is required to restore access.
                            LogUtil.i(AppConfig.TAG, "Subscription monitor: retrying online validation for locked license")
                            validateStoredLicense(stored.key, showDialogOnFailure = true)
                        }
                    }
                    is SubscriptionLicenseRepository.StoredLicenseReadResult.Missing -> {
                        if (state.licenseValid) {
                            LogUtil.w(AppConfig.TAG, "Subscription monitor: stored entitlement is missing; locking app UI")
                            _uiState.update {
                                it.copy(
                                    licenseValid = false,
                                    canConnect = false,
                                    licenseDialogVisible = true,
                                    message = getApplication<Application>().getString(R.string.simple_license_network_error),
                                )
                            }
                        }
                    }
                    is SubscriptionLicenseRepository.StoredLicenseReadResult.Unreadable -> {
                        // Do not convert a temporary Keystore/MMKV failure into a false expiry.
                        LogUtil.e(AppConfig.TAG, "Subscription monitor: unable to read local entitlement; retrying next cycle (${storedResult.reason})")
                    }
                }
            }
        }
    }

    /**
     * Re-check the saved entitlement whenever the app returns to the foreground.
     * This makes revocations take effect on resume instead of waiting for a user
     * action or the best-effort periodic WorkManager check.
     */
    fun onAppResumed() {
        ImportDiagnosticLog.record(getApplication(), "VM onAppResumed validating=${_uiState.value.isValidatingLicense}")
        if (_uiState.value.isValidatingLicense) {
            ImportDiagnosticLog.record(getApplication(), "VM onAppResumed skipped validation already running")
            return
        }

        // Start the resume check before any disk I/O. If the offline grace expired
        // while the app was backgrounded, do not briefly render the stale dialog
        // while an online validation is already about to restore the entitlement.
        // Keep the dialog visible for a first launch where no saved expiry exists.
        _uiState.update {
            it.copy(
                isValidatingLicense = true,
                licenseDialogVisible = if (it.licenseExpiresAtMillis != null || it.licenseValid) {
                    false
                } else {
                    it.licenseDialogVisible
                },
            )
        }

        viewModelScope.launch {
            when (val storedResult = withContext(Dispatchers.IO) {
                SubscriptionLicenseRepository.readStoredLicense()
            }) {
                is SubscriptionLicenseRepository.StoredLicenseReadResult.Found -> {
                    validateStoredLicense(storedResult.license.key, showDialogOnFailure = true)
                }
                is SubscriptionLicenseRepository.StoredLicenseReadResult.Missing -> {
                    _uiState.update {
                        it.copy(
                            isValidatingLicense = false,
                            licenseValid = false,
                            canConnect = false,
                            licenseDialogVisible = true,
                        )
                    }
                }
                is SubscriptionLicenseRepository.StoredLicenseReadResult.Unreadable -> {
                    LogUtil.e(AppConfig.TAG, "Subscription monitor: resume license read failed; preserving existing UI entitlement (${storedResult.reason})")
                    _uiState.update {
                        it.copy(
                            isValidatingLicense = false,
                            message = getApplication<Application>().getString(R.string.simple_license_network_error),
                        )
                    }
                }
            }
            // Feed refresh remains user-driven. License validation on resume must
            // not unexpectedly refresh whichever protocol tab happens to be selected.
        }
    }

    private fun loadLocalState() {
        SimpleVpnRepository.ensureSubscriptions()
        val requestedSourceId = _uiState.value.selectedSourceId
        val sourceId = if (requestedSourceId == SimpleVpnRepository.PERSONAL_SUB_ID &&
            SimpleVpnRepository.getPersonalServers().isEmpty()
        ) SimpleVpnRepository.AETHER_SUB_ID else requestedSourceId
        refreshJob?.cancel()
        refreshJob = null
        val servers = if (sourceId == SimpleVpnRepository.PERSONAL_SUB_ID || sourceId.startsWith("personal_sub_")) {
            SimpleVpnRepository.getPersonalServers(sourceId)
        } else SimpleVpnRepository.getServersForSource(sourceId)
        val selected = MmkvManager.getSelectServer(sourceId)
            ?.takeIf { guid -> servers.any { it.guid == guid } }
            ?: servers.firstOrNull()?.guid
        selected?.let { MmkvManager.setSelectServer(it, sourceId) }
        val activeGuid = MmkvManager.getSelectServer()
        if (!CoreServiceManager.isRunning() &&
            (activeGuid.isNullOrBlank() || MmkvManager.decodeServerConfig(activeGuid) == null)
        ) {
            selected?.let(MmkvManager::setSelectServer)
        }
        _uiState.update {
            it.copy(
                selectedSourceId = sourceId,
                personalSubscriptionUsage = SimpleVpnRepository.getPersonalSubscriptionUsage(sourceId),
                servers = servers,
                selectedGuid = selected,
                canConnect = canConnectForSource(sourceId) && _uiState.value.licenseValid,
            )
        }
    }

    fun onSelectProfile(tab: SimpleVpnProfileTab) {
        val sourceId = when (tab) {
            SimpleVpnProfileTab.WIREGUARD -> SimpleVpnRepository.AETHER_SUB_ID
            SimpleVpnProfileTab.V2RAY -> _uiState.value.selectedV2RaySourceId
            SimpleVpnProfileTab.COMBINED -> SimpleVpnRepository.COMBINED_SUB_ID
            SimpleVpnProfileTab.SERVICES_FOR_IRAN -> SimpleVpnRepository.SERVICES_SUB_ID
            SimpleVpnProfileTab.PERSONAL -> SimpleVpnRepository.PERSONAL_SUB_ID
        }
        onSelectSource(sourceId)
    }

    fun onSelectV2RaySubtab(sourceId: String) {
        if (_uiState.value.status == SimpleConnectionStatus.CONNECTING) return
        if (sourceId != SimpleVpnRepository.SIMPLE_SUB_ID &&
            sourceId != SimpleVpnRepository.HAMRAH_SUB_ID
        ) return
        val isV2RayVisible = _uiState.value.selectedSourceId == SimpleVpnRepository.SIMPLE_SUB_ID ||
            _uiState.value.selectedSourceId == SimpleVpnRepository.HAMRAH_SUB_ID
        _uiState.update { it.copy(selectedV2RaySourceId = sourceId) }
        if (isV2RayVisible) onSelectSource(sourceId)
    }

    fun onSelectSource(sourceId: String) {
        if (_uiState.value.status == SimpleConnectionStatus.CONNECTING) return
        if (sourceId !in setOf(
                SimpleVpnRepository.SIMPLE_SUB_ID,
                SimpleVpnRepository.HAMRAH_SUB_ID,
                SimpleVpnRepository.AETHER_SUB_ID,
                SimpleVpnRepository.COMBINED_SUB_ID,
                SimpleVpnRepository.SERVICES_SUB_ID,
                SimpleVpnRepository.PERSONAL_SUB_ID,
            ) && !sourceId.startsWith("personal_sub_")
        ) return
        refreshJob?.cancel()
        refreshJob = null
        // Keep the current ping batch alive while the user browses another source.
        val servers = if (sourceId == SimpleVpnRepository.PERSONAL_SUB_ID || sourceId.startsWith("personal_sub_")) {
            SimpleVpnRepository.getPersonalServers(sourceId)
        } else SimpleVpnRepository.getServersForSource(sourceId)
        val selected = MmkvManager.getSelectServer(sourceId)
            ?.takeIf { guid -> servers.any { it.guid == guid } }
            ?: servers.firstOrNull()?.guid
        selected?.let {
            MmkvManager.setSelectServer(it, sourceId)
            if (_uiState.value.status == SimpleConnectionStatus.DISCONNECTED) {
                MmkvManager.setSelectServer(it)
            }
        }
        val current = _uiState.value
        val next = selectSimpleVpnSourceTab(
            current = current,
            sourceId = sourceId,
            servers = servers,
            selectedGuid = selected,
            canConnect = (if (sourceId == SimpleVpnRepository.PERSONAL_SUB_ID) servers.isNotEmpty() else canConnectForSource(sourceId)) && current.licenseValid,
        ) ?: return
        _uiState.value = next.copy(
            personalSubscriptionUsage = SimpleVpnRepository.getPersonalSubscriptionUsage(sourceId),
        )
    }


    fun importPersonalConfig(content: String) {
        val normalized = content.trim()
        ImportDiagnosticLog.record(getApplication(), "VM import requested chars=${normalized.length} lines=${normalized.lineSequence().count()}")
        LogUtil.w(message = "IMPORT_TRACE VM import requested chars=${normalized.length} lines=${normalized.lineSequence().count()}")
        if (normalized.isBlank()) {
            _uiState.update { it.copy(message = "متن کانفیگ خالی است") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                ImportDiagnosticLog.record(getApplication(), "VM worker started thread=${Thread.currentThread().name}")
                LogUtil.w(message = "IMPORT_TRACE VM worker started")
                val subscriptionUrls = normalized.lineSequence().map { it.trim() }
                    .filter { Utils.isValidSubUrl(it) }.distinct().toList()
                val configLines = normalized.lineSequence().map { it.trim() }
                    .filter { it.isNotEmpty() && !Utils.isValidSubUrl(it) }.joinToString("\n")
                ImportDiagnosticLog.record(getApplication(), "VM classified subscriptions=${subscriptionUrls.size} configLines=${configLines.lineSequence().count()}")
                LogUtil.w(message = "IMPORT_TRACE VM classified subscriptions=${subscriptionUrls.size} configLines=${configLines.lineSequence().count()}")
                var imported = 0
                var lastImportedSubscriptionId: String? = null
                ImportDiagnosticLog.record(getApplication(), "VM subscription index read started")
                val existingPersonalSubscriptions = MmkvManager.decodeSubscriptions()
                    .filter { it.guid.startsWith("personal_sub_") }
                ImportDiagnosticLog.record(getApplication(), "VM subscription index read finished count=${existingPersonalSubscriptions.size}")
                subscriptionUrls.forEachIndexed { index, url ->
                    ImportDiagnosticLog.record(getApplication(), "VM subscription item started index=$index")
                    val existing = existingPersonalSubscriptions.firstOrNull { it.subscription.url == url }
                    if (existing != null) {
                        lastImportedSubscriptionId = existing.guid
                        ImportDiagnosticLog.record(getApplication(), "VM subscription item already exists index=$index")
                        return@forEachIndexed
                    }
                    val id = "personal_sub_" + Utils.getUuid()
                    val item = SubscriptionItem(
                        remarks = SimpleVpnRepository.personalSubscriptionName(url),
                        url = url,
                        enabled = true,
                        autoUpdate = false,
                    )
                    ImportDiagnosticLog.record(getApplication(), "VM subscription metadata prepared index=$index")
                    MmkvManager.encodeSubscription(id, item)
                    ImportDiagnosticLog.record(getApplication(), "VM subscription metadata saved index=$index")
                    val result = com.v2ray.ang.handler.AngConfigManager
                        .updateConfigViaSub(SubscriptionCache(id, item))
                    imported += result.configCount
                    lastImportedSubscriptionId = id
                    ImportDiagnosticLog.record(getApplication(), "VM subscription update finished index=$index configs=${result.configCount} failures=${result.failureCount}")
                }
                if (configLines.isNotBlank()) {
                    ImportDiagnosticLog.record(getApplication(), "VM manual config parse started")
                    val manualCount = com.v2ray.ang.handler.AngConfigManager.importBatchConfigWithoutSubscriptions(
                        configLines, SimpleVpnRepository.PERSONAL_SUB_ID, true
                    )
                    imported += manualCount
                    ImportDiagnosticLog.record(getApplication(), "VM manual config parse finished configs=$manualCount")
                }
                val targetSourceId = if (configLines.isNotBlank()) {
                    SimpleVpnRepository.PERSONAL_SUB_ID
                } else {
                    lastImportedSubscriptionId ?: SimpleVpnRepository.PERSONAL_SUB_ID
                }
                ImportDiagnosticLog.record(getApplication(), "VM storage finished imported=$imported target=$targetSourceId")
                LogUtil.w(message = "IMPORT_TRACE VM storage finished imported=$imported targetSource=$targetSourceId")
                withContext(Dispatchers.Main) {
                    ImportDiagnosticLog.record(getApplication(), "VM UI model read started target=$targetSourceId")
                    val servers = SimpleVpnRepository.getPersonalServers(targetSourceId)
                    ImportDiagnosticLog.record(getApplication(), "VM UI model read finished servers=${servers.size}")
                    val selected = MmkvManager.getSelectServer(targetSourceId)
                        ?.takeIf { guid -> servers.any { it.guid == guid } } ?: servers.firstOrNull()?.guid
                    ImportDiagnosticLog.record(getApplication(), "VM selection resolved selected=${selected != null}")
                    _uiState.update {
                        it.copy(
                            selectedSourceId = targetSourceId,
                            personalSubscriptionUsage = SimpleVpnRepository.getPersonalSubscriptionUsage(targetSourceId),
                            servers = servers,
                            selectedGuid = selected,
                            canConnect = servers.isNotEmpty() && it.licenseValid,
                            message = if (imported > 0) "$imported مورد شخصی اضافه شد" else "لینک یا کانفیگ قابل شناسایی نیست",
                        )
                    }
                    ImportDiagnosticLog.record(getApplication(), "VM state published")
                    selected?.let {
                        MmkvManager.setSelectServer(it, targetSourceId)
                        ImportDiagnosticLog.record(getApplication(), "VM source selection saved")
                        if (_uiState.value.status == SimpleConnectionStatus.DISCONNECTED) {
                            MmkvManager.setSelectServer(it)
                            ImportDiagnosticLog.record(getApplication(), "VM active selection saved")
                        }
                    }
                    ImportDiagnosticLog.record(getApplication(), "VM UI published servers=${servers.size} selected=${selected != null}")
                    LogUtil.w(message = "IMPORT_TRACE VM UI published servers=${servers.size} selected=${selected != null}")
                }
            } catch (error: Exception) {
                val frames = error.stackTrace.take(16).joinToString(" <- ") {
                    "${it.className}.${it.methodName}(${it.fileName}:${it.lineNumber})"
                }
                ImportDiagnosticLog.record(
                    getApplication(),
                    "VM import failed type=${error.javaClass.name} message=${error.message?.take(240)} thread=${Thread.currentThread().name} frames=$frames"
                )
                throw error
            }
        }
    }

    fun deletePersonalConfig(guid: String) {
        if (MmkvManager.isCentralProfile(guid)) return
        val profileSubId = MmkvManager.decodeServerConfig(guid)?.subscriptionId ?: return
        val stateBeforeDelete = _uiState.value
        MmkvManager.removeServers(listOf(guid), profileSubId)

        val remainingInSubscription = MmkvManager.decodeServerList(profileSubId)
            .mapNotNull(MmkvManager::decodeServerConfig)
        if (remainingInSubscription.isEmpty() && profileSubId.startsWith("personal_sub_")) {
            personalSubscriptionRefreshJobs.remove(profileSubId)?.cancel()
            cancelPingWorker(profileSubId)
            MmkvManager.removeSubscription(profileSubId)
        }

        val isDeletingActivePersonalSource =
            stateBeforeDelete.selectedSourceId == profileSubId &&
                (profileSubId == SimpleVpnRepository.PERSONAL_SUB_ID ||
                    profileSubId.startsWith("personal_sub_"))
        val nextSourceId = if (isDeletingActivePersonalSource &&
            MmkvManager.decodeServerList(profileSubId).isEmpty()
        ) {
            SimpleVpnRepository.getPersonalSubscriptionTabs().firstOrNull()?.id
                ?: if (SimpleVpnRepository.getPersonalServers().isNotEmpty()) {
                    SimpleVpnRepository.PERSONAL_SUB_ID
                } else {
                    SimpleVpnRepository.AETHER_SUB_ID
                }
        } else {
            stateBeforeDelete.selectedSourceId
        }

        // Resolve the destination list before publishing a single coherent UI state.
        // This avoids briefly switching to WireGuard with an empty list while the
        // tab's normal selection callback reloads its cached profiles.
        val destinationServers = when {
            nextSourceId == SimpleVpnRepository.PERSONAL_SUB_ID ||
                nextSourceId.startsWith("personal_sub_") ->
                SimpleVpnRepository.getPersonalServers(nextSourceId)
            nextSourceId == stateBeforeDelete.selectedSourceId ->
                SimpleVpnRepository.getServersForSource(nextSourceId)
            else -> SimpleVpnRepository.getServersForSource(nextSourceId)
        }
        val destinationSelected = MmkvManager.getSelectServer(nextSourceId)
            ?.takeIf { selectedGuid -> destinationServers.any { it.guid == selectedGuid } }
            ?: destinationServers.firstOrNull()?.guid

        destinationSelected?.let { selectedGuid ->
            MmkvManager.setSelectServer(selectedGuid, nextSourceId)
            if (stateBeforeDelete.status == SimpleConnectionStatus.DISCONNECTED) {
                MmkvManager.setSelectServer(selectedGuid)
            }
        }

        _uiState.update { current ->
            if (current.selectedSourceId != stateBeforeDelete.selectedSourceId) {
                // A user navigation happened while this operation was being prepared.
                current.copy(message = "کانفیگ حذف شد")
            } else {
                current.copy(
                    selectedSourceId = nextSourceId,
                    servers = destinationServers,
                    selectedGuid = destinationSelected,
                    canConnect = canConnectForSource(nextSourceId) && current.licenseValid,
                    testingGuids = current.testingGuids - guid,
                    message = "کانفیگ حذف شد",
                )
            }
        }
    }

    /** Refreshes exactly one user-owned subscription without touching sibling groups. */
    fun refreshPersonalSubscription(subscriptionId: String) {
        if (!subscriptionId.startsWith("personal_sub_")) return
        if (personalSubscriptionRefreshJobs[subscriptionId]?.isActive == true) return
        val subscription = MmkvManager.decodeSubscription(subscriptionId)
        if (subscription == null) {
            _uiState.update { it.copy(message = getApplication<Application>().getString(R.string.import_subscription_failure)) }
            return
        }

        _uiState.update {
            it.copy(
                refreshingPersonalSubscriptionIds = it.refreshingPersonalSubscriptionIds + subscriptionId,
                message = null,
            )
        }
        val job = viewModelScope.launch(Dispatchers.IO) {
            val count = try {
                com.v2ray.ang.handler.AngConfigManager
                    .updateConfigViaSub(SubscriptionCache(subscriptionId, subscription)).configCount
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Personal subscription refresh failed for $subscriptionId", e)
                -1
            }
            val servers = SimpleVpnRepository.getPersonalServers(subscriptionId)
            withContext(Dispatchers.Main) {
                _uiState.update { state ->
                    state.copy(
                        personalSubscriptionUsage = if (state.selectedSourceId == subscriptionId) {
                            SimpleVpnRepository.getPersonalSubscriptionUsage(subscriptionId)
                        } else state.personalSubscriptionUsage,
                        servers = if (state.selectedSourceId == subscriptionId) servers else state.servers,
                        selectedGuid = if (state.selectedSourceId == subscriptionId) {
                            state.selectedGuid?.takeIf { guid -> servers.any { it.guid == guid } }
                                ?: servers.firstOrNull()?.guid
                        } else state.selectedGuid,
                        refreshingPersonalSubscriptionIds = state.refreshingPersonalSubscriptionIds - subscriptionId,
                        canConnect = if (state.selectedSourceId == subscriptionId) {
                            servers.isNotEmpty() && state.licenseValid
                        } else state.canConnect,
                        message = getApplication<Application>().getString(
                            when {
                                count < 0 -> R.string.toast_failure
                                count > 0 -> R.string.toast_success
                                else -> R.string.toast_none_data
                            }
                        ),
                    )
                }
            }
        }
        personalSubscriptionRefreshJobs[subscriptionId] = job
        job.invokeOnCompletion { personalSubscriptionRefreshJobs.remove(subscriptionId, job) }
    }

    /** Deletes only one personal subscription and all profiles indexed under its ID. */
    fun deletePersonalSubscription(subscriptionId: String) {
        if (!subscriptionId.startsWith("personal_sub_")) return
        personalSubscriptionRefreshJobs.remove(subscriptionId)?.cancel()
        val removedGuids = MmkvManager.decodeServerList(subscriptionId).toSet()
        MmkvManager.removeSubscription(subscriptionId)
        val state = _uiState.value
        val remainingTabs = SimpleVpnRepository.getPersonalSubscriptionTabs()
        val nextSourceId = if (state.selectedSourceId == subscriptionId) {
            if (MmkvManager.decodeServerList(SimpleVpnRepository.PERSONAL_SUB_ID).any {
                    MmkvManager.decodeServerConfig(it) != null
                }) {
                SimpleVpnRepository.PERSONAL_SUB_ID
            } else {
                // If the last URL subscription is deleted and there are no manual
                // profiles, return to the real WireGuard source, not the hidden
                // empty manual tab (whose visual index is also zero).
                remainingTabs.firstOrNull()?.id ?: SimpleVpnRepository.AETHER_SUB_ID
            }
        } else state.selectedSourceId
        val servers = when {
            nextSourceId == SimpleVpnRepository.PERSONAL_SUB_ID ||
                nextSourceId.startsWith("personal_sub_") ->
                SimpleVpnRepository.getPersonalServers(nextSourceId)
            nextSourceId == state.selectedSourceId -> state.servers
            else -> SimpleVpnRepository.getServersForSource(nextSourceId)
        }
        val selected = if (nextSourceId == state.selectedSourceId) {
            state.selectedGuid?.takeIf { it !in removedGuids && servers.any { server -> server.guid == it } }
                ?: servers.firstOrNull()?.guid
        } else {
            MmkvManager.getSelectServer(nextSourceId)
                ?.takeIf { guid -> servers.any { server -> server.guid == guid } }
                ?: servers.firstOrNull()?.guid
        }
        cancelPingWorker(subscriptionId)
        _uiState.update {
            it.copy(
                selectedSourceId = nextSourceId,
                servers = if (it.selectedSourceId == subscriptionId) servers else it.servers,
                selectedGuid = if (it.selectedSourceId == subscriptionId) selected else it.selectedGuid,
                testingGuids = it.testingGuids - removedGuids,
                refreshingPersonalSubscriptionIds = it.refreshingPersonalSubscriptionIds - subscriptionId,
                canConnect = if (it.selectedSourceId == subscriptionId) {
                    canConnectForSource(nextSourceId) && it.licenseValid
                } else it.canConnect,
                message = getApplication<Application>().getString(R.string.toast_success),
            )
        }
        // Other personal groups keep their ping workers running.
    }

    fun onSelectServer(guid: String) {
        val state = _uiState.value
        val sourceId = state.selectedSourceId
        if (state.servers.none { it.guid == guid }) return
        MmkvManager.setSelectServer(guid, sourceId)
        if (state.status == SimpleConnectionStatus.DISCONNECTED) {
            MmkvManager.setSelectServer(guid)
        }
        _uiState.update { it.copy(selectedGuid = guid) }
    }

    fun dismissMessage() {
        _uiState.update { it.copy(message = null) }
    }

    fun onRefresh() {
        if (_uiState.value.isRefreshing) return
        if (_uiState.value.selectedSourceId.startsWith("personal_sub_")) {
            refreshPersonalSubscription(_uiState.value.selectedSourceId)
            return
        }
        if (_uiState.value.selectedSourceId == SimpleVpnRepository.PERSONAL_SUB_ID) {
            _uiState.update { it.copy(isRefreshing = true, message = null) }
            refreshJob = viewModelScope.launch(Dispatchers.IO) {
                val count = SimpleVpnRepository.refreshPersonalSubscriptions()
                val servers = SimpleVpnRepository.getPersonalServers()
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            servers = servers,
                            selectedGuid = it.selectedGuid?.takeIf { guid -> servers.any { s -> s.guid == guid } }
                                ?: servers.firstOrNull()?.guid,
                            isRefreshing = false,
                            canConnect = servers.isNotEmpty() && it.licenseValid,
                            message = if (count > 0) "$count کانفیگ شخصی به‌روزرسانی شد" else "اشتراک شخصی به‌روزرسانی نشد",
                        )
                    }
                }
            }
            return
        }
        val requestedSourceId = _uiState.value.selectedSourceId
        _uiState.update { it.copy(isRefreshing = true, message = null) }

        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            when (val outcome = SimpleVpnRepository.refresh(app, requestedSourceId)) {
                is SimpleVpnRepository.RefreshOutcome.Updated -> {
                    val sourceId = requestedSourceId
                    val servers = SimpleVpnRepository.getServersForSource(sourceId)
                    val sourceGuids = servers.map { it.guid }
                    val selected = MmkvManager.getSelectServer(sourceId)
                        ?.takeIf { guid -> servers.any { it.guid == guid } }
                        ?: servers.firstOrNull()?.guid
                    val aetherFailure = outcome.aetherFailure.takeIf {
                        sourceId in setOf(
                            SimpleVpnRepository.AETHER_SUB_ID,
                            SimpleVpnRepository.COMBINED_SUB_ID,
                        ) && servers.isEmpty()
                    }
                    val aetherMessageId = when (aetherFailure) {
                        SimpleVpnRepository.AetherFailure.LICENSE_MISSING -> R.string.simple_aether_license_required
                        SimpleVpnRepository.AetherFailure.LICENSE_EXPIRED -> R.string.simple_aether_license_expired
                        SimpleVpnRepository.AetherFailure.UNAUTHORIZED -> R.string.simple_aether_license_rejected
                        SimpleVpnRepository.AetherFailure.HTTP_ERROR,
                        SimpleVpnRepository.AetherFailure.NETWORK_ERROR,
                        SimpleVpnRepository.AetherFailure.INVALID_CONTENT -> R.string.simple_network_error_no_cache
                        null -> null
                    }
                    val needsLicenseDialog = aetherFailure == SimpleVpnRepository.AetherFailure.LICENSE_MISSING ||
                        aetherFailure == SimpleVpnRepository.AetherFailure.LICENSE_EXPIRED ||
                        aetherFailure == SimpleVpnRepository.AetherFailure.UNAUTHORIZED
                    withContext(Dispatchers.Main) {
                        _uiState.update { state ->
                            if (state.selectedSourceId != sourceId) {
                                state.copy(
                                    isRefreshing = false,
                                    canConnect = canConnectForSource(state.selectedSourceId) && state.licenseValid,
                                )
                            } else {
                                selected?.let {
                                    MmkvManager.setSelectServer(it, sourceId)
                                    if (state.status == SimpleConnectionStatus.DISCONNECTED) {
                                        MmkvManager.setSelectServer(it)
                                    }
                                }
                                state.copy(
                                    servers = servers,
                                    selectedGuid = selected,
                                    canConnect = canConnectForSource(sourceId) && state.licenseValid,
                                    message = aetherMessageId?.let(app::getString),
                                    // A normal feed refresh must not dismiss an already
                                    // visible first-run/license prompt. Only explicit
                                    // entitlement failures may force it open.
                                    licenseDialogVisible = state.licenseDialogVisible || needsLicenseDialog,
                                )
                            }
                        }
                    }
                }

                SimpleVpnRepository.RefreshOutcome.EmptiedByServer -> withContext(Dispatchers.Main) {
                    _uiState.update { state ->
                        if (state.selectedSourceId != requestedSourceId) {
                            state.copy(
                                isRefreshing = false,
                                canConnect = canConnectForSource(state.selectedSourceId) && state.licenseValid,
                            )
                        } else {
                            state.copy(
                                servers = emptyList(),
                                selectedGuid = null,
                                canConnect = false,
                                isRefreshing = false,
                                // The refresh may target a different tab than the running VPN.
                                // The service receiver alone reports an actual disconnect.
                                message = app.getString(R.string.simple_no_servers_available),
                            )
                        }
                    }
                }

                SimpleVpnRepository.RefreshOutcome.KeepingCacheAfterNetworkError -> withContext(Dispatchers.Main) {
                    _uiState.update { state ->
                        state.copy(
                            isRefreshing = false,
                            canConnect = canConnectForSource(state.selectedSourceId) && state.licenseValid,
                            message = if (state.selectedSourceId == requestedSourceId)
                                app.getString(R.string.simple_network_error_using_cache) else null,
                        )
                    }
                }

                is SimpleVpnRepository.RefreshOutcome.CacheUnavailableAfterNetworkError -> withContext(Dispatchers.Main) {
                    val messageId = when (outcome.aetherFailure) {
                        SimpleVpnRepository.AetherFailure.LICENSE_MISSING -> R.string.simple_aether_license_required
                        SimpleVpnRepository.AetherFailure.LICENSE_EXPIRED -> R.string.simple_aether_license_expired
                        SimpleVpnRepository.AetherFailure.UNAUTHORIZED -> R.string.simple_aether_license_rejected
                        SimpleVpnRepository.AetherFailure.HTTP_ERROR,
                        SimpleVpnRepository.AetherFailure.NETWORK_ERROR,
                        SimpleVpnRepository.AetherFailure.INVALID_CONTENT,
                        null -> R.string.simple_network_error_no_cache
                    }
                    _uiState.update { state ->
                        if (state.selectedSourceId != requestedSourceId) {
                            state.copy(
                                isRefreshing = false,
                                canConnect = canConnectForSource(state.selectedSourceId) && state.licenseValid,
                            )
                        } else {
                            state.copy(
                                isRefreshing = false,
                                canConnect = false,
                                // A feed error does not stop an already-running tunnel.
                                status = state.status,
                                message = app.getString(messageId),
                                licenseDialogVisible = state.licenseDialogVisible ||
                                    outcome.aetherFailure == SimpleVpnRepository.AetherFailure.LICENSE_MISSING ||
                                    outcome.aetherFailure == SimpleVpnRepository.AetherFailure.LICENSE_EXPIRED ||
                                    outcome.aetherFailure == SimpleVpnRepository.AetherFailure.UNAUTHORIZED,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun cancelPingWorker(batchId: String? = null) {
        val targets = if (batchId == null) pingWorkers.toMap() else {
            pingWorkers[batchId]?.let { mapOf(batchId to it) }.orEmpty()
        }
        val cancelledGuids = targets.keys.flatMap { id -> pingBatchGuids.remove(id).orEmpty() }.toSet()
        targets.forEach { (id, worker) ->
            if (pingWorkers[id] === worker) pingWorkers.remove(id)
            worker.cancel()
        }
        if (batchId == null) {
            pingBatchGuids.clear()
            _uiState.update { it.copy(testingGuids = emptySet()) }
        } else if (cancelledGuids.isNotEmpty()) {
            val remainingActiveGuids = pingBatchGuids.values.flatten().toSet()
            _uiState.update {
                it.copy(testingGuids = (it.testingGuids - cancelledGuids) + remainingActiveGuids)
            }
        }
    }

    private fun runPingTest(guids: List<String>, batchId: String = "default") {
        cancelPingWorker(batchId)
        val distinctGuids = guids.distinct()
        if (distinctGuids.isEmpty()) {
            _uiState.update {
                it.copy(isRefreshing = false, canConnect = canConnectForSource(it.selectedSourceId) && it.licenseValid)
            }
            return
        }

        val app = getApplication<Application>()
        var worker: RealPingWorkerService? = null
        _uiState.update { it.copy(testingGuids = it.testingGuids + distinctGuids) }
        val newWorker = RealPingWorkerService(
            context = app,
            guids = distinctGuids,
            onEvent = { event ->
                if (pingWorkers[batchId] === worker) handlePingEvent(event, batchId, distinctGuids)
            }
        )
        worker = newWorker
        pingWorkers[batchId] = newWorker
        pingBatchGuids[batchId] = distinctGuids.toSet()
        newWorker.start()
    }

    fun testPersonalSubscriptionPing(subscriptionId: String) {
        if (subscriptionId != SimpleVpnRepository.PERSONAL_SUB_ID &&
            !subscriptionId.startsWith("personal_sub_")
        ) return
        val guids = MmkvManager.decodeServerList(subscriptionId)
            .filter { MmkvManager.decodeServerConfig(it) != null }
        runPingTest(guids, subscriptionId)
    }

    /** Starts a ping batch only after an explicit user action on the current tab. */
    fun testCurrentSourcePing() {
        val state = _uiState.value
        if (state.selectedSourceId == SimpleVpnRepository.PERSONAL_SUB_ID ||
            state.selectedSourceId.startsWith("personal_sub_")
        ) {
            testPersonalSubscriptionPing(state.selectedSourceId)
        } else {
            runPingTest(state.servers.map { it.guid }, "source:${state.selectedSourceId}")
        }
    }

    /** Cancels only the ping batch owned by the selected personal subscription. */
    fun cancelPersonalSubscriptionPing(subscriptionId: String) {
        if (subscriptionId == SimpleVpnRepository.PERSONAL_SUB_ID ||
            subscriptionId.startsWith("personal_sub_")
        ) cancelPingWorker(subscriptionId)
    }

    /** Cancels only the currently selected official source's ping batch. */
    fun cancelCurrentSourcePing() {
        val sourceId = _uiState.value.selectedSourceId
        if (sourceId == SimpleVpnRepository.PERSONAL_SUB_ID || sourceId.startsWith("personal_sub_")) {
            cancelPersonalSubscriptionPing(sourceId)
        } else {
            cancelPingWorker("source:$sourceId")
        }
    }

    fun deleteAllPersonalConfigs() {
        val personalIds = MmkvManager.decodeSubscriptions()
            .map { it.guid }
            .filter { it.startsWith("personal_sub_") }
        val removedGuids = personalIds.flatMap { MmkvManager.decodeServerList(it) }.toSet() +
            MmkvManager.decodeServerList(SimpleVpnRepository.PERSONAL_SUB_ID).toSet()
        personalIds.forEach { id ->
            personalSubscriptionRefreshJobs.remove(id)?.cancel()
            cancelPingWorker(id)
            MmkvManager.removeSubscription(id)
        }
        cancelPingWorker("personal_import")
        cancelPingWorker("personal_all")
        cancelPingWorker(SimpleVpnRepository.PERSONAL_SUB_ID)
        MmkvManager.removeServers(
            MmkvManager.decodeServerList(SimpleVpnRepository.PERSONAL_SUB_ID),
            SimpleVpnRepository.PERSONAL_SUB_ID,
        )
        val servers = SimpleVpnRepository.getPersonalServers()
        _uiState.update { state ->
            val wasOnPersonalSource = state.selectedSourceId == SimpleVpnRepository.PERSONAL_SUB_ID ||
                state.selectedSourceId.startsWith("personal_sub_")
            state.copy(
                selectedSourceId = if (wasOnPersonalSource) SimpleVpnRepository.AETHER_SUB_ID else state.selectedSourceId,
                servers = if (wasOnPersonalSource) SimpleVpnRepository.getServersForSource(SimpleVpnRepository.AETHER_SUB_ID) else state.servers,
                selectedGuid = if (wasOnPersonalSource) {
                    SimpleVpnRepository.getServersForSource(SimpleVpnRepository.AETHER_SUB_ID).firstOrNull()?.guid
                } else state.selectedGuid,
                testingGuids = state.testingGuids - removedGuids,
                refreshingPersonalSubscriptionIds = emptySet(),
                canConnect = if (wasOnPersonalSource) false else state.canConnect,
                message = "همه کانفیگ‌های شخصی حذف شدند",
            )
        }
    }

    private fun handlePingEvent(event: RealPingEvent, batchId: String, batchGuids: List<String>) {
        when (event) {
            is RealPingEvent.Result -> {
                MmkvManager.encodeServerTestDelayMillis(event.guid, event.delayMillis)
                _uiState.update { state ->
                    state.copy(
                        testingGuids = if (pingBatchGuids.any { (id, ids) -> id != batchId && event.guid in ids }) {
                            state.testingGuids
                        } else {
                            state.testingGuids - event.guid
                        },
                        servers = state.servers.map { s ->
                            if (s.guid == event.guid) s.copy(delayMillis = event.delayMillis) else s
                        }
                    )
                }
            }

            is RealPingEvent.Finish -> {
                pingWorkers.remove(batchId)
                pingBatchGuids.remove(batchId)
                val otherActiveGuids = pingBatchGuids.values.flatten().toSet()
                val activeSourceId = _uiState.value.selectedSourceId
                when {
                    batchId.startsWith("source:") -> SimpleVpnRepository.sortByPing()
                    batchId == SimpleVpnRepository.PERSONAL_SUB_ID ||
                        batchId.startsWith("personal_sub_") ->
                        SimpleVpnRepository.sortPersonalSubscriptionByPing(batchId)
                }
                val refreshedServers = if (activeSourceId == SimpleVpnRepository.PERSONAL_SUB_ID ||
                    activeSourceId.startsWith("personal_sub_"))
                    SimpleVpnRepository.getPersonalServers(activeSourceId)
                else SimpleVpnRepository.getServersForSource(activeSourceId)
                _uiState.update { state ->
                    state.copy(
                        servers = refreshedServers,
                        testingGuids = (state.testingGuids - batchGuids.toSet()) + otherActiveGuids,
                        isRefreshing = false,
                        canConnect = canConnectForSource(state.selectedSourceId) && state.licenseValid,
                    )
                }
            }

            is RealPingEvent.Progress -> Unit
        }
    }

    /**
     * Called by the Activity when the user taps Connect/Disconnect.
     * [requestVpnPermission] should run the platform VpnService.prepare() dance and
     * call [confirmConnect] once permission is granted (or immediately, in proxy-only mode).
     */
    fun onToggleConnect(requestVpnPermission: () -> Unit) {
        val state = _uiState.value
        val app = getApplication<Application>()
        if (state.status == SimpleConnectionStatus.CONNECTING) {
            // Cancel pending entitlement validation as well as the service start.
            // Otherwise a late validation response could start the previously selected
            // (possibly unreachable) profile after the user has cancelled.
            connectValidationJob?.cancel()
            connectValidationJob = null
            state.selectedGuid?.let(MmkvManager::setSelectServer)
            stopCurrentService(app)
            _uiState.update {
                it.copy(
                    status = SimpleConnectionStatus.DISCONNECTED,
                    isValidatingLicense = false,
                    canConnect = it.licenseValid && canConnectForSource(it.selectedSourceId),
                )
            }
            return
        }
        if (state.status == SimpleConnectionStatus.CONNECTED) {
            stopCurrentService(app)
            return
        }
        if (!state.licenseValid) {
            _uiState.update { it.copy(licenseDialogVisible = true, message = null) }
            return
        }
        if (!state.canConnect || state.selectedGuid.isNullOrEmpty()) {
            _uiState.update { it.copy(message = app.getString(R.string.simple_no_servers_available)) }
            return
        }
        // Aether probes use the same local listener as a live session. Stop the
        // current batch before launching the daemon so its native process releases
        // the port and identity files first.
        refreshJob?.cancel()
        refreshJob = null
        cancelPingWorker()
        // Validate after the permission prompt, immediately before starting the VPN.
        _uiState.update {
            it.copy(
                status = SimpleConnectionStatus.CONNECTING,
                isRefreshing = false,
                testingGuids = emptySet(),
            )
        }
        requestVpnPermission()
    }

    fun onLicenseKeyInputChanged(value: String) {
        _uiState.update { it.copy(licenseKeyInput = value) }
    }

    fun showLicenseDialog() {
        _uiState.update { it.copy(licenseDialogVisible = true, message = null) }
    }

    fun dismissLicenseDialog() {
        _uiState.update { it.copy(licenseDialogVisible = false) }
    }

    private fun licenseRejectedMessage(status: String): String {
        val app = getApplication<Application>()
        return when (status) {
            "device_limit" -> app.getString(R.string.simple_license_device_limit)
            "device_revoked" -> app.getString(R.string.simple_license_device_revoked)
            else -> app.getString(R.string.simple_license_invalid)
        }
    }

    fun activateLicense() {
        val app = getApplication<Application>()
        val key = _uiState.value.licenseKeyInput.trim()
        if (key.isBlank()) {
            _uiState.update { it.copy(message = app.getString(R.string.simple_license_key_required)) }
            return
        }
        if (_uiState.value.isValidatingLicense) return

        _uiState.update { it.copy(isValidatingLicense = true, message = null) }
        viewModelScope.launch {
            when (val result = withContext(Dispatchers.IO) {
                SubscriptionLicenseRepository.validate(key)
            }) {
                is SubscriptionLicenseRepository.ValidationResult.Active -> {
                    val previous = withContext(Dispatchers.IO) {
                        SubscriptionLicenseRepository.getStoredLicense()
                    }
                    val saved = withContext(Dispatchers.IO) {
                        SubscriptionLicenseRepository.saveActiveLicense(key, result.expiresAtMillis, result.serverTimeMillis)
                    }
                    if (!saved) {
                        _uiState.update {
                            it.copy(
                                isValidatingLicense = false,
                                message = app.getString(R.string.simple_license_network_error),
                            )
                        }
                        return@launch
                    }
                    if (previous != null && previous.key != key) {
                        stopCurrentService(app)
                    }
                    SubscriptionLicenseWorker.schedule(app)
                    val canConnect = canConnectForSource(_uiState.value.selectedSourceId)
                    _uiState.update {
                        it.copy(
                            licenseDialogVisible = false,
                            licenseKeyInput = "",
                            isValidatingLicense = false,
                            licenseValid = true,
                            licenseExpiresAtMillis = result.expiresAtMillis,
                            canConnect = canConnect,
                            message = app.getString(R.string.simple_license_active),
                        )
                    }
                    onRefresh()
                }

                is SubscriptionLicenseRepository.ValidationResult.Rejected -> {
                    _uiState.update {
                        it.copy(
                            isValidatingLicense = false,
                            message = licenseRejectedMessage(result.status),
                        )
                    }
                }

                SubscriptionLicenseRepository.ValidationResult.NetworkError -> {
                    _uiState.update {
                        it.copy(
                            isValidatingLicense = false,
                            message = app.getString(R.string.simple_license_network_error),
                        )
                    }
                }
            }
        }
    }

    private suspend fun validateStoredLicense(key: String, showDialogOnFailure: Boolean) {
        ImportDiagnosticLog.record(getApplication(), "VM license validation started showDialogOnFailure=$showDialogOnFailure")
        _uiState.update { it.copy(isValidatingLicense = true) }
        val storedReadResult = withContext(Dispatchers.IO) {
            SubscriptionLicenseRepository.readStoredLicense()
        }
        val stored = (storedReadResult as? SubscriptionLicenseRepository.StoredLicenseReadResult.Found)?.license
        val validationResult = withContext(Dispatchers.IO) {
            SubscriptionLicenseRepository.validate(key)
        }
        val validationLabel = when (validationResult) {
            is SubscriptionLicenseRepository.ValidationResult.Active -> "Active"
            is SubscriptionLicenseRepository.ValidationResult.Rejected -> "Rejected"
            SubscriptionLicenseRepository.ValidationResult.NetworkError -> "NetworkError"
        }
        ImportDiagnosticLog.record(getApplication(), "VM license validation response=$validationLabel")
        when (val result = validationResult) {
            is SubscriptionLicenseRepository.ValidationResult.Active -> {
                val saved = withContext(Dispatchers.IO) {
                    SubscriptionLicenseRepository.saveActiveLicense(key, result.expiresAtMillis, result.serverTimeMillis)
                }
                val canConnect = saved && canConnectForSource(_uiState.value.selectedSourceId)
                _uiState.update {
                    it.copy(
                        isValidatingLicense = false,
                        licenseValid = saved,
                        licenseExpiresAtMillis = result.expiresAtMillis,
                        canConnect = canConnect,
                        // A successful online validation also clears a stale license-entry dialog.
                        // Keep it visible if the refreshed entitlement could not be persisted.
                        licenseDialogVisible = if (saved) false else it.licenseDialogVisible,
                        licenseKeyInput = if (saved) "" else it.licenseKeyInput,
                        message = if (saved) null else getApplication<Application>().getString(R.string.simple_license_network_error),
                    )
                }
            }

            is SubscriptionLicenseRepository.ValidationResult.Rejected -> {
                stopCurrentService(getApplication())
                _uiState.update {
                    it.copy(
                        isValidatingLicense = false,
                        licenseValid = false,
                        canConnect = false,
                        licenseDialogVisible = showDialogOnFailure,
                        message = licenseRejectedMessage(result.status),
                    )
                }
            }

            SubscriptionLicenseRepository.ValidationResult.NetworkError -> {
                if (storedReadResult is SubscriptionLicenseRepository.StoredLicenseReadResult.Unreadable) {
                    // A failed local read is not proof that the offline grant expired.
                    // Preserve the current entitlement state and retry on the next resume/monitor cycle.
                    LogUtil.e(
                        AppConfig.TAG,
                        "VM license validation: stored entitlement unreadable after network error; preserving current UI state (${storedReadResult.reason})"
                    )
                    _uiState.update {
                        it.copy(
                            isValidatingLicense = false,
                            message = getApplication<Application>().getString(R.string.simple_license_network_error),
                        )
                    }
                } else {
                    val offlineAccess = stored != null && withContext(Dispatchers.IO) {
                        SubscriptionLicenseRepository.hasOfflineAccess(stored)
                    }
                    _uiState.update {
                        it.copy(
                            isValidatingLicense = false,
                            licenseValid = offlineAccess,
                            canConnect = offlineAccess && canConnectForSource(it.selectedSourceId),
                            // Network failure is not revocation; only a valid offline grant
                            // may keep the app unlocked.
                            licenseDialogVisible = showDialogOnFailure && !offlineAccess,
                            message = if (offlineAccess) null else getApplication<Application>().getString(R.string.simple_license_network_error),
                        )
                    }
                }
            }
        }
        ImportDiagnosticLog.record(getApplication(), "VM license validation finished validating=${_uiState.value.isValidatingLicense} licenseValid=${_uiState.value.licenseValid}")
    }

    /** Called when the user cancels/denies the VPN permission prompt. */
    fun cancelConnectAttempt() {
        _uiState.update {
            if (it.status == SimpleConnectionStatus.CONNECTING) {
                it.selectedGuid?.let(MmkvManager::setSelectServer)
                it.copy(status = SimpleConnectionStatus.DISCONNECTED)
            } else {
                it
            }
        }
    }

    fun confirmConnect() {
        val app = getApplication<Application>()
        val guid = _uiState.value.selectedGuid
        if (guid.isNullOrEmpty()) {
            _uiState.update {
                it.copy(
                    status = SimpleConnectionStatus.DISCONNECTED,
                    message = app.getString(R.string.simple_no_servers_available),
                )
            }
            return
        }

        connectValidationJob?.cancel()
        _uiState.update { it.copy(isValidatingLicense = true) }
        connectValidationJob = viewModelScope.launch {
            val stored = when (val storedResult = withContext(Dispatchers.IO) {
                SubscriptionLicenseRepository.readStoredLicense()
            }) {
                is SubscriptionLicenseRepository.StoredLicenseReadResult.Found -> storedResult.license
                is SubscriptionLicenseRepository.StoredLicenseReadResult.Missing -> {
                    _uiState.update {
                        it.copy(
                            status = SimpleConnectionStatus.DISCONNECTED,
                            isValidatingLicense = false,
                            licenseValid = false,
                            canConnect = false,
                            licenseDialogVisible = true,
                        )
                    }
                    return@launch
                }
                is SubscriptionLicenseRepository.StoredLicenseReadResult.Unreadable -> {
                    LogUtil.e(AppConfig.TAG, "Subscription monitor: cannot read license before connect; not treating it as missing (${storedResult.reason})")
                    _uiState.update {
                        it.copy(
                            status = SimpleConnectionStatus.DISCONNECTED,
                            isValidatingLicense = false,
                            message = app.getString(R.string.simple_license_network_error),
                        )
                    }
                    return@launch
                }
            }

            when (val result = withContext(Dispatchers.IO) {
                SubscriptionLicenseRepository.validate(stored.key)
            }) {
                is SubscriptionLicenseRepository.ValidationResult.Active -> {
                    val saved = withContext(Dispatchers.IO) {
                        SubscriptionLicenseRepository.saveActiveLicense(stored.key, result.expiresAtMillis, result.serverTimeMillis)
                    }
                    val canConnect = saved && canConnectForSource(_uiState.value.selectedSourceId)
                    if (!canConnect) {
                        _uiState.update {
                            it.copy(
                                status = SimpleConnectionStatus.DISCONNECTED,
                                isValidatingLicense = false,
                                licenseValid = saved,
                                licenseExpiresAtMillis = result.expiresAtMillis,
                                canConnect = false,
                                message = app.getString(
                                    if (saved) R.string.simple_no_servers_available
                                    else R.string.simple_license_network_error
                                ),
                            )
                        }
                        return@launch
                    }

                    SubscriptionLicenseWorker.schedule(app)
                    _uiState.update {
                        it.copy(
                            isValidatingLicense = false,
                            licenseValid = true,
                            licenseExpiresAtMillis = result.expiresAtMillis,
                            canConnect = true,
                        )
                    }
                    try {
                        val startedSessionId = LauncherManager.startService(app, guid)
                        if (startedSessionId == null) {
                            expectedServiceSessionId = null
                            _uiState.update {
                                it.copy(
                                    status = SimpleConnectionStatus.DISCONNECTED,
                                    isValidatingLicense = false,
                                    licenseValid = true,
                                    canConnect = true,
                                    message = app.getString(R.string.simple_connect_failed),
                                )
                            }
                        } else {
                            expectedServiceSessionId = startedSessionId
                        }
                    } catch (e: Exception) {
                        expectedServiceSessionId = null
                        LogUtil.e(AppConfig.TAG, "SimpleVpnViewModel: failed to start service", e)
                        _uiState.update {
                            it.copy(
                                status = SimpleConnectionStatus.DISCONNECTED,
                                isValidatingLicense = false,
                                licenseValid = true,
                                canConnect = true,
                            )
                        }
                    }
                }

                is SubscriptionLicenseRepository.ValidationResult.Rejected -> {
                    stopCurrentService(app)
                    _uiState.update {
                        it.copy(
                            status = SimpleConnectionStatus.DISCONNECTED,
                            isValidatingLicense = false,
                            licenseValid = false,
                            canConnect = false,
                            licenseDialogVisible = true,
                            message = licenseRejectedMessage(result.status),
                        )
                    }
                }

                SubscriptionLicenseRepository.ValidationResult.NetworkError -> {
                    val offlineAccess = withContext(Dispatchers.IO) {
                        SubscriptionLicenseRepository.hasOfflineAccess(stored)
                    }
                    if (!offlineAccess) {
                        _uiState.update {
                            it.copy(
                                status = SimpleConnectionStatus.DISCONNECTED,
                                isValidatingLicense = false,
                                licenseValid = false,
                                canConnect = false,
                                licenseDialogVisible = true,
                                message = app.getString(R.string.simple_license_network_error),
                            )
                        }
                        return@launch
                    }
                    val canConnectOffline = canConnectForSource(_uiState.value.selectedSourceId)
                    if (!canConnectOffline) {
                        _uiState.update {
                            it.copy(
                                status = SimpleConnectionStatus.DISCONNECTED,
                                isValidatingLicense = false,
                                licenseValid = true,
                                canConnect = false,
                                licenseExpiresAtMillis = stored.expiresAtMillis,
                                message = app.getString(R.string.simple_no_servers_available),
                            )
                        }
                        return@launch
                    }

                    SubscriptionLicenseWorker.schedule(app)
                    _uiState.update {
                        it.copy(
                            isValidatingLicense = false,
                            licenseValid = true,
                            licenseExpiresAtMillis = stored.expiresAtMillis,
                            canConnect = true,
                        )
                    }
                    try {
                        val startedSessionId = LauncherManager.startService(app, guid)
                        if (startedSessionId == null) {
                            expectedServiceSessionId = null
                            _uiState.update {
                                it.copy(
                                    status = SimpleConnectionStatus.DISCONNECTED,
                                    isValidatingLicense = false,
                                    licenseValid = true,
                                    canConnect = true,
                                    message = app.getString(R.string.simple_connect_failed),
                                )
                            }
                        } else {
                            expectedServiceSessionId = startedSessionId
                        }
                    } catch (e: Exception) {
                        expectedServiceSessionId = null
                        LogUtil.e(AppConfig.TAG, "SimpleVpnViewModel: failed to start service during offline grace", e)
                        _uiState.update {
                            it.copy(
                                status = SimpleConnectionStatus.DISCONNECTED,
                                isValidatingLicense = false,
                                licenseValid = true,
                                canConnect = true,
                                message = app.getString(R.string.simple_connect_failed),
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        refreshJob?.cancel()
        refreshJob = null
        personalSubscriptionRefreshJobs.values.forEach { it.cancel() }
        personalSubscriptionRefreshJobs.clear()
        cancelPingWorker()
        val app = getApplication<Application>()
        runCatching { MessageHelper.sendMsg2Service(app, AppConfig.MSG_UNREGISTER_CLIENT, "") }
        runCatching { app.unregisterReceiver(serviceReceiver) }
    }
}
