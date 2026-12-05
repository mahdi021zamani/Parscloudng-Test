package com.v2ray.ang.handler

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import com.tencent.mmkv.MMKV
import com.tencent.mmkv.MMKVHandler
import com.tencent.mmkv.MMKVLogLevel
import com.tencent.mmkv.MMKVRecoverStrategic
import com.v2ray.ang.AppConfig.DEFAULT_SUBSCRIPTION_ID
import com.v2ray.ang.AppConfig.PREF_IS_BOOTED
import com.v2ray.ang.AppConfig.PREF_ROUTING_RULESET
import com.v2ray.ang.AppConfig.TAG
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.entities.AssetUrlCache
import com.v2ray.ang.dto.entities.AssetUrlItem
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.dto.entities.ServerAffiliationInfo
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.dto.entities.WebDavConfig
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop

internal class ProfileStorageException(message: String) : IllegalStateException(message)

object MmkvManager {

    //region private

    private const val ID_MAIN = "MAIN"
    private const val ID_PROFILE_FULL_CONFIG = "PROFILE_FULL_CONFIG"
    private const val ID_SERVER_RAW = "SERVER_RAW"
    private const val ID_SERVER_AFF = "SERVER_AFF"
    private const val ID_SUB = "SUB"
    private const val ID_ASSET = "ASSET"
    private const val ID_SETTING = "SETTING"
    private const val KEY_SELECTED_SERVER = "SELECTED_SERVER"
    private const val KEY_SELECTED_SERVER_SOURCE_PREFIX = "SELECTED_SERVER_SOURCE_"
    private const val KEY_ANG_CONFIGS = "ANG_CONFIGS"
    private const val KEY_SUB_SERVER_PREFIX = "SUB_SERVERS_"
    private const val KEY_SUB_IDS = "SUB_IDS"
    private const val KEY_WEBDAV_CONFIG = "WEBDAV_CONFIG"

    // These IDs are backed by PARSCLOUD-owned RemoteConfig sources. Users may clear
    // their downloaded profiles, but must not delete the source identity/metadata.
    private val CENTRAL_SUBSCRIPTION_IDS = setOf(
        "simple_free_vpn",
        "simple_hamrah",
        "simple_aether",
        "simple_combined",
        "simple_services_iran",
        "PARSCLOUD_AETHER_FEED",
    )

    private val recoveryHandler = object : MMKVHandler {
        override fun onMMKVCRCCheckFail(mmapID: String) =
            recoverFromStorageError(mmapID, "CRC check")

        override fun onMMKVFileLengthError(mmapID: String) =
            recoverFromStorageError(mmapID, "file length check")

        override fun wantLogRedirecting(): Boolean = false

        override fun mmkvLog(
            level: MMKVLogLevel,
            file: String,
            line: Int,
            function: String,
            message: String
        ) = Unit
    }

    private val mainStorage by lazy { MMKV.mmkvWithID(ID_MAIN, MMKV.MULTI_PROCESS_MODE) }
    private val profileFullStorage by lazy { MMKV.mmkvWithID(ID_PROFILE_FULL_CONFIG, MMKV.MULTI_PROCESS_MODE) }
    private val serverRawStorage by lazy { MMKV.mmkvWithID(ID_SERVER_RAW, MMKV.MULTI_PROCESS_MODE) }
    private val serverAffStorage by lazy { MMKV.mmkvWithID(ID_SERVER_AFF, MMKV.MULTI_PROCESS_MODE) }
    private val subStorage by lazy { MMKV.mmkvWithID(ID_SUB, MMKV.MULTI_PROCESS_MODE) }
    private val assetStorage by lazy { MMKV.mmkvWithID(ID_ASSET, MMKV.MULTI_PROCESS_MODE) }
    private val settingsStorage by lazy { MMKV.mmkvWithID(ID_SETTING, MMKV.MULTI_PROCESS_MODE) }
    // Dedicated cross-process lock for the one-time device challenge + validation pair.
    // Keep it separate from profile/settings storage so network I/O never blocks app data writes.
    private val subscriptionValidationLockStorage by lazy {
        MMKV.mmkvWithID("SUBSCRIPTION_VALIDATION_LOCK", MMKV.MULTI_PROCESS_MODE)
    }

    private inline fun <T> withProfileIndexLock(block: () -> T): T {
        return synchronized(mainStorage) {
            mainStorage.lock()
            try {
                block()
            } finally {
                mainStorage.unlock()
            }
        }
    }

    /**
     * Serializes subscription challenge/validation across the UI, WorkManager,
     * and VPN daemon processes without locking profile or settings storage.
     */
    internal fun <T> withSubscriptionValidationLock(block: () -> T): T {
        return synchronized(subscriptionValidationLockStorage) {
            subscriptionValidationLockStorage.lock()
            try {
                block()
            } finally {
                subscriptionValidationLockStorage.unlock()
            }
        }
    }

    private fun removeProfilePayloads(guids: Collection<String>) {
        if (guids.isEmpty()) return
        val keys = guids.toTypedArray()
        profileFullStorage.removeValuesForKeys(keys)
        serverAffStorage.removeValuesForKeys(keys)
        serverRawStorage.removeValuesForKeys(keys)
    }

    private fun requireStorageWrite(success: Boolean, message: String) {
        if (!success) throw ProfileStorageException(message)
    }

    private fun persistServerList(serverList: List<String>, subscriptionId: String): Boolean {
        return mainStorage.encode(serverListKey(subscriptionId), JsonUtil.toJson(serverList))
    }

