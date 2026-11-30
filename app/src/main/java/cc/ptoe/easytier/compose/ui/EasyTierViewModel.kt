package cc.ptoe.easytier.compose.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cc.ptoe.easytier.compose.R
import cc.ptoe.easytier.compose.core.EasyTierRuntimeCoordinator
import cc.ptoe.easytier.compose.core.ProfileValidator
import cc.ptoe.easytier.compose.core.ValidationMessage
import cc.ptoe.easytier.compose.core.WebSyncResult
import cc.ptoe.easytier.compose.core.configServerHost
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.GlobalSettingsRepository
import cc.ptoe.easytier.compose.data.ProfileKind
import cc.ptoe.easytier.compose.data.ProfileRepository
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class EasyTierUiState(
    val profiles: List<EasyTierProfile> = emptyList(),
    val selectedProfileId: String? = null,
    val draft: EasyTierProfile? = null,
    val runtime: RuntimeStatus = RuntimeStatus.Stopped,
    val fieldErrors: Map<String, ValidationMessage> = emptyMap(),
    val globalSettings: GlobalSettings = GlobalSettings(),
    val webSyncRunning: Boolean = false,
    val webSyncError: ValidationMessage? = null,
)

class EasyTierViewModel(
    private val repository: ProfileRepository,
    private val coordinator: EasyTierRuntimeCoordinator,
    private val globalSettingsRepository: GlobalSettingsRepository,
) : ViewModel() {
    private val selectedId = MutableStateFlow<String?>(null)
    private val draft = MutableStateFlow<EasyTierProfile?>(null)
    private val errors = MutableStateFlow<Map<String, ValidationMessage>>(emptyMap())
    private val globalSettings = MutableStateFlow(GlobalSettings())
    private val webSyncRunning = MutableStateFlow(false)
    private val webSyncError = MutableStateFlow<ValidationMessage?>(null)
    private val webSync = combine(webSyncRunning, webSyncError) { running, error -> running to error }
    private data class ProfileInputs(
        val profiles: List<EasyTierProfile>,
        val persistedSelection: String?,
        val localSelection: String?,
        val editing: EasyTierProfile?,
    )

    private val profileInputs = combine(
        repository.profiles,
        repository.selectedProfileId,
        selectedId,
        draft,
    ) { profiles, persistedSelection, localSelection, editing ->
        ProfileInputs(profiles, persistedSelection, localSelection, editing)
    }

    val state: StateFlow<EasyTierUiState> = combine(
        profileInputs,
        coordinator.status,
        errors,
        globalSettings,
        webSync,
    ) { inputs, runtime, fieldErrors, settings, (syncRunning, syncError) ->
        EasyTierUiState(
            profiles = inputs.profiles,
            selectedProfileId = inputs.localSelection
                ?: inputs.persistedSelection
                ?: inputs.profiles.firstOrNull()?.id,
            draft = inputs.editing,
            runtime = runtime,
            fieldErrors = fieldErrors,
            globalSettings = settings,
            webSyncRunning = syncRunning,
            webSyncError = syncError,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), EasyTierUiState())


    init {
        viewModelScope.launch {
            globalSettingsRepository.settings.collect { globalSettings.value = it }
        }
        // On app launch, try to adopt an EasyTier instance left running by a previous
        // process or BootCompletedReceiver. Two attach paths:
        //  1. attachRunningInstance: in-process EasyTier core (VPN_SERVICE / no_tun mode
        //     started by BootCompletedReceiver while the app process was still alive).
        //  2. attachOrphanRoot: ROOT_TUN mode runs in a libsu daemon process that
        //     survives app death; bind to it and resume polling.
        // Wait for profiles + settings to load first so we can match the profileId and
        // know whether no_tun was active. attachRunningInstance is attempted first: on
        // success it sets activeProfile and attachOrphanRoot becomes a no-op, avoiding
        // a needless bind to an empty root daemon in VPN_SERVICE / no_tun modes.
        viewModelScope.launch {
            val profiles = repository.profiles.first()
            val settings = globalSettingsRepository.settings.first()
            coordinator.attachRunningInstance(settings) { id -> profiles.firstOrNull { it.id == id } }
            coordinator.attachOrphanRoot { id -> profiles.firstOrNull { it.id == id } }
        }
    }

    fun selectProfile(id: String?) = viewModelScope.launch { selectedId.value = id; repository.select(id) }
    fun beginCreate() {
        draft.value = repository.newProfile()
        errors.value = emptyMap()
        webSyncError.value = null
    }

    /** Creates a web-managed profile draft from a config-server endpoint. */
    fun beginCreateWebManaged(url: String) {
        val host = configServerHost(url)
        draft.value = repository.newProfile().copy(
            kind = ProfileKind.WEB_MANAGED,
            name = host,
            configServerUrl = url.trim(),
        )
        errors.value = emptyMap()
        webSyncError.value = null
    }

    fun beginEdit(profile: EasyTierProfile) {
        draft.value = profile
        errors.value = emptyMap()
        webSyncError.value = null
    }

    fun discardDraft() {
        draft.value = null
        errors.value = emptyMap()
        webSyncError.value = null
    }
    fun updateDraft(transform: (EasyTierProfile) -> EasyTierProfile) { draft.value = draft.value?.let(transform) }

    /**
     * "Sync now" in the config-server profile editor: performs one sync (same
     * wait and error reporting as Connect, see runWebConfigSync)
     * and stores the cache in the draft. An already-saved copy is updated only
     * when it still points at the same endpoint, so an edited URL never pairs a
     * stored profile with a cache from a different server.
     */
    fun syncWebConfig() = viewModelScope.launch {
        val profile = draft.value ?: return@launch
        if (webSyncRunning.value) return@launch
        webSyncRunning.value = true
        webSyncError.value = null
        val result = coordinator.syncWebManagedConfig(profile)
        webSyncRunning.value = false
        when (result) {
            is WebSyncResult.Success -> {
                // The editor may have changed while the sync was in flight: only
                // apply the cache when it still belongs to the same endpoint.
                val current = draft.value?.takeIf {
                    it.id == profile.id && it.configServerUrl?.trim() == profile.configServerUrl?.trim()
                }
                if (current != null) {
                    draft.value = current.copy(cachedToml = result.toml, cachedAt = result.syncedAt)
                }
                val stored = state.value.profiles.firstOrNull { it.id == profile.id }
                if (stored != null && stored.configServerUrl?.trim() == profile.configServerUrl?.trim()) {
                    repository.save(stored.copy(cachedToml = result.toml, cachedAt = result.syncedAt))
                }
            }

            is WebSyncResult.Failure -> {
                // The stored cache is already deleted; drop the open draft's copy too.
                if (result.messageRes == R.string.error_web_device_blocked) {
                    draft.value = draft.value?.let {
                        if (it.id == profile.id) it.copy(cachedToml = null, cachedAt = null) else it
                    }
                }
                webSyncError.value = result.detail
                    ?.let { ValidationMessage.Detailed(result.messageRes, it) }
                    ?: ValidationMessage.Resource(result.messageRes)
            }
        }
    }

    fun saveDraft() = viewModelScope.launch {
        val value = draft.value ?: return@launch
        if (state.value.runtime.profileId == value.id && state.value.runtime.state in setOf(RuntimeState.STARTING, RuntimeState.RUNNING)) {
            errors.value = mapOf("form" to ValidationMessage.Resource(R.string.error_disconnect_before_save))
            return@launch
        }
        val validation = ProfileValidator().validate(value, globalSettings.value)
        if (validation.isNotEmpty()) { errors.value = validation; return@launch }
        repository.save(value)
        selectedId.value = value.id
        repository.select(value.id)
        draft.value = null
        errors.value = emptyMap()
    }

    fun delete(profile: EasyTierProfile) = viewModelScope.launch {
        if (state.value.runtime.profileId == profile.id && state.value.runtime.state != RuntimeState.STOPPED) return@launch
        repository.delete(profile.id)
    }

    fun updateTunMode(mode: TunMode) = viewModelScope.launch {
        val profile = selectedProfile() ?: return@launch
        if (state.value.runtime.state in setOf(RuntimeState.STARTING, RuntimeState.RUNNING)) return@launch
        // The core runs the config-server client in the app process; ROOT_TUN
        // executes EasyTier in the root daemon, which the client cannot manage.
        if (profile.kind == ProfileKind.WEB_MANAGED && mode == TunMode.ROOT_TUN) return@launch
        val updated = profile.copy(tunMode = mode)
        repository.save(updated)
        draft.value = draft.value?.takeIf { it.id == updated.id }?.copy(tunMode = mode)
    }

    fun updateStartOnBoot(enabled: Boolean) = viewModelScope.launch {
        val profile = selectedProfile() ?: return@launch
        val updated = profile.copy(startOnBoot = enabled)
        repository.save(updated)
        draft.value = draft.value?.takeIf { it.id == updated.id }?.copy(startOnBoot = enabled)
    }

    fun updateGlobalSettings(settings: GlobalSettings) = viewModelScope.launch {
        Log.d(TAG, "updateGlobalSettings: $settings")
        // Optimistic update: reflect the change immediately so toggles respond
        // without waiting for the DataStore write round-trip. The repository
        // collector then stays in sync with the persisted value.
        globalSettings.value = settings
        globalSettingsRepository.update(settings)
    }

    fun connect() = viewModelScope.launch { selectedProfile()?.let { coordinator.start(it, globalSettings.value) } }
    fun disconnect() = viewModelScope.launch { coordinator.stop() }
    fun resetProfiles() = viewModelScope.launch { coordinator.stop(); repository.reset(); selectedId.value = null }
    private fun selectedProfile() = state.value.profiles.firstOrNull { it.id == state.value.selectedProfileId }

    companion object {
        private const val TAG = "EasyTierSettings"
    }
}
