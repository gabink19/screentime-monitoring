package com.gabink.screentime

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.gabink.screentime.databinding.ActivityAppLockBinding

/**
 * Full-screen blocker shown immediately whenever a child opens an app
 * locked by parents. Offers a Home button or temporary parent-PIN override.
 */
class AppLockActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAppLockBinding
    private lateinit var pinManager: PinManager

    private var lockedPackage: String = ""
    private var lockedLabel: String = ""
    private val enteredPin = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAppLockBinding.inflate(layoutInflater)
        setContentView(binding.root)

        pinManager = PinManager(this)
        applyIntentExtras(intent)
        setupActions()
        setupPinKeypad()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                goHomeAndFinish()
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntentExtras(intent)
        showNoticeView()
    }

    private fun applyIntentExtras(intent: Intent?) {
        lockedPackage = intent?.getStringExtra(EXTRA_LOCKED_PACKAGE).orEmpty()
        lockedLabel = intent?.getStringExtra(EXTRA_LOCKED_LABEL)
            ?.takeIf { it.isNotBlank() }
            ?: if (lockedPackage.isNotBlank()) AppLockManager.resolveAppLabel(this, lockedPackage) else ""

        binding.tvLockedAppMessage.text = if (lockedLabel.isNotBlank()) {
            getString(R.string.applock_desc_named, lockedLabel)
        } else {
            getString(R.string.applock_desc_default)
        }

        binding.btnUnlockWithPin.visibility = if (pinManager.isPinSet()) View.VISIBLE else View.GONE
    }

    private fun setupActions() {
        binding.btnGoHome.setOnClickListener {
            goHomeAndFinish()
        }
        binding.btnUnlockWithPin.setOnClickListener {
            showPinView()
        }
        binding.btnLockPinCancel.setOnClickListener {
            showNoticeView()
        }
    }

    private fun setupPinKeypad() {
        val digitButtons = listOf(
            binding.btnLockPin0 to '0',
            binding.btnLockPin1 to '1',
            binding.btnLockPin2 to '2',
            binding.btnLockPin3 to '3',
            binding.btnLockPin4 to '4',
            binding.btnLockPin5 to '5',
            binding.btnLockPin6 to '6',
            binding.btnLockPin7 to '7',
            binding.btnLockPin8 to '8',
            binding.btnLockPin9 to '9'
        )
        for ((btn, digit) in digitButtons) {
            btn.setOnClickListener { onDigitPressed(digit) }
        }
        binding.btnLockPinBackspace.setOnClickListener {
            if (enteredPin.isNotEmpty()) {
                enteredPin.deleteCharAt(enteredPin.length - 1)
                updateDots()
            }
        }
        binding.btnLockPinClear.setOnClickListener {
            enteredPin.clear()
            binding.tvLockPinError.visibility = View.INVISIBLE
            updateDots()
        }
    }

    private fun showNoticeView() {
        enteredPin.clear()
        updateDots()
        binding.tvLockPinError.visibility = View.INVISIBLE
        binding.cardAppLockPin.visibility = View.GONE
        binding.cardAppLockedNotice.visibility = View.VISIBLE
    }

    private fun showPinView() {
        enteredPin.clear()
        updateDots()
        binding.tvLockPinError.visibility = View.INVISIBLE
        binding.cardAppLockedNotice.visibility = View.GONE
        binding.cardAppLockPin.visibility = View.VISIBLE
    }

    private fun onDigitPressed(digit: Char) {
        if (enteredPin.length >= PinHasher.PIN_LENGTH) return
        binding.tvLockPinError.visibility = View.INVISIBLE
        enteredPin.append(digit)
        updateDots()

        if (enteredPin.length == PinHasher.PIN_LENGTH) {
            val pin = enteredPin.toString()
            if (pinManager.verifyPin(pin)) {
                if (lockedPackage.isNotBlank()) {
                    AppLockManager.grantTemporaryUnlock(lockedPackage)
                }
                Toast.makeText(this, R.string.applock_unlocked_temp_toast, Toast.LENGTH_SHORT).show()
                finish()
            } else {
                enteredPin.clear()
                updateDots()
                binding.tvLockPinError.setText(R.string.pin_error_wrong)
                binding.tvLockPinError.visibility = View.VISIBLE
            }
        }
    }

    private fun updateDots() {
        val dots = listOf(binding.lockPinDot1, binding.lockPinDot2, binding.lockPinDot3, binding.lockPinDot4)
        dots.forEachIndexed { index, dot ->
            dot.setBackgroundResource(
                if (index < enteredPin.length) R.drawable.pin_dot_filled else R.drawable.pin_dot_empty
            )
        }
    }

    private fun goHomeAndFinish() {
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(homeIntent)
        finish()
    }

    companion object {
        const val EXTRA_LOCKED_PACKAGE = "extra_locked_package"
        const val EXTRA_LOCKED_LABEL = "extra_locked_label"
    }
}