    private fun serverListKey(subscriptionId: String): String {
        return "$KEY_SUB_SERVER_PREFIX${getSubscriptionId(subscriptionId)}"
    }

    /**
     * Returns every server referenced outside the target group, or null if the raw indexes
     * cannot provide a complete view.
     */
    private fun decodeServersReferencedByOtherGroups(subscriptionId: String): Set<String>? {
        val targetKey = serverListKey(subscriptionId)
        val keys = mainStorage.allKeys() ?: return null
        if (targetKey !in keys) return null

        val referencedServers = mutableSetOf<String>()
        for (key in keys) {
            if (!key.startsWith(KEY_SUB_SERVER_PREFIX) || key == targetKey) continue

            val json = mainStorage.decodeString(key)
            if (json.isNullOrBlank()) return null
            val serverIds = JsonUtil.fromJsonSafe(json, Array<String>::class.java) ?: return null
            referencedServers.addAll(serverIds)
        }
        return referencedServers
    }

    //endregion

    /**
     * Initializes MMKV with best-effort recovery so a damaged store is not silently discarded.
     */
    fun initialize(context: Context) {
        val logLevel = if (BuildConfig.DEBUG) {
            MMKVLogLevel.LevelDebug
        } else {
            MMKVLogLevel.LevelInfo
        }
        MMKV.initialize(
            context,
            context.filesDir.resolve("mmkv").absolutePath,
            null,
            logLevel,
            recoveryHandler
        )
    }

    private fun recoverFromStorageError(mmapID: String, error: String): MMKVRecoverStrategic {
        Log.e(TAG, "MMKV $error failed for $mmapID; attempting data recovery")
        return MMKVRecoverStrategic.OnErrorRecover
    }

    // Session metadata is shared by the UI and daemon processes through MULTI_PROCESS_MODE.
    private const val KEY_SERVICE_SESSION_COUNTER = "SERVICE_SESSION_COUNTER"
    private const val KEY_ACTIVE_SERVICE_SESSION = "ACTIVE_SERVICE_SESSION"
    private const val KEY_LAST_ISSUED_SERVICE_SESSION = "LAST_ISSUED_SERVICE_SESSION"
    private const val KEY_RETIRED_SERVICE_SESSION_PREFIX = "RETIRED_SERVICE_SESSION_"
    private const val KEY_SERVICE_SESSION_ENGINE_PREFIX = "SERVICE_SESSION_ENGINE_"
    private const val KEY_SELECTED_VPN_ENGINE_MODE = "SELECTED_VPN_ENGINE_MODE"

    /**
     * Allocates a monotonically increasing request ID under MMKV's inter-process file lock.
     * The daemon promotes it to the active owner only after accepting the start request.
     * Every app-originated service start must carry this ID and the private marker.
     */
    fun beginServiceSession(
        engineMode: String? = null,
        updatePreferredMode: Boolean = false,
    ): Long = withProfileIndexLock {
        val normalizedMode = engineMode?.trim()?.takeIf { it.isNotEmpty() }
        require(engineMode == null || (normalizedMode != null && normalizedMode.length <= 64)) {
            "Invalid VPN engine mode"
        }
        val next = mainStorage.decodeLong(KEY_SERVICE_SESSION_COUNTER, 0L) + 1L
        requireStorageWrite(mainStorage.encode(KEY_SERVICE_SESSION_COUNTER, next), "Failed to persist service session counter")
        requireStorageWrite(mainStorage.encode(KEY_LAST_ISSUED_SERVICE_SESSION, next), "Failed to persist last issued service session")
        normalizedMode?.let {
            requireStorageWrite(
                mainStorage.encode(KEY_SERVICE_SESSION_ENGINE_PREFIX + next, it),
                "Failed to persist service session engine mode",
            )
            if (updatePreferredMode) {
                requireStorageWrite(
                    mainStorage.encode(KEY_SELECTED_VPN_ENGINE_MODE, it),
                    "Failed to persist selected VPN engine mode",
                )
            }
        }
        next
    }

    fun getServiceSessionEngineMode(sessionId: Long): String? {
        if (sessionId <= 0L) return null
        return mainStorage.decodeString(KEY_SERVICE_SESSION_ENGINE_PREFIX + sessionId)
    }

    fun getSelectedVpnEngineMode(): String? =
        mainStorage.decodeString(KEY_SELECTED_VPN_ENGINE_MODE)

    fun setSelectedVpnEngineMode(engineMode: String): Boolean {
        val normalizedMode = engineMode.trim()
        require(normalizedMode.isNotEmpty() && normalizedMode.length <= 64) {
            "Invalid VPN engine mode"
        }
        return withProfileIndexLock {
            mainStorage.encode(KEY_SELECTED_VPN_ENGINE_MODE, normalizedMode)
        }
    }

    fun getActiveServiceSession(): Long = mainStorage.decodeLong(KEY_ACTIVE_SERVICE_SESSION, 0L)

    fun getLastIssuedServiceSession(): Long = mainStorage.decodeLong(KEY_LAST_ISSUED_SERVICE_SESSION, 0L)

