package dev.ujhhgtg.wekit.features.items.debug

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import com.tencent.mm.ui.LauncherUI
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.ui.content.AlertDialogContent
import dev.ujhhgtg.wekit.ui.content.TextButton
import dev.ujhhgtg.wekit.ui.utils.showComposeDialog
import dev.ujhhgtg.wekit.utils.WeLogger
import dev.ujhhgtg.wekit.utils.android.copyToClipboard
import dev.ujhhgtg.wekit.utils.crash.CrashLogsManager
import java.io.File
import java.nio.file.Path

object CrashInterceptorUtils {
    fun isMainProcess(appContext: Context): Boolean = runCatching {
        getProcessName() == appContext.packageName
    }
        .getOrDefault(false)

    fun getProcessName(): String =
        try {
            File("/proc/${Process.myPid()}/cmdline").readText().trim('\u0000')
        } catch (_: Throwable) {
            ""
        }

    /**
     * Waits until a live [LauncherUI] Activity is available, then invokes [onReady] once.
     *
     * Unlike a fixed retry loop, this uses [Application.ActivityLifecycleCallbacks] so a pending
     * crash dialog is not abandoned when the host main process starts in the background without an
     * Activity and the user opens WeChat later.
     *
     * @return a cancellation handle that unregisters callbacks and cancels any pending delivery.
     */
    fun waitForLauncherActivity(
        application: Application,
        tag: String,
        initialDelayMs: Long = 1000L,
        onReady: (Activity) -> Unit,
    ): () -> Unit {
        val handler = Handler(Looper.getMainLooper())
        val waiter =
            LauncherActivityWaiter<Activity>(
                currentLauncher = { LauncherUI.getInstance() },
                isAlive = { !it.isFinishing && !it.isDestroyed },
                isTarget = { it is LauncherUI },
                registerOnResumed = { listener ->
                    val callbacks =
                        object : Application.ActivityLifecycleCallbacks {
                            override fun onActivityResumed(activity: Activity) {
                                listener(activity)
                            }

                            override fun onActivityCreated(
                                activity: Activity,
                                savedInstanceState: Bundle?,
                            ) {}

                            override fun onActivityStarted(activity: Activity) {}

                            override fun onActivityPaused(activity: Activity) {}

                            override fun onActivityStopped(activity: Activity) {}

                            override fun onActivitySaveInstanceState(
                                activity: Activity,
                                outState: Bundle,
                            ) {}

                            override fun onActivityDestroyed(activity: Activity) {}
                        }
                    application.registerActivityLifecycleCallbacks(callbacks)
                    ({ application.unregisterActivityLifecycleCallbacks(callbacks) })
                },
                scheduleDelayed = { delayMs, runnable ->
                    handler.postDelayed(runnable, delayMs)
                    ({ handler.removeCallbacks(runnable) })
                },
                initialDelayMs = initialDelayMs,
                onReady = { activity ->
                    WeLogger.i(tag, "activity is ready")
                    onReady(activity)
                },
                onError = { e -> WeLogger.e(tag, "error waiting for activity", e) },
            )
        waiter.start()
        return waiter::cancel
    }

    /** Truncates [crashInfo] for display and appends an overflow notice if needed. */
    fun buildDisplayCrashInfo(
        crashInfo: String,
        overflowNotice: String,
        maxLength: Int = 15 * 1024,
    ): String =
        if (crashInfo.length > maxLength) {
            crashInfo.take(maxLength) +
                "\n\n=============================\n" +
                overflowNotice +
                "\n" +
                "============================="
        } else {
            crashInfo
        }

