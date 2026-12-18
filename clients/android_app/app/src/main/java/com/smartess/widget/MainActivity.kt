package com.smartess.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var etServerUrl: EditText
    private lateinit var etUsername: EditText
    private lateinit var etPassword: EditText
    private lateinit var btnSaveTest: Button
    private lateinit var btnPinWidget: Button
    private lateinit var previewBox: LinearLayout
    private lateinit var tvPreviewTitle: TextView
    private lateinit var tvPreviewDetails: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etServerUrl = findViewById(R.id.et_server_url)
        etUsername = findViewById(R.id.et_username)
        etPassword = findViewById(R.id.et_password)
        btnSaveTest = findViewById(R.id.btn_save_test)
        btnPinWidget = findViewById(R.id.btn_pin_widget)
        previewBox = findViewById(R.id.preview_box)
        tvPreviewTitle = findViewById(R.id.tv_preview_title)
        tvPreviewDetails = findViewById(R.id.tv_preview_details)

        val current = StatusRepository.loadSettings(this)
        etServerUrl.setText(current.serverUrl)
        etUsername.setText(current.username)
        etPassword.setText(current.password)

        StatusRepository.loadCachedStatus(this, markStale = false)?.let {
            showPreview(it)
        }

        btnSaveTest.setOnClickListener {
            saveAndVerify()
        }

        btnPinWidget.setOnClickListener {
            persistCurrentInputsIfValid()
            requestPinToHomeScreen()
        }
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
            password = etPassword.text.toString()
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
        val gridFormatted = String.format(Locale.US, "%.1f", data.gridV)
        tvPreviewTitle.text = "● ${data.label} (${gridFormatted} В)"
        tvPreviewDetails.text = "☀️ ${data.pvW} Вт · ${data.formatFooterLine()}"
    }

    private fun requestPinToHomeScreen() {
        val manager = AppWidgetManager.getInstance(this)
        val provider = ComponentName(this, SmartEssWidgetProvider::class.java)

        if (manager.isRequestPinAppWidgetSupported) {
            val pinned = manager.requestPinAppWidget(provider, null, null)
            if (pinned) {
                SmartEssWidgetProvider.triggerImmediateUpdate(this, forceRefresh = false)
                return
            }
        }

        Toast.makeText(
            this,
            "Затисніть палець на робочому столі → Віджети → перетягніть «SmartESS Віджет»",
            Toast.LENGTH_LONG
        ).show()
    }
}