    /**
     * Atomically selects and retires the current session for an unscoped user STOP.
     * Keeping selection and retirement under MMKV's inter-process lock prevents a
     * concurrent daemon promotion from being mistaken for a stale last-issued ID.
     */
    fun retireCurrentServiceSession(): Long? = withProfileIndexLock {
        val activeSession = mainStorage.decodeLong(KEY_ACTIVE_SERVICE_SESSION, 0L)
        val targetSession = when {
            activeSession > 0L &&
                !mainStorage.decodeBool(KEY_RETIRED_SERVICE_SESSION_PREFIX + activeSession, false) -> activeSession
            else -> mainStorage.decodeLong(KEY_LAST_ISSUED_SERVICE_SESSION, 0L).takeIf { candidate ->
                candidate > 0L &&
                    !mainStorage.decodeBool(KEY_RETIRED_SERVICE_SESSION_PREFIX + candidate, false)
            }
        } ?: return@withProfileIndexLock null

        if (!mainStorage.encode(KEY_RETIRED_SERVICE_SESSION_PREFIX + targetSession, true)) {
            return@withProfileIndexLock null
        }
        if (activeSession == targetSession) mainStorage.remove(KEY_ACTIVE_SERVICE_SESSION)
        mainStorage.remove(KEY_SERVICE_SESSION_ENGINE_PREFIX + targetSession)
        targetSession
    }

    fun clearActiveServiceSession(sessionId: Long): Boolean {
        if (sessionId <= 0L) return false
        return withProfileIndexLock {
            if (mainStorage.decodeLong(KEY_ACTIVE_SERVICE_SESSION, 0L) == sessionId) {
                mainStorage.remove(KEY_ACTIVE_SERVICE_SESSION)
                mainStorage.remove(KEY_SERVICE_SESSION_ENGINE_PREFIX + sessionId)
                true
            } else {
                false
            }
        }
    }

    fun setActiveServiceSession(sessionId: Long): Boolean {
        if (sessionId <= 0L) return false
        return withProfileIndexLock {
            if (mainStorage.decodeBool(KEY_RETIRED_SERVICE_SESSION_PREFIX + sessionId, false)) {
                false
            } else {
                mainStorage.encode(KEY_ACTIVE_SERVICE_SESSION, sessionId)
            }
        }
    }

    fun isServiceSessionRetired(sessionId: Long): Boolean {
        if (sessionId <= 0L) return true
        return mainStorage.decodeBool(KEY_RETIRED_SERVICE_SESSION_PREFIX + sessionId, false)
    }

    /**
     * Retires only the supplied session. A late STOP must never retire a newer session.
     */
    fun retireServiceSession(sessionId: Long): Boolean {
        if (sessionId <= 0L) return false
        return withProfileIndexLock {
            val saved = mainStorage.encode(KEY_RETIRED_SERVICE_SESSION_PREFIX + sessionId, true)
            if (mainStorage.decodeLong(KEY_ACTIVE_SERVICE_SESSION, 0L) == sessionId) {
                mainStorage.remove(KEY_ACTIVE_SERVICE_SESSION)
            }
            mainStorage.remove(KEY_SERVICE_SESSION_ENGINE_PREFIX + sessionId)
            saved
        }
    }

    //region Server

    /**
     * Reads the legacy server list from KEY_ANG_CONFIGS for migration.
     * This method is for migration purposes only.
     *
     * @return The JSON string of legacy server list, or null if not exists.
     */
    fun readLegacyServerList(): String? {
        return mainStorage.decodeString(KEY_ANG_CONFIGS)
    }


    /**
     * Gets the selected server GUID.
     *
     * @return The selected server GUID.
     */
    fun getSelectServer(): String? {
        return mainStorage.decodeString(KEY_SELECTED_SERVER)
    }

    /**
     * Sets the selected server GUID.
     *
     * @param guid The server GUID.
     */
    fun setSelectServer(guid: String) {
        withProfileIndexLock {
            mainStorage.encode(KEY_SELECTED_SERVER, guid)
        }
    }

    /**
     * Gets the selected profile for one PARSCLOUD feed without changing the
     * process-wide active profile used by LauncherManager.
     *
     * The old global selection is migrated only when it belongs to this feed.
     */
    fun getSelectServer(subscriptionId: String): String? {
        val key = KEY_SELECTED_SERVER_SOURCE_PREFIX + getSubscriptionId(subscriptionId)
        mainStorage.decodeString(key)?.takeIf { it.isNotBlank() }?.let { return it }

        val legacyGuid = getSelectServer() ?: return null
        val legacySubscriptionId = decodeServerConfig(legacyGuid)?.subscriptionId
        val belongsToSource = legacySubscriptionId == subscriptionId
        if (!belongsToSource) return null

        withProfileIndexLock {
            mainStorage.encode(key, legacyGuid)
        }
        return legacyGuid
    }

    /**
     * Persists a feed's UI selection independently from the active VPN profile.
     * LauncherManager continues to own KEY_SELECTED_SERVER when a connection starts.
     */
    fun setSelectServer(guid: String, subscriptionId: String) {
        val key = KEY_SELECTED_SERVER_SOURCE_PREFIX + getSubscriptionId(subscriptionId)
        withProfileIndexLock {
            mainStorage.encode(key, guid)
        }
    }

    /**
     * Encodes the server list for a given subscription.
     * Saves to the subscription's serverList (including default subscription for ungrouped servers).
     *
     * @param serverList The list of server GUIDs.
     * @param subscriptionId The subscription ID.
     */
    fun encodeServerList(serverList: MutableList<String>, subscriptionId: String) {
        withProfileIndexLock {
            persistServerList(serverList, subscriptionId)
        }
    }


    /**
     * Decodes the server list for a given subscription.
     * If subscriptionId is empty, returns ungrouped servers.
     * Otherwise, returns servers from the specified subscription's serverList.
     *
     * @param subscriptionId The subscription ID.
     * @return The list of server GUIDs.
     */
    fun decodeServerList(subscriptionId: String): MutableList<String> {
        val json = mainStorage.decodeString(serverListKey(subscriptionId))
        return if (json.isNullOrBlank()) {
            mutableListOf()
        } else {
            JsonUtil.fromJsonSafe(json, Array<String>::class.java)?.toMutableList() ?: mutableListOf()
        }
    }

