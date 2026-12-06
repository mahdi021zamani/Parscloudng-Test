package com.v2ray.ang.core

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.toast
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SubscriptionLicenseRepository
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.root.RootManager
import com.v2ray.ang.service.CoreProxyOnlyService
import com.v2ray.ang.service.CoreRootService
import com.v2ray.ang.service.CoreVpnService
import com.v2ray.ang.service.lantern.VpnEngineMode
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils

object LauncherManager {

    fun startServiceFromToggle(context: Context): Boolean {
        if (MmkvManager.getSelectedVpnEngineMode() == VpnEngineMode.LANTERN.wireValue) {
            return startLanternService(context) != null
        }
        if (MmkvManager.getSelectServer().isNullOrEmpty()) {
            context.toast(R.string.app_tile_first_use)
            return false
        }
        try {
            startContextService(context)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "LauncherManager: ${e.message}", e)
            context.toast(e.message ?: e.javaClass.simpleName)
            return false
        }
        return true
    }

    fun startService(context: Context, guid: String? = null): Long? {
        LogUtil.i(AppConfig.TAG, "LauncherManager: startService from ${context::class.java.simpleName}")

        if (guid == null && MmkvManager.getSelectedVpnEngineMode() == VpnEngineMode.LANTERN.wireValue) {
            return startLanternService(context)
        }

        if (guid != null) {
            MmkvManager.setSelectServer(guid)
        }

        try {
            return startContextService(context)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "LauncherManager: ${e.message}", e)
            context.toast(e.message ?: e.javaClass.simpleName)
            return null
        }
    }

    /**
     * Starts Lantern as an independent VPN engine; it does not require a
     * selected V2Ray/Aether profile and never enters root or proxy-only mode.
     */
    fun startLanternService(context: Context): Long? {
        LogUtil.i(AppConfig.TAG, "LauncherManager: start Lantern VPN service")
        return try {
            if (!SubscriptionLicenseRepository.hasActiveLocalLicense()) {
                error(context.getString(R.string.simple_license_required))
            }
            if (!SettingsManager.isVpnMode()) {
                error("Lantern requires VPN mode")
            }
            if (SettingsManager.isRootMode()) {
                error("Lantern is not available in root mode")
            }

            context.toast(R.string.toast_services_start)
            val intent = Intent(context.applicationContext, CoreVpnService::class.java)
            val mode = VpnEngineMode.LANTERN
            val sessionId = MmkvManager.beginServiceSession(
                engineMode = mode.wireValue,
                updatePreferredMode = true,
            )
            intent.putExtra(ServiceSessionContract.EXTRA_INTERNAL_START, true)
            intent.putExtra(ServiceSessionContract.EXTRA_SESSION_ID, sessionId)
            intent.putExtra(ServiceSessionContract.EXTRA_ENGINE_MODE, mode.wireValue)

            try {
                ContextCompat.startForegroundService(context, intent)
                sessionId
            } catch (error: SecurityException) {
                MmkvManager.retireServiceSession(sessionId)
                throw IllegalStateException(error.message ?: error.javaClass.simpleName, error)
            } catch (error: RuntimeException) {
                MmkvManager.retireServiceSession(sessionId)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    error.javaClass.name == "android.app.ForegroundServiceStartNotAllowedException"
                ) {
                    throw IllegalStateException(error.message ?: error.javaClass.simpleName, error)
                }
                throw error
            }
        } catch (error: Exception) {
            LogUtil.e(AppConfig.TAG, "LauncherManager: Lantern start failed: ${error.message}", error)
            context.toast(error.message ?: error.javaClass.simpleName)
            null
        }
    }

    fun stopService(context: Context, sessionId: Long? = null) {
        val targetSession = if (sessionId != null) {
            if (sessionId <= 0L) {
                null
            } else {
                MmkvManager.retireServiceSession(sessionId)
                sessionId
            }
        } else {
            MmkvManager.retireCurrentServiceSession()
        }
        if (targetSession == null || targetSession <= 0L) {
            LogUtil.w(AppConfig.TAG, "LauncherManager: no live service session to stop")
            return
        }
        MessageHelper.sendMsg2Service(context, AppConfig.MSG_STATE_STOP, "", targetSession)
    }

    /** Restarts the active daemon without starting a stopped service. */
    fun restartService(context: Context) {
        MessageHelper.sendMsg2Service(context, AppConfig.MSG_STATE_RESTART, "")
    }

    /** Restarts the active daemon, or delegates to the caller's permission-aware start flow. */
    fun restartServiceOrStart(context: Context, startIfStopped: () -> Unit) {
        MessageHelper.sendMsg2ServiceForResult(context, AppConfig.MSG_STATE_RESTART, "") { handled ->
            if (!handled) startIfStopped()
        }
    }

    internal fun hasUsableServer(config: ProfileItem): Boolean =
        config.configType.isComplexType()
            || config.configType == EConfigType.AETHER
            || Utils.isPureIpAddress(config.server.orEmpty())
            || Utils.isValidUrl(config.server)

    @Throws(Exception::class)
    private fun startContextService(context: Context): Long {
        // Every entry point (launcher, tile, Tasker, boot, and restart) passes through
        // this local entitlement gate. The daemon also checks independently.
        if (!SubscriptionLicenseRepository.hasActiveLocalLicense()) {
            error(context.getString(R.string.simple_license_required))
        }

        // Note: isRunning check is removed here to avoid loading Native libraries in the UI process.
        // The check is performed in CoreServiceManager when the service starts in the daemon process.

        val guid = MmkvManager.getSelectServer()
            ?: run {
                LogUtil.e(AppConfig.TAG, "LauncherManager: No server selected")
                error(context.getString(R.string.app_tile_first_use))
            }

        val config = MmkvManager.decodeServerConfig(guid)
            ?: run {
                LogUtil.e(AppConfig.TAG, "LauncherManager: Failed to decode server config")
                error(context.getString(R.string.toast_config_file_invalid))
            }

        if (!hasUsableServer(config)) {
            LogUtil.e(AppConfig.TAG, "LauncherManager: Invalid server configuration")
            error(context.getString(R.string.toast_config_file_invalid))
        }

        SettingsManager.refreshRuntimeSocksPort()

        if (config.insecure == true && config.pinnedCA256.isNullOrEmpty()) {
            context.toastError(R.string.toast_allow_insecure_deprecated)
            Utils.setClipboard(context, context.getString(R.string.toast_allow_insecure_deprecated))
        }

        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_PROXY_SHARING)) {
            context.toast(R.string.toast_warning_pref_proxysharing_short)
        } else {
            context.toast(R.string.toast_services_start)
        }

        val isRootMode = SettingsManager.isRootMode()
        if (isRootMode && !RootManager.isRootAvailable()) {
            LogUtil.e(AppConfig.TAG, "LauncherManager: root mode requires root but none available")
            error(context.getString(R.string.toast_root_required))
        }

        val intent = if (isRootMode) {
            LogUtil.i(AppConfig.TAG, "LauncherManager: Starting Root service")
            Intent(context.applicationContext, CoreRootService::class.java)
        } else if (SettingsManager.isVpnMode()) {
            LogUtil.i(AppConfig.TAG, "LauncherManager: Starting VPN service")
            Intent(context.applicationContext, CoreVpnService::class.java)
        } else {
            LogUtil.i(AppConfig.TAG, "LauncherManager: Starting Proxy service")
            Intent(context.applicationContext, CoreProxyOnlyService::class.java)
        }

        val standardEngineMode = VpnEngineMode.STANDARD_CORE
        val sessionId = MmkvManager.beginServiceSession(
            engineMode = standardEngineMode.wireValue,
            updatePreferredMode = true,
        )
        intent.putExtra(ServiceSessionContract.EXTRA_INTERNAL_START, true)
        intent.putExtra(ServiceSessionContract.EXTRA_SESSION_ID, sessionId)
        intent.putExtra(ServiceSessionContract.EXTRA_ENGINE_MODE, standardEngineMode.wireValue)

        try {
            ContextCompat.startForegroundService(context, intent)
            return sessionId
        } catch (e: SecurityException) {
            MmkvManager.retireServiceSession(sessionId)
            LogUtil.e(AppConfig.TAG, "LauncherManager: Missing permission to start foreground service", e)
            throw IllegalStateException(e.message ?: e.javaClass.simpleName, e)
        } catch (e: RuntimeException) {
            MmkvManager.retireServiceSession(sessionId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e.javaClass.name == "android.app.ForegroundServiceStartNotAllowedException"
            ) {
                LogUtil.e(AppConfig.TAG, "LauncherManager: Foreground service start not allowed", e)
                throw IllegalStateException(e.message ?: e.javaClass.simpleName, e)
            }
            throw e
        }
    }
}
