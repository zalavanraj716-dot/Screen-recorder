package com.example.screenrecorder

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.TileService
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat

class QuickRecordPopupActivity : AppCompatActivity() {

    private lateinit var spinnerQuality: Spinner
    private lateinit var spinnerFps: Spinner
    private lateinit var spinnerCodec: Spinner
    private lateinit var switchAudio: SwitchCompat
    private lateinit var btnCancel: Button
    private lateinit var btnConfirm: Button

    private val projectionManager by lazy {
        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenRecordService::class.java).apply {
                action = ScreenRecordService.ACTION_START
                putExtra(ScreenRecordService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenRecordService.EXTRA_RESULT_DATA, result.data)
                putExtra(ScreenRecordService.EXTRA_AUDIO, RecorderPrefs.isAudioEnabled(this@QuickRecordPopupActivity))
                putExtra(ScreenRecordService.EXTRA_QUALITY, RecorderPrefs.getQuality(this@QuickRecordPopupActivity))
                putExtra(ScreenRecordService.EXTRA_FPS, RecorderPrefs.getFps(this@QuickRecordPopupActivity))
                putExtra(ScreenRecordService.EXTRA_CODEC, RecorderPrefs.getCodec(this@QuickRecordPopupActivity))
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            finish()
        } else {
            Toast.makeText(this, "Recording cancel thai", Toast.LENGTH_SHORT).show()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.values.all { it }
        if (allGranted) {
            requestScreenCapture()
        } else {
            Toast.makeText(this, "Jaruri permissions allow karo", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (ScreenRecordService.isRecording) {
            finish()
            return
        }

        setContentView(R.layout.activity_popup)

        val popupRoot = findViewById<View>(R.id.popupRoot)
        spinnerQuality = findViewById(R.id.spinnerQuality)
        spinnerFps = findViewById(R.id.spinnerFps)
        spinnerCodec = findViewById(R.id.spinnerCodec)
        switchAudio = findViewById(R.id.switchAudio)
        btnCancel = findViewById(R.id.btnCancel)
        btnConfirm = findViewById(R.id.btnConfirm)

        setupControls()

        popupRoot.setOnClickListener { finish() }
        btnCancel.setOnClickListener { finish() }
        btnConfirm.setOnClickListener { checkPermissionsAndStart() }
    }

    private fun setupControls() {
        val qualityAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            RecorderPrefs.qualityOptions
        )
        spinnerQuality.adapter = qualityAdapter
        val savedQualityIdx = RecorderPrefs.qualityOptions.indexOf(RecorderPrefs.getQuality(this))
        if (savedQualityIdx >= 0) spinnerQuality.setSelection(savedQualityIdx)
        spinnerQuality.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                RecorderPrefs.setQuality(this@QuickRecordPopupActivity, RecorderPrefs.qualityOptions[pos])
                requestTileRefresh()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val fpsLabels = RecorderPrefs.fpsOptions.map { "$it FPS" }
        val fpsAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            fpsLabels
        )
        spinnerFps.adapter = fpsAdapter
        val savedFpsIdx = RecorderPrefs.fpsOptions.indexOf(RecorderPrefs.getFps(this))
        if (savedFpsIdx >= 0) spinnerFps.setSelection(savedFpsIdx)
        spinnerFps.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                RecorderPrefs.setFps(this@QuickRecordPopupActivity, RecorderPrefs.fpsOptions[pos])
                requestTileRefresh()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val codecAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            RecorderPrefs.codecOptions
        )
        spinnerCodec.adapter = codecAdapter
        val savedCodecIdx = RecorderPrefs.codecOptions.indexOf(RecorderPrefs.getCodec(this))
        if (savedCodecIdx >= 0) spinnerCodec.setSelection(savedCodecIdx)
        spinnerCodec.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                RecorderPrefs.setCodec(this@QuickRecordPopupActivity, RecorderPrefs.codecOptions[pos])
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        switchAudio.isChecked = RecorderPrefs.isAudioEnabled(this)
        switchAudio.setOnCheckedChangeListener { _, isChecked ->
            RecorderPrefs.setAudioEnabled(this, isChecked)
        }
    }

    private fun requestTileRefresh() {
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, ScreenRecordTileService::class.java)
            )
        } catch (_: Exception) {
        }
    }

    private fun checkPermissionsAndStart() {
        val needed = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (RecorderPrefs.isAudioEnabled(this)) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.RECORD_AUDIO)
            }
        }

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            requestScreenCapture()
        }
    }

    private fun requestScreenCapture() {
        screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
    }
}
