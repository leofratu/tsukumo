package app.tsukumo.live

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.core.CorePhase
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.webrtc.LiveSessionStateMachine
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var coreAlertView: TextView
    private lateinit var countView: TextView
    private lateinit var thresholdView: TextView
    private lateinit var thresholdSeek: SeekBar
    private lateinit var startButton: Button
    private lateinit var resumeView: TextView
    private lateinit var cancelResumeButton: Button
    private lateinit var assistant: AssistantSection
    private lateinit var enrollment: EnrollmentSection
    private var coreHeld = false
    private var savedVolumeControlStream: Int? = null
    private val coreListener: (CorePhase) -> Unit = { phase ->
        runOnUiThread {
            if (!isDestroyed) enrollment.showPhase(phase)
        }
    }
    private var devWebrtc: DevWebrtcSection? = null
    private var recording: RecordingSection? = null

    private val detectionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                WakeWordService.ACTION_DETECTED -> {
                    val count = intent.getIntExtra(
                        WakeWordService.EXTRA_COUNT,
                        Settings.count(this@MainActivity),
                    )
                    val score = intent.getFloatExtra(WakeWordService.EXTRA_SCORE, 0f)
                    countView.text = getString(R.string.count_label, count)
                    statusView.text = getString(R.string.last_detection, twoDecimals(score))
                }
                WakeWordService.ACTION_STATE -> refresh()
                WakeWordService.ACTION_LIVE_STATE -> {
                    // Solo avisa que algo cambió y puede llegar atrasada. El FAILED se
                    // muestra tal cual: el servicio también lo manda sin cambiar el estado.
                    val failed = LiveSessionStateMachine.State.FAILED.name
                    if (intent.getStringExtra(WakeWordService.EXTRA_LIVE_STATE) == failed) {
                        devWebrtc?.updateStatus(
                            failed,
                            intent.getStringExtra(WakeWordService.EXTRA_LIVE_DETAIL),
                        )
                    } else {
                        devWebrtc?.updateStatus(
                            ListeningStatus.lastLiveState,
                            ListeningStatus.lastLiveDetail,
                        )
                    }
                    applyCallVolumeControlStream()
                    updateCoreAlert()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(WakeWordService.ACTION_DETECTED).apply {
            addAction(WakeWordService.ACTION_STATE)
            addAction(WakeWordService.ACTION_LIVE_STATE)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(detectionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(detectionReceiver, filter)
        }
        CoreLink.addListener(coreListener)
        if (!coreHeld) {
            runCatching { CoreLink.acquire(this) }
            coreHeld = true
        }
        enrollment.fill()
        refresh()
        enrollment.showPhase(CoreLink.phase)
        applyCallVolumeControlStream()
    }

    private fun applyCallVolumeControlStream() {
        if (ListeningStatus.isLiveSessionActive) {
            if (savedVolumeControlStream == null) {
                savedVolumeControlStream = volumeControlStream.takeIf { it >= 0 }
                    ?: AudioManager.USE_DEFAULT_STREAM_TYPE
            }
            volumeControlStream = AudioManager.STREAM_VOICE_CALL
        } else {
            val previous = savedVolumeControlStream ?: return
            volumeControlStream = previous
            savedVolumeControlStream = null
        }
    }

    override fun onPause() {
        if (::enrollment.isInitialized) enrollment.onPause()
        CoreLink.removeListener(coreListener)
        if (coreHeld) {
            runCatching { CoreLink.release() }
            coreHeld = false
        }
        runCatching { unregisterReceiver(detectionReceiver) }
        super.onPause()
    }

    override fun onDestroy() {
        if (::enrollment.isInitialized) enrollment.onDestroy()
        recording?.onDestroy()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MIC) refresh()
    }

    private fun buildUi(): ScrollView {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.WHITE)
        }

        root.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 26f
            setTextColor(Color.BLACK)
        })
        root.addView(TextView(this).apply {
            text = getString(R.string.subtitle)
            textSize = 15f
            setTextColor(Color.DKGRAY)
        })

        statusView = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.BLACK)
            setPadding(0, pad, 0, 0)
        }
        root.addView(statusView)

        coreAlertView = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.parseColor("#B00020"))
            setPadding(0, pad / 2, 0, 0)
            visibility = View.GONE
        }
        root.addView(coreAlertView)

        countView = TextView(this).apply {
            textSize = 44f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#1A73E8"))
        }
        root.addView(countView)

        startButton = Button(this).apply {
            text = getString(R.string.start)
            setOnClickListener { toggleListening() }
        }
        root.addView(startButton)

        resumeView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.BLACK)
            setPadding(0, pad / 2, 0, 0)
            visibility = View.GONE
        }
        root.addView(resumeView)

        cancelResumeButton = Button(this).apply {
            text = getString(R.string.cancel_resume)
            visibility = View.GONE
            setOnClickListener {
                // Clearing the request is not enough while the service waits
                // in the foreground: stop it so "No reanudar" really stops.
                Settings.setListeningRequested(this@MainActivity, false)
                WakeWordService.stop(this@MainActivity)
                refresh()
            }
        }
        root.addView(cancelResumeButton)

        val resetButton = Button(this).apply {
            text = getString(R.string.reset_counter)
            setOnClickListener {
                Settings.resetCount(this@MainActivity)
                refresh()
            }
        }
        root.addView(resetButton)

        thresholdView = TextView(this).apply {
            textSize = 16f
            setPadding(0, pad, 0, 0)
        }
        root.addView(thresholdView)

        thresholdSeek = SeekBar(this).apply {
            max = (999 - 500)
            progress = thresholdProgress(Settings.threshold(this@MainActivity))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val value = (progress + 500) / 1000f
                    Settings.setThreshold(this@MainActivity, value)
                    thresholdView.text = getString(R.string.threshold_label, twoDecimals(value))
                }
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        }
        root.addView(thresholdSeek)

        assistant = AssistantSection(this).also { it.addTo(root, pad) }

        enrollment = EnrollmentSection(this, ::updateCoreAlert).also { it.addTo(root, pad) }
        if (BuildConfig.DEBUG) {
            devWebrtc = DevWebrtcSection(this, ::updateCoreAlert).also { it.addTo(root, pad) }
            recording = RecordingSection(this).also { it.addTo(root, pad) }
        }

        root.addView(TextView(this).apply {
            text = getString(R.string.howto)
            textSize = 13f
            setTextColor(Color.DKGRAY)
            setPadding(0, pad, 0, 0)
        })

        return ScrollView(this).apply { addView(root) }
    }

    private fun toggleListening() {
        if (ListeningStatus.isRunning) {
            WakeWordService.stop(this)
            statusView.text = getString(R.string.stopped)
            startButton.text = getString(R.string.start)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        requestNotificationPermissionIfNeeded()
        WakeWordService.start(this)
        statusView.text = getString(R.string.starting)
        startButton.text = getString(R.string.stop)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    /**
     * Aviso en la pantalla principal y motivo del silencio: sin registro
     * utilizable y sin otra ruta, hay que registrar la tablet.
     */
    private fun updateCoreAlert() {
        if (!::coreAlertView.isInitialized) return
        val needs = needsCoreEnrollment()
        coreAlertView.text = getString(R.string.core_missing_notice)
        coreAlertView.visibility = if (needs) View.VISIBLE else View.GONE
    }

    private fun showThreshold(value: Float) {
        thresholdView.text = getString(R.string.threshold_label, twoDecimals(value))
        thresholdSeek.progress = thresholdProgress(value)
    }

    private fun thresholdProgress(value: Float): Int =
        ((value * 1000).toInt() - 500).coerceIn(0, 999 - 500)

    private fun refresh() {
        countView.text = getString(R.string.count_label, Settings.count(this))
        showThreshold(Settings.threshold(this))
        statusView.text = when {
            ListeningStatus.isRunning -> getString(R.string.listening)
            ListeningStatus.restartPending -> getString(R.string.resuming)
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                getString(R.string.need_mic)
            else -> getString(R.string.stopped)
        }
        startButton.text = if (ListeningStatus.isRunning) {
            getString(R.string.stop)
        } else {
            getString(R.string.start)
        }
        val resumeLater = Settings.listeningRequested(this) && !ListeningStatus.isRunning
        resumeView.text = getString(R.string.resume_pending)
        resumeView.visibility = if (resumeLater) View.VISIBLE else View.GONE
        cancelResumeButton.visibility = if (resumeLater) View.VISIBLE else View.GONE
        assistant.refresh()
        devWebrtc?.refresh()
        recording?.refresh()
        updateCoreAlert()
        enrollment.refresh()
    }

    private fun twoDecimals(value: Float): String = String.format(Locale.US, "%.2f", value)

    companion object {
        private const val REQUEST_MIC = 100
        private const val REQUEST_NOTIFICATIONS = 101
    }
}
