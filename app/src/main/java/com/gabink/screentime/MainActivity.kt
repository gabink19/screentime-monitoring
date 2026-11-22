package com.gabink.screentime

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gabink.screentime.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val prefs by lazy {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
    }

    private val adminLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshAdminBanner()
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

        setupInputs()
        setupButtons()
        observeTimerState()
        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        refreshAdminBanner()
    }

    private fun setupInputs() {
        val savedName = prefs.getString(KEY_LAST_USER_NAME, "").orEmpty()
        if (savedName.isNotEmpty()) {
            binding.etName.setText(savedName)
        }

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
            if (!TimerStateHolder.state.value.isRunning && minutes != null && minutes in 1..1440) {
                binding.tvCountdown.text = TimerMilestoneTracker.formatCountdown(minutes * 60_000L)
            }
        }
    }

    private fun setupButtons() {
        binding.btnActivateAdmin.setOnClickListener {
            adminLauncher.launch(ScreenTimeDeviceAdminReceiver.createAddAdminIntent(this))
        }

        binding.btnStartTimer.setOnClickListener {
            startTimerFromInput()
        }

        binding.btnStopTimer.setOnClickListener {
            val stopIntent = Intent(this, ScreenTimeService::class.java).apply {
                action = ScreenTimeService.ACTION_STOP
            }
            startService(stopIntent)
        }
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

    private fun observeTimerState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TimerStateHolder.state.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: TimerUiState) {
        val activeOrFinishing = state.isRunning || state.isFinishing

        binding.tvStatus.text = when {
            state.isFinishing -> getString(R.string.status_finishing)
            state.isRunning -> getString(R.string.status_running)
            else -> getString(R.string.status_idle)
        }

        val displayedMillis = if (activeOrFinishing) {
            state.remainingMillis
        } else {
            val inputMinutes = binding.etMinutes.text?.toString()?.toIntOrNull()
                ?.takeIf { it in 1..1440 } ?: TimerUiState.DEFAULT_MINUTES
            inputMinutes * 60_000L
        }

        binding.tvCountdown.text = TimerMilestoneTracker.formatCountdown(displayedMillis)

        val progress = if (state.totalMillis > 0L && activeOrFinishing) {
            ((state.remainingMillis * 1000L) / state.totalMillis).toInt().coerceIn(0, 1000)
        } else {
            1000
        }
        binding.progressTimer.progress = progress

        binding.etName.isEnabled = !activeOrFinishing
        binding.etMinutes.isEnabled = !activeOrFinishing
        binding.chipGroupPresets.isEnabled = !activeOrFinishing
        for (i in 0 until binding.chipGroupPresets.childCount) {
            binding.chipGroupPresets.getChildAt(i).isEnabled = !activeOrFinishing
        }

        binding.btnStartTimer.visibility = if (activeOrFinishing) View.GONE else View.VISIBLE
        binding.btnStopTimer.visibility = if (state.isRunning) View.VISIBLE else View.GONE
    }

    private fun refreshAdminBanner() {
        val isActive = ScreenTimeDeviceAdminReceiver.isAdminActive(this)
        binding.cardAdminWarning.visibility = if (isActive) View.GONE else View.VISIBLE
        binding.cardAdminActive.visibility = if (isActive) View.VISIBLE else View.GONE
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
