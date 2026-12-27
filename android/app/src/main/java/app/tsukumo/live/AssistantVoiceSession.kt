package app.tsukumo.live

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Minimal screen for the system assistant gesture, including from the
 * keyguard. It does not open a voice session and it does not use the network.
 */
class AssistantVoiceSession(
    private val sessionContext: Context,
    closeAction: (() -> Unit)? = null,
) : VoiceInteractionSession(sessionContext) {
    private val onClose: () -> Unit = closeAction ?: { finish() }

    override fun onCreateContentView(): View {
        val pad = (24 * sessionContext.resources.displayMetrics.density).toInt()
        val root = LinearLayout(sessionContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.WHITE)
        }
        root.addView(TextView(sessionContext).apply {
            text = sessionContext.getString(R.string.session_title)
            textSize = 28f
            setTextColor(Color.BLACK)
        })
        root.addView(TextView(sessionContext).apply {
            text = sessionContext.getString(R.string.session_body)
            textSize = 16f
            setTextColor(Color.DKGRAY)
            setPadding(0, pad / 2, 0, pad)
        })
        root.addView(Button(sessionContext).apply {
            text = sessionContext.getString(R.string.session_close)
            setOnClickListener { onClose() }
        })
        root.gravity = Gravity.START
        return root
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        Log.i(WakeWordService.TAG, "assistant session shown flags=$showFlags")
    }
}
