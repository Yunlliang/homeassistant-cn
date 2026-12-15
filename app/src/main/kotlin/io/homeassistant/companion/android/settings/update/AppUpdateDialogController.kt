package io.homeassistant.companion.android.settings.update

import android.content.Context
import android.content.Intent
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import com.google.android.material.snackbar.Snackbar
import io.homeassistant.companion.android.BuildConfig
import io.homeassistant.companion.android.common.R as commonR
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

private const val DIALOG_PADDING_DP = 24
private const val PROGRESS_TOP_MARGIN_DP = 12
private const val MAX_PROGRESS = 100

/**
 * Coordinates the Settings screen UI flow for checking, downloading, and installing APK updates
 * from `Yunlliang/homeassistant-cn` GitHub Releases.
 */
internal class AppUpdateDialogController(
    private val fragment: Fragment,
    private val installPermissionLauncher: ActivityResultLauncher<Intent>,
) {
    private var isChecking = false
    private var pendingInstallApk: File? = null

    fun onCheckUpdateClicked(preference: Preference) {
        if (isChecking) return
        val context = fragment.context ?: return

        isChecking = true
        val originalSummary = preference.summary
        preference.summary = context.getString(commonR.string.check_for_updates_checking)

        fragment.viewLifecycleOwner.lifecycleScope.launch {
            try {
                when (val result = AppUpdateManager.checkForUpdate(BuildConfig.VERSION_NAME)) {
                    is AppUpdateCheckResult.UpToDate -> {
                        showSnackbar(
                            fragment.getString(commonR.string.check_for_updates_up_to_date, result.latestVersion),
                        )
                    }

                    is AppUpdateCheckResult.UpdateAvailable -> {
                        showUpdateAvailableDialog(result.release)
                    }

                    is AppUpdateCheckResult.Error -> {
                        showCheckFailedDialog(result.message)
                    }
                }
            } finally {
                isChecking = false
                preference.summary = originalSummary
            }
        }
    }

    fun onInstallPermissionResult() {
        val context = fragment.context ?: return
        val apkFile = pendingInstallApk ?: return
        if (apkFile.exists() && AppUpdateManager.canInstallPackages(context)) {
            pendingInstallApk = null
            launchApkInstaller(context, apkFile)
        }
    }

    private fun showUpdateAvailableDialog(release: AppReleaseInfo) {
        val context = fragment.context ?: return
        val currentVersion = AppUpdateManager.normalizeVersion(BuildConfig.VERSION_NAME)
        val message = context.getString(
            commonR.string.check_for_updates_available_message,
            currentVersion,
            release.tagName,
            release.notes,
        ).trim()

        AlertDialog.Builder(context)
            .setTitle(context.getString(commonR.string.check_for_updates_available_title, release.tagName))
            .setMessage(message)
            .setPositiveButton(commonR.string.check_for_updates_download_install) { _, _ ->
                startDownloadAndInstall(release)
            }
            .setNeutralButton(commonR.string.check_for_updates_open_browser) { _, _ ->
                openUrlInBrowser(context, release.htmlUrl)
            }
            .setNegativeButton(commonR.string.cancel, null)
            .show()
    }

    private fun showCheckFailedDialog(errorMessage: String) {
        val context = fragment.context ?: return
        AlertDialog.Builder(context)
            .setTitle(commonR.string.check_for_updates_failed_title)
            .setMessage(errorMessage)
            .setPositiveButton(commonR.string.check_for_updates_open_browser) { _, _ ->
                openUrlInBrowser(context, GITHUB_RELEASES_PAGE_URL)
            }
            .setNegativeButton(commonR.string.cancel, null)
            .show()
    }

    private fun startDownloadAndInstall(release: AppReleaseInfo) {
        val context = fragment.context ?: return
        val density = context.resources.displayMetrics.density
        val paddingPx = (DIALOG_PADDING_DP * density).toInt()

        val statusText = TextView(context).apply {
            text = context.getString(commonR.string.check_for_updates_downloading_indeterminate)
        }
        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = MAX_PROGRESS
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (PROGRESS_TOP_MARGIN_DP * density).toInt()
            }
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(paddingPx, paddingPx / 2, paddingPx, 0)
            addView(statusText)
            addView(progressBar)
        }

        val downloadJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val dialog = AlertDialog.Builder(context)
                .setTitle(context.getString(commonR.string.check_for_updates_downloading_title, release.tagName))
                .setView(container)
                .setCancelable(false)
                .setNegativeButton(commonR.string.cancel, null)
                .create()
            dialog.show()

            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
                dialog.dismiss()
                coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }

            try {
                val apkFile = AppUpdateManager.downloadApk(context, release) { percent ->
                    fragment.viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                        if (percent >= 0) {
                            progressBar.isIndeterminate = false
                            progressBar.progress = percent
                            statusText.text = context.getString(
                                commonR.string.check_for_updates_downloading_progress,
                                percent,
                            )
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    installOrRequestPermission(context, apkFile)
                }
            } catch (e: CancellationException) {
                dialog.dismiss()
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to download APK update")
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    showSnackbar(
                        context.getString(
                            commonR.string.check_for_updates_download_failed,
                            e.localizedMessage ?: e.javaClass.simpleName,
                        ),
                    )
                }
            }
        }
        downloadJob.invokeOnCompletion {
            Timber.d("APK update download job completed")
        }
    }

    private fun installOrRequestPermission(context: Context, apkFile: File) {
        if (!AppUpdateManager.canInstallPackages(context)) {
            pendingInstallApk = apkFile
            showSnackbar(context.getString(commonR.string.check_for_updates_permission_needed))
            installPermissionLauncher.launch(AppUpdateManager.createUnknownSourcesSettingsIntent(context))
            return
        }
        launchApkInstaller(context, apkFile)
    }

    private fun launchApkInstaller(context: Context, apkFile: File) {
        try {
            context.startActivity(AppUpdateManager.createInstallApkIntent(context, apkFile))
        } catch (e: Exception) {
            Timber.e(e, "Failed to launch APK installer")
            showSnackbar(
                context.getString(
                    commonR.string.check_for_updates_download_failed,
                    e.localizedMessage ?: e.javaClass.simpleName,
                ),
            )
        }
    }

    private fun openUrlInBrowser(context: Context, url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (e: Exception) {
            Timber.w(e, "Failed to open release URL in browser")
        }
    }

    private fun showSnackbar(message: String) {
        val view = fragment.view ?: return
        Snackbar.make(view, message, Snackbar.LENGTH_LONG).show()
    }
}
