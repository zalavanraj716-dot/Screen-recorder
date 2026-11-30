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
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_AUTO_START = "EXTRA_AUTO_START"
    }

    private lateinit var tvStatus: TextView
    private lateinit var spinnerQuality: Spinner
    private lateinit var spinnerFps: Spinner
    private lateinit var spinnerCodec: Spinner
    private lateinit var switchAudio: SwitchCompat
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button

    private var startedFromTile = false

    private val projectionManager by lazy {
        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            saveCurrentSelections()
            val quality = RecorderPrefs.qualityOptions[spinnerQuality.selectedItemPosition]
            val fps = RecorderPrefs.fpsOptions[spinnerFps.selectedItemPosition]
            val codec = RecorderPrefs.codecOptions[spinnerCodec.selectedItemPosition]
            val audio = switchAudio.isChecked

            val serviceIntent = Intent(this, ScreenRecordService::class.java).apply {
                action = ScreenRecordService.ACTION_START
                putExtra(ScreenRecordService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenRecordService.EXTRA_RESULT_DATA, result.data)
                putExtra(ScreenRecordService.EXTRA_AUDIO, audio)
                putExtra(ScreenRecordService.EXTRA_QUALITY, quality)
                putExtra(ScreenRecordService.EXTRA_FPS, fps)
                putExtra(ScreenRecordService.EXTRA_CODEC, codec)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            updateUi(true)

            if (startedFromTile) {
                startedFromTile = false
                moveTaskToBack(true)
            }
        } else {
            startedFromTile = false
            Toast.makeText(this, "Screen recording permission cancel thai", Toast.LENGTH_SHORT).show()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.values.all { it }
        if (allGranted) {
            requestScreenCapture()
        } else {
            startedFromTile = false
            Toast.makeText(this, "Jaruri permissions allow karo", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        spinnerQuality = findViewById(R.id.spinnerQuality)
        spinnerFps = findViewById(R.id.spinnerFps)
        spinnerCodec = findViewById(R.id.spinnerCodec)
        switchAudio = findViewById(R.id.switchAudio)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)

        setupControls()
        updateUi(ScreenRecordService.isRecording)

        ScreenRecordService.onStateChanged = { recording ->
            runOnUiThread { updateUi(recording) }
        }

        btnStart.setOnClickListener {
            startedFromTile = false
            saveCurrentSelections()
            checkPermissionsAndStart()
        }

        btnStop.setOnClickListener {
            val stopIntent = Intent(this, ScreenRecordService::class.java).apply {
                action = ScreenRecordService.ACTION_STOP
            }
            startService(stopIntent)
            updateUi(false)
        }

        handleAutoStart(intent)
    }

    override fun onResume() {
        super.onResume()
        syncControlsFromPrefs()
        updateUi(ScreenRecordService.isRecording)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAutoStart(intent)
    }

    private fun handleAutoStart(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true) {
            intent.removeExtra(EXTRA_AUTO_START)
            if (!ScreenRecordService.isRecording) {
                startedFromTile = true
                checkPermissionsAndStart()
            }
        }
    }

    private fun setupControls() {
        spinnerQuality.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            RecorderPrefs.qualityOptions
        )
        spinnerFps.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            RecorderPrefs.fpsOptions.map { "$it FPS" }
        )
        spinnerCodec.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            RecorderPrefs.codecOptions
        )

        syncControlsFromPrefs()

        spinnerQuality.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                RecorderPrefs.setQuality(this@MainActivity, RecorderPrefs.qualityOptions[pos])
                requestTileRefresh()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        spinnerFps.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                RecorderPrefs.setFps(this@MainActivity, RecorderPrefs.fpsOptions[pos])
                requestTileRefresh()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        spinnerCodec.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                RecorderPrefs.setCodec(this@MainActivity, RecorderPrefs.codecOptions[pos])
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        switchAudio.setOnCheckedChangeListener { _, isChecked ->
            RecorderPrefs.setAudioEnabled(this, isChecked)
        }
    }

    private fun syncControlsFromPrefs() {
        val qIdx = RecorderPrefs.qualityOptions.indexOf(RecorderPrefs.getQuality(this))
        if (qIdx >= 0 && spinnerQuality.selectedItemPosition != qIdx) {
            spinnerQuality.setSelection(qIdx, false)
        }
        val fIdx = RecorderPrefs.fpsOptions.indexOf(RecorderPrefs.getFps(this))
        if (fIdx >= 0 && spinnerFps.selectedItemPosition != fIdx) {
            spinnerFps.setSelection(fIdx, false)
        }
        val cIdx = RecorderPrefs.codecOptions.indexOf(RecorderPrefs.getCodec(this))
        if (cIdx >= 0 && spinnerCodec.selectedItemPosition != cIdx) {
            spinnerCodec.setSelection(cIdx, false)
        }
        switchAudio.isChecked = RecorderPrefs.isAudioEnabled(this)
    }

    private fun saveCurrentSelections() {
        RecorderPrefs.setQuality(this, RecorderPrefs.qualityOptions[spinnerQuality.selectedItemPosition])
        RecorderPrefs.setFps(this, RecorderPrefs.fpsOptions[spinnerFps.selectedItemPosition])
        RecorderPrefs.setCodec(this, RecorderPrefs.codecOptions[spinnerCodec.selectedItemPosition])
        RecorderPrefs.setAudioEnabled(this, switchAudio.isChecked)
        requestTileRefresh()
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

        if (switchAudio.isChecked) {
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

    private fun updateUi(recording: Boolean) {
        tvStatus.text = if (recording) {
            ScreenRecordService.activeStatusText
        } else {
            "Ready to Record"
        }
        btnStart.isEnabled = !recording
        btnStop.isEnabled = recording
        spinnerQuality.isEnabled = !recording
        spinnerFps.isEnabled = !recording
        spinnerCodec.isEnabled = !recording
        switchAudio.isEnabled = !recording
    }

    override fun onDestroy() {
        super.onDestroy()
        ScreenRecordService.onStateChanged = null
    }
}
