package com.example.ui

import android.app.Application
import android.net.Uri
import android.webkit.WebView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AutomationStorage
import com.example.data.ExtensionManager
import com.example.data.VaultExporter
import com.example.engine.ExtensionBackgroundHost
import com.example.engine.OkHttpBridgeClient
import com.example.engine.TabAutomationEngine
import com.example.model.CountryOption
import com.example.model.InstalledExtension
import com.example.model.TabUiState
import com.example.model.TabViewOverride
import com.example.model.VaultAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MetaAutoViewModel(application: Application) : AndroidViewModel(application) {
    private val storage = AutomationStorage(application)
    val extensionManager = ExtensionManager(application)
    val httpClient = OkHttpBridgeClient(application)

    private val _password = MutableStateFlow(storage.getSavedPassword())
    val password: StateFlow<String> = _password.asStateFlow()

    private val _selectedCountry = MutableStateFlow(CountryOption.fromCode(storage.getSelectedCountry()))
    val selectedCountry: StateFlow<CountryOption> = _selectedCountry.asStateFlow()

    private val _vaultAccounts = MutableStateFlow(storage.getSavedAccounts())
    val vaultAccounts: StateFlow<List<VaultAccount>> = _vaultAccounts.asStateFlow()

    private val _extensions = MutableStateFlow(extensionManager.listExtensions())
    val extensions: StateFlow<List<InstalledExtension>> = _extensions.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val refreshVaultCallback: () -> Unit = {
        _vaultAccounts.value = storage.getSavedAccounts()
    }

    private val notifyBannerCallback: (String) -> Unit = { msg ->
        _statusBanner.value = msg
    }

    val extensionBackgroundHost = ExtensionBackgroundHost(
        context = application,
        extensionManager = extensionManager,
        httpClient = httpClient,
        onStorageUpdatedByExtension = {
            _extensions.value = extensionManager.listExtensions()
        },
    ).apply {
        syncExtensions(_extensions.value)
    }

    val tab1Engine = TabAutomationEngine(
        context = application,
        tabIndex = 1,
        storage = storage,
        extensionManager = extensionManager,
        extensionBackgroundHost = extensionBackgroundHost,
        httpClient = httpClient,
        onVaultChanged = refreshVaultCallback,
        onDownloadNotification = notifyBannerCallback,
    )

    val tab2Engine = TabAutomationEngine(
        context = application,
        tabIndex = 2,
        storage = storage,
        extensionManager = extensionManager,
        extensionBackgroundHost = extensionBackgroundHost,
        httpClient = httpClient,
        onVaultChanged = refreshVaultCallback,
        onDownloadNotification = notifyBannerCallback,
    )

    val tab1State: StateFlow<TabUiState> = tab1Engine.uiState
    val tab2State: StateFlow<TabUiState> = tab2Engine.uiState

    val tab1WebView: WebView get() = tab1Engine.targetWebView
    val tab2WebView: WebView get() = tab2Engine.targetWebView

    fun updatePassword(newPassword: String) {
        _password.value = newPassword
        storage.savePassword(newPassword)
    }

    fun selectCountry(option: CountryOption) {
        _selectedCountry.value = option
        storage.saveSelectedCountry(option.code)
        tab1Engine.setCountry(option.code)
        tab2Engine.setCountry(option.code)
    }

    fun startBothTabs() {
        val pw = _password.value
        if (pw.length < 6) {
            _statusBanner.value = "Password must be at least 6 characters."
            return
        }
        val countryCode = _selectedCountry.value.code
        storage.savePassword(pw)
        storage.saveSelectedCountry(countryCode)
        tab1Engine.start(pw, countryCode)
        tab2Engine.start(pw, countryCode)
    }

    fun stopBothTabs() {
        tab1Engine.stop()
        tab2Engine.stop()
    }

    fun toggleSingleTab(tabIndex: Int) {
        val engine = if (tabIndex == 1) tab1Engine else tab2Engine
        if (engine.uiState.value.isRunning) {
            engine.stop()
        } else {
            val pw = _password.value
            if (pw.length < 6) {
                _statusBanner.value = "Password must be at least 6 characters."
                return
            }
            engine.start(pw, _selectedCountry.value.code)
        }
    }

    fun setTabViewOverride(tabIndex: Int, mode: TabViewOverride) {
        if (tabIndex == 1) {
            tab1Engine.setViewOverride(mode)
        } else {
            tab2Engine.setViewOverride(mode)
        }
    }

    fun importExtension(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = extensionManager.importFromUri(uri)
            res.onSuccess { ext ->
                val list = extensionManager.listExtensions()
                _extensions.value = list
                extensionBackgroundHost.syncExtensions(list)
                _statusBanner.value = "Added extension: ${ext.name} (active on T1 & T2)"
                tab1Engine.triggerManualExtensionReinject()
                tab2Engine.triggerManualExtensionReinject()
            }.onFailure { err ->
                _statusBanner.value = "Extension import failed: ${err.message}"
            }
        }
    }

    fun toggleExtension(id: String, enabled: Boolean) {
        val updated = extensionManager.setExtensionEnabled(id, enabled)
        _extensions.value = updated
        extensionBackgroundHost.syncExtensions(updated)
        tab1Engine.refreshRegisteredExtensions()
        tab2Engine.refreshRegisteredExtensions()
        if (enabled) {
            tab1Engine.triggerManualExtensionReinject()
            tab2Engine.triggerManualExtensionReinject()
        }
    }

    fun deleteExtension(id: String) {
        val updated = extensionManager.deleteExtension(id)
        _extensions.value = updated
        extensionBackgroundHost.syncExtensions(updated)
        tab1Engine.refreshRegisteredExtensions()
        tab2Engine.refreshRegisteredExtensions()
        _statusBanner.value = "Removed extension."
    }

    fun updateExtensionStorage(id: String, storageJson: String) {
        val updated = extensionManager.updateExtensionStorage(id, storageJson)
        _extensions.value = updated
        extensionBackgroundHost.notifyStorageChanged(id, storageJson)
        tab1Engine.refreshRegisteredExtensions()
        tab2Engine.refreshRegisteredExtensions()
        _statusBanner.value = "Extension settings saved for T1 & T2."
        tab1Engine.triggerManualExtensionReinject()
        tab2Engine.triggerManualExtensionReinject()
    }

    fun reinjectExtensionsNow() {
        extensionBackgroundHost.syncExtensions(_extensions.value)
        tab1Engine.triggerManualExtensionReinject()
        tab2Engine.triggerManualExtensionReinject()
        _statusBanner.value = "Re-injected enabled extensions into both tabs."
    }

    fun exportVaultXlsx() {
        viewModelScope.launch(Dispatchers.IO) {
            val accounts = storage.getSavedAccounts()
            _vaultAccounts.value = accounts
            val res = VaultExporter.exportAccountsXlsx(getApplication(), accounts)
            _statusBanner.value = if (res.success) {
                "Exported ${accounts.size} account(s) to ${res.filePathLabel}"
            } else {
                res.error ?: "Export failed"
            }
        }
    }

    fun clearVault() {
        storage.clearSavedAccounts()
        _vaultAccounts.value = emptyList()
        _statusBanner.value = "Cleared saved vault records."
    }

    fun dismissBanner() {
        _statusBanner.value = null
    }

    override fun onCleared() {
        super.onCleared()
        tab1Engine.destroy()
        tab2Engine.destroy()
        extensionBackgroundHost.destroy()
    }
}