    fun showPendingCrashDialog(
        activity: Activity,
        crashLogFile: Path,
        @StringRes titleSummaryRes: Int,
        @StringRes titleDetailRes: Int,
        clearPendingFlag: () -> Unit,
        extractSummary: (String) -> String,
    ) {
        val crashInfo = CrashLogsManager.readCrashLog(crashLogFile) ?: return

        showComposeDialog(activity) {
            var showDetail by remember { mutableStateOf(false) }

            if (showDetail) {
                val overflowNotice = stringResource(R.string.debug_crash_log_truncated_notice)
                val displayInfo =
                    remember(crashInfo, overflowNotice) {
                        buildDisplayCrashInfo(crashInfo, overflowNotice)
                    }
                AlertDialogContent(
                    title = { Text(stringResource(titleDetailRes)) },
                    text = {
                        SelectionContainer {
                            Text(
                                displayInfo,
                                fontFamily = FontFamily.Monospace,
                                modifier =
                                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                val fullCrashInfo =
                                    CrashLogsManager.readFullCrashLog(crashLogFile) ?: crashInfo
                                copyToClipboard(activity, fullCrashInfo)
                                onDismiss()
                                clearPendingFlag()
                            },
                        ) {
                            Text(stringResource(R.string.debug_crash_copy_full_log))
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = {
                                onDismiss()
                                clearPendingFlag()
                            },
                        ) {
                            Text(stringResource(R.string.action_close))
                        }
                    },
                )
            } else {
                AlertDialogContent(
                    title = { Text(stringResource(titleSummaryRes)) },
                    text = {
                        Text(
                            extractSummary(crashInfo),
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { showDetail = true }) {
                            Text(stringResource(R.string.debug_crash_view_details))
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = {
                                onDismiss()
                                clearPendingFlag()
                            },
                        ) {
                            Text(stringResource(R.string.debug_crash_ignore))
                        }
                    },
                )
            }
        }
    }
}

internal class LauncherActivityWaiter<T : Any>(
    private val currentLauncher: () -> T?,
    private val isAlive: (T) -> Boolean,
    private val isTarget: (T) -> Boolean,
    private val registerOnResumed: ((T) -> Unit) -> () -> Unit,
    private val scheduleDelayed: (Long, Runnable) -> () -> Unit,
    private val initialDelayMs: Long = 1000L,
    private val onReady: (T) -> Unit,
    private val onError: (Throwable) -> Unit = {},
) {
    private val lock = Any()
    private var finished = false
    private var unregisterLifecycle: (() -> Unit)? = null
    private var cancelScheduled: (() -> Unit)? = null

    fun start() {
        val existing =
            runCatching(currentLauncher).getOrElse {
                onError(it)
                return
            }
        if (existing != null && isAlive(existing)) {
            scheduleDelivery(existing)
        } else {
            waitForNextResume()
        }
    }

    fun cancel() {
        val unregister: (() -> Unit)?
        val cancelPending: (() -> Unit)?
        synchronized(lock) {
            if (finished) return
            finished = true
            unregister = unregisterLifecycle
            unregisterLifecycle = null
            cancelPending = cancelScheduled
            cancelScheduled = null
        }
        runCatching { cancelPending?.invoke() }
        runCatching { unregister?.invoke() }
    }

    private fun waitForNextResume() {
        synchronized(lock) {
            if (finished || unregisterLifecycle != null) return
        }
        val unregister = runCatching {
            registerOnResumed(::onActivityResumed)
        }
            .getOrElse {
                onError(it)
                return
            }
        val shouldUndo =
            synchronized(lock) {
                if (finished || unregisterLifecycle != null) {
                    true
                } else {
                    unregisterLifecycle = unregister
                    false
                }
            }
        if (shouldUndo) {
            runCatching { unregister() }
            return
        }

        // Catch an activity that resumed in the window between the initial check and registration.
        val current = runCatching(currentLauncher).getOrNull()
        if (current != null && isAlive(current)) {
            scheduleDelivery(current)
        }
    }

    private fun onActivityResumed(activity: T) {
        if (!isTarget(activity) || !isAlive(activity)) return
        scheduleDelivery(activity)
    }

    private fun scheduleDelivery(candidate: T) {
        val unregister: (() -> Unit)?
        val previousScheduled: (() -> Unit)?
        synchronized(lock) {
            if (finished) return
            unregister = unregisterLifecycle
            unregisterLifecycle = null
            previousScheduled = cancelScheduled
            cancelScheduled = null
        }
        runCatching { unregister?.invoke() }
        runCatching { previousScheduled?.invoke() }

        val cancelHandle = runCatching {
            scheduleDelayed(initialDelayMs, Runnable { deliverIfAlive(candidate) })
        }
            .getOrElse {
                onError(it)
                return
            }

        val shouldCancel =
            synchronized(lock) {
                if (finished) {
                    true
                } else {
                    cancelScheduled = cancelHandle
                    false
                }
            }
        if (shouldCancel) {
            runCatching { cancelHandle() }
        }
    }

    private fun deliverIfAlive(candidate: T) {
        synchronized(lock) {
            if (finished) return
            cancelScheduled = null
        }
        val alive = runCatching {
            isAlive(candidate)
        }
            .getOrElse {
                onError(it)
                false
            }
        if (!alive) {
            waitForNextResume()
            return
        }
        synchronized(lock) {
            if (finished) return
            finished = true
        }
        runCatching { onReady(candidate) }.onFailure(onError)
    }
}
