package com.smartess.widget

import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    private lateinit var etServerUrl: EditText
    private lateinit var etUsername: EditText
    private lateinit var etPassword: EditText
    private lateinit var tvLoeGroup: TextView
    private lateinit var btnSaveTest: Button
    private lateinit var btnPinWidget: Button
    private lateinit var previewBox: LinearLayout
    private lateinit var tvPreviewTitle: TextView
    private lateinit var tvPreviewDetails: TextView
    private lateinit var pinFeedbackBox: LinearLayout
    private lateinit var pbPinLoading: ProgressBar
    private lateinit var tvPinFeedback: TextView

    private var selectedLoeGroup: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        SmartEssWidgetProvider.ensureNetworkMonitorRegistered(this)

        etServerUrl = findViewById(R.id.et_server_url)
        etUsername = findViewById(R.id.et_username)
        etPassword = findViewById(R.id.et_password)
        tvLoeGroup = findViewById(R.id.tv_loe_group)
        btnSaveTest = findViewById(R.id.btn_save_test)
        btnPinWidget = findViewById(R.id.btn_pin_widget)
        previewBox = findViewById(R.id.preview_box)
        tvPreviewTitle = findViewById(R.id.tv_preview_title)
        tvPreviewDetails = findViewById(R.id.tv_preview_details)
        pinFeedbackBox = findViewById(R.id.pin_feedback_box)
        pbPinLoading = findViewById(R.id.pb_pin_loading)
        tvPinFeedback = findViewById(R.id.tv_pin_feedback)

        val current = StatusRepository.loadSettings(this)
        etServerUrl.setText(current.serverUrl)
        etUsername.setText(current.username)
        etPassword.setText(current.password)
        selectedLoeGroup = current.loeGroup
        updateLoeGroupDisplay()

        tvLoeGroup.setOnClickListener {
            showLoeGroupPicker()
        }

        StatusRepository.loadCachedStatus(this, markStale = false)?.let {
            showPreview(it)
        }

        btnSaveTest.setOnClickListener {
            saveAndVerify()
        }

        btnPinWidget.setOnClickListener {
            if (persistCurrentInputsIfValid()) {
                requestPinToHomeScreenWithFeedback()
            }
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun updateLoeGroupDisplay() {
        tvLoeGroup.text = if (selectedLoeGroup.isEmpty()) {
            "Не вказано (лише інвертор)  ▾"
        } else {
            "Група $selectedLoeGroup (Львівобленерго)  ▾"
        }
    }

    private fun showLoeGroupPicker() {
        val groups = StatusRepository.AVAILABLE_GROUPS
        val labels = groups.map { g ->
            if (g.isEmpty()) "Не вказано (лише інвертор)" else "Група $g"
        }.toTypedArray()
        val checkedIdx = groups.indexOf(selectedLoeGroup).coerceAtLeast(0)

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Група відключень Львівобленерго")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                selectedLoeGroup = groups.getOrElse(which) { "" }
                updateLoeGroupDisplay()
                dialog.dismiss()
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    private fun persistCurrentInputsIfValid(): Boolean {
        val rawUrl = etServerUrl.text.toString().trim()
        if (rawUrl.isEmpty()) {
            Toast.makeText(this, "Вкажіть URL вашого сервера Render", Toast.LENGTH_SHORT).show()
            return false
        }
        val normalized = StatusRepository.normalizeServerUrl(rawUrl)
        etServerUrl.setText(normalized)
        StatusRepository.saveSettings(
            context = this,
            serverUrl = normalized,
            username = etUsername.text.toString(),
            password = etPassword.text.toString(),
            loeGroup = selectedLoeGroup
        )
        return true
    }

    private fun saveAndVerify() {
        if (!persistCurrentInputsIfValid()) return

        btnSaveTest.isEnabled = false
        btnSaveTest.text = "Перевірка з'єднання..."

        val appCtx = applicationContext
        ioExecutor.execute {
            val status = StatusRepository.fetchStatus(appCtx, forceRefresh = true)
            SmartEssWidgetProvider.renderStatusToWidgets(appCtx, status)

            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    btnSaveTest.isEnabled = true
                    btnSaveTest.text = "Зберегти та перевірити зв'язок"
                    showPreview(status)
                    Toast.makeText(this, "Дані оновлено: ${status.label}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showPreview(data: InverterStatus) {
        previewBox.visibility = View.VISIBLE
        if (data.isNetworkDisconnected) {
            tvPreviewTitle.text = "📵 Немає підключення до інтернету"
            tvPreviewDetails.text = "Увімкніть Wi-Fi або мобільний інтернет"
            return
        }
        if (data.isServerUnreachable) {
            tvPreviewTitle.text = "🖥️ Немає зв'язку з сервером"
            tvPreviewDetails.text = data.serverErrorDetail.ifEmpty {
                "Сервер тимчасово недоступний або прокидається"
            }
            return
        }
        val gridFormatted = String.format(Locale.US, "%.1f", data.gridV)
        tvPreviewTitle.text = "● ${data.label} (🔌 ${gridFormatted} В)"
        val baseLine = "☀️ ${data.pvW} Вт · ${data.formatFooterLine()}"
        val out = data.outages
        tvPreviewDetails.text = if (out != null && selectedLoeGroup.isNotEmpty()) {
            val outSummary = if (out.hasOutages) {
                "🔴 ЛОЕ Група ${out.group}: без світла ${out.totalHoursText}"
            } else {
                "🟢 ЛОЕ Група ${out.group}: сьогодні відключень немає"
            }
            "$baseLine\n$outSummary"
        } else {
            baseLine
        }
    }

    private fun showPinLoadingState() {
        btnPinWidget.isEnabled = false
        btnPinWidget.text = "Додавання віджета..."
        pinFeedbackBox.setBackgroundResource(R.drawable.pin_status_bg)
        pinFeedbackBox.visibility = View.VISIBLE
        pbPinLoading.visibility = View.VISIBLE
        tvPinFeedback.setTextColor(Color.parseColor("#FFD1FAE5"))
        tvPinFeedback.text = "Додаємо віджет на головний екран та завантажуємо дані..."
    }

    private fun showPinCompletedState(confirmedAdded: Boolean, totalActive: Int) {
        if (isFinishing || isDestroyed) return
        btnPinWidget.isEnabled = true
        pbPinLoading.visibility = View.GONE

        if (confirmedAdded) {
            btnPinWidget.text = "✓ Віджет додано (додати ще)"
            pinFeedbackBox.setBackgroundResource(R.drawable.pin_status_bg)
            tvPinFeedback.setTextColor(Color.parseColor("#FF6EE7B7"))
            tvPinFeedback.text =
                "✅ Віджет успішно додано на головний екран! Активних віджетів: $totalActive. Можна виходити на робочий стіл."
            Toast.makeText(this, "✅ Віджет додано на головний екран!", Toast.LENGTH_SHORT).show()
        } else {
            btnPinWidget.text = "＋ Додати віджет на головний екран"
            pinFeedbackBox.setBackgroundResource(R.drawable.card_input_bg)
            tvPinFeedback.setTextColor(Color.parseColor("#FFFDE68A"))
            tvPinFeedback.text =
                "ℹ️ Запит надіслано. Якщо віджет не з'явився на екрані — увімкніть дозвіл «Ярлики робочого столу» у налаштуваннях додатка або додайте його через меню Віджетів."
        }
    }

    private fun requestPinToHomeScreenWithFeedback() {
        val manager = AppWidgetManager.getInstance(this)
        val provider = ComponentName(this, SmartEssWidgetProvider::class.java)

        if (!manager.isRequestPinAppWidgetSupported) {
            pinFeedbackBox.setBackgroundResource(R.drawable.card_input_bg)
            pinFeedbackBox.visibility = View.VISIBLE
            pbPinLoading.visibility = View.GONE
            tvPinFeedback.setTextColor(Color.parseColor("#FFFDE68A"))
            tvPinFeedback.text =
                "Ваш лаунчер не підтримує автододавання: затисніть робочий стіл → Віджети → перетягніть «SmartESS Віджет»."
            return
        }

        val initialWidgetCount = SmartEssWidgetProvider.getActiveWidgetIds(this).size
        val requestStartedAt = System.currentTimeMillis()
        showPinLoadingState()

        val callbackPi = SmartEssWidgetProvider.buildPinSuccessCallback(this)
        val accepted = manager.requestPinAppWidget(provider, null, callbackPi)
        if (!accepted) {
            showPinCompletedState(confirmedAdded = false, totalActive = initialWidgetCount)
            return
        }

        // Паралельно підвантажуємо свіжі дані для миттєвого заповнення нового віджета
        val appCtx = applicationContext
        ioExecutor.execute {
            val fresh = StatusRepository.fetchStatus(appCtx, forceRefresh = false)
            SmartEssWidgetProvider.renderStatusToWidgets(appCtx, fresh)
        }

        // Відстежуємо підтвердження від лаунчера (callback або збільшення кількості активних віджетів у MIUI/HyperOS)
        var attempt = 0
        val maxAttempts = 10 // 10 * 350 мс = 3.5 сек
        val checker = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                attempt++
                val currentCount = SmartEssWidgetProvider.getActiveWidgetIds(appCtx).size
                val callbackFired = SmartEssWidgetProvider.lastPinCallbackAtMs >= requestStartedAt

                if (callbackFired || currentCount > initialWidgetCount) {
                    SmartEssWidgetProvider.triggerImmediateUpdate(appCtx, forceRefresh = false)
                    showPinCompletedState(
                        confirmedAdded = true,
                        totalActive = maxOf(currentCount, initialWidgetCount + 1)
                    )
                } else if (attempt < maxAttempts) {
                    uiHandler.postDelayed(this, 350L)
                } else {
                    showPinCompletedState(confirmedAdded = false, totalActive = currentCount)
                }
            }
        }
        uiHandler.postDelayed(checker, 400L)
    }
}
