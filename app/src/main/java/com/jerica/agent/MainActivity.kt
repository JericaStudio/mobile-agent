package com.jerica.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jerica.agent.access.AgentAccessibilityService
import com.jerica.agent.access.OverlayHost
import com.jerica.agent.model.ModelRole
import com.jerica.agent.ui.ConfirmFallbackDialog
import com.jerica.agent.ui.HomeScreen
import com.jerica.agent.ui.JericaColors
import com.jerica.agent.ui.JericaTheme
import com.jerica.agent.ui.ModelPickerDialog
import com.jerica.agent.ui.SettingsScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            JericaTheme {
                JericaRoot(application as JericaApp)
            }
        }
    }
}

@Composable
private fun JericaRoot(app: JericaApp) {
    val context = LocalContext.current
    val controller = app.controller

    val live by controller.live.collectAsStateWithLifecycle()
    val items by controller.timeline.items.collectAsStateWithLifecycle()
    val settings by app.settingsStore.settings.collectAsStateWithLifecycle()
    val primaryStatus by app.models.primary.status.collectAsStateWithLifecycle()
    val secondaryStatus by app.models.secondary.status.collectAsStateWithLifecycle()
    val importState by app.models.importState.collectAsStateWithLifecycle()
    val connected by AgentAccessibilityService.connected.collectAsStateWithLifecycle()
    val overlayAvailable by OverlayHost.available.collectAsStateWithLifecycle()

    var showSettings by rememberSaveable { mutableStateOf(false) }
    var pendingImportRole by remember { mutableStateOf<ModelRole?>(null) }
    // Role for which the model picker (mirror download list) is open.
    var pickerRoleKey by rememberSaveable { mutableStateOf<String?>(null) }
    val pickerRole = ModelRole.entries.firstOrNull { it.key == pickerRoleKey }

    // SAF picker: the chosen GGUF is copied into app-private storage immediately,
    // so no persistable URI permission is needed. The copy runs in the
    // application scope so rotating the device does not abort it.
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val role = pendingImportRole
        pendingImportRole = null
        if (uri != null && role != null) {
            app.models.clearImportError()
            app.models.startImport(role, uri)
        }
    }

    val launchLocalFilePicker: (ModelRole) -> Unit = { role ->
        pendingImportRole = role
        try {
            importLauncher.launch(arrayOf("*/*"))
        } catch (t: Throwable) {
            pendingImportRole = null
            Toast.makeText(context, "无法打开文件选择器：${t.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
        }
    }

    // Tapping "选择模型 / 更换模型" now opens the in-app list of common models
    // (downloaded from hf-mirror.com); the system file picker lives inside it.
    val requestImport: (ModelRole) -> Unit = { role ->
        app.models.clearImportError()
        pickerRoleKey = role.key
    }

    // Ask for notification permission once on Android 13+ so the ongoing task
    // notification and its stop button are visible.
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    val openAccessibilitySettings: () -> Unit = {
        context.tryStartActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), "无法打开无障碍设置")
    }
    val openNotificationSettings: () -> Unit = {
        val intent = if (Build.VERSION.SDK_INT >= 26) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        }
        context.tryStartActivity(intent, "无法打开通知设置")
    }
    val openLink: (String) -> Unit = { url ->
        context.tryStartActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)), "没有可打开链接的浏览器")
    }

    BackHandler(enabled = showSettings) { showSettings = false }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(JericaColors.Bg),
    ) {
        if (showSettings) {
            SettingsScreen(
                controller = controller,
                settings = settings,
                primaryStatus = primaryStatus,
                secondaryStatus = secondaryStatus,
                importState = importState,
                connected = connected,
                onBack = { showSettings = false },
                onImportModel = requestImport,
                onOpenLink = openLink,
                onOpenAccessibilitySettings = openAccessibilitySettings,
                onOpenNotificationSettings = openNotificationSettings,
            )
        } else {
            HomeScreen(
                controller = controller,
                live = live,
                items = items,
                settings = settings,
                primaryStatus = primaryStatus,
                secondaryStatus = secondaryStatus,
                importState = importState,
                connected = connected,
                onOpenSettings = { showSettings = true },
                onImportModel = requestImport,
                onOpenLink = openLink,
                onOpenAccessibilitySettings = openAccessibilitySettings,
            )
        }

        // Compose fallback: only used when the accessibility overlay is unavailable.
        val confirm = live.pendingConfirm
        if (confirm != null && !overlayAvailable) {
            ConfirmFallbackDialog(
                confirm = confirm,
                onAllow = { controller.confirmSensitive(confirm.id, true) },
                onDeny = { controller.confirmSensitive(confirm.id, false) },
                onStop = { controller.stop() },
            )
        }

        if (pickerRole != null) {
            ModelPickerDialog(
                role = pickerRole,
                settings = settings,
                importState = importState,
                models = app.models,
                onDownload = { role, option -> app.models.startDownload(role, option) },
                onPickLocalFile = {
                    pickerRoleKey = null
                    launchLocalFilePicker(pickerRole)
                },
                onDismiss = { pickerRoleKey = null },
            )
        }
    }
}

private fun Context.tryStartActivity(intent: Intent, errorMessage: String) {
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (t: Throwable) {
        Toast.makeText(this, errorMessage, Toast.LENGTH_SHORT).show()
    }
}