    /**
     * Decodes all server list (merged from all subscriptions including default subscription).
     * Use this when you need the complete server list.
     *
     * @return The list of all server GUIDs.
     */
    fun decodeAllServerList(): MutableList<String> {
        val allServers = mutableListOf<String>()
        val subsList = decodeSubsList()

        // If DEFAULT_SUBSCRIPTION_ID is not in the subscriptions list, add its servers
        if (!subsList.contains(DEFAULT_SUBSCRIPTION_ID)) {
            allServers.addAll(decodeServerList(DEFAULT_SUBSCRIPTION_ID))
        }

        // Add servers from all subscriptions
        subsList.forEach { guid ->
            allServers.addAll(decodeServerList(guid))
        }

        return allServers
    }


    /**
     * Decodes the server configuration.
     *
     * @param guid The server GUID.
     * @return The server configuration.
     */
    fun decodeServerConfig(guid: String): ProfileItem? {
        if (guid.isBlank()) {
            return null
        }
        val json = profileFullStorage.decodeString(guid)
        if (json.isNullOrBlank()) {
            return null
        }
        return JsonUtil.fromJsonSafe(json, ProfileItem::class.java)
    }


    /**
     * Encodes the server configuration.
     *
     * @param guid The server GUID.
     * @param config The server configuration.
     * @return The server GUID.
     */
    fun encodeServerConfig(guid: String, config: ProfileItem): String {
        val key = guid.ifBlank { Utils.getUuid() }
        withProfileIndexLock {
            requireStorageWrite(
                profileFullStorage.encode(key, JsonUtil.toJson(config)),
                "Failed to save profile payload",
            )

            // Use default subscription for servers without subscription
            val subId = getSubscriptionId(config.subscriptionId)
            val serverList = decodeServerList(subId)

            if (!serverList.contains(key)) {
                serverList.add(0, key)
                requireStorageWrite(
                    persistServerList(serverList, subId),
                    "Failed to publish profile index",
                )
                if (getSelectServer().isNullOrBlank()) {
                    requireStorageWrite(
                        mainStorage.encode(KEY_SELECTED_SERVER, key),
                        "Failed to update selected profile",
                    )
                }
            }
        }

        return key
    }

    /**
     * Saves a profile batch before publishing its group index and removing replaced payloads.
     *
     * @param profiles Generated GUIDs and parsed profiles, in insertion order.
     * @param rawConfigs Optional raw configuration payloads keyed by profile GUID.
     * @param subscriptionId The destination subscription ID.
     * @param append Whether to append to the existing group index.
     */
    internal fun saveServerProfiles(
        profiles: Map<String, ProfileItem>,
        rawConfigs: Map<String, String>,
        subscriptionId: String,
        append: Boolean,
    ) {
        if (profiles.isEmpty()) return

        withProfileIndexLock {
            val replacedServers = if (append) {
                emptyList()
            } else {
                decodeServerList(subscriptionId).toList()
            }
            val previousSelection = getSelectServer()
            val selectedProfile = if (!append &&
                previousSelection != null &&
                previousSelection in replacedServers
            ) {
                decodeServerConfig(previousSelection)
            } else {
                null
            }
            val replacementSelection = ProfileReplacement.findSelectedReplacement(
                profiles = profiles,
                currentSelection = previousSelection,
                selectedProfile = selectedProfile,
            )

            profiles.forEach { (guid, profile) ->
                requireStorageWrite(
                    profileFullStorage.encode(guid, JsonUtil.toJson(profile)),
                    "Failed to save profile payload",
                )
                rawConfigs[guid]?.let { raw ->
                    requireStorageWrite(
                        serverRawStorage.encode(guid, raw),
                        "Failed to save raw profile payload",
                    )
                }
            }

            val serverList = if (append) {
                decodeServerList(subscriptionId)
            } else {
                mutableListOf()
            }
            val indexedServers = serverList.toHashSet()
            profiles.keys.forEach { guid ->
                if (indexedServers.add(guid)) {
                    serverList.add(0, guid)
                }
            }
            requireStorageWrite(
                persistServerList(serverList, subscriptionId),
                "Failed to publish profile index",
            )
            replacementSelection?.let { guid ->
                requireStorageWrite(
                    mainStorage.encode(KEY_SELECTED_SERVER, guid),
                    "Failed to update selected profile",
                )
            }
            if (replacedServers.isEmpty()) return@withProfileIndexLock

            val protectedServer = replacementSelection ?: previousSelection
            val referencedByOtherGroups = decodeServersReferencedByOtherGroups(subscriptionId)
            val removablePayloads = ProfileReplacement.findRemovablePayloads(
                replacedServers = replacedServers,
                replacementServers = profiles.keys,
                protectedServer = protectedServer,
                serversReferencedByOtherGroups = referencedByOtherGroups,
            )
            removeProfilePayloads(removablePayloads)
        }
    }

