package app.tsukumo.live

import android.app.Activity
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.webrtc.StubUrlPolicy
import app.tsukumo.live.webrtc.textoPantalla

/** Controles de desarrollo de la sesión en vivo; solo en builds de depuración. */
internal class DevWebrtcSection(
    private val activity: Activity,
    private val onStubChanged: () -> Unit,
) {
    private var devWebrtcCheck: CheckBox? = null
    private var devStubUrlInput: EditText? = null
    private var devWebrtcStatusView: TextView? = null
    private var devCloseLiveButton: Button? = null
    private var devNearMissCheck: CheckBox? = null

    fun addTo(root: LinearLayout, pad: Int) {
        root.addView(TextView(activity).apply {
            text = activity.getString(R.string.dev_webrtc_title)
            textSize = 15f
            setTextColor(Color.BLACK)
            setPadding(0, pad, 0, 0)
        })

        devWebrtcCheck = CheckBox(activity).apply {
            text = activity.getString(R.string.dev_webrtc_toggle)
            isChecked = Settings.webrtcStubEnabled(activity)
            setOnCheckedChangeListener { _, isChecked ->
                Settings.setWebrtcStubEnabled(activity, isChecked)
                onStubChanged()
            }
        }.also { root.addView(it) }

        devStubUrlInput = EditText(activity).apply {
            setText(Settings.webrtcStubUrl(activity))
            hint = Settings.DEFAULT_WEBRTC_STUB_URL
            setSingleLine(true)
        }.also { root.addView(it) }

        root.addView(Button(activity).apply {
            text = activity.getString(R.string.dev_webrtc_save_url)
            setOnClickListener {
                val raw = devStubUrlInput?.text?.toString().orEmpty()
                try {
                    val normalized = StubUrlPolicy.normalize(raw, activity.textoPantalla())
                    Settings.setWebrtcStubUrl(activity, normalized)
                    devStubUrlInput?.setText(normalized)
                    devWebrtcStatusView?.text = activity.getString(R.string.dev_webrtc_url_saved, normalized)
                } catch (e: IllegalArgumentException) {
                    devWebrtcStatusView?.text = e.message ?: activity.getString(R.string.dev_webrtc_url_invalid)
                }
            }
        })

        devWebrtcStatusView = TextView(activity).apply {
            textSize = 13f
            setTextColor(Color.DKGRAY)
            setPadding(0, pad / 4, 0, 0)
        }.also { root.addView(it) }

        devCloseLiveButton = Button(activity).apply {
            text = activity.getString(R.string.dev_webrtc_close)
            visibility = View.GONE
            setOnClickListener { WakeWordService.closeLiveSession(activity) }
        }.also { root.addView(it) }

        devNearMissCheck = CheckBox(activity).apply {
            text = activity.getString(R.string.dev_near_miss_toggle)
            isChecked = Settings.nearMissClipsEnabled(activity)
            setOnCheckedChangeListener { _, isChecked ->
                Settings.setNearMissClipsEnabled(activity, isChecked)
            }
        }.also { root.addView(it) }
    }

    fun refresh() {
        devWebrtcCheck?.isChecked = Settings.webrtcStubEnabled(activity)
        devNearMissCheck?.isChecked = Settings.nearMissClipsEnabled(activity)
        updateStatus(ListeningStatus.lastLiveState, ListeningStatus.lastLiveDetail)
    }

    fun updateStatus(state: String, detail: String?) {
        val statusLabel = devWebrtcStatusView ?: return
        statusLabel.text = if (detail.isNullOrBlank()) {
            activity.getString(R.string.dev_webrtc_status, state)
        } else {
            activity.getString(R.string.dev_webrtc_status_detail, state, detail)
        }
        devCloseLiveButton?.visibility =
            if (ListeningStatus.isLiveSessionActive) View.VISIBLE else View.GONE
    }
}
