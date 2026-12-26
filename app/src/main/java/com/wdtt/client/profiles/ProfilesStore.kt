package com.wdtt.client

import android.content.Context
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.UUID

data class ConnectionProfile(
    val id: String,
    val name: String,
    val peer: String,
    val vkHashes: String,
    val workersPerHash: Int,
    val listenPort: Int,
    val password: String,
    val trafficMb: Double = 0.0,
    val groupId: String = "",
    val useGlobalHashes: Boolean = vkHashes.isBlank()
)

data class ProfileGroup(
    val id: String,
    val name: String
)

data class ProfileSubscription(
    val id: String,
    val name: String,
    val url: String,
    val description: String = "",
    val groupId: String = "",
    val trafficLimitMb: Double = 0.0,
    val remoteTrafficUsedMb: Double = 0.0,
    val remoteUpdatedAt: String = "",
    val lastSyncAt: Long = 0L,
    val lastSyncError: String = ""
)

class ProfilesStore(context: Context) {
    private val appContext = context.applicationContext
    private val settings = SettingsStore(appContext)

    companion object {
        private val Context.dataStore by preferencesDataStore("profiles")
        private const val IDS_KEY = "profiles_ids"
        private fun idsKey() = stringPreferencesKey(IDS_KEY)

        private fun nameKey(id: String) = stringPreferencesKey("profile_name_$id")
        private fun peerKey(id: String) = stringPreferencesKey("profile_peer_$id")
        private fun hashesKey(id: String) = stringPreferencesKey("profile_hashes_$id")
        private fun workersKey(id: String) = intPreferencesKey("profile_workers_$id")
        private fun portKey(id: String) = intPreferencesKey("profile_port_$id")
        private fun passKey(id: String) = stringPreferencesKey("profile_pass_enc_$id")
        private fun useGlobalHashesKey(id: String) = booleanPreferencesKey("profile_use_global_hashes_$id")
        private fun trafficKey(id: String) = androidx.datastore.preferences.core.doublePreferencesKey("profile_traffic_$id")
        private fun groupIdKey(id: String) = stringPreferencesKey("profile_group_id_$id")

        private const val GROUPS_IDS_KEY = "groups_ids"
        private fun groupsIdsKey() = stringPreferencesKey(GROUPS_IDS_KEY)
        private fun groupNameKey(id: String) = stringPreferencesKey("group_name_$id")

        private const val SUBSCRIPTIONS_IDS_KEY = "subscriptions_ids"
        private fun subscriptionsIdsKey() = stringPreferencesKey(SUBSCRIPTIONS_IDS_KEY)
        private fun subNameKey(id: String) = stringPreferencesKey("sub_name_$id")
        private fun subUrlKey(id: String) = stringPreferencesKey("sub_url_$id")
        private fun subDescKey(id: String) = stringPreferencesKey("sub_desc_$id")
        private fun subGroupIdKey(id: String) = stringPreferencesKey("sub_group_id_$id")
        private fun subTrafficLimitKey(id: String) = androidx.datastore.preferences.core.doublePreferencesKey("sub_traffic_limit_$id")
        private fun subRemoteTrafficKey(id: String) = androidx.datastore.preferences.core.doublePreferencesKey("sub_remote_traffic_$id")
        private fun subRemoteUpdatedKey(id: String) = stringPreferencesKey("sub_remote_updated_$id")
        private fun subLastSyncKey(id: String) = androidx.datastore.preferences.core.longPreferencesKey("sub_last_sync_$id")
        private fun subLastErrorKey(id: String) = stringPreferencesKey("sub_last_error_$id")

        /** Входы подписанного конфига, удалённые пользователем: обновление их не возвращает. */
        private val DELETED_REMOTE = stringPreferencesKey("remote_config_deleted_ids")

        private fun splitIds(raw: String?): List<String> =
            raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

        private fun readProfiles(prefs: Preferences, decrypt: (String) -> String?): List<ConnectionProfile> =
            splitIds(prefs[idsKey()]).map { id ->
                ConnectionProfile(
                    id = id,
                    name = prefs[nameKey(id)] ?: "",
                    peer = prefs[peerKey(id)] ?: "",
                    vkHashes = prefs[hashesKey(id)] ?: "",
                    workersPerHash = prefs[workersKey(id)] ?: 9,
                    listenPort = prefs[portKey(id)] ?: 9000,
                    password = decrypt(prefs[passKey(id)] ?: "") ?: "",
                    trafficMb = prefs[trafficKey(id)] ?: 0.0,
                    groupId = prefs[groupIdKey(id)] ?: "",
                    useGlobalHashes = prefs[useGlobalHashesKey(id)] ?: true,
                )
            }

        internal fun putProfile(prefs: MutablePreferences, profile: ConnectionProfile, encrypt: (String) -> String) {
            val ids = splitIds(prefs[idsKey()])
            if (profile.id !in ids) prefs[idsKey()] = (ids + profile.id).joinToString(",")
            prefs[nameKey(profile.id)] = profile.name
            prefs[peerKey(profile.id)] = profile.peer
            prefs[hashesKey(profile.id)] = profile.vkHashes
            prefs[workersKey(profile.id)] = profile.workersPerHash
            prefs[portKey(profile.id)] = profile.listenPort
            prefs[passKey(profile.id)] = encrypt(profile.password)
            prefs[trafficKey(profile.id)] = profile.trafficMb
            prefs[groupIdKey(profile.id)] = profile.groupId
            prefs[useGlobalHashesKey(profile.id)] = profile.useGlobalHashes
        }

        internal fun removeProfile(prefs: MutablePreferences, id: String) {
            prefs[idsKey()] = (splitIds(prefs[idsKey()]) - id).joinToString(",")
            if (RemoteConfigSync.isManaged(id)) {
                prefs[DELETED_REMOTE] = (splitIds(prefs[DELETED_REMOTE]) + id).distinct().joinToString(",")
            }
            prefs.remove(nameKey(id))
            prefs.remove(peerKey(id))
            prefs.remove(hashesKey(id))
            prefs.remove(workersKey(id))
            prefs.remove(portKey(id))
            prefs.remove(passKey(id))
            prefs.remove(useGlobalHashesKey(id))
            prefs.remove(trafficKey(id))
            prefs.remove(groupIdKey(id))
        }

        internal fun addTraffic(prefs: MutablePreferences, id: String, additionalMb: Double) {
            prefs[trafficKey(id)] = (prefs[trafficKey(id)] ?: 0.0) + additionalMb
        }

        internal fun reorder(prefs: MutablePreferences, newOrderForSubset: List<String>) {
            val ids = splitIds(prefs[idsKey()]).toMutableList()
            val positions = ids.indices.filter { ids[it] in newOrderForSubset }
            if (positions.size == newOrderForSubset.size) {
                positions.forEachIndexed { i, position -> ids[position] = newOrderForSubset[i] }
                prefs[idsKey()] = ids.joinToString(",")
            } else if (newOrderForSubset.containsAll(ids)) {
                prefs[idsKey()] = newOrderForSubset.joinToString(",")
            }
        }

        internal fun deletedRemoteProfiles(prefs: Preferences): Set<String> = splitIds(prefs[DELETED_REMOTE]).toSet()

        /**
         * Сливает конфиг с тем, что лежит в [prefs] сейчас. У существующих профилей
         * пишутся только управляемые поля: остальное могло измениться, пока конфиг
         * скачивался. [restore] — удалённые входы, которые пользователь попросил вернуть.
         */
        internal fun mergeRemoteConfig(
            prefs: MutablePreferences,
            bundle: RemoteConfigBundle,
            restore: Set<String>,
            decrypt: (String) -> String?,
            encrypt: (String) -> String,
        ): RemoteConfigPlan {
            val existing = readProfiles(prefs, decrypt).associateBy { it.id }
            val deleted = deletedRemoteProfiles(prefs) - restore
            val plan = RemoteConfigSync.plan(existing.values.toList(), bundle, deleted)
            for (profile in plan.profiles) {
                val old = existing[profile.id]
                if (old == null) {
                    putProfile(prefs, profile, encrypt)
                    continue
                }
                prefs[nameKey(profile.id)] = profile.name
                prefs[peerKey(profile.id)] = profile.peer
                prefs[hashesKey(profile.id)] = profile.vkHashes
                prefs[useGlobalHashesKey(profile.id)] = profile.useGlobalHashes
                if (profile.password != old.password) prefs[passKey(profile.id)] = encrypt(profile.password)
            }
            val groupId = RemoteConfigSync.GROUP_ID
            val groups = splitIds(prefs[groupsIdsKey()])
            if (groupId !in groups && plan.profiles.any { it.groupId == groupId }) {
                prefs[groupsIdsKey()] = (groups + groupId).joinToString(",")
                prefs[groupNameKey(groupId)] = RemoteConfigSync.GROUP_NAME
            }
            if (plan.order.isNotEmpty()) reorder(prefs, plan.order)
            // Нет пароля — вход ещё не вернулся, пометка нужна следующей попытке.
            prefs[DELETED_REMOTE] = (deletedRemoteProfiles(prefs) - plan.order.toSet()).joinToString(",")
            return plan
        }
    }