    /**
     * Removes the server configuration.
     *
     * @param guid The server GUID.
     */
    fun removeServer(guid: String) {
        if (guid.isBlank()) return

        withProfileIndexLock {
            // Central feed profiles are owned by PARSCLOUD. User-facing delete actions
            // must never remove them; an explicit source refresh uses removeServers().
            if (isCentralProfileGuid(guid)) return@withProfileIndexLock

            val config = decodeServerConfig(guid)
            val indexedGroupIds = mainStorage.allKeys()
                ?.filter { it.startsWith(KEY_SUB_SERVER_PREFIX) }
                ?.map { it.removePrefix(KEY_SUB_SERVER_PREFIX) }
                .orEmpty()
            val knownGroups = (decodeSubsList() + indexedGroupIds + DEFAULT_SUBSCRIPTION_ID).distinct()
            val indexedGroups = knownGroups.filter { guid in decodeServerList(it) }
            val targetGroups = indexedGroups.ifEmpty {
                listOf(getSubscriptionId(config?.subscriptionId))
            }

            // Publish every index update before removing the profile payload. If an
            // index write fails, the profile data remains available for recovery.
            targetGroups.forEach { subscriptionId ->
                val serverList = decodeServerList(subscriptionId)
                if (serverList.remove(guid)) {
                    requireStorageWrite(
                        persistServerList(serverList, subscriptionId),
                        "Failed to update subscription profile index",
                    )
                }
            }

            if (getSelectServer() == guid) {
                mainStorage.remove(KEY_SELECTED_SERVER)
            }
            removeProfilePayloads(listOf(guid))
        }
    }

    /**
     * Removes the server configurations via subscription ID.
     *
     * @param subscriptionId The subscription ID.
     */
    fun removeServerViaSubid(subscriptionId: String?) {
        val subId = getSubscriptionId(subscriptionId)
        if (isCentralSubscriptionId(subId)) return
        withProfileIndexLock {
            val serverList = decodeServerList(subId)
            val removedGuids = serverList.toList()
            // A GUID can be referenced by more than one group. If any other group
            // index is unreadable, preserve payloads rather than risk deleting a
            // profile that is still in use elsewhere.
            val referencedByOtherGroups = decodeServersReferencedByOtherGroups(subId)

            // Persist the empty index before deleting payloads. If the index write
            // fails, the old index and its payloads remain intact and readable.
            serverList.clear()
            requireStorageWrite(
                persistServerList(serverList, subId),
                "Failed to clear subscription profile index",
            )

            val removableGuids = referencedByOtherGroups
                ?.let { referenced -> removedGuids.filterNot { it in referenced } }
                .orEmpty()
            if (getSelectServer()?.let { it in removableGuids } == true) {
                mainStorage.remove(KEY_SELECTED_SERVER)
            }
            removeProfilePayloads(removableGuids)
        }
    }

    /**
     * Removes multiple server configurations from a subscription.
     *
     * @param guids The list of server GUIDs.
     * @param subscriptionId The subscription ID.
     */
    fun removeServers(guids: List<String>, subscriptionId: String) {
        if (guids.isEmpty()) return

        withProfileIndexLock {
            val subId = getSubscriptionId(subscriptionId)
            // A source refresh may clear its own central cache, but a personal-group
            // operation cannot delete a profile owned by a central PARSCLOUD feed.
            val requestedGuids = if (isCentralSubscriptionId(subId)) {
                guids.distinct().filter(::isCentralProfileGuid)
            } else {
                guids.distinct().filterNot(::isCentralProfileGuid)
            }
            if (requestedGuids.isEmpty()) return@withProfileIndexLock

            val referencedByOtherGroups = decodeServersReferencedByOtherGroups(subId)
            val serverList = decodeServerList(subId)
            if (serverList.removeAll(requestedGuids.toSet())) {
                requireStorageWrite(
                    persistServerList(serverList, subId),
                    "Failed to update subscription profile index",
                )
            }

            val removableGuids = referencedByOtherGroups
                ?.let { referenced -> requestedGuids.filterNot { it in referenced } }
                .orEmpty()
            if (getSelectServer()?.let { it in removableGuids } == true) {
                mainStorage.remove(KEY_SELECTED_SERVER)
            }
            removeProfilePayloads(removableGuids)
        }
    }

    /**
     * Decodes the server affiliation information.
     *
     * @param guid The server GUID.
     * @return The server affiliation information.
     */
    fun decodeServerAffiliationInfo(guid: String): ServerAffiliationInfo? {
        if (guid.isBlank()) {
            return null
        }
        val json = serverAffStorage.decodeString(guid)
        if (json.isNullOrBlank()) {
            return null
        }
        return JsonUtil.fromJsonSafe(json, ServerAffiliationInfo::class.java)
    }

    /**
     * Encodes the server test delay in milliseconds.
     *
     * @param guid The server GUID.
     * @param testResult The test delay in milliseconds.
     */
    fun encodeServerTestDelayMillis(guid: String, testResult: Long) {
        if (guid.isBlank()) {
            return
        }
        val aff = decodeServerAffiliationInfo(guid) ?: ServerAffiliationInfo()
        aff.testDelayMillis = testResult
        serverAffStorage.encode(guid, JsonUtil.toJson(aff))
    }

    /**
     * Clears all test delay results.
     *
     * @param keys The list of server GUIDs.
     */
    fun clearAllTestDelayResults(keys: List<String>?) {
        keys?.forEach { key ->
            decodeServerAffiliationInfo(key)?.let { aff ->
                aff.testDelayMillis = 0
                serverAffStorage.encode(key, JsonUtil.toJson(aff))
            }
        }
    }

