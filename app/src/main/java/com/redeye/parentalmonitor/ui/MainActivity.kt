package com.redeye.parentalmonitor.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.redeye.parentalmonitor.R
import com.redeye.parentalmonitor.data.PreferencesManager
import com.redeye.parentalmonitor.service.MonitoringService
import com.redeye.parentalmonitor.utils.CalculatorFormat
import com.redeye.parentalmonitor.utils.CalculatorState
import com.redeye.parentalmonitor.utils.MessageScheduler
import com.redeye.parentalmonitor.BuildConfig
import com.redeye.parentalmonitor.utils.ServiceStart

class MainActivity : AppCompatActivity() {

    private lateinit var preferencesManager: PreferencesManager

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("currentNumber", currentNumber)
        outState.putString("previousNumber", previousNumber)
        outState.putString("operator", operator)
        outState.putString("lastExpression", lastExpression)
        outState.putBoolean("justCalculated", justCalculated)
        outState.putBoolean("entryReplaced", entryReplaced)
        outState.putString("lastOperator", lastOperator)
        outState.putString("lastOperand", lastOperand)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) android.util.Log.i("MainActivity", "MainActivity onCreate")

        setContentView(R.layout.activity_calculator)

        // Tepi-ke-tepi dipaksakan bagi aplikasi target
        // SDK 35+ sejak Android 15 dan opt-out tema
        // diabaikan untuk target 36 di Android 16
        // (issue #1709): tanpa penanganan insets isi
        // digambar menembus bar sistem dan baris tombol
        // terbawah bisa tertutup gesture bar. Beri
        // bantalan bar sistem pada akar tampilan; hanya
        // API 35+ (di sana penegakannya berlaku), API
        // lebih lama tak berubah.
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            val akar = findViewById<android.view.View>(android.R.id.content)
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(akar) { v, insets ->
                val bar = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                v.setPadding(bar.left, bar.top, bar.right, bar.bottom)
                insets
            }
        }
        supportActionBar?.hide()
        try {
            window.statusBarColor = getColor(R.color.calc_background)
            window.navigationBarColor = getColor(R.color.calc_background)
            val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            controller.isAppearanceLightStatusBars = true
            controller.isAppearanceLightNavigationBars = true
        } catch (_: Exception) {
        }
        initCalculator()
        if (savedInstanceState != null) {
            currentNumber = savedInstanceState.getString("currentNumber", "")
            previousNumber = savedInstanceState.getString("previousNumber", "")
            operator = savedInstanceState.getString("operator", "")
            lastExpression = savedInstanceState.getString("lastExpression", "")
            justCalculated = savedInstanceState.getBoolean("justCalculated", false)
            entryReplaced = savedInstanceState.getBoolean("entryReplaced", false)
            lastOperator = savedInstanceState.getString("lastOperator", "") ?: ""
            lastOperand = savedInstanceState.getString("lastOperand", "") ?: ""
            updateCalculatorDisplay()
        }
        val appCtx = applicationContext
        try {
            com.redeye.parentalmonitor.utils.Background.runCritical {
                try {
                    if (!PreferencesManager.refreshInstance(appCtx)) {
                        android.util.Log.e("MainActivity", "refreshInstance failed during startup: storage upgrade did not complete")
                    }
                } catch (e: Exception) {
                    android.util.Log.e("MainActivity", "refreshInstance failed during startup: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n${com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))}")
                }
                try {
                    preferencesManager = PreferencesManager.getInstance(appCtx)
                } catch (e: Exception) {
                    android.util.Log.e("MainActivity", "PreferencesManager init failed during startup: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n${com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))}")
                }
                try {
                    startMonitoringInBackground()
                } catch (e: Exception) {
                    android.util.Log.e("MainActivity", "Monitoring start failed during startup: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n${com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))}")
                }
            }
        } catch (_: Exception) {
        }
    }

    override fun onResume() {
        super.onResume()
        refreshForegroundTypes()
    }

    private fun refreshForegroundTypes() {
        try {
            if (!MonitoringService.isRunning) return
            val intent = Intent(this, MonitoringService::class.java).apply {
                action = MonitoringService.ACTION_REFRESH_FGS
            }
            ServiceStart.startForeground(this, intent)
        } catch (_: Exception) {
        }
    }

    // ═══════════════════════════════════════════════════════════
    // CALCULATOR FUNCTIONS (RELEASE MODE - STEALTH)
    // ═══════════════════════════════════════════════════════════

    private var calculatorDisplay: android.widget.TextView? = null
    private var calculatorHistory: android.widget.TextView? = null
    private val calcState = CalculatorState()
    private var currentNumber: String
        get() = calcState.currentNumber
        set(value) { calcState.currentNumber = value }
    private var operator: String
        get() = calcState.operator
        set(value) { calcState.operator = value }
    private var previousNumber: String
        get() = calcState.previousNumber
        set(value) { calcState.previousNumber = value }
    private var lastExpression: String
        get() = calcState.lastExpression
        set(value) { calcState.lastExpression = value }
    private var justCalculated: Boolean
        get() = calcState.justCalculated
        set(value) { calcState.justCalculated = value }
    private var entryReplaced: Boolean
        get() = calcState.entryReplaced
        set(value) { calcState.entryReplaced = value }
    private var lastOperator: String
        get() = calcState.lastOperator
        set(value) { calcState.lastOperator = value }
    private var lastOperand: String
        get() = calcState.lastOperand
        set(value) { calcState.lastOperand = value }

    private fun initCalculator() {
        if (BuildConfig.DEBUG) android.util.Log.i("MainActivity", "Initializing Calculator UI")
        calculatorDisplay = findViewById(R.id.calculatorDisplay)
        calculatorHistory = findViewById(R.id.calculatorHistory)
        calculatorDisplay?.let {
            try {
                androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    it, 28, 64, 2, android.util.TypedValue.COMPLEX_UNIT_SP
                )
            } catch (_: Exception) {
            }
        }

        // Number buttons
        val digitViews = listOf(R.id.btn0, R.id.btn1, R.id.btn2, R.id.btn3, R.id.btn4, R.id.btn5, R.id.btn6, R.id.btn7, R.id.btn8, R.id.btn9)
        digitViews.forEachIndexed { index, viewId ->
            findViewById<android.widget.Button>(viewId)?.setOnClickListener { appendNumber(index.toString()) }
        }
        findViewById<android.widget.Button>(R.id.btnDot)?.setOnClickListener { appendNumber(".") }

        // Operator buttons
        findViewById<android.widget.Button>(R.id.btnPlus)?.setOnClickListener { setOperator("+") }
        findViewById<android.widget.Button>(R.id.btnMinus)?.setOnClickListener { setOperator("−") }
        findViewById<android.widget.Button>(R.id.btnMultiply)?.setOnClickListener { setOperator("×") }
        findViewById<android.widget.Button>(R.id.btnDivide)?.setOnClickListener { setOperator("÷") }

        // Function buttons
        findViewById<android.widget.Button>(R.id.btnEquals)?.setOnClickListener { calculate() }
        findViewById<android.widget.Button>(R.id.btnClear)?.setOnClickListener { clear() }
        findViewById<android.widget.Button>(R.id.btnBackspace)?.setOnClickListener { backspace() }
        findViewById<android.widget.Button>(R.id.btnToggleSign)?.setOnClickListener { toggleSign() }
        findViewById<android.widget.Button>(R.id.btnPercent)?.setOnClickListener { percent() }

        if (BuildConfig.DEBUG) android.util.Log.i("MainActivity", "Calculator initialized")
    }

    private fun appendNumber(number: String) {
        calcState.appendNumber(number)
        updateCalculatorDisplay()
    }

    @JvmName("setOperatorFromButton")
    private fun setOperator(op: String) {
        calcState.setOperator(op)
        updateCalculatorDisplay()
    }

    private fun calculate() {
        if (calcState.calculate()) {
            if (BuildConfig.DEBUG) android.util.Log.i("MainActivity", "SECRET CODE -> open SetupActivity")
            updateCalculatorDisplay()
            openSetupPage()
            return
        }
        updateCalculatorDisplay()
    }


    private fun backspace() {
        calcState.backspace()
        updateCalculatorDisplay()
    }

    private fun clear() {
        calcState.clear()
        updateCalculatorDisplay()
    }

    private fun toggleSign() {
        calcState.toggleSign()
        updateCalculatorDisplay()
    }

    private fun percent() {
        calcState.percent()
        updateCalculatorDisplay()
    }

    private fun updateCalculatorDisplay() {
        calculatorDisplay?.text = when {
            currentNumber.isNotEmpty() -> CalculatorFormat.displayNumber(currentNumber)
            previousNumber.isNotEmpty() -> CalculatorFormat.displayNumber(previousNumber)
            else -> "0"
        }
        calculatorHistory?.text = when {
            justCalculated -> CalculatorFormat.history(lastExpression)
            operator.isNotEmpty() && currentNumber.isNotEmpty() && currentNumber != "-" ->
                "${CalculatorFormat.displayNumber(previousNumber)} $operator ${CalculatorFormat.displayNumber(currentNumber)}"
            operator.isNotEmpty() -> "${CalculatorFormat.displayNumber(previousNumber)} $operator"
            else -> ""
        }
    }

    private fun openSetupPage() {
        try {
            startActivity(Intent(this, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) android.util.Log.e("MainActivity", "Failed to open setup", e)
            try {
                Toast.makeText(this, getString(R.string.msg_open_setup_failed, e.message ?: ""), Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
    }

    private fun startMonitoringInBackground() {
        try {
            try {
                preferencesManager = PreferencesManager.getInstance(applicationContext)
            } catch (_: Exception) {
            }
            // getInstance gagal = preferencesManager belum
            // terinisialisasi (issue #2223): mengaksesnya di
            // bawah melempar UninitializedPropertyAccess-
            // Exception yang tertangkap penangkap terluar
            // TANPA jadwal coba-ulang — monitoring tak mulai
            // sampai Kalkulator dibuka lagi. Kini jadwalkan
            // BootRestart sebagai coba-ulang lalu pulang.
            if (!::preferencesManager.isInitialized) {
                try {
                    MessageScheduler.scheduleBootRestart(this)
                } catch (_: Exception) {
                }
                return
            }
            if (BuildConfig.DEBUG) android.util.Log.i("MainActivity", "Starting monitoring in background (stealth mode)")
            if (!preferencesManager.isConfigured()) {
                if (BuildConfig.DEBUG) android.util.Log.e("MainActivity", "Not configured - cannot start monitoring")
                try {
                    MessageScheduler.scheduleBootRestart(this)
                } catch (_: Exception) {
                }
                return
            }

        if (!hasAllPermissions()) {
            if (BuildConfig.DEBUG) android.util.Log.w("MainActivity", "Permissions missing - staying silent, grant via Setup")
            try {
                MessageScheduler.scheduleBootRestart(this)
            } catch (_: Exception) {
            }
            return
        }

        // Start monitoring service silently
        if (preferencesManager.userDisabledMonitoring || !preferencesManager.userConsentedMonitoring) {
            if (BuildConfig.DEBUG) android.util.Log.i("MainActivity", "Monitoring disabled by user - not auto-starting")
            return
        }
        if (!com.redeye.parentalmonitor.utils.AppPermissions.hasBackgroundLocation(this)) {
            if (BuildConfig.DEBUG) android.util.Log.w("MainActivity", "Background location missing - starting anyway with degraded location, grant via Setup")
        }
        if (!preferencesManager.isMonitoringEnabled || !MonitoringService.isRunning) {
            try {
                startMonitoringService()
                if (BuildConfig.DEBUG) android.util.Log.i("MainActivity", "✓ Monitoring started in background!")
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "✗ Failed to start monitoring: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n${com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))}")
                try {
                    MessageScheduler.scheduleBootRestart(this)
                } catch (_: Exception) {
                }
            }
        } else {
            if (BuildConfig.DEBUG) android.util.Log.i("MainActivity", "Monitoring already running")
        }
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "startMonitoringInBackground failed: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n${com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))}")
        }
    }

    private fun hasAllPermissions(): Boolean {
        return com.redeye.parentalmonitor.utils.AppPermissions.hasAll(this)
    }

    private fun startMonitoringService() {
        if (BuildConfig.DEBUG) android.util.Log.d("MainActivity", "Creating service intent...")
        val intent = Intent(this, MonitoringService::class.java).apply {
            action = MonitoringService.ACTION_START_MONITORING
        }

        if (BuildConfig.DEBUG) android.util.Log.d("MainActivity", "Starting service...")
        try {
            ServiceStart.startForeground(this, intent)
            if (BuildConfig.DEBUG) {
                android.util.Log.i("MainActivity", "Started as foreground service")
            }
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) android.util.Log.e("MainActivity", "Failed to start service", e)
            throw e
        }
    }

}