    private val dataStore = appContext.dataStore
    private val secureStore = SecureStringStore(appContext)

    val profiles: Flow<List<ConnectionProfile>> = dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs -> readProfiles(prefs, secureStore::decrypt) }

    val groups: Flow<List<ProfileGroup>> = dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val idsRaw = prefs[groupsIdsKey()] ?: ""
            if (idsRaw.isBlank()) return@map emptyList()
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val list = mutableListOf<ProfileGroup>()
            for (id in ids) {
                val name = prefs[groupNameKey(id)] ?: ""
                list.add(ProfileGroup(id, name))
            }
            list
        }

    val subscriptions: Flow<List<ProfileSubscription>> = dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val idsRaw = prefs[subscriptionsIdsKey()] ?: ""
            if (idsRaw.isBlank()) return@map emptyList()
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            ids.mapNotNull { id ->
                val name = prefs[subNameKey(id)] ?: return@mapNotNull null
                val url = prefs[subUrlKey(id)] ?: ""
                ProfileSubscription(
                    id = id,
                    name = name,
                    url = url,
                    description = prefs[subDescKey(id)] ?: "",
                    groupId = prefs[subGroupIdKey(id)] ?: "",
                    trafficLimitMb = prefs[subTrafficLimitKey(id)] ?: 0.0,
                    remoteTrafficUsedMb = prefs[subRemoteTrafficKey(id)] ?: 0.0,
                    remoteUpdatedAt = prefs[subRemoteUpdatedKey(id)] ?: "",
                    lastSyncAt = prefs[subLastSyncKey(id)] ?: 0L,
                    lastSyncError = prefs[subLastErrorKey(id)] ?: ""
                )
        }
    }

    suspend fun saveSubscription(sub: ProfileSubscription) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            val idsRaw = prefs[subscriptionsIdsKey()] ?: ""
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            if (!ids.contains(sub.id)) ids.add(sub.id)
            prefs[subscriptionsIdsKey()] = ids.joinToString(",")
            prefs[subNameKey(sub.id)] = sub.name
            prefs[subUrlKey(sub.id)] = sub.url
            prefs[subDescKey(sub.id)] = sub.description
            prefs[subGroupIdKey(sub.id)] = sub.groupId
            prefs[subTrafficLimitKey(sub.id)] = sub.trafficLimitMb
            prefs[subRemoteTrafficKey(sub.id)] = sub.remoteTrafficUsedMb
            prefs[subRemoteUpdatedKey(sub.id)] = sub.remoteUpdatedAt
            prefs[subLastSyncKey(sub.id)] = sub.lastSyncAt
            prefs[subLastErrorKey(sub.id)] = sub.lastSyncError
        }
    }

    suspend fun deleteSubscription(id: String) = withContext(Dispatchers.IO) {
        val sub = getSubscriptionOnce(id)
        if (sub?.groupId?.isNotBlank() == true) {
            deleteProfilesInGroup(sub.groupId)
            dataStore.edit { prefs ->
                val idsRaw = prefs[groupsIdsKey()] ?: ""
                val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                ids.remove(sub.groupId)
                prefs[groupsIdsKey()] = ids.joinToString(",")
                prefs.remove(groupNameKey(sub.groupId))
            }
        }
        clearSubscriptionMetadata(id)
    }

    suspend fun getSubscriptionOnce(id: String): ProfileSubscription? {
        val prefs = dataStore.data.first()
        val name = prefs[subNameKey(id)] ?: return null
        return ProfileSubscription(
            id = id,
            name = name,
            url = prefs[subUrlKey(id)] ?: "",
            description = prefs[subDescKey(id)] ?: "",
            groupId = prefs[subGroupIdKey(id)] ?: "",
            trafficLimitMb = prefs[subTrafficLimitKey(id)] ?: 0.0,
            remoteTrafficUsedMb = prefs[subRemoteTrafficKey(id)] ?: 0.0,
            remoteUpdatedAt = prefs[subRemoteUpdatedKey(id)] ?: "",
            lastSyncAt = prefs[subLastSyncKey(id)] ?: 0L,
            lastSyncError = prefs[subLastErrorKey(id)] ?: ""
        )
    }

    suspend fun addSubscription(url: String): Result<ProfileSubscription> = withContext(Dispatchers.IO) {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Укажите адрес подписки"))

        try {
            val parsed = SubscriptionImport.fetch(trimmedUrl).getOrThrow()
            val groupName = parsed.subscriptionName?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@withContext Result.failure(IllegalArgumentException("В подписке не указано название"))
            importProfilesToGroup(groupName, parsed.profiles, fromSubscription = true)
            val groupId = findGroupByName(groupName)?.id ?: ""
            val id = UUID.randomUUID().toString()
            val sub = ProfileSubscription(
                id = id,
                name = groupName,
                url = trimmedUrl,
                description = parsed.description,
                groupId = groupId,
                trafficLimitMb = parsed.trafficLimitMb,
                remoteTrafficUsedMb = parsed.trafficUsedMb,
                remoteUpdatedAt = parsed.updatedAt,
                lastSyncAt = System.currentTimeMillis(),
                lastSyncError = ""
            )
            saveSubscription(sub)
            Result.success(sub)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun refreshSubscription(id: String): Result<Int> = withContext(Dispatchers.IO) {
        val sub = getSubscriptionOnce(id) ?: return@withContext Result.failure(IllegalStateException("Подписка не найдена"))
        if (sub.url.isBlank()) return@withContext Result.failure(IllegalStateException("Адрес подписки пуст"))

        try {
            val parsed = SubscriptionImport.fetch(sub.url).getOrThrow()
            val groupName = parsed.subscriptionName?.trim()?.takeIf { it.isNotEmpty() } ?: sub.name
            importProfilesToGroup(groupName, parsed.profiles, fromSubscription = true)
            val groupId = findGroupByName(groupName)?.id ?: sub.groupId
            saveSubscription(
                sub.copy(
                    name = groupName,
                    description = parsed.description.ifBlank { sub.description },
                    groupId = groupId,
                    trafficLimitMb = parsed.trafficLimitMb,
                    remoteTrafficUsedMb = parsed.trafficUsedMb,
                    remoteUpdatedAt = parsed.updatedAt,
                    lastSyncAt = System.currentTimeMillis(),
                    lastSyncError = ""
                )
            )
            Result.success(parsed.profiles.size)
        } catch (e: Exception) {
            saveSubscription(
                sub.copy(
                    lastSyncAt = System.currentTimeMillis(),
                    lastSyncError = e.message ?: "Ошибка"
                )
            )
            Result.failure(e)
        }
    }

    data class SubscriptionAutoRefreshResult(
        val refreshedOk: Int,
        val failed: Int,
        val skippedFresh: Int,
    )

    /**
     * Тихое автообновление: только «устаревшие» по интервалу, либо все при [SettingsStore.SUB_AUTO_REFRESH_EVERY_OPEN].
     * Не трогает свежие подписки. Вызывать когда туннель не запущен.
     */
    suspend fun autoRefreshSubscriptionsIfDue(intervalHours: Int): SubscriptionAutoRefreshResult =
        withContext(Dispatchers.IO) {
            if (intervalHours == SettingsStore.SUB_AUTO_REFRESH_NEVER) {
                return@withContext SubscriptionAutoRefreshResult(0, 0, 0)
            }
            val all = subscriptions.first()
            if (all.isEmpty()) return@withContext SubscriptionAutoRefreshResult(0, 0, 0)

            val now = System.currentTimeMillis()
            val due = if (intervalHours == SettingsStore.SUB_AUTO_REFRESH_EVERY_OPEN) {
                all
            } else {
                val minAgeMs = intervalHours.coerceAtLeast(1) * 60L * 60L * 1000L
                all.filter { now - it.lastSyncAt >= minAgeMs }
            }
            val skipped = all.size - due.size
            var ok = 0
            var fail = 0
            due.forEach { sub ->
                if (refreshSubscription(sub.id).isSuccess) ok++ else fail++
            }
            SubscriptionAutoRefreshResult(ok, fail, skipped)
        }

    suspend fun isSubscriptionGroup(groupId: String): Boolean {
        if (groupId.isBlank()) return false
        return subscriptions.first().any { it.groupId == groupId }
    }

    private suspend fun clearSubscriptionMetadata(id: String) {
        dataStore.edit { prefs ->
            val idsRaw = prefs[subscriptionsIdsKey()] ?: ""
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            ids.remove(id)
            prefs[subscriptionsIdsKey()] = ids.joinToString(",")
            prefs.remove(subNameKey(id))
            prefs.remove(subUrlKey(id))
            prefs.remove(subDescKey(id))
            prefs.remove(subGroupIdKey(id))
            prefs.remove(subTrafficLimitKey(id))
            prefs.remove(subRemoteTrafficKey(id))
            prefs.remove(subRemoteUpdatedKey(id))
            prefs.remove(subLastSyncKey(id))
            prefs.remove(subLastErrorKey(id))
        }
    }

    suspend fun saveProfile(profile: ConnectionProfile, fromSubscriptionSync: Boolean = false) = withContext(Dispatchers.IO) {
        if (!fromSubscriptionSync && profile.groupId.isNotBlank() && isSubscriptionGroup(profile.groupId)) {
            val existing = getProfileOnce(profile.id)
            if (existing == null || existing.groupId != profile.groupId) {
                throw IllegalArgumentException("В папку подписки нельзя добавлять профили вручную")
            }
        }
        dataStore.edit { prefs -> putProfile(prefs, profile, secureStore::encrypt) }
    }

    /**
     * Сохраняет правки профиля и, если он выбран, переносит их в активное подключение.
     * NonCancellable: уход с вкладки не должен оставить профиль и подключение разными.
     * true — активное подключение обновлено.
     */
    suspend fun saveEditedProfile(profile: ConnectionProfile): Boolean = withContext(NonCancellable) {
        saveProfile(profile)
        settings.syncActiveConnectionProfile(profile)
    }

    suspend fun saveGroup(group: ProfileGroup) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            val idsRaw = prefs[groupsIdsKey()] ?: ""
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            if (!ids.contains(group.id)) ids.add(group.id)
            prefs[groupsIdsKey()] = ids.joinToString(",")
            prefs[groupNameKey(group.id)] = group.name
        }
    }

    suspend fun deleteProfile(id: String) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs -> removeProfile(prefs, id) }
    }

    suspend fun findGroupByName(name: String): ProfileGroup? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        return groups.first().find { it.name.equals(trimmed, ignoreCase = true) }
    }

    suspend fun deleteProfilesInGroup(groupId: String) = withContext(Dispatchers.IO) {
        if (groupId.isBlank()) return@withContext
        val toDelete = profiles.first().filter { it.groupId == groupId }
        if (toDelete.isEmpty()) return@withContext
        val currentId = settings.currentProfileId.first()
        toDelete.forEach { deleteProfile(it.id) }
        if (toDelete.any { it.id == currentId }) {
            settings.saveCurrentProfile("", "")
        }
    }

    /** Существующая папка с тем же именем: профили в ней удаляются, затем импортируются новые. */
    suspend fun resolveGroupIdForImport(groupName: String, fromSubscription: Boolean = false): String = withContext(Dispatchers.IO) {
        val trimmed = groupName.trim()
        if (trimmed.isEmpty()) return@withContext ""
        val existing = findGroupByName(trimmed)
        if (existing != null) {
            if (!fromSubscription && isSubscriptionGroup(existing.id)) {
                throw IllegalArgumentException("Папка «$trimmed» — подписка, добавлять профили вручную нельзя")
            }
            deleteProfilesInGroup(existing.id)
            return@withContext existing.id
        }
        val newId = UUID.randomUUID().toString()
        saveGroup(ProfileGroup(newId, trimmed))
        newId
    }

    suspend fun importProfilesToGroup(groupName: String, profiles: List<ConnectionProfile>, fromSubscription: Boolean = false) = withContext(Dispatchers.IO) {
        val groupId = resolveGroupIdForImport(groupName, fromSubscription)
        for (p in profiles) {
            saveProfile(p.copy(id = UUID.randomUUID().toString(), groupId = groupId), fromSubscriptionSync = fromSubscription)
        }
    }

    suspend fun deleteGroup(id: String) = withContext(Dispatchers.IO) {
        subscriptions.first().find { it.groupId == id }?.let { clearSubscriptionMetadata(it.id) }
        deleteProfilesInGroup(id)
        dataStore.edit { prefs ->
            val idsRaw = prefs[groupsIdsKey()] ?: ""
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            ids.remove(id)
            prefs[groupsIdsKey()] = ids.joinToString(",")
            prefs.remove(groupNameKey(id))
        }
    }

    suspend fun createProfile(name: String, peer: String, vkHashes: String, workers: Int, listenPort: Int, password: String, groupId: String = ""): ConnectionProfile {
        val id = UUID.randomUUID().toString()
        val p = ConnectionProfile(id, name, peer, vkHashes, workers, listenPort, password, 0.0, groupId)
        saveProfile(p)
        return p
    }

    suspend fun getProfileOnce(id: String): ConnectionProfile? {
        val prefs = dataStore.data.first()
        val name = prefs[nameKey(id)] ?: return null
        val peer = prefs[peerKey(id)] ?: ""
        val hashes = prefs[hashesKey(id)] ?: ""
        val workers = prefs[workersKey(id)] ?: 9
        val port = prefs[portKey(id)] ?: 9000
        val enc = prefs[passKey(id)] ?: ""
        val pass = secureStore.decrypt(enc) ?: ""
        val traffic = prefs[trafficKey(id)] ?: 0.0
        val groupId = prefs[groupIdKey(id)] ?: ""
        val useGlobal = prefs[useGlobalHashesKey(id)] ?: hashes.isBlank()
        return ConnectionProfile(id, name, peer, hashes, workers, port, pass, traffic, groupId, useGlobal)
    }

    suspend fun incrementProfileTraffic(id: String, additionalTrafficMb: Double) = withContext(Dispatchers.IO) {
        if (id.isBlank() || additionalTrafficMb <= 0.0) return@withContext
        dataStore.edit { prefs -> addTraffic(prefs, id, additionalTrafficMb) }
    }

    suspend fun reorderProfiles(newOrderForSubset: List<String>) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs -> reorder(prefs, newOrderForSubset) }
    }

    suspend fun deletedRemoteProfiles(): Set<String> = deletedRemoteProfiles(dataStore.data.first())

    /**
     * Сливает подписанный конфиг с текущими профилями одной транзакцией. Она вложена
     * в транзакцию настроек, поэтому активное подключение получает ровно то, что
     * записано в профиль, а не затирает параллельную правку.
     */
    suspend fun mergeRemoteConfig(bundle: RemoteConfigBundle, restore: Set<String>): RemoteConfigPlan =
        withContext(NonCancellable + Dispatchers.IO) {
            var plan = RemoteConfigPlan(emptyList(), emptyList(), emptyList())
            settings.syncActiveConnectionProfile {
                dataStore.edit { prefs ->
                    plan = mergeRemoteConfig(prefs, bundle, restore, secureStore::decrypt, secureStore::encrypt)
                }
                plan.profiles
            }
            plan
        }

    /** Меняет свои хеши профиля, только если они всё ещё [expected]. */
    suspend fun replaceProfileHashes(id: String, expected: String, hashes: String): Boolean = withContext(Dispatchers.IO) {
        var done = false
        dataStore.edit { prefs ->
            if (prefs[nameKey(id)] == null || (prefs[hashesKey(id)] ?: "") != expected) return@edit
            prefs[hashesKey(id)] = hashes
            done = true
        }
        done
    }

    suspend fun updateProfileWorkers(id: String, workers: Int) = withContext(Dispatchers.IO) {
        if (id.isBlank() || workers <= 0) return@withContext
        dataStore.edit { prefs ->
            if (prefs[nameKey(id)] == null) return@edit
            prefs[workersKey(id)] = workers
        }
    }

    /** Делает профиль активным подключением; false — профиль удалён, настройки не тронуты. */
    suspend fun applyProfile(
        context: Context,
        id: String,
        preserveUserWorkers: Boolean = false,
    ): Boolean {
        val p = getProfileOnce(id) ?: return false
        settings.applyConnectionProfile(p, preserveUserWorkers)
        return true
    }
}
