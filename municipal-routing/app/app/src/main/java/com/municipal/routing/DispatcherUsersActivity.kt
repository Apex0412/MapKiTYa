package com.municipal.routing

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.PersistableBundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.municipal.routing.databinding.ActivityDispatcherUsersBinding
import com.municipal.routing.databinding.ItemDispatcherUserBinding
import com.municipal.routing.worker.DispatcherExecutor
import com.municipal.routing.worker.DispatcherExecutorAccess
import com.municipal.routing.worker.WorkerApi
import com.municipal.routing.worker.WorkerApiException
import java.io.IOException
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.launch

/** Account management for an authenticated dispatcher. */
class DispatcherUsersActivity : AppCompatActivity() {
    private lateinit var binding: ActivityDispatcherUsersBinding
    private lateinit var adapter: DispatcherUsersAdapter
    private var api: WorkerApi? = null
    private var users = emptyList<DispatcherExecutor>()
    private var authorized = false
    private var listLoaded = false
    private var busy = false
    private var feedback = ""
    private var feedbackIsError = false
    private val names = Collator.getInstance(Locale.forLanguageTag("ru"))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDispatcherUsersBinding.inflate(layoutInflater)
        setContentView(binding.root)
        adapter = DispatcherUsersAdapter(::openActions)
        binding.adminList.layoutManager = LinearLayoutManager(this)
        binding.adminList.adapter = adapter
        binding.adminSearch.doAfterTextChanged { renderList() }
        binding.adminAdd.setOnClickListener { openEditor(null) }
        binding.adminRefresh.setOnClickListener { refresh() }
        binding.adminRetry.setOnClickListener { refresh() }
        binding.adminSignOut.setOnClickListener { signOut() }
        refresh()
    }

    private fun refresh() {
        if (busy) return
        if (api == null) {
            api = try {
                WorkerApi(this)
            } catch (_: IllegalArgumentException) {
                showFeedback(R.string.admin_not_configured, error = true)
                return
            }
        }
        feedback = ""
        runAction { service ->
            val session = service.dispatcherSession()
            if (!session.authenticated) {
                closeSession(expired = true)
                return@runAction
            }
            authorized = true
            binding.adminAccount.text = session.name?.takeIf(String::isNotBlank)?.let {
                getString(R.string.admin_dispatcher_identity, it)
            }
            binding.adminAccount.isVisible = !binding.adminAccount.text.isNullOrBlank()
            users = sorted(service.executors())
            listLoaded = true
        }
    }

    private fun signOut() {
        val service = api ?: run {
            closeSession()
            return
        }
        if (busy) return
        lifecycleScope.launch {
            try {
                setBusy(true)
                service.dispatcherLogout()
            } catch (_: IOException) {
                // The API clears the local dispatcher session even if the server is unreachable.
            } finally {
                closeSession()
            }
        }
    }

    private fun closeSession(expired: Boolean = false) {
        if (isFinishing || isDestroyed) return
        authorized = false
        users = emptyList()
        listLoaded = false
        renderList()
        if (expired) Toast.makeText(this, R.string.admin_session_ended, Toast.LENGTH_SHORT).show()
        setResult(Activity.RESULT_OK)
        finish()
    }

    private fun renderList() {
        val search = binding.adminSearch.text?.toString().orEmpty().trim()
        val matches = users.filter { it.name.contains(search, ignoreCase = true) ||
            it.username.orEmpty().contains(search, ignoreCase = true) }
        adapter.submitList(if (authorized) matches else emptyList())
        binding.adminList.isVisible = authorized
        binding.adminControls.isVisible = authorized
        binding.adminLoading.isVisible = busy
        binding.adminRetry.isVisible = !listLoaded && feedbackIsError && feedback.isNotBlank()
        val text = when {
            feedback.isNotBlank() -> feedback
            !listLoaded && busy -> getString(R.string.admin_loading)
            listLoaded && users.isEmpty() -> getString(R.string.admin_empty)
            listLoaded && matches.isEmpty() -> getString(R.string.admin_no_matches)
            else -> ""
        }
        binding.adminFeedback.text = text
        binding.adminFeedback.setTextColor(color(if (feedback.isNotBlank() && feedbackIsError)
            R.color.worker_error else R.color.worker_muted))
        binding.adminFeedback.isVisible = text.isNotBlank()
    }

    private fun showFeedback(message: Int, error: Boolean = false) {
        showFeedback(getString(message), error)
    }

    private fun showFeedback(message: String, error: Boolean = false) {
        feedback = message
        feedbackIsError = error
        renderList()
    }

    private fun setBusy(value: Boolean) {
        busy = value
        binding.adminAdd.isEnabled = !value
        binding.adminRefresh.isEnabled = !value
        binding.adminRetry.isEnabled = !value
        binding.adminSignOut.isEnabled = !value
        renderList()
    }

    private fun runAction(
        dialog: AlertDialog? = null,
        handleError: (WorkerApiException) -> Boolean = { false },
        action: suspend (WorkerApi) -> Unit,
    ) {
        val service = api ?: return
        if (busy) return
        lifecycleScope.launch {
            setBusy(true)
            setDialogBusy(dialog, true)
            try {
                action(service)
            } catch (error: WorkerApiException) {
                if (error.statusCode == 401 || error.statusCode == 403) {
                    dialog?.dismiss()
                    closeSession(expired = true)
                } else if (!handleError(error)) {
                    val message = if (error.statusCode == 0) R.string.admin_unavailable else R.string.admin_request_error
                    showRequestError(dialog, message)
                }
            } catch (_: IOException) {
                showRequestError(dialog, R.string.admin_unavailable)
            } finally {
                if (!isFinishing && !isDestroyed) {
                    setDialogBusy(dialog, false)
                    setBusy(false)
                }
            }
        }
    }

    private fun setDialogBusy(dialog: AlertDialog?, value: Boolean) {
        if (dialog?.isShowing != true) return
        dialog.setCancelable(!value)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !value
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = !value
    }

    private fun showRequestError(dialog: AlertDialog?, message: Int) {
        if (dialog?.isShowing == true) {
            val errorView = dialog.findViewById<TextView>(R.id.admin_dialog_error)
            if (errorView != null) {
                errorView.setText(message)
                errorView.isVisible = true
                return
            }
        }
        showFeedback(message, error = true)
    }

    private fun openActions(executor: DispatcherExecutor) {
        if (!authorized || busy) return
        val reset = if (executor.credentialMode == "password") R.string.admin_password_reset else R.string.admin_password_enable
        MaterialAlertDialogBuilder(this)
            .setTitle(executor.name)
            .setItems(arrayOf(getString(R.string.admin_edit), getString(reset), getString(R.string.admin_archive))) { _, item ->
                when (item) {
                    0 -> openEditor(executor)
                    1 -> showPasswordReset(executor)
                    2 -> confirmArchive(executor)
                }
            }
            .setNegativeButton(R.string.admin_cancel, null)
            .show()
    }

    private fun openEditor(executor: DispatcherExecutor?) {
        if (!authorized || busy) return
        val name = field(R.string.admin_name, executor?.name.orEmpty(), InputType.TYPE_TEXT_FLAG_CAP_WORDS, 100)
        val username = usernameField(executor?.username.orEmpty())
        val password = field(if (executor == null) R.string.admin_password_create else R.string.admin_password_edit,
            "", InputType.TYPE_TEXT_VARIATION_PASSWORD, 128)
        password.layout.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        password.layout.helperText = getString(if (executor == null)
            R.string.admin_password_create_help else R.string.admin_password_edit_help)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (executor == null) R.string.admin_add else R.string.admin_edit_title)
            .setView(dialogContent(name.layout, username.layout, password.layout))
            .setNegativeButton(R.string.admin_cancel, null)
            .setPositiveButton(if (executor == null) R.string.admin_create_action else R.string.admin_save_action, null)
            .create()
        dialog.show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { password.input.text?.clear() }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val displayName = name.value.trim()
            val normalizedLogin = username.value.trim().lowercase(Locale.ROOT)
            val newPassword = password.value.takeIf(String::isNotEmpty)
            name.layout.error = if (displayName.isEmpty()) getString(R.string.admin_name_required) else null
            val needsLogin = executor == null || executor.credentialMode == "password" || newPassword != null
            val loginAccepted = validateUsername(username, normalizedLogin, needsLogin)
            val length = newPassword?.let { it.codePointCount(0, it.length) } ?: 0
            password.layout.error = if (newPassword != null && length !in 8..128)
                getString(R.string.admin_password_invalid) else null
            if (!loginAccepted || name.layout.error != null || password.layout.error != null) return@setOnClickListener

            runAction(dialog, handleError = { duplicateLogin(it, username) }) { service ->
                val login = normalizedLogin.takeIf(String::isNotEmpty)
                val access = if (executor == null) {
                    service.createExecutor(displayName, login, newPassword)
                } else {
                    service.updateExecutor(executor.id, name = displayName, username = login, password = newPassword)
                }
                dialog.dismiss()
                saveAccess(access, created = executor == null)
            }
        }
    }

    private fun showPasswordReset(executor: DispatcherExecutor) {
        val newUsername = if (executor.username.isNullOrBlank()) usernameField("") else null
        val warning = dialogText().apply {
            text = getString(R.string.admin_password_reset_prompt, executor.name)
        }
        val content = if (newUsername == null) arrayOf<View>(warning) else arrayOf(warning, newUsername.layout)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (executor.credentialMode == "password") R.string.admin_password_reset else R.string.admin_password_enable)
            .setView(dialogContent(*content))
            .setNegativeButton(R.string.admin_cancel, null)
            .setPositiveButton(R.string.admin_password_generate, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val login = newUsername?.value?.trim()?.lowercase(Locale.ROOT)
            if (newUsername != null && !validateUsername(newUsername, login.orEmpty(), required = true)) {
                return@setOnClickListener
            }
            runAction(dialog, handleError = { newUsername != null && duplicateLogin(it, newUsername) }) { service ->
                val access = service.resetExecutorPassword(executor.id, login)
                dialog.dismiss()
                saveAccess(access, created = false)
            }
        }
    }

    private fun saveAccess(access: DispatcherExecutorAccess, created: Boolean) {
        users = sorted(users.filterNot { it.id == access.executor.id } + access.executor)
        showFeedback(if (created) R.string.admin_created else R.string.admin_saved)
        access.temporaryPassword?.takeIf(String::isNotEmpty)?.let {
            showOneTimePassword(access.executor.username, it)
        }
    }

    private fun showOneTimePassword(login: String?, password: String) {
        val explanation = dialogText().apply {
            setText(R.string.admin_password_once_help)
        }
        val loginView = dialogText().apply {
            text = login?.let { getString(R.string.admin_credentials_login, it) }
            isVisible = !login.isNullOrBlank()
        }
        val secret = dialogText().apply {
            text = password
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 20f
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.admin_password_once_title)
            .setView(dialogContent(explanation, loginView, secret))
            .setNeutralButton(R.string.admin_copy_password, null)
            .setPositiveButton(R.string.admin_done, null)
            .create()
        dialog.setOnShowListener {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val copy = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            copy.setOnClickListener {
                val clipboard = getSystemService(ClipboardManager::class.java) ?: return@setOnClickListener
                val clip = ClipData.newPlainText(getString(R.string.admin_password_once_title), password)
                clip.description.extras = PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
                clipboard.setPrimaryClip(clip)
                copy.setText(R.string.admin_password_copied)
                copy.isEnabled = false
            }
        }
        dialog.setOnDismissListener { secret.text = "" }
        dialog.show()
    }

    private fun confirmArchive(executor: DispatcherExecutor) {
        val notice = dialogText().apply { text = getString(R.string.admin_archive_prompt, executor.name) }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.admin_archive)
            .setView(dialogContent(notice))
            .setNegativeButton(R.string.admin_cancel, null)
            .setPositiveButton(R.string.admin_archive, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { archive(executor, null, dialog) }
    }

    private fun archive(executor: DispatcherExecutor, replacementId: Long?, dialog: AlertDialog) {
        runAction(dialog, handleError = { error ->
            val unfinished = error.unfinishedCount
            if (error.statusCode == 409 && unfinished != null && replacementId == null) {
                dialog.dismiss()
                showHandoff(executor, unfinished)
                true
            } else {
                false
            }
        }) { service ->
            val result = service.archiveExecutor(executor.id, replacementId)
            users = users.filterNot { it.id == result.archivedId }
            dialog.dismiss()
            val message = if (result.reassignedCount > 0) {
                getString(R.string.admin_archive_handoff_done, result.reassignedCount)
            } else {
                getString(R.string.admin_archive_done)
            }
            showFeedback(message)
        }
    }

    private fun showHandoff(executor: DispatcherExecutor, count: Int) {
        val candidates = users.filterNot { it.id == executor.id }
        val prompt = getString(R.string.admin_handoff_remaining, count)
        if (candidates.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.admin_handoff_title)
                .setMessage(prompt + "\n\n" + getString(R.string.admin_handoff_no_workers))
                .setPositiveButton(R.string.admin_done, null)
                .show()
            return
        }
        val choices = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val replacements = mutableMapOf<Int, Long>()
        for (candidate in candidates) {
            choices.addView(MaterialRadioButton(this).apply {
                id = View.generateViewId()
                minHeight = dp(48)
                setTextColor(color(R.color.worker_text))
                text = handoffLabel(candidate)
                replacements[id] = candidate.id
            })
        }
        val heading = dialogText().apply { text = prompt }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.admin_handoff_title)
            .setView(dialogContent(heading, choices))
            .setNegativeButton(R.string.admin_cancel, null)
            .setPositiveButton(R.string.admin_handoff_action, null)
            .create()
        dialog.setOnShowListener {
            val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            confirm.isEnabled = false
            choices.setOnCheckedChangeListener { _, id -> confirm.isEnabled = id in replacements }
            confirm.setOnClickListener { replacements[choices.checkedRadioButtonId]?.let { archive(executor, it, dialog) } }
        }
        dialog.show()
    }

    private fun handoffLabel(executor: DispatcherExecutor): String =
        executor.username?.let { "${executor.name} · $it" } ?: executor.name

    private fun validateUsername(field: Field, value: String, required: Boolean): Boolean {
        val valid = (!required && value.isEmpty()) || loginPattern.matches(value)
        field.layout.error = if (!valid) getString(R.string.admin_login_invalid) else null
        return valid
    }

    private fun duplicateLogin(error: WorkerApiException, field: Field): Boolean {
        if (error.statusCode != 409) return false
        field.layout.error = getString(R.string.admin_login_exists)
        field.input.requestFocus()
        return true
    }

    private fun usernameField(value: String): Field =
        field(R.string.admin_login, value, InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 64)

    private fun field(label: Int, initial: String, type: Int, limit: Int): Field {
        val input = TextInputEditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or type
            maxLines = 1
            filters = arrayOf(InputFilter.LengthFilter(limit))
            setTextColor(color(R.color.worker_text))
            setText(initial)
            isSaveEnabled = type != InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val field = TextInputLayout(this).apply {
            hint = getString(label)
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            boxBackgroundColor = color(R.color.worker_input)
            boxStrokeColor = color(R.color.worker_mint)
            defaultHintTextColor = ColorStateList.valueOf(color(R.color.worker_muted))
            setBoxCornerRadii(dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat())
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            input.doAfterTextChanged { error = null }
        }
        return Field(field, input)
    }

    private fun dialogContent(vararg items: View): ScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(5), dp(24), dp(6))
        }
        val feedbackView = dialogText().apply {
            id = R.id.admin_dialog_error
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setTextColor(color(R.color.worker_error))
            isVisible = false
        }
        (items.asList() + feedbackView).forEach { view ->
            content.addView(view, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) })
        }
        return ScrollView(this).apply {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            addView(content)
        }
    }

    private fun dialogText(): TextView = TextView(this).apply {
        setTextColor(color(R.color.worker_muted))
        textSize = 14f
    }

    private fun sorted(items: List<DispatcherExecutor>): List<DispatcherExecutor> =
        items.sortedWith { first, second -> names.compare(first.name, second.name) }

    private fun color(id: Int) = ContextCompat.getColor(this, id)

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

    private data class Field(val layout: TextInputLayout, val input: TextInputEditText) {
        val value: String get() = input.text?.toString().orEmpty()
    }

    private companion object {
        val loginPattern = Regex("[a-z0-9][a-z0-9._-]{2,63}")
    }
}

