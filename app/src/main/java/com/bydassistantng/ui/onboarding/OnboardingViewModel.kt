package com.bydassistantng.ui.onboarding

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydassistantng.R
import com.bydassistantng.data.AssistantLanguage
import com.bydassistantng.data.LiveService
import com.bydassistantng.data.PreferencesRepository
import com.bydassistantng.data.SecureCredentials
import com.bydassistantng.phone.PhoneLink
import com.bydassistantng.phone.PhoneLinkState
import com.bydassistantng.util.AppLanguage
import com.bydassistantng.util.AppLanguageChoice
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val secureCredentials: SecureCredentials,
    private val preferencesRepository: PreferencesRepository,
    private val phoneLinkController: PhoneLink,
) : ViewModel() {
    private val _appLanguage = MutableStateFlow(AppLanguage.choice(context))
    val appLanguage: StateFlow<AppLanguageChoice> = _appLanguage.asStateFlow()

    fun setAppLanguage(choice: AppLanguageChoice) {
        AppLanguage.setChoice(context, choice)
        _appLanguage.value = choice
        _errorMessage.value = null
    }

    private val _language = MutableStateFlow(AssistantLanguage.AUTO)
    val language: StateFlow<AssistantLanguage> = _language.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    /** The service the key step is about: Google's own, or OpenRouter. Kept with the key, when the setup finishes. */
    private val _service = MutableStateFlow(LiveService.GEMINI)
    val service: StateFlow<LiveService> = _service.asStateFlow()

    fun setService(service: LiveService) {
        _service.value = service
        _errorMessage.value = null
    }

    /** The services that have a key saved already (the setup run again). */
    private val savedKeys = MutableStateFlow(emptySet<LiveService>())

    /** Whether the chosen service's key is already saved: the key field may then be left empty to keep it. */
    val hasSavedKey: StateFlow<Boolean> = combine(_service, savedKeys) { service, saved -> service in saved }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The pairing with a phone, while the key is being typed there instead of here. */
    val phoneLink: StateFlow<PhoneLinkState> = phoneLinkController.state

    /** Shows the code a phone scans to type the key of the service chosen on this step; it is saved as it arrives. */
    fun startPhoneKey() = phoneLinkController.startKey(_service.value)

    fun stopPhoneLink() = phoneLinkController.stop()

    /** Looks again at which services have a key, after one may have come from the phone. */
    fun refreshSavedKeys() {
        viewModelScope.launch { savedKeys.value = LiveService.entries.filter { secureCredentials.hasApiKey(it) }.toSet() }
    }

    override fun onCleared() {
        phoneLinkController.stop()
    }

    /** Whether the head unit's auto-start screen was opened since the last update, as Settings shows it. */
    private val _autoStartVisited = MutableStateFlow(false)
    val autoStartVisited: StateFlow<Boolean> = _autoStartVisited.asStateFlow()

    /**
     * Reads what is set now, each time the setup is shown: it can be run again from Settings, and shows the current choices
     * rather than the defaults. This model lives as long as the activity, so nothing may be left over from the last run.
     */
    fun load() {
        _errorMessage.value = null
        _appLanguage.value = AppLanguage.choice(context)
        viewModelScope.launch {
            _language.value = preferencesRepository.assistantLanguage.first()
            _service.value = preferencesRepository.liveService.first()
            savedKeys.value = LiveService.entries.filter { secureCredentials.hasApiKey(it) }.toSet()
            val updated = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)
            _autoStartVisited.value = preferencesRepository.autoStartVisitedAt.first() > updated
        }
    }

    fun setLanguage(language: AssistantLanguage) {
        _language.value = language
        viewModelScope.launch { preferencesRepository.setAssistantLanguage(language) }
    }

    /** The user has been sent to the head unit's auto-start screen (the app cannot see what they did there). */
    fun markAutoStartVisited() {
        viewModelScope.launch { preferencesRepository.markAutoStartVisited() }
    }

    /** Saves a key that was typed, for the chosen service, and finishes; with the field left empty, a key saved before stays as it is. */
    fun saveApiKeyAndFinish(apiKey: String, onFinished: () -> Unit) {
        viewModelScope.launch {
            val service = _service.value
            if (apiKey.isBlank()) {
                if (!secureCredentials.hasApiKey(service)) {
                    _errorMessage.value = AppLanguage.string(
                        context,
                        if (service == LiveService.OPENROUTER) R.string.onb_enter_key_openrouter else R.string.onb_enter_key,
                    )
                    return@launch
                }
            } else if (!secureCredentials.setApiKey(apiKey.trim(), service)) {
                _errorMessage.value = AppLanguage.string(context, R.string.api_save_failed)
                return@launch
            }
            preferencesRepository.setLiveService(service)
            preferencesRepository.setOnboardingCompleted(true)
            onFinished()
        }
    }
}
