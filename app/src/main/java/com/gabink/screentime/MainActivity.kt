package com.gabink.screentime

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gabink.screentime.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private enum class PinGateMode {
        SETUP_NEW,
        SETUP_CONFIRM,
        UNLOCK_APP,
        VERIFY_STOP_TIMER,
        CHANGE_PIN_NEW,
        CHANGE_PIN_CONFIRM
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var pinManager: PinManager

    private val prefs by lazy {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
    }

    private var isUnlocked = false
    private var activePinGateMode: PinGateMode? = null
    private var enteredPin = StringBuilder()
    private var pendingNewPin: String? = null
    private var pendingInstallApkFile: File? = null

    private val adminLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshAdminBanner()
    }

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val apkFile = pendingInstallApkFile ?: return@registerForActivityResult
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
            pendingInstallApkFile = null
            launchApkInstaller(apkFile)
        } else {
            Toast.makeText(this, R.string.update_install_permission_needed, Toast.LENGTH_LONG).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Timer can still run even if notification permission is declined.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        pinManager = PinManager(this)
        AppLockManager.loadFromPrefs(this)
        RemoteConfigManager.refreshState(this)
        RemoteControlService.startIfPaired(this)

        setupPinKeypad()
        setupInputs()
        setupButtons()
        observeTimerState()
        observeRemoteState()
        requestNotificationPermissionIfNeeded()

        if (!pinManager.isPinSet()) {
            enterPinGate(PinGateMode.SETUP_NEW)
        } else {
            enterPinGate(PinGateMode.UNLOCK_APP)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAdminBanner()
        refreshAppLockPermissionBanner()
        RemoteConfigManager.refreshState(this)
        renderScreenMode(TimerStateHolder.state.value)
    }

    override fun onStop() {
        super.onStop()
        // Re-lock parent dashboard when leaving the app so children cannot alter settings.
        if (!isChangingConfigurations) {
            isUnlocked = false
            if (activePinGateMode == PinGateMode.VERIFY_STOP_TIMER ||
                activePinGateMode == PinGateMode.CHANGE_PIN_NEW ||
                activePinGateMode == PinGateMode.CHANGE_PIN_CONFIRM
            ) {
                activePinGateMode = null
            }
        }
    }

    private fun setupPinKeypad() {
        val digitButtons = listOf(
            binding.btnPin0 to '0',
            binding.btnPin1 to '1',
            binding.btnPin2 to '2',
            binding.btnPin3 to '3',
            binding.btnPin4 to '4',
            binding.btnPin5 to '5',
            binding.btnPin6 to '6',
            binding.btnPin7 to '7',
            binding.btnPin8 to '8',
            binding.btnPin9 to '9'
        )
        for ((button, digit) in digitButtons) {
            button.setOnClickListener { onPinDigitPressed(digit) }
        }

        binding.btnPinBackspace.setOnClickListener {
            if (enteredPin.isNotEmpty()) {
                enteredPin.deleteCharAt(enteredPin.length - 1)
                updatePinDots()
            }
        }

        binding.btnPinClear.setOnClickListener {
            enteredPin.clear()
            binding.tvPinError.visibility = View.INVISIBLE
            updatePinDots()
        }

        binding.btnPinCancel.setOnClickListener {
            activePinGateMode = null
            enteredPin.clear()
            pendingNewPin = null
            renderScreenMode(TimerStateHolder.state.value)
        }
    }

    private fun onPinDigitPressed(digit: Char) {
        if (enteredPin.length >= PinHasher.PIN_LENGTH) return
        binding.tvPinError.visibility = View.INVISIBLE
        enteredPin.append(digit)
        updatePinDots()

        if (enteredPin.length == PinHasher.PIN_LENGTH) {
            handleCompletedPin(enteredPin.toString())
        }
    }

    private fun handleCompletedPin(pin: String) {
        when (activePinGateMode) {
            PinGateMode.SETUP_NEW -> {
                pendingNewPin = pin
                enterPinGate(PinGateMode.SETUP_CONFIRM)
            }

            PinGateMode.SETUP_CONFIRM -> {
                if (pin == pendingNewPin) {
                    pinManager.savePin(pin)
                    pendingNewPin = null
                    isUnlocked = true
                    activePinGateMode = null
                    Toast.makeText(this, R.string.pin_saved_toast, Toast.LENGTH_SHORT).show()
                    renderScreenMode(TimerStateHolder.state.value)
                } else {
                    pendingNewPin = null
                    enterPinGate(PinGateMode.SETUP_NEW, errorRes = R.string.pin_error_mismatch)
                }
            }

            PinGateMode.UNLOCK_APP -> {
                if (pinManager.verifyPin(pin)) {
                    isUnlocked = true
                    activePinGateMode = null
                    enteredPin.clear()
                    renderScreenMode(TimerStateHolder.state.value)
                } else {
                    showPinError(R.string.pin_error_wrong)
                }
            }

            PinGateMode.VERIFY_STOP_TIMER -> {
                if (pinManager.verifyPin(pin)) {
                    isUnlocked = true
                    activePinGateMode = null
                    enteredPin.clear()
                    stopRunningTimerService()
                } else {
                    showPinError(R.string.pin_error_wrong)
                }
            }

            PinGateMode.CHANGE_PIN_NEW -> {
                pendingNewPin = pin
                enterPinGate(PinGateMode.CHANGE_PIN_CONFIRM)
            }

            PinGateMode.CHANGE_PIN_CONFIRM -> {
                if (pin == pendingNewPin) {
                    pinManager.savePin(pin)
                    pendingNewPin = null
                    isUnlocked = true
                    activePinGateMode = null
                    Toast.makeText(this, R.string.pin_saved_toast, Toast.LENGTH_SHORT).show()
                    renderScreenMode(TimerStateHolder.state.value)
                } else {
                    pendingNewPin = null
                    enterPinGate(PinGateMode.CHANGE_PIN_NEW, errorRes = R.string.pin_error_mismatch)
                }
            }

            null -> Unit
        }
    }

    private fun enterPinGate(mode: PinGateMode, errorRes: Int? = null) {
        activePinGateMode = mode
        enteredPin.clear()
        updatePinDots()

        val (titleRes, subtitleRes, showCancel) = when (mode) {
            PinGateMode.SETUP_NEW -> Triple(R.string.pin_setup_title, R.string.pin_setup_subtitle, false)
            PinGateMode.SETUP_CONFIRM -> Triple(R.string.pin_confirm_title, R.string.pin_confirm_subtitle, false)
            PinGateMode.UNLOCK_APP -> Triple(R.string.pin_unlock_title, R.string.pin_unlock_subtitle, false)
            PinGateMode.VERIFY_STOP_TIMER -> Triple(R.string.pin_stop_title, R.string.pin_stop_subtitle, true)
            PinGateMode.CHANGE_PIN_NEW -> Triple(R.string.pin_change_title, R.string.pin_change_subtitle, true)
            PinGateMode.CHANGE_PIN_CONFIRM -> Triple(R.string.pin_confirm_title, R.string.pin_confirm_subtitle, true)
        }

        binding.tvPinTitle.setText(titleRes)
        binding.tvPinSubtitle.setText(subtitleRes)
        binding.btnPinCancel.visibility = if (showCancel) View.VISIBLE else View.GONE

        if (errorRes != null) {
            binding.tvPinError.setText(errorRes)
            binding.tvPinError.visibility = View.VISIBLE
        } else {
            binding.tvPinError.visibility = View.INVISIBLE
        }

        renderScreenMode(TimerStateHolder.state.value)
    }

    private fun showPinError(errorRes: Int) {
        enteredPin.clear()
        updatePinDots()
        binding.tvPinError.setText(errorRes)
        binding.tvPinError.visibility = View.VISIBLE
    }

    private fun updatePinDots() {
        val dots = listOf(binding.pinDot1, binding.pinDot2, binding.pinDot3, binding.pinDot4)
        dots.forEachIndexed { index, dot ->
            dot.setBackgroundResource(
                if (index < enteredPin.length) R.drawable.pin_dot_filled else R.drawable.pin_dot_empty
            )
        }
    }

    private fun setupInputs() {
        val savedName = prefs.getString(KEY_LAST_USER_NAME, "").orEmpty()
        if (savedName.isNotEmpty()) {
            binding.etName.setText(savedName)
        }
        binding.etServerUrl.setText(RemoteConfigManager.getServerUrl(this))

        val chipToMinutes = mapOf(
            R.id.chip10 to 10,
            R.id.chip15 to 15,
            R.id.chip20 to 20,
            R.id.chip30 to 30,
            R.id.chip45 to 45,
            R.id.chip60 to 60
        )

        binding.chipGroupPresets.setOnCheckedStateChangeListener { _, checkedIds ->
            val selectedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val minutes = chipToMinutes[selectedId] ?: return@setOnCheckedStateChangeListener
            val text = minutes.toString()
            if (binding.etMinutes.text?.toString() != text) {
                binding.etMinutes.setText(text)
                binding.etMinutes.setSelection(text.length)
            }
        }

        binding.etMinutes.doAfterTextChanged { editable ->
            binding.tilMinutes.error = null
            val minutes = editable?.toString()?.toIntOrNull()
            if (minutes != null && minutes in 1..1440) {
                binding.tvPreviewCountdown.text = TimerMilestoneTracker.formatCountdown(minutes * 60_000L)
            }
        }
    }

    private fun setupButtons() {
        binding.btnActivateAdmin.setOnClickListener {
            adminLauncher.launch(ScreenTimeDeviceAdminReceiver.createAddAdminIntent(this))
        }

        binding.btnActivateUsageAccess.setOnClickListener {
            openUsageAccessSettings()
        }

        binding.btnActivateOverlay.setOnClickListener {
            startActivity(AppLockManager.createOverlaySettingsIntent(this))
        }

        binding.btnPairDevice.setOnClickListener {
            pairWithParentServer()
        }

        binding.btnSyncApps.setOnClickListener {
            RemoteControlService.syncAppsNow(this)
            Toast.makeText(this, R.string.remote_sync_apps_toast, Toast.LENGTH_SHORT).show()
        }

        binding.btnDisconnectRemote.setOnClickListener {
            RemoteControlService.stop(this)
            RemoteConfigManager.clearPairing(this)
            AppLockManager.clearPolicy(this)
            Toast.makeText(this, R.string.remote_disconnected_toast, Toast.LENGTH_SHORT).show()
        }

        binding.btnStartTimer.setOnClickListener {
            startTimerFromInput()
        }

        binding.btnStopWithPin.setOnClickListener {
            enterPinGate(PinGateMode.VERIFY_STOP_TIMER)
        }

        binding.btnChangePin.setOnClickListener {
            enterPinGate(PinGateMode.CHANGE_PIN_NEW)
        }

        binding.btnLockApp.setOnClickListener {
            isUnlocked = false
            enterPinGate(PinGateMode.UNLOCK_APP)
        }

        binding.tvAppVersion.text = getString(R.string.app_version_label, BuildConfig.VERSION_NAME)
        binding.btnCheckUpdate.setOnClickListener {
            checkForGitHubUpdate()
        }
    }

    private fun checkForGitHubUpdate() {
        binding.btnCheckUpdate.isEnabled = false
        Toast.makeText(this, R.string.update_checking, Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            val result = GitHubUpdater.checkForUpdate(this@MainActivity, BuildConfig.VERSION_NAME)
            binding.btnCheckUpdate.isEnabled = true

            when (result) {
                is GitHubUpdater.CheckResult.UpToDate -> {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.update_up_to_date, result.currentVersion),
                        Toast.LENGTH_SHORT
                    ).show()
                }

                is GitHubUpdater.CheckResult.UpdateAvailable -> {
                    showUpdateAvailableDialog(result.release)
                }

                is GitHubUpdater.CheckResult.Error -> {
                    showUpdateErrorDialog(result.message, result.releasePageUrl)
                }
            }
        }
    }

    private fun showUpdateErrorDialog(message: String, releasePageUrl: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_check_failed_title)
            .setMessage(message)
            .setPositiveButton(R.string.update_open_release) { _, _ ->
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(releasePageUrl))
                startActivity(browserIntent)
            }
            .setNegativeButton(R.string.update_close, null)
            .show()
    }

    private fun showUpdateAvailableDialog(release: GitHubUpdater.ReleaseInfo) {
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_available_title, release.versionName))
            .setMessage(release.releaseNotes)
            .setNegativeButton(R.string.update_later, null)

        if (release.canDownloadInApp) {
            builder
                .setPositiveButton(R.string.update_download_and_install) { _, _ ->
                    downloadAndInstallUpdate(release)
                }
                .setNeutralButton(R.string.update_open_browser) { _, _ ->
                    openUrlInBrowser(release.releasePageUrl)
                }
        } else {
            builder.setPositiveButton(R.string.update_open_release) { _, _ ->
                openUrlInBrowser(release.releasePageUrl)
            }
        }
        builder.show()
    }

    private fun downloadAndInstallUpdate(release: GitHubUpdater.ReleaseInfo) {
        val padH = (24 * resources.displayMetrics.density).toInt()
        val padV = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
        }
        val statusText = TextView(this).apply {
            text = getString(R.string.update_downloading_indeterminate, release.versionName)
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = release.apkSizeBytes <= 0L
            setPadding(0, padV / 2, 0, 0)
        }
        container.addView(statusText)
        container.addView(progressBar)

        val progressDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_downloading_title)
            .setView(container)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            val result = GitHubUpdater.downloadApk(this@MainActivity, release) { percent ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        progressBar.isIndeterminate = false
                        progressBar.progress = percent
                        statusText.text = getString(
                            R.string.update_downloading_progress,
                            release.versionName,
                            percent
                        )
                    }
                }
            }
            if (!isFinishing && !isDestroyed) {
                progressDialog.dismiss()
            }
            result.onSuccess { apkFile ->
                promptInstallApk(apkFile)
            }.onFailure { err ->
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(R.string.update_download_failed_title)
                    .setMessage(err.localizedMessage ?: "Gagal mengunduh file APK.")
                    .setPositiveButton(R.string.update_open_release) { _, _ ->
                        openUrlInBrowser(release.releasePageUrl)
                    }
                    .setNegativeButton(R.string.update_close, null)
                    .show()
            }
        }
    }

    private fun promptInstallApk(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingInstallApkFile = apkFile
            Toast.makeText(this, R.string.update_install_permission_needed, Toast.LENGTH_LONG).show()
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            installPermissionLauncher.launch(settingsIntent)
            return
        }
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        try {
            val installIntent = GitHubUpdater.createInstallIntent(this, apkFile)
            startActivity(installIntent)
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Gagal membuka pemasang APK: ${e.localizedMessage ?: "error"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openUrlInBrowser(url: String) {
        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        startActivity(browserIntent)
    }

    private fun startTimerFromInput() {
        if (!ScreenTimeDeviceAdminReceiver.isAdminActive(this)) {
            Toast.makeText(this, R.string.error_admin_required, Toast.LENGTH_LONG).show()
            adminLauncher.launch(ScreenTimeDeviceAdminReceiver.createAddAdminIntent(this))
            return
        }

        val minutes = binding.etMinutes.text?.toString()?.trim()?.toIntOrNull()
        if (minutes == null || minutes !in 1..1440) {
            binding.tilMinutes.error = getString(R.string.error_invalid_minutes)
            return
        }

        val userName = binding.etName.text?.toString()?.trim().orEmpty()
        prefs.edit().putString(KEY_LAST_USER_NAME, userName).apply()

        val intent = Intent(this, ScreenTimeService::class.java).apply {
            action = ScreenTimeService.ACTION_START
            putExtra(ScreenTimeService.EXTRA_DURATION_MINUTES, minutes)
            putExtra(ScreenTimeService.EXTRA_USER_NAME, userName)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopRunningTimerService() {
        val stopIntent = Intent(this, ScreenTimeService::class.java).apply {
            action = ScreenTimeService.ACTION_STOP
        }
        startService(stopIntent)
    }

    private fun observeTimerState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TimerStateHolder.state.collect { state ->
                    renderScreenMode(state)
                }
            }
        }
    }

    private fun renderScreenMode(state: TimerUiState) {
        val activeOrFinishing = state.isRunning || state.isFinishing

        // If timer is running and user is NOT explicitly in a PIN modal, show the live countdown screen.
        if (activeOrFinishing && activePinGateMode != PinGateMode.VERIFY_STOP_TIMER) {
            binding.viewPinGate.visibility = View.GONE
            binding.viewDashboard.visibility = View.GONE
            binding.viewRunning.visibility = View.VISIBLE
            renderRunningView(state)
            return
        }

        // If PIN is not yet set or app is locked (or user tapped Stop/Change PIN), show PIN gate.
        if (!pinManager.isPinSet() || !isUnlocked || activePinGateMode != null) {
            if (activePinGateMode == null) {
                enterPinGate(if (pinManager.isPinSet()) PinGateMode.UNLOCK_APP else PinGateMode.SETUP_NEW)
                return
            }
            binding.viewPinGate.visibility = View.VISIBLE
            binding.viewDashboard.visibility = View.GONE
            binding.viewRunning.visibility = View.GONE
            return
        }

        // Otherwise show unlocked parent dashboard.
        binding.viewPinGate.visibility = View.GONE
        binding.viewRunning.visibility = View.GONE
        binding.viewDashboard.visibility = View.VISIBLE

        val inputMinutes = binding.etMinutes.text?.toString()?.toIntOrNull()
            ?.takeIf { it in 1..1440 } ?: TimerUiState.DEFAULT_MINUTES
        binding.tvPreviewCountdown.text = TimerMilestoneTracker.formatCountdown(inputMinutes * 60_000L)
    }

    private fun renderRunningView(state: TimerUiState) {
        binding.tvRunningTitle.text = if (state.userName.isNotBlank()) {
            getString(R.string.running_title_named, state.userName)
        } else {
            getString(R.string.running_title_default)
        }

        binding.tvRunningStatus.text = if (state.isFinishing) {
            getString(R.string.status_finishing)
        } else {
            getString(R.string.status_running)
        }

        binding.tvRunningCountdown.text = TimerMilestoneTracker.formatCountdown(state.remainingMillis)

        val progress = if (state.totalMillis > 0L) {
            ((state.remainingMillis * 1000L) / state.totalMillis).toInt().coerceIn(0, 1000)
        } else {
            0
        }
        binding.progressRunning.progress = progress
        binding.btnStopWithPin.visibility = if (state.isRunning) View.VISIBLE else View.GONE
    }

    private fun refreshAdminBanner() {
        val isActive = ScreenTimeDeviceAdminReceiver.isAdminActive(this)
        binding.cardAdminWarning.visibility = if (isActive) View.GONE else View.VISIBLE
        binding.cardAdminActive.visibility = if (isActive) View.VISIBLE else View.GONE
    }

    private fun refreshAppLockPermissionBanner() {
        val hasUsage = AppLockManager.hasUsageAccessPermission(this)
        val hasOverlay = AppLockManager.hasOverlayPermission(this)
        val ready = hasUsage && hasOverlay

        binding.cardAppLockPermWarning.visibility = if (ready) View.GONE else View.VISIBLE
        binding.cardAppLockPermActive.visibility = if (ready) View.VISIBLE else View.GONE
        binding.btnActivateUsageAccess.visibility = if (hasUsage) View.GONE else View.VISIBLE
        binding.btnActivateOverlay.visibility = if (hasOverlay) View.GONE else View.VISIBLE
    }

    private fun openUsageAccessSettings() {
        try {
            startActivity(AppLockManager.createUsageAccessSettingsIntent(this))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
    }

    private fun observeRemoteState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    RemoteConfigManager.connectionState.collect { conn ->
                        renderRemoteState(conn, AppLockManager.lockedPackages.value.size)
                    }
                }
                launch {
                    AppLockManager.lockedPackages.collect { locked ->
                        renderRemoteState(RemoteConfigManager.connectionState.value, locked.size)
                    }
                }
            }
        }
    }

    private fun renderRemoteState(conn: RemoteConnectionState, lockedCount: Int) {
        if (conn.isPaired) {
            binding.layoutRemoteUnpaired.visibility = View.GONE
            binding.layoutRemotePaired.visibility = View.VISIBLE
            binding.tvRemoteStatus.text = if (conn.isConnected) {
                getString(R.string.remote_status_connected, conn.serverUrl)
            } else {
                getString(R.string.remote_status_reconnecting, conn.serverUrl)
            }
            binding.tvRemoteStatus.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (conn.isConnected) R.color.success_text else R.color.warning_text
                )
            )
            binding.tvRemoteLockedCount.text = getString(R.string.remote_locked_apps_count, lockedCount)
            if (conn.lastError.isNotBlank() && !conn.isConnected) {
                binding.tvRemoteError.text = conn.lastError
                binding.tvRemoteError.visibility = View.VISIBLE
            } else {
                binding.tvRemoteError.visibility = View.GONE
            }
        } else {
            binding.layoutRemoteUnpaired.visibility = View.VISIBLE
            binding.layoutRemotePaired.visibility = View.GONE
            if (binding.etServerUrl.text.isNullOrBlank()) {
                binding.etServerUrl.setText(conn.serverUrl)
            }
        }
    }

    private fun pairWithParentServer() {
        val rawUrl = binding.etServerUrl.text?.toString().orEmpty()
        val serverUrl = AppLockPolicy.normalizeServerUrl(rawUrl)
        val code = binding.etPairingCode.text?.toString()?.trim().orEmpty()
        if (serverUrl.isBlank() || code.length != 6) {
            Toast.makeText(this, R.string.remote_error_invalid_input, Toast.LENGTH_LONG).show()
            return
        }

        binding.btnPairDevice.isEnabled = false
        Toast.makeText(this, R.string.remote_pairing_progress, Toast.LENGTH_SHORT).show()

        val deviceId = RemoteConfigManager.getOrCreateDeviceId(this)
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val childName = binding.etName.text?.toString()?.trim().orEmpty()
        val androidVersion = Build.VERSION.RELEASE.orEmpty()

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    RemoteControlClient.pairDevice(
                        serverUrl = serverUrl,
                        code = code,
                        deviceId = deviceId,
                        deviceName = deviceName,
                        childName = childName,
                        androidVersion = androidVersion,
                        appVersion = BuildConfig.VERSION_NAME
                    )
                }
            }
            binding.btnPairDevice.isEnabled = true

            result
                .onSuccess { paired ->
                    binding.etPairingCode.setText("")
                    RemoteConfigManager.savePairing(this@MainActivity, serverUrl, paired.deviceToken)
                    AppLockManager.updatePolicy(
                        this@MainActivity,
                        paired.lockedPackages,
                        paired.policyVersion
                    )
                    RemoteControlService.startIfPaired(this@MainActivity)
                    Toast.makeText(this@MainActivity, R.string.remote_paired_toast, Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("Gagal Menghubungkan")
                        .setMessage(err.localizedMessage ?: "Periksa URL server dan kode pairing.")
                        .setPositiveButton("OK", null)
                        .show()
                }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "screentime_prefs"
        private const val KEY_LAST_USER_NAME = "last_user_name"
    }
}