    /**
     * Removes all server configurations.
     *
     * @return The number of server configurations removed.
     */
    fun removeAllServer(): Int = withProfileIndexLock {
        // Rebuild SUB_IDS from subscription metadata first if an older installation
        // has a missing/empty index.
        initSubsList()

        val indexedGroupIds = mainStorage.allKeys()
            ?.filter { it.startsWith(KEY_SUB_SERVER_PREFIX) }
            ?.map { it.removePrefix(KEY_SUB_SERVER_PREFIX) }
            .orEmpty()
        val groupIds = (decodeSubsList() + indexedGroupIds + DEFAULT_SUBSCRIPTION_ID).distinct()

        val profileKeys = profileFullStorage.allKeys()?.toList().orEmpty()
        // Keep profiles identified by central ownership, plus orphaned IDs still
        // referenced by a central index. Unknown/unreadable profile payloads fail closed.
        val protectedGuids = linkedSetOf<String>().apply {
            CENTRAL_SUBSCRIPTION_IDS.forEach { addAll(decodeServerList(it)) }
            profileKeys.forEach { guid ->
                val profile = decodeServerConfig(guid)
                if (profile == null || isCentralSubscriptionId(profile.subscriptionId)) add(guid)
            }
        }
        val removableGuids = profileKeys.filter { guid ->
            guid !in protectedGuids && decodeServerConfig(guid) != null
        }

        // Clear personal indexes, but retain the central indexes and any central IDs
        // that were accidentally referenced by a personal index.
        groupIds.forEach { subscriptionId ->
            if (isCentralSubscriptionId(subscriptionId)) return@forEach
            val retained = decodeServerList(subscriptionId).filter { it in protectedGuids }
            requireStorageWrite(
                persistServerList(retained, subscriptionId),
                "Failed to clear personal subscription profile index",
            )
        }

        // Preserve the active central profile; clear selection only when it belongs
        // to a profile that is actually being removed.
        getSelectServer()?.takeIf { it !in protectedGuids }?.let {
            mainStorage.remove(KEY_SELECTED_SERVER)
        }

        val keys = removableGuids.toTypedArray()
        if (keys.isNotEmpty()) {
            profileFullStorage.removeValuesForKeys(keys)
            serverAffStorage.removeValuesForKeys(keys)
            serverRawStorage.removeValuesForKeys(keys)
        }

        val remainingProfileKeys = profileFullStorage.allKeys()?.toSet().orEmpty()
        val remainingAffiliationKeys = serverAffStorage.allKeys()?.toSet().orEmpty()
        val remainingRawKeys = serverRawStorage.allKeys()?.toSet().orEmpty()
        if (removableGuids.any { guid ->
                guid in remainingProfileKeys ||
                    guid in remainingAffiliationKeys ||
                    guid in remainingRawKeys
            }
        ) {
            throw ProfileStorageException("Failed to remove all personal profile payloads")
        }
        removableGuids.size
    }

    /**
     * Removes invalid server configurations.
     *
     * @param guid The server GUID.
     * @return The number of server configurations removed.
     */
    fun removeInvalidServer(guid: String): Int {
        var count = 0
        val candidates = if (guid.isNotEmpty()) listOf(guid) else serverAffStorage.allKeys()?.toList().orEmpty()
        candidates.forEach { key ->
            if (isCentralProfileGuid(key)) return@forEach
            val aff = decodeServerAffiliationInfo(key) ?: return@forEach
            if (aff.testDelayMillis < 0L) {
                removeServer(key)
                if (decodeServerConfig(key) == null) count++
            }
        }
        return count
    }

    /**
     * Encodes the raw server configuration.
     *
     * @param guid The server GUID.
     * @param config The raw server configuration.
     */
    fun encodeServerRaw(guid: String, config: String) {
        serverRawStorage.encode(guid, config)
    }

    /**
     * Decodes the raw server configuration.
     *
     * @param guid The server GUID.
     * @return The raw server configuration.
     */
    fun decodeServerRaw(guid: String): String? {
        return serverRawStorage.decodeString(guid)
    }

    /**
     * Removes profile payloads that are provably absent from their raw SUB_SERVERS_* index.
     *
     * SUB_IDS and SUB are intentionally ignored: either store can be missing after MMKV
     * recovery while the group indexes still identify live profiles. If any group index or
     * profile payload needed for a decision is unreadable, that data is preserved.
     *
     * @return The number of profile payloads removed, or null if cleanup could not run safely.
     */
    internal fun removeOrphanedServerProfiles(): Int? = synchronized(mainStorage) {
        mainStorage.lock()
        try {
            val indexedServersBySubscription = mainStorage.allKeys().orEmpty()
                .asSequence()
                .filter { key -> key.startsWith(KEY_SUB_SERVER_PREFIX) }
                .associate { key ->
                    val subscriptionId = key.removePrefix(KEY_SUB_SERVER_PREFIX)
                    val json = mainStorage.decodeString(key)
                    val serverIds = if (json.isNullOrBlank()) {
                        null
                    } else {
                        JsonUtil.fromJsonSafe(json, Array<String>::class.java)?.toSet()
                    }
                    subscriptionId to serverIds
                }

            val profiles = profileFullStorage.allKeys().orEmpty().map { guid ->
                StoredProfileReference(
                    guid = guid,
                    subscriptionId = decodeServerConfig(guid)?.subscriptionId,
                )
            }
            val centralProfileGuids = profiles
                .filter { isCentralSubscriptionId(it.subscriptionId) }
                .mapTo(mutableSetOf()) { it.guid }
            val orphans = OrphanProfileCleaner.findOrphans(
                profiles = profiles,
                indexedServersBySubscription = indexedServersBySubscription,
                selectedServer = getSelectServer(),
                protectedProfileGuids = centralProfileGuids,
            ) ?: return@synchronized null

            if (orphans.isNotEmpty()) {
                val keys = orphans.toTypedArray()
                profileFullStorage.removeValuesForKeys(keys)
                serverAffStorage.removeValuesForKeys(keys)
                serverRawStorage.removeValuesForKeys(keys)
            }
            orphans.size
        } finally {
            mainStorage.unlock()
        }
    }

