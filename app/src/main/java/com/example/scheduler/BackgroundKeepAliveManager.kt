package com.example.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.PersonalAiApplication
import com.example.whatsapp.WhatsAppNotificationService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pure JVM-testable decision logic for 24/7 background persistence across reboots,
 * app updates (MY_PACKAGE_REPLACED), OEM task removal, and Android 15+ FGS timeouts.
 */
object KeepAlivePolicy {
    fun shouldKeepBackgroundDaemonAlive(
        keepAliveEnabled: Boolean,
        waBotEnabled: Boolean = false,
        handsFreeVoiceEnabled: Boolean = false,
        hasPendingWork: Boolean = false,
        waWebEnabled: Boolean = false,
        waNotificationReplyEnabled: Boolean = false,
        virtualHandsEnabled: Boolean = false
    ): Boolean = keepAliveEnabled ||
        waBotEnabled ||
        waWebEnabled ||
        waNotificationReplyEnabled ||
        virtualHandsEnabled ||
        handsFreeVoiceEnabled ||
        hasPendingWork

    fun shouldStartWhatsAppBridgeOnWake(waWebEnabled: Boolean): Boolean = waWebEnabled

    fun shouldRebindNotificationListener(
        waNotificationReplyEnabled: Boolean = false,
        permissionGrantedInSettings: Boolean,
        isListenerBound: Boolean,
        waBotEnabled: Boolean = false
    ): Boolean = (waNotificationReplyEnabled || waBotEnabled) && permissionGrantedInSettings && !isListenerBound

    fun computeRestartBackoffMs(attempt: Int): Long {
        val clamped = attempt.coerceIn(0, 4)
        return (2_000L * (1L shl clamped)).coerceAtMost(32_000L)
    }
}

/**
 * Periodic & one-shot WorkManager watchdog that revives background components even if an OEM
 * battery killer terminates the foreground service or process after an app update / swipe-away.
 */
class KeepAliveWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? PersonalAiApplication ?: return Result.success()
        val container = app.container

        val settings = runCatching { container.settingsStore.settings.first() }.getOrNull()
        val pendingWa = runCatching { container.repository.getPendingWhatsAppSchedulesSnapshot() }
            .getOrDefault(emptyList())
        val hasEnabledRules = runCatching { container.repository.automationRules.first().any { it.enabled } }
            .getOrDefault(false)

        val keepAlive = settings?.backgroundKeepAliveEnabled ?: true
        val waWebEnabled = settings?.waWebEnabled ?: false
        val waNotifEnabled = settings?.waNotificationReplyEnabled ?: false
        val virtualHandsEnabled = settings?.virtualHandsEnabled ?: false
        val voiceEnabled = settings?.voiceHandsFreeEnabled ?: false

        com.example.accessibility.PersonalAiAccessibilityService.setVirtualHandsActive(virtualHandsEnabled)
        WhatsAppNotificationService.isNotificationReplyEnabledFlag = waNotifEnabled

        val shouldRun = KeepAlivePolicy.shouldKeepBackgroundDaemonAlive(
            keepAliveEnabled = keepAlive,
            waWebEnabled = waWebEnabled,
            waNotificationReplyEnabled = waNotifEnabled,
            virtualHandsEnabled = virtualHandsEnabled,
            handsFreeVoiceEnabled = voiceEnabled,
            hasPendingWork = pendingWa.isNotEmpty() || hasEnabledRules
        )

        if (shouldRun && !AgentForegroundService.isRunning.value) {
            val canStartFgsFromBackground = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
                AgentForegroundService.isIgnoringBatteryOptimizations(applicationContext)
            if (canStartFgsFromBackground) {
                val statusLabel = when {
                    waWebEnabled -> "24/7 Active • WhatsApp Web Live"
                    waNotifEnabled -> "24/7 Active • Notification Quick-Reply"
                    virtualHandsEnabled -> "24/7 Active • Virtual Hands Ready"
                    voiceEnabled -> "24/7 Active • Voice Guard Ready"
                    else -> "24/7 Background Engine Active • Standby"
                }
                AgentForegroundService.startOrRefresh(applicationContext, statusLabel)
            }
        }

        val notifGranted = WhatsAppNotificationService.isPermissionEnabled(applicationContext)
        val listenerBound = WhatsAppNotificationService.isBound()
        if (KeepAlivePolicy.shouldRebindNotificationListener(
                waNotificationReplyEnabled = waNotifEnabled,
                permissionGrantedInSettings = notifGranted,
                isListenerBound = listenerBound
            )
        ) {
            WhatsAppNotificationService.requestRebindIfNeeded(applicationContext)
        }

        if (KeepAlivePolicy.shouldStartWhatsAppBridgeOnWake(waWebEnabled)) {
            withContext(Dispatchers.Main) {
                runCatching {
                    container.whatsAppWebBridge.ensureInitialized(loadIfNeeded = true)
                    container.whatsAppWebBridge.pulseKeepAlive()
                }
            }
        }

        if (pendingWa.isNotEmpty() && (waWebEnabled || waNotifEnabled)) {
            runCatching {
                container.workScheduler.scheduleAllPendingWhatsApp(pendingWa)
                container.whatsAppBotEngine.sweepDueScheduledDispatches()
            }
        }

        runCatching { container.whatsAppBotEngine.refreshNotificationStatus() }

        if (settings?.autoCheckUpdatesEnabled == true) {
            runCatching {
                val pat = container.keyStore.getSecret(com.example.security.SecureKeyStore.SecretSlot.GITHUB_PAT)
                val info = container.updateChecker.checkLatestRelease(
                    repoSlug = settings.updateRepoSlug,
                    githubToken = pat
                ).getOrNull()
                if (info != null && info.isUpdateAvailable && info.latestVersionCode > settings.lastNotifiedVersionCode) {
                    container.updateChecker.postUpdateAvailableNotification(info)
                    container.settingsStore.markUpdateVersionNotified(info.latestVersionCode)
                }
            }
        }
        return Result.success()
    }
}

