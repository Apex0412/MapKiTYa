package com.municipal.routing.worker

import android.content.Context
import android.graphics.Typeface
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.municipal.routing.R
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal class WorkerProfileEditor(
    private val activity: AppCompatActivity,
    private val api: WorkerApi,
    private val onSaved: (WorkerProfile) -> Unit,
    private val onSessionExpired: () -> Unit,
) {
    private var dialog: AlertDialog? = null

    fun show() {
        if (dialog?.isShowing == true) return
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(24), dp(8), dp(24), dp(4))
        }
        val status = TextView(activity).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            textSize = 14f
            setTextColor(ContextCompat.getColor(activity, R.color.worker_text))
            setText(R.string.worker_profile_loading)
        }
        form.addView(status)
        val body = ScrollView(activity).apply { addView(form) }
        val editor = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.worker_profile)
            .setView(body)
            .setNegativeButton(R.string.worker_close, null)
            .setPositiveButton(R.string.worker_profile_save, null)
            .create()
        dialog = editor
        var request: Job? = null
        var fields: ProfileFields? = null
        editor.setOnDismissListener {
            request?.cancel()
            fields?.current?.edit?.text?.clear()
            fields?.password?.edit?.text?.clear()
            if (dialog === editor) dialog = null
        }
        editor.setOnShowListener {
            val save = editor.getButton(AlertDialog.BUTTON_POSITIVE)
            save.isEnabled = false
            request = activity.lifecycleScope.launch {
                try {
                    val profile = api.profile()
                    if (!editor.isShowing) return@launch
                    val inputs = addFields(form, profile)
                    fields = inputs
                    status.isVisible = false
                    save.isEnabled = true
                    save.setOnClickListener onSave@{
                        val changes = validate(profile, inputs) ?: return@onSave
                        if (changes.name == null && changes.username == null && changes.password == null) {
                            editor.dismiss()
                            return@onSave
                        }
                        status.isVisible = false
                        save.isEnabled = false
                        inputs.setEnabled(false)
                        request = activity.lifecycleScope.launch {
                            try {
                                val updated = api.updateProfile(
                                    name = changes.name,
                                    username = changes.username,
                                    password = changes.password,
                                    currentPassword = changes.current.takeUnless { inputs.legacy },
                                    currentCode = changes.current.takeIf { inputs.legacy },
                                )
                                if (editor.isShowing) {
                                    onSaved(updated)
                                    editor.dismiss()
                                }
                            } catch (failure: IOException) {
                                if (editor.isShowing) {
                                    val expired = failure is WorkerApiException && failure.statusCode == 401 && sessionExpired()
                                    if (expired) {
                                        editor.dismiss()
                                        onSessionExpired()
                                    } else {
                                        showError(status, inputs, failure)
                                    }
                                }
                            } finally {
                                inputs.setEnabled(true)
                                save.isEnabled = true
                            }
                        }
                    }
                } catch (failure: IOException) {
                    if (!editor.isShowing) return@launch
                    if (failure is WorkerApiException && failure.statusCode == 401) {
                        editor.dismiss()
                        onSessionExpired()
                    } else {
                        showError(status, null, failure)
                    }
                }
            }
        }
        editor.show()
    }

    fun dismiss() {
        dialog?.dismiss()
    }

    private suspend fun sessionExpired(): Boolean = try {
        !api.session().authenticated
    } catch (_: IOException) {
        false
    }

    private fun addFields(form: LinearLayout, profile: WorkerProfile): ProfileFields {
        val legacy = profile.credentialMode == "code"
        val name = field(form, R.string.worker_profile_name, 200).apply { edit.setText(profile.name) }
        val username = field(form, R.string.worker_username, 64).apply { edit.setText(profile.username.orEmpty()) }
        val helper = TextView(activity).apply {
            textSize = 13f
            setTextColor(ContextCompat.getColor(activity, R.color.worker_muted))
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setText(if (legacy) R.string.worker_profile_legacy_hint else R.string.worker_profile_current_hint)
            setPaddingRelative(0, dp(10), 0, 0)
        }
        form.addView(helper)
        val current = field(form, if (legacy) R.string.worker_profile_current_code else R.string.worker_profile_current_password, 256, true)
        val password = field(form, R.string.worker_profile_new_password, 256, true)
        return ProfileFields(name, username, current, password, legacy)
    }

    private fun field(form: LinearLayout, hint: Int, maxLength: Int, secret: Boolean = false): Field {
        val frame = TextInputLayout(activity).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            this.hint = activity.getString(hint)
            if (secret) endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        }
        val edit = TextInputEditText(frame.context).apply {
            inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
            filters = arrayOf(InputFilter.LengthFilter(maxLength))
            setSingleLine(true)
            isSaveEnabled = !secret
            if (secret) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        frame.addView(edit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        form.addView(frame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        return Field(frame, edit)
    }

    private fun validate(profile: WorkerProfile, fields: ProfileFields): Changes? {
        listOf(fields.name, fields.username, fields.current, fields.password).forEach { it.frame.error = null }
        val name = fields.name.value.trim()
        val username = fields.username.value.trim()
        val password = fields.password.value
        val changedName = name.takeIf { it != profile.name }
        val changedUsername = username.takeIf { it != profile.username.orEmpty() }
        val changedPassword = password.takeIf(String::isNotEmpty)
        if (name.isBlank() || name.codePointLength() > 100) return invalid(fields.name, R.string.worker_profile_name_error)
        if (changedUsername != null && !USERNAME.matches(changedUsername)) return invalid(fields.username, R.string.worker_profile_username_hint)
        if (changedPassword != null && (changedPassword.isBlank() || changedPassword.codePointLength() !in 8..128)) {
            return invalid(fields.password, R.string.worker_profile_password_error)
        }
        if (fields.legacy && changedUsername != null && changedPassword == null) return invalid(fields.password, R.string.worker_profile_password_required)
        if (fields.legacy && changedPassword != null && changedUsername == null) return invalid(fields.username, R.string.worker_enter_username)
        val needsCredential = changedUsername != null || changedPassword != null
        val current = fields.current.value.takeIf { needsCredential }
        if (needsCredential && current.isNullOrBlank()) return invalid(fields.current, R.string.worker_profile_current_required)
        return Changes(changedName, changedUsername, changedPassword, current)
    }

    private fun invalid(field: Field, string: Int): Changes? {
        field.frame.error = activity.getString(string)
        field.edit.requestFocus()
        return null
    }

    private fun showError(status: TextView, fields: ProfileFields?, failure: IOException) {
        val statusCode = (failure as? WorkerApiException)?.statusCode
        if (statusCode == 401 && fields != null) {
            fields.current.frame.error = activity.getString(R.string.worker_profile_current_error)
            fields.current.edit.requestFocus()
            return
        }
        if (statusCode == 409 && fields != null) {
            fields.username.frame.error = activity.getString(R.string.worker_profile_username_taken)
            fields.username.edit.requestFocus()
            return
        }
        status.setTextColor(ContextCompat.getColor(activity, R.color.worker_error))
        status.setText(when (statusCode) {
            0 -> R.string.worker_unreachable
            429 -> R.string.worker_login_limited
            else -> if (fields == null) R.string.worker_profile_load_error else R.string.worker_profile_error
        })
        status.isVisible = true
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).roundToInt()

    private fun String.codePointLength(): Int = codePointCount(0, length)

    private data class Field(val frame: TextInputLayout, val edit: TextInputEditText) {
        val value: String get() = edit.text?.toString().orEmpty()
    }

    private data class ProfileFields(val name: Field, val username: Field, val current: Field, val password: Field, val legacy: Boolean) {
        fun setEnabled(enabled: Boolean) {
            listOf(name, username, current, password).forEach { it.frame.isEnabled = enabled }
        }
    }

    private data class Changes(val name: String?, val username: String?, val password: String?, val current: String?)

    private companion object {
        val USERNAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{2,63}")
    }
}