    //endregion

    //region Subscriptions

    private fun getSubscriptionId(subscriptionId: String?): String {
        return subscriptionId?.ifEmpty { DEFAULT_SUBSCRIPTION_ID } ?: DEFAULT_SUBSCRIPTION_ID
    }

    /**
     * Initializes the subscription list.
     */
    private fun initSubsList() {
        val subsList = decodeSubsList()
        if (subsList.isNotEmpty()) {
            return
        }
        subStorage.allKeys()?.forEach { key ->
            subsList.add(key)
        }
        encodeSubsList(subsList)
    }

    /**
     * Decodes the subscriptions.
     *
     * @return The list of subscriptions.
     */
    fun decodeSubscriptions(): List<SubscriptionCache> {
        initSubsList()

        val subscriptions = mutableListOf<SubscriptionCache>()
        decodeSubsList().forEach { key ->
            val json = subStorage.decodeString(key)
            if (!json.isNullOrBlank()) {
                val item = JsonUtil.fromJsonSafe(json, SubscriptionItem::class.java) ?: SubscriptionItem()
                subscriptions.add(SubscriptionCache(key, item))
            }
        }
        return subscriptions
    }

    /**
     * Removes the subscription.
     *
     * @param subid The subscription ID.
     */
    fun removeSubscription(subid: String) {
        // Central subscriptions are managed by PARSCLOUD, not by the generic
        // subscription editor. Their metadata and profile index remain protected.
        if (isCentralSubscriptionId(subid)) return

        subStorage.remove(subid)
        val subsList = decodeSubsList()
        subsList.remove(subid)
        encodeSubsList(subsList)

        removeServerViaSubid(subid)
    }

    /**
     * Encodes the subscription.
     *
     * @param guid The subscription GUID.
     * @param subItem The subscription item.
     */
    fun encodeSubscription(guid: String, subItem: SubscriptionItem) {
        val key = guid.ifBlank { Utils.getUuid() }
        subStorage.encode(key, JsonUtil.toJson(subItem))

        val subsList = decodeSubsList()
        if (!subsList.contains(key)) {
            subsList.add(key)
            encodeSubsList(subsList)
        }
    }

    /**
     * Decodes the subscription.
     *
     * @param subscriptionId The subscription ID.
     * @return The subscription item.
     */
    fun isCentralSubscriptionId(subscriptionId: String?): Boolean =
        subscriptionId?.let { it in CENTRAL_SUBSCRIPTION_IDS } == true

    private fun isCentralProfileGuid(guid: String): Boolean {
        if (guid.isBlank()) return false
        val profile = decodeServerConfig(guid)
        return isCentralSubscriptionId(profile?.subscriptionId) ||
            CENTRAL_SUBSCRIPTION_IDS.any { guid in decodeServerList(it) }
    }

    fun isCentralProfile(guid: String): Boolean = isCentralProfileGuid(guid)

    fun decodeSubscription(subscriptionId: String): SubscriptionItem? {
        val json = subStorage.decodeString(subscriptionId) ?: return null
        return JsonUtil.fromJsonSafe(json, SubscriptionItem::class.java)
    }

    /**
     * Encodes the subscription list.
     *
     * @param subsList The list of subscription IDs.
     */
    fun encodeSubsList(subsList: MutableList<String>) {
        mainStorage.encode(KEY_SUB_IDS, JsonUtil.toJson(subsList))
    }

    /**
     * Decodes the subscription list.
     *
     * @return The list of subscription IDs.
     */
    fun decodeSubsList(): MutableList<String> {
        val json = mainStorage.decodeString(KEY_SUB_IDS)
        return if (json.isNullOrBlank()) {
            mutableListOf()
        } else {
            JsonUtil.fromJsonSafe(json, Array<String>::class.java)?.toMutableList() ?: mutableListOf()
        }
    }

    //endregion

    //region Asset

    /**
     * Decodes the asset URLs.
     *
     * @return The list of asset URLs.
     */
    fun decodeAssetUrls(): List<AssetUrlCache> {
        val assetUrlItems = mutableListOf<AssetUrlCache>()
        assetStorage.allKeys()?.forEach { key ->
            val json = assetStorage.decodeString(key)
            if (!json.isNullOrBlank()) {
                val item = JsonUtil.fromJsonSafe(json, AssetUrlItem::class.java) ?: AssetUrlItem()
                assetUrlItems.add(AssetUrlCache(key, item))
            }
        }
        return assetUrlItems.sortedBy { it.assetUrl.addedTime }
    }

    /**
     * Removes the asset URL.
     *
     * @param assetid The asset ID.
     */
    fun removeAssetUrl(assetid: String) {
        assetStorage.remove(assetid)
    }

    /**
     * Encodes the asset.
     *
     * @param assetid The asset ID.
     * @param assetItem The asset item.
     */
    fun encodeAsset(assetid: String, assetItem: AssetUrlItem) {
        val key = assetid.ifBlank { Utils.getUuid() }
        assetStorage.encode(key, JsonUtil.toJson(assetItem))
    }

    /**
     * Decodes the asset.
     *
     * @param assetid The asset ID.
     * @return The asset item.
     */
    fun decodeAsset(assetid: String): AssetUrlItem? {
        val json = assetStorage.decodeString(assetid) ?: return null
        return JsonUtil.fromJsonSafe(json, AssetUrlItem::class.java)
    }

    //endregion

    //region Routing