private class DispatcherUsersAdapter(
    private val open: (DispatcherExecutor) -> Unit,
) : ListAdapter<DispatcherExecutor, DispatcherUsersAdapter.Holder>(object : DiffUtil.ItemCallback<DispatcherExecutor>() {
    override fun areItemsTheSame(oldItem: DispatcherExecutor, newItem: DispatcherExecutor) = oldItem.id == newItem.id

    override fun areContentsTheSame(oldItem: DispatcherExecutor, newItem: DispatcherExecutor) = oldItem == newItem
}) {
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemDispatcherUserBinding.inflate(android.view.LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val executor = getItem(position)
        with(holder.binding) {
            val context = root.context
            adminUserName.text = executor.name
            val login = executor.username
            val credentials = when {
                executor.credentialMode == "password" && !login.isNullOrBlank() ->
                    context.getString(R.string.admin_credentials_login, login)
                login.isNullOrBlank() -> context.getString(R.string.admin_credentials_legacy)
                else -> context.getString(R.string.admin_credentials_legacy_login, login)
            }
            adminUserLogin.text = credentials
            root.contentDescription = "${executor.name}. $credentials"
            root.setOnClickListener { open(executor) }
        }
    }

    class Holder(val binding: ItemDispatcherUserBinding) : RecyclerView.ViewHolder(binding.root)
}