/**
 * Restores WorkManager watchdog, NotificationListener binding, and background daemon
 * automatically after device boot or seamless in-place APK update (MY_PACKAGE_REPLACED).
 */
class BootAndKeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val relevant = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == ACTION_REVIVE_DAEMON
        if (!relevant) return

        val pendingResult = goAsync()
        val appCtx = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val scheduler = AgentWorkScheduler(appCtx)
                scheduler.ensureKeepAliveWatchdogScheduled()
                scheduler.triggerImmediateKeepAliveSync(delaySeconds = 1L)

                val app = appCtx as? PersonalAiApplication
                val settings = app?.container?.settingsStore?.settings?.first()
                if (settings != null) {
                    com.example.accessibility.PersonalAiAccessibilityService.setVirtualHandsActive(settings.virtualHandsEnabled)
                    WhatsAppNotificationService.isNotificationReplyEnabledFlag = settings.waNotificationReplyEnabled
                }
                val shouldRun = settings == null || KeepAlivePolicy.shouldKeepBackgroundDaemonAlive(
                    keepAliveEnabled = settings.backgroundKeepAliveEnabled,
                    waWebEnabled = settings.waWebEnabled,
                    waNotificationReplyEnabled = settings.waNotificationReplyEnabled,
                    virtualHandsEnabled = settings.virtualHandsEnabled,
                    handsFreeVoiceEnabled = settings.voiceHandsFreeEnabled
                )
                if (shouldRun) {
                    val label = when {
                        settings?.waWebEnabled == true -> "24/7 Active • WhatsApp Web Live"
                        settings?.waNotificationReplyEnabled == true -> "24/7 Active • Notification Quick-Reply"
                        settings?.virtualHandsEnabled == true -> "24/7 Active • Virtual Hands Ready"
                        else -> "Personal AI Computer Restored in Background"
                    }
                    AgentForegroundService.startOrRefresh(appCtx, label)
                    if (settings?.waNotificationReplyEnabled == true) {
                        WhatsAppNotificationService.requestRebindIfNeeded(appCtx)
                    }
                    if (settings?.waWebEnabled == true) {
                        withContext(Dispatchers.Main) {
                            runCatching {
                                app?.container?.whatsAppWebBridge?.ensureInitialized(loadIfNeeded = true)
                            }
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_REVIVE_DAEMON = "com.example.scheduler.ACTION_REVIVE_DAEMON"
    }
}
