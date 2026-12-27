package app.tsukumo.live

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.core.CorePhase
import app.tsukumo.live.core.EnrollProblem
import app.tsukumo.live.core.EnrollResult
import app.tsukumo.live.core.coreNeedsEnrollment

/** Sin registro utilizable y sin otra ruta, hay que registrar la tablet. */
internal fun Context.needsCoreEnrollment(): Boolean = coreNeedsEnrollment(
    CoreLink.enrollmentState(this),
    debugBuild = BuildConfig.DEBUG,
    stubSettingEnabled = Settings.webrtcStubEnabled(this),
)

/** Registro de la tablet en Core. */
internal class EnrollmentSection(
    private val activity: Activity,
    private val onCoreChanged: () -> Unit,
) {
    private lateinit var coreView: TextView
    private lateinit var enrollUrl: EditText
    private lateinit var enrollPin: EditText
    private lateinit var enrollToken: EditText
    private lateinit var enrollButton: Button
    private lateinit var unenrollButton: Button
    private var unenrollDialog: AlertDialog? = null
    private var unenrollWorking = false
    private var enrollWorking = false

    fun onPause() {
        if (::enrollToken.isInitialized) enrollToken.setText("")
    }

    fun onDestroy() {
        unenrollDialog?.dismiss()
        unenrollDialog = null
    }

    fun addTo(root: LinearLayout, pad: Int) {
        root.addView(TextView(activity).apply {
            text = activity.getString(R.string.enroll_title)
            textSize = 18f
            setTextColor(Color.BLACK)
            setPadding(0, pad, 0, 0)
        })
        coreView = TextView(activity).apply {
            textSize = 14f
            setTextColor(Color.BLACK)
            setPadding(0, pad / 4, 0, pad / 2)
        }
        root.addView(coreView)
        enrollUrl = field(activity.getString(R.string.enroll_url_hint)).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        enrollPin = field(activity.getString(R.string.enroll_pin_hint))
        enrollToken = field(activity.getString(R.string.enroll_token_hint)).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setSaveEnabled(false)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        root.addView(enrollUrl)
        root.addView(enrollPin)
        root.addView(enrollToken)
        enrollButton = Button(activity).apply {
            text = activity.getString(R.string.enroll_button)
            setOnClickListener { submitEnrollment() }
        }
        unenrollButton = Button(activity).apply {
            text = activity.getString(R.string.unenroll_button)
            setOnClickListener { confirmUnenroll() }
        }
        root.addView(enrollButton)
        root.addView(unenrollButton)
    }

    private fun field(hint: String): EditText = EditText(activity).apply {
        this.hint = hint
        setSingleLine(true)
        setTextColor(Color.BLACK)
        setHintTextColor(Color.GRAY)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }

    fun fill() {
        val saved = runCatching { CoreLink.savedEndpoint(activity) }.getOrNull() ?: return
        if (enrollUrl.text.isEmpty()) enrollUrl.setText(saved.baseUrl)
        if (enrollPin.text.isEmpty()) enrollPin.setText(saved.pin)
    }

    private fun submitEnrollment() {
        val url = enrollUrl.text.toString()
        val pin = enrollPin.text.toString()
        val token = enrollToken.text.toString()
        enrollWorking = true
        enrollButton.isEnabled = false
        unenrollButton.isEnabled = false
        coreView.text = activity.getString(R.string.enroll_working)
        Thread {
            val result = CoreLink.enroll(activity.applicationContext, url, pin, token)
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                enrollWorking = false
                enrollButton.isEnabled = true
                enrollToken.setText("")
                when (result) {
                    is EnrollResult.Saved -> {
                        coreView.text = activity.getString(R.string.enroll_saved, result.baseUrl.host)
                    }
                    is EnrollResult.Rejected -> {
                        coreView.text = activity.getString(problemText(result.problem))
                    }
                }
                onCoreChanged()
                refresh()
            }
        }.apply {
            name = "enroll"
            isDaemon = true
            start()
        }
    }

    /**
     * Borrar el registro deja a Tsukumo sin responder hasta registrar de nuevo,
     * así que pide confirmación. «Cancelar», el botón de atrás y tocar fuera
     * dejan el registro intacto.
     */
    private fun confirmUnenroll() {
        val hasEnrollment = runCatching { CoreLink.savedEndpoint(activity) }.getOrNull() != null
        if (!UnenrollConfirmation.mayOpen(
                hasEnrollment = hasEnrollment,
                showing = unenrollDialog?.isShowing == true,
                working = unenrollWorking,
            )
        ) {
            return
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.unenroll_confirm_title)
            .setMessage(R.string.unenroll_confirm_message)
            .setCancelable(true)
            .setNegativeButton(R.string.unenroll_confirm_cancel) { current, _ -> current.cancel() }
            .setPositiveButton(R.string.unenroll_confirm_ok) { _, _ -> submitUnenroll() }
            .setOnCancelListener { unenrollDialog = null }
            .setOnDismissListener { unenrollDialog = null }
            .create()
        unenrollDialog = dialog
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
    }

    private fun submitUnenroll() {
        unenrollWorking = true
        enrollToken.setText("")
        enrollButton.isEnabled = false
        unenrollButton.isEnabled = false
        Thread {
            val cleared = CoreLink.unenroll(activity.applicationContext)
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                unenrollWorking = false
                enrollButton.isEnabled = true
                enrollToken.setText("")
                coreView.text = activity.getString(
                    if (cleared) R.string.unenroll_done else R.string.unenroll_failed,
                )
                onCoreChanged()
                refresh()
            }
        }.apply {
            name = "unenroll"
            isDaemon = true
            start()
        }
    }

    /**
     * «Desenrolar» solo sirve si hay un registro que borrar. Las marcas propias
     * cubren el hueco hasta que el hilo recién lanzado marque [CoreLink.busy].
     */
    fun refresh() {
        if (!::unenrollButton.isInitialized) return
        val saved = runCatching { CoreLink.savedEndpoint(activity) }.getOrNull()
        val idle = !CoreLink.busy && !unenrollWorking && !enrollWorking
        enrollButton.isEnabled = idle
        unenrollButton.isEnabled = saved != null && idle
    }

    private fun problemText(problem: EnrollProblem): Int = when (problem) {
        EnrollProblem.URL -> R.string.enroll_bad_url
        EnrollProblem.PIN -> R.string.enroll_bad_pin
        EnrollProblem.TOKEN -> R.string.enroll_bad_token
        EnrollProblem.PIN_MISMATCH -> R.string.enroll_pin_mismatch
        EnrollProblem.UNREACHABLE -> R.string.enroll_failed
        EnrollProblem.TOKEN_REJECTED -> R.string.enroll_token_rejected
        EnrollProblem.KEY_UNUSABLE -> R.string.enroll_key_unusable
        EnrollProblem.STORAGE -> R.string.enroll_storage_failed
    }

    fun showPhase(phase: CorePhase) {
        coreView.text = if (activity.needsCoreEnrollment()) {
            activity.getString(R.string.core_missing_notice)
        } else {
            when (phase) {
                CorePhase.IDLE -> activity.getString(R.string.enroll_idle)
                CorePhase.CONNECTED -> activity.getString(R.string.enroll_connected)
                CorePhase.RECONNECTING -> activity.getString(R.string.enroll_reconnecting)
                CorePhase.REVOKED -> activity.getString(R.string.enroll_revoked)
                CorePhase.FAILED -> activity.getString(R.string.enroll_failed)
            }
        }
        onCoreChanged()
        refresh()
    }
}
