package com.example

import android.os.Bundle
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.MetaAutoViewModel
import com.example.ui.components.ExtensionManagerDialog
import com.example.ui.components.TabWorkspacePane
import com.example.ui.components.TopControlPanel
import com.example.ui.components.VaultDialog
import com.example.ui.theme.CardElevated
import com.example.ui.theme.DeepBg
import com.example.ui.theme.MetaAutoTheme
import com.example.ui.theme.NeonBlue
import com.example.ui.theme.NeonGreen
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MetaAutoTheme {
                MetaAutoAppScreen()
            }
        }
    }
}

@Composable
fun MetaAutoAppScreen(
    vm: MetaAutoViewModel = viewModel(),
) {
    val password by vm.password.collectAsStateWithLifecycle()
    val selectedCountry by vm.selectedCountry.collectAsStateWithLifecycle()
    val tab1State by vm.tab1State.collectAsStateWithLifecycle()
    val tab2State by vm.tab2State.collectAsStateWithLifecycle()
    val vaultAccounts by vm.vaultAccounts.collectAsStateWithLifecycle()
    val extensions by vm.extensions.collectAsStateWithLifecycle()
    val statusBanner by vm.statusBanner.collectAsStateWithLifecycle()

    var showVaultDialog by rememberSaveable { mutableStateOf(false) }
    var showExtensionsDialog by rememberSaveable { mutableStateOf(false) }

    val extensionPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.importExtension(uri)
        }
    }

    LaunchedEffect(statusBanner) {
        if (statusBanner != null) {
            delay(4500L)
            vm.dismissBanner()
        }
    }

    val ambientBackdrop = Brush.verticalGradient(
        colors = listOf(
            DeepBg,
            DeepBg,
            NeonBlue.copy(alpha = 0.04f),
        )
    )

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = DeepBg,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(ambientBackdrop)
                .padding(innerPadding)
        ) {
            // Keep both headless JS extension controllers attached at 1dp so V8 timers run unthrottled
            AndroidView(
                factory = {
                    val wv = vm.tab1Engine.controllerWebView
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv
                },
                modifier = Modifier
                    .size(1.dp)
                    .alpha(0f),
            )
            AndroidView(
                factory = {
                    val wv = vm.tab2Engine.controllerWebView
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv
                },
                modifier = Modifier
                    .size(1.dp)
                    .alpha(0f),
            )
            AndroidView(
                factory = {
                    val container = vm.extensionBackgroundHost.hostContainer
                    (container.parent as? ViewGroup)?.removeView(container)
                    container
                },
                modifier = Modifier
                    .size(1.dp)
                    .alpha(0f),
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TopControlPanel(
                    password = password,
                    selectedCountry = selectedCountry,
                    isAnyTabRunning = tab1State.isRunning || tab2State.isRunning,
                    vaultCount = vaultAccounts.size,
                    enabledExtensionCount = extensions.count { it.enabled },
                    totalExtensionCount = extensions.size,
                    onPasswordChange = vm::updatePassword,
                    onSelectCountry = vm::selectCountry,
                    onStartBothTabs = vm::startBothTabs,
                    onStopBothTabs = vm::stopBothTabs,
                    onOpenVault = { showVaultDialog = true },
                    onOpenExtensions = { showExtensionsDialog = true },
                )

                AnimatedVisibility(visible = statusBanner != null) {
                    statusBanner?.let { bannerText ->
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { vm.dismissBanner() }
                                .testTag("status_banner"),
                            shape = RoundedCornerShape(10.dp),
                            color = CardElevated,
                            border = BorderStroke(0.9.dp, NeonGreen.copy(alpha = 0.5f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Info,
                                    contentDescription = null,
                                    tint = NeonGreen,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = bannerText,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TextPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Dismiss notification",
                                    tint = TextSecondary,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                }

                // Side-by-Side T1 and T2 WebView / Terminal Row
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("dual_tab_row"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TabWorkspacePane(
                        state = tab1State,
                        webView = vm.tab1WebView,
                        onToggleTab = { vm.toggleSingleTab(1) },
                        onCycleViewOverride = { mode -> vm.setTabViewOverride(1, mode) },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .testTag("tab_1_pane"),
                    )

                    TabWorkspacePane(
                        state = tab2State,
                        webView = vm.tab2WebView,
                        onToggleTab = { vm.toggleSingleTab(2) },
                        onCycleViewOverride = { mode -> vm.setTabViewOverride(2, mode) },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .testTag("tab_2_pane"),
                    )
                }
            }
        }
    }

    if (showVaultDialog) {
        VaultDialog(
            accounts = vaultAccounts,
            onDismiss = { showVaultDialog = false },
            onExportXlsx = vm::exportVaultXlsx,
            onClearVault = vm::clearVault,
        )
    }

    if (showExtensionsDialog) {
        ExtensionManagerDialog(
            extensions = extensions,
            extensionManager = vm.extensionManager,
            extensionBackgroundHost = vm.extensionBackgroundHost,
            httpClient = vm.httpClient,
            onDismiss = { showExtensionsDialog = false },
            onPickExtensionFile = {
                extensionPickerLauncher.launch(arrayOf("*/*"))
            },
            onToggleExtension = vm::toggleExtension,
            onDeleteExtension = vm::deleteExtension,
            onSaveStorageJson = vm::updateExtensionStorage,
            onReinjectAll = vm::reinjectExtensionsNow,
        )
    }
}
