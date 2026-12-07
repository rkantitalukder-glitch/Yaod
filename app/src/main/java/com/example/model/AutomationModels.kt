package com.example.model

enum class CountryOption(
    val code: String,
    val label: String,
    val dialCode: String,
) {
    US("US", "US +1", "+1"),
    CA("CA", "CA +1", "+1"),
    BD("BD", "BD +880", "+880"),
    JP("JP", "JP +81", "+81");

    companion object {
        fun fromCode(code: String?): CountryOption {
            val upper = code?.trim()?.uppercase() ?: "US"
            return entries.firstOrNull { it.code == upper } ?: US
        }
    }
}

enum class TabViewOverride {
    AUTO,
    TERMINAL,
    BROWSER,
}

data class LogEntry(
    val id: Long,
    val timestamp: String,
    val message: String,
    val step: String = "",
)

data class TabUiState(
    val tabIndex: Int,
    val isRunning: Boolean = false,
    val taskCount: Int = 0,
    val currentStep: String = "idle",
    val currentUrl: String = "",
    val isPageLoading: Boolean = false,
    val viewOverride: TabViewOverride = TabViewOverride.AUTO,
    val logs: List<LogEntry> = emptyList(),
) {
    val isMusePhase: Boolean
        get() = isMuseBrowserStep(currentStep, currentUrl)

    val shouldShowBrowser: Boolean
        get() = when (viewOverride) {
            TabViewOverride.BROWSER -> true
            TabViewOverride.TERMINAL -> false
            TabViewOverride.AUTO -> isMusePhase
        }
}

data class VaultAccount(
    val phone: String,
    val password: String,
    val twoFaKey: String,
    val initialGmail: String,
    val email: String,
    val username: String,
    val country: String,
    val createdAt: String,
)

data class ExtensionContentScript(
    val matches: List<String>,
    val jsFiles: List<String>,
    val cssFiles: List<String>,
    val runAt: String = "document_idle",
    val allFrames: Boolean = false,
)

data class InstalledExtension(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val enabled: Boolean = true,
    val folderPath: String,
    val popupPath: String? = null,
    val optionsPath: String? = null,
    val contentScripts: List<ExtensionContentScript> = emptyList(),
    val backgroundScripts: List<String> = emptyList(),
    val backgroundPage: String? = null,
    val backgroundIsModule: Boolean = false,
    val webAccessibleResources: List<String> = emptyList(),
    val defaultLocale: String? = null,
    val storageJson: String = "{}",
)

fun isMuseBrowserStep(step: String, url: String): Boolean {
    val s = step.lowercase()
    val u = url.lowercase()

    // Explicit Muse AI workflow steps -> Full Browser View
    if (
        s == "open_muse" ||
        s == "fill_muse_email" ||
        s == "click_continue_muse" ||
        s == "fill_muse_code" ||
        s == "handle_verification_and_selfie" ||
        s == "waitlist_check"
    ) {
        return true
    }

    // Explicit Meta-side steps -> Hacker Terminal View
    if (
        s == "open_meta" ||
        s == "click_login" ||
        s == "click_mobile_option" ||
        s == "fill_random_gmail" ||
        s == "click_continue_meta" ||
        s == "fill_dob_password" ||
        s == "click_continue_meta2" ||
        s == "fill_username" ||
        s == "click_continue_meta3" ||
        s == "meta_otp_switch_tempmail" ||
        s == "open_2fa_url" ||
        s == "click_get_started" ||
        s == "click_sms_whatsapp" ||
        s == "click_continue_2fa" ||
        s == "fill_phone_2fa" ||
        s == "click_next_2fa" ||
        s == "open_contact_points" ||
        s == "click_add_contact" ||
        s == "click_add_mobile" ||
        s == "fill_phone_contact" ||
        s == "open_2fa_auth_url" ||
        s == "setup_2fa_authenticator" ||
        s == "open_contact_points_delete" ||
        s == "delete_contact_email" ||
        s == "save_credentials" ||
        s == "clear_and_next"
    ) {
        return false
    }

    // Fallback by URL when idle or transitional
    return u.contains("muse.ai") ||
        u.contains("/checkpoints/") ||
        u.contains("recaptcha") ||
        u.contains("captcha")
}
