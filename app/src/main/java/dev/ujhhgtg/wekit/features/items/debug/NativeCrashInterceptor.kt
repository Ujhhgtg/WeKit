package dev.ujhhgtg.wekit.features.items.debug

import android.app.Activity
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.features.core.FeatureCategoryIds
import dev.ujhhgtg.wekit.features.core.SwitchFeature
import dev.ujhhgtg.wekit.i18n.localizedString
import dev.ujhhgtg.wekit.utils.HostInfo
import dev.ujhhgtg.wekit.utils.WeLogger
import dev.ujhhgtg.wekit.utils.android.showToast
import dev.ujhhgtg.wekit.utils.crash.CrashLogsManager
import dev.ujhhgtg.wekit.utils.crash.NativeCrashHandler

object NativeCrashInterceptor : SwitchFeature() {
    override val technicalId = "崩溃拦截 (Native)"
    override val nameRes = R.string.feature_native_crash_interceptor_name
    override val categoryIds = listOf(FeatureCategoryIds.DEBUG)
    override val descriptionRes = R.string.feature_native_crash_interceptor_description

    private const val TAG = "NativeCrashInterceptor"
    private var cancelPendingDialogWait: (() -> Unit)? = null

    override fun onEnable() {
        if (!NativeCrashHandler.install()) {
            WeLogger.e(TAG, "failed to install native crash interceptor")
        }

        checkPendingCrash()
    }

    private fun checkPendingCrash() {
        runCatching {
            if (!CrashInterceptorUtils.isMainProcess(HostInfo.application)) {
                WeLogger.d(TAG, "skipping pending crash check in non-main process")
                return
            }

            if (CrashLogsManager.hasPendingNativeCrash()) {
                WeLogger.i(
                    TAG,
                    "pending native crash detected, will show dialog when Activity is ready",
                )
                cancelPendingDialogWait?.invoke()
                cancelPendingDialogWait =
                    CrashInterceptorUtils.waitForLauncherActivity(HostInfo.application, TAG) {
                        activity ->
                        cancelPendingDialogWait = null
                        showToast(localizedString(R.string.debug_native_crash_preparing_report))
                        showPendingNativeCrashDialog(activity)
                    }
            }
        }
            .onFailure { WeLogger.e(TAG, "failed to check for pending crash", it) }
    }

    private fun showPendingNativeCrashDialog(activity: Activity) {
        runCatching {
            if (activity.isFinishing || activity.isDestroyed) return
            val crashLogFile = CrashLogsManager.pendingNativeCrashLogFile ?: return
            CrashInterceptorUtils.showPendingCrashDialog(
                activity = activity,
                crashLogFile = crashLogFile,
                titleSummaryRes = R.string.debug_native_crash_detected,
                titleDetailRes = R.string.debug_native_crash_details,
                clearPendingFlag = CrashLogsManager::clearPendingNativeCrashFlag,
                extractSummary = ::extractCrashSummary,
            )
        }
            .onFailure { WeLogger.e(TAG, "failed to show pending crash dialog", it) }
    }

    private fun extractCrashSummary(crashInfo: String): String {
        val lines = crashInfo.lines()
        val summary = StringBuilder()

        var foundStackTrace = false
        var stackTraceLineCount = 0

        for (line in lines) {
            when {
                line.startsWith("Crash Time:") -> {
                    summary.append(line).append("\n")
                }

                line.startsWith("Crash Type:") -> {
                    summary.append(line).append("\n\n")
                }

                line.startsWith("Signal:") -> {
                    summary.append(line).append("\n")
                }

                line.startsWith("Description:") -> {
                    summary.append(line).append("\n")
                }

                line.startsWith("Fault Address:") -> {
                    summary.append(line).append("\n\n")
                }

                line.contains("Stack Trace") -> {
                    foundStackTrace = true
                    summary.append(localizedString(R.string.debug_crash_stack_preview)).append("\n")
                }

                foundStackTrace -> {
                    if (line.trim().isNotEmpty() && !line.contains("====")) {
                        summary.append(line).append("\n")
                        stackTraceLineCount++
                    }
                }
            }

            if (stackTraceLineCount >= 5) break
        }

        if (summary.isEmpty()) {
            return localizedString(R.string.debug_crash_summary_parse_failed)
        }

        summary.append("\n").append(localizedString(R.string.debug_crash_view_full_log_hint))
        return summary.toString()
    }

    override fun onDisable() {
        cancelPendingDialogWait?.invoke()
        cancelPendingDialogWait = null
        NativeCrashHandler.uninstall()
    }
}
