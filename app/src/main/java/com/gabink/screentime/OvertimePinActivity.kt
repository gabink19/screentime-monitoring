package com.gabink.screentime

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.gabink.screentime.databinding.ActivityOvertimePinBinding

/**
 * Popup PIN dialog shown when the daily screen time limit has been reached
 * and the tablet is unlocked, allowing parents to grant a 10-minute overtime session.
 */
class OvertimePinActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOvertimePinBinding
    private lateinit var pinManager: PinManager
    private val enteredPin = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityOvertimePinBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setFinishOnTouchOutside(false)

        pinManager = PinManager(this)
        setupPinKeypad()

        binding.btnOvertimePinCancel.setOnClickListener {
            finish()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                finish()
            }
        })
    }

    private fun setupPinKeypad() {
        val digitButtons = listOf(
            binding.btnOvertimePin0 to '0',
            binding.btnOvertimePin1 to '1',
            binding.btnOvertimePin2 to '2',
            binding.btnOvertimePin3 to '3',
            binding.btnOvertimePin4 to '4',
            binding.btnOvertimePin5 to '5',
            binding.btnOvertimePin6 to '6',
            binding.btnOvertimePin7 to '7',
            binding.btnOvertimePin8 to '8',
            binding.btnOvertimePin9 to '9'
        )
        for ((btn, digit) in digitButtons) {
            btn.setOnClickListener { onDigitPressed(digit) }
        }
        binding.btnOvertimePinBackspace.setOnClickListener {
            if (enteredPin.isNotEmpty()) {
                enteredPin.deleteCharAt(enteredPin.length - 1)
                updateDots()
            }
        }
        binding.btnOvertimePinClear.setOnClickListener {
            enteredPin.clear()
            binding.tvOvertimePinError.visibility = View.INVISIBLE
            updateDots()
        }
    }

    private fun onDigitPressed(digit: Char) {
        if (enteredPin.length >= PinHasher.PIN_LENGTH) return
        binding.tvOvertimePinError.visibility = View.INVISIBLE
        enteredPin.append(digit)
        updateDots()

        if (enteredPin.length == PinHasher.PIN_LENGTH) {
            val pin = enteredPin.toString()
            if (!pinManager.isPinSet() || pinManager.verifyPin(pin)) {
                startOvertimeTimer()
                Toast.makeText(this, "Sesi tambahan 10 menit dimulai", Toast.LENGTH_SHORT).show()
                finish()
            } else {
                enteredPin.clear()
                updateDots()
                binding.tvOvertimePinError.setText(R.string.pin_error_wrong)
                binding.tvOvertimePinError.visibility = View.VISIBLE
            }
        }
    }

    private fun startOvertimeTimer() {
        val intent = Intent(this, ScreenTimeService::class.java).apply {
            action = ScreenTimeService.ACTION_START
            putExtra(ScreenTimeService.EXTRA_DURATION_MINUTES, TimerUiState.OVERTIME_MINUTES)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun updateDots() {
        val dots = listOf(
            binding.overtimePinDot1,
            binding.overtimePinDot2,
            binding.overtimePinDot3,
            binding.overtimePinDot4
        )
        dots.forEachIndexed { index, dot ->
            dot.setBackgroundResource(
                if (index < enteredPin.length) R.drawable.pin_dot_filled else R.drawable.pin_dot_empty
            )
        }
    }
}
