package app.tsukumo.live

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.anillo.PcmRingBuffer
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Interruptor y borrado de las grabaciones; solo donde se graba (depuración). */
internal class RecordingSection(private val activity: Activity) {
    private var toggle: CheckBox? = null
    private var info: TextView? = null
    private var dialog: AlertDialog? = null

    fun addTo(root: LinearLayout, pad: Int) {
        toggle = CheckBox(activity).apply {
            text = activity.getString(R.string.recording_toggle)
            isChecked = Settings.recordingEnabled(activity)
            setOnCheckedChangeListener { _, isChecked ->
                Settings.setRecordingEnabled(activity, isChecked)
            }
        }.also { root.addView(it) }

        info = TextView(activity).apply {
            text = recordingInfo()
            textSize = 13f
            setTextColor(Color.DKGRAY)
            setPadding(0, pad / 4, 0, 0)
        }.also { root.addView(it) }

        root.addView(Button(activity).apply {
            text = activity.getString(R.string.recording_delete)
            setOnClickListener { confirmDelete() }
        })
    }

    fun refresh() {
        toggle?.isChecked = Settings.recordingEnabled(activity)
    }

    fun onDestroy() {
        dialog?.dismiss()
        dialog = null
    }

    /** El texto toma sus duraciones y límites del código que graba. */
    private fun recordingInfo(): String {
        val bytesPerSecond = PcmRingBuffer.SAMPLE_RATE * PcmRingBuffer.BYTES_PER_SAMPLE
        return String.format(
            Locale.US,
            activity.getString(R.string.recording_info),
            DetectionClip.PRE_SECONDS + DetectionClip.POST_SECONDS,
            DetectionClip.MAX_FILES,
            NearMissClip.plan.totalBytes / bytesPerSecond,
            NearMissClip.MAX_FILES,
            NearMissClip.MAX_BYTES / BYTES_PER_MB,
            TimeUnit.MILLISECONDS.toDays(NearMissClip.MAX_AGE_MS),
            PcmRingBuffer.RING_SECONDS,
            DebugRecordings.MAX_DUMPS,
            AmbientCapture.MAX_BYTES / BYTES_PER_MB,
        )
    }

    private fun confirmDelete() {
        if (dialog?.isShowing == true) return
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.recording_delete_title)
            .setMessage(R.string.recording_delete_message)
            .setNegativeButton(R.string.recording_delete_cancel) { current, _ -> current.cancel() }
            .setPositiveButton(R.string.recording_delete_ok) { _, _ -> delete() }
            .create()
            .also { it.show() }
    }

    private fun delete() {
        val count = DebugRecordings.deleteClips(activity.filesDir)
        info?.text = recordingInfo() + "\n" +
            activity.getString(R.string.recording_deleted) + " " + count
    }

    private companion object {
        const val BYTES_PER_MB = 1024L * 1024
    }
}