    /**
     * Decodes the routing rulesets.
     *
     * @return The list of routing rulesets.
     */
    fun decodeRoutingRulesets(): MutableList<RulesetItem>? {
        val ruleset = settingsStorage.decodeString(PREF_ROUTING_RULESET)
        if (ruleset.isNullOrEmpty()) return null
        return JsonUtil.fromJsonSafe(ruleset, Array<RulesetItem>::class.java)?.toMutableList() ?: mutableListOf()
    }

    /**
     * Encodes the routing rulesets.
     *
     * @param rulesetList The list of routing rulesets.
     */
    fun encodeRoutingRulesets(rulesetList: MutableList<RulesetItem>?) {
        if (rulesetList.isNullOrEmpty())
            encodeSettings(PREF_ROUTING_RULESET, "")
        else
            encodeSettings(PREF_ROUTING_RULESET, JsonUtil.toJson(rulesetList))
    }

    //endregion

    //region settings
    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: String?): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: Int): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: Long): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: Float): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: Boolean): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: MutableSet<String>): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Decodes the settings string.
     *
     * @param key The settings key.
     * @return The settings value.
     */
    fun decodeSettingsString(key: String): String? {
        return settingsStorage.decodeString(key)
    }

    /** True when the key is present, even if its value cannot currently be decoded. */
    fun containsSettingsKey(key: String): Boolean {
        return settingsStorage.containsKey(key)
    }

    /**
     * Decodes the settings string.
     *
     * @param key The settings key.
     * @param defaultValue The default value.
     * @return The settings value.
     */
    fun decodeSettingsString(key: String, defaultValue: String?): String? {
        return settingsStorage.decodeString(key, defaultValue)
    }

    /**
     * Decodes the settings integer.
     *
     * @param key The settings key.
     * @param defaultValue The default value.
     * @return The settings value.
     */
    fun decodeSettingsInt(key: String, defaultValue: Int): Int {
        return settingsStorage.decodeInt(key, defaultValue)
    }

    /**
     * Decodes the settings long.
     *
     * @param key The settings key.
     * @param defaultValue The default value.
     * @return The settings value.
     */
    fun decodeSettingsLong(key: String, defaultValue: Long): Long {
        return settingsStorage.decodeLong(key, defaultValue)
    }

    /**
     * Decodes the settings float.
     *
     * @param key The settings key.
     * @param defaultValue The default value.
     * @return The settings value.
     */
    fun decodeSettingsFloat(key: String, defaultValue: Float): Float {
        return settingsStorage.decodeFloat(key, defaultValue)
    }

    /**
     * Decodes the settings boolean.
     *
     * @param key The settings key.
     * @return The settings value.
     */
    fun decodeSettingsBool(key: String): Boolean {
        return settingsStorage.decodeBool(key, false)
    }

    /**
     * Decodes the settings boolean.
     *
     * @param key The settings key.
     * @param defaultValue The default value.
     * @return The settings value.
     */
    fun decodeSettingsBool(key: String, defaultValue: Boolean): Boolean {
        return settingsStorage.decodeBool(key, defaultValue)
    }

    /**
     * Decodes the settings string set.
     *
     * @param key The settings key.
     * @return The settings value.
     */
    fun decodeSettingsStringSet(key: String): MutableSet<String>? {
        return settingsStorage.decodeStringSet(key)
    }


    /**
     * Encodes the start on boot setting.
     *
     * @param startOnBoot Whether to start on boot.
     */
    fun encodeStartOnBoot(startOnBoot: Boolean) {
        encodeSettings(PREF_IS_BOOTED, startOnBoot)
    }

    /**
     * Decodes the start on boot setting.
     *
     * @return Whether to start on boot.
     */
    fun decodeStartOnBoot(): Boolean {
        return decodeSettingsBool(PREF_IS_BOOTED, false)
    }

    //endregion

    //region WebDAV

    /**
     * Encodes the WebDAV config as JSON into storage.
     */
    fun encodeWebDavConfig(config: WebDavConfig): Boolean {
        return mainStorage.encode(KEY_WEBDAV_CONFIG, JsonUtil.toJson(config))
    }

    /**
     * Decodes the WebDAV config from storage.
     */
    fun decodeWebDavConfig(): WebDavConfig? {
        val json = mainStorage.decodeString(KEY_WEBDAV_CONFIG) ?: return null
        return JsonUtil.fromJsonSafe(json, WebDavConfig::class.java)
    }

    //endregion

    //region Compose helpers for Settings

    /**
     * MMKV-backed String state, auto-persists and notifies on change.
     */
    @Composable
    fun rememberMmkvString(
        key: String,
        default: String = ""
    ): MutableState<String> {
        val state = remember(key) {
            mutableStateOf(decodeSettingsString(key, default) ?: default)
        }

        LaunchedEffect(key) {
            snapshotFlow { state.value }
                .drop(1)
                .distinctUntilChanged()
                .collectLatest { value ->
                    encodeSettings(key, value)
                    SettingsChangeManager.notifySettingChanged(key)
                }
        }
        return state
    }

    /**
     * MMKV-backed Boolean state, auto-persists and notifies on change.
     */
    @Composable
    fun rememberMmkvBool(
        key: String,
        default: Boolean = false
    ): MutableState<Boolean> {
        val state = remember(key) {
            mutableStateOf(decodeSettingsBool(key, default))
        }

        LaunchedEffect(key) {
            snapshotFlow { state.value }
                .drop(1)
                .distinctUntilChanged()
                .collectLatest { value ->
                    encodeSettings(key, value)
                    SettingsChangeManager.notifySettingChanged(key)
                }
        }
        return state
    }

    //endregion
}
