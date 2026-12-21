package io.nekohasekai.sagernet.update

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.format.Formatter
import android.view.View
import android.widget.Button
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.databinding.LayoutUpdateBinding
import io.nekohasekai.sagernet.ktx.launchCustomTab
import io.nekohasekai.sagernet.ui.ThemedActivity
import io.nekohasekai.sagernet.update.UpdateManager.State
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The updater UI (a dialog): check result, download progress, verification and install, driven by [UpdateManager]. */
class UpdateActivity : ThemedActivity() {

    companion object {
        private const val EXTRA_HANDOFF = "handoff"
        private const val EXTRA_INSTALL = "install"
        internal const val EXTRA_READY = "ready"
        private const val STATE_OFFER = "permissionOffer"

        /**
         * [handoff]: the simple interface underneath shows a found release in its own sheet, so this dialog closes
         * instead of offering it. [install]: starts the update of the offered release ([UpdateManager.State.Available])
         * at once (the sheet's «Обновить»), asking for the install permission first when needed.
         */
        fun start(context: Context, handoff: Boolean = false, install: UpdateChecker.Offer? = null) {
            context.startActivity(
                Intent(context, UpdateActivity::class.java)
                    .putExtra(EXTRA_HANDOFF, handoff)
                    .putExtra(EXTRA_INSTALL, install?.key)
                    .putExtra(EXTRA_READY, install?.key?.takeIf { it == UpdateManager.ready.value })
            )
        }
    }

    override val isDialog = true

    private lateinit var binding: LayoutUpdateBinding
    private var awaitingPermission: UpdateChecker.Offer? = null
    private var cacheOnly = false
    private val handoff get() = intent.getBooleanExtra(EXTRA_HANDOFF, false)

    private val unknownSources = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val offer = awaitingPermission ?: return@registerForActivityResult
        if (canInstall()) {
            awaitingPermission = null
            UpdateManager.download(offer, cacheOnly)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        theme.applyStyle(R.style.ThemeOverlay_SagerNet_Dialog_WrapHeight, true)
        binding = LayoutUpdateBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setFinishOnTouchOutside(false)
        val pending = savedInstanceState?.getString(STATE_OFFER)
        val ready = if (savedInstanceState == null) intent.getStringExtra(EXTRA_READY) else null
        if (ready != null || pending != null) {
            cacheOnly = ready != null || savedInstanceState?.getBoolean(EXTRA_READY) == true
        } else if (savedInstanceState == null) {
            val state = UpdateManager.state.value
            val install = intent.getStringExtra(EXTRA_INSTALL)
            if (install != null) {
                // Rendering starts below, after the download (or the permission question) has taken over.
                if (state is State.Available && state.offer.key == install) startUpdate(state.offer)
            } else if (state is State.Idle || state is State.UpToDate || state is State.Available ||
                // Also a quiet check on entry, which then shows its result here like this one.
                state is State.Checking || state is State.Failed && state.offer == null
            ) {
                UpdateManager.check()
            }
        }
        lifecycleScope.launch {
            if (ready != null || pending != null) openStored(ready ?: pending!!, cacheOnly)
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(UpdateManager.state, UpdateManager.ready) { state, _ -> state }.collect { render(it) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val key = intent.getStringExtra(EXTRA_READY) ?: return
        lifecycleScope.launch { openStored(key, true) }
    }

    private suspend fun openStored(key: String, localOnly: Boolean) {
        val offer = withContext(Dispatchers.IO) { UpdateCache.current() }
        if (offer == null || offer.key != key ||
            intent.getStringExtra(EXTRA_INSTALL) == null && UpdateManager.unwanted(offer)) {
            Toast.makeText(this, R.string.update_error_version, Toast.LENGTH_LONG).show()
            return
        }
        if (UpdateManager.state.value is State.Checking) UpdateManager.cancel()
        UpdateManager.offer(offer)
        if ((UpdateManager.state.value as? State.Available)?.offer === offer) startUpdate(offer, localOnly)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_OFFER, awaitingPermission?.key)
        outState.putBoolean(EXTRA_READY, cacheOnly)
    }

    override fun onStart() {
        super.onStart()
        UpdateManager.uiVisible = true
    }

    override fun onStop() {
        UpdateManager.uiVisible = false
        super.onStop()
    }

    private fun canInstall() = Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()

    private fun render(state: State) {
        awaitingPermission?.let {
            if (state is State.Available && state.offer.key == it.key) return renderPermission(it)
            awaitingPermission = null
        }
        binding.progressText.visibility = View.GONE
        when (state) {
            State.Idle -> finish()
            State.Checking -> {
                show(getString(R.string.update_checking), null, progress = true)
                buttons(negative = getString(android.R.string.cancel) to {
                    UpdateManager.cancel()
                    finish()
                })
            }

            State.UpToDate -> {
                val channel = if (DataStore.allowBetaUpdate) R.string.update_channel_beta else R.string.update_channel_stable
                show(
                    getString(R.string.update_up_to_date),
                    getString(R.string.update_current_version, BuildConfig.VERSION_NAME) + "\n" + getString(channel),
                )
                buttons(positive = getString(android.R.string.ok) to {
                    UpdateManager.dismiss()
                    finish()
                })
            }

            is State.Available -> renderOffer(state.offer)

            is State.Downloading -> {
                show(getString(R.string.update_downloading), null, progress = false)
                binding.progress.max = 1000
                binding.progress.progress = if (state.total > 0) (state.done * 1000 / state.total).toInt() else 0
                binding.progressText.apply {
                    visibility = View.VISIBLE
                    text = getString(
                        R.string.update_progress,
                        Formatter.formatShortFileSize(context, state.done),
                        Formatter.formatShortFileSize(context, state.total)
                    )
                }
                buttons(
                    negative = getString(android.R.string.cancel) to { UpdateManager.cancel() },
                    positive = getString(R.string.update_action_hide) to { finish() },
                )
            }

            is State.Verifying -> {
                show(getString(R.string.update_verifying), null, progress = true)
                buttons(positive = getString(R.string.update_action_hide) to { finish() })
            }

            is State.Installing -> {
                show(getString(R.string.update_installing), getString(R.string.update_installing_hint), progress = true)
                buttons(
                    negative = getString(R.string.update_action_close) to {
                        UpdateManager.dismiss()
                        finish()
                    },
                    positive = getString(R.string.update_action_hide) to { finish() },
                )
            }

            is State.Failed -> {
                val offer = state.offer
                show(getString(if (offer == null) R.string.update_check_failed else R.string.update_failed), state.message)
                buttons(
                    neutral = getString(R.string.update_action_browser) to { openReleasePage(offer) },
                    negative = getString(R.string.update_action_close) to {
                        UpdateManager.dismiss()
                        finish()
                    },
                    positive = getString(R.string.update_action_retry) to {
                        if (offer != null && offer.installable) startUpdate(offer) else UpdateManager.check()
                    },
                )
            }
        }
    }

    private fun renderOffer(offer: UpdateChecker.Offer) {
        // The simple interface underneath offers it in its sheet once this dialog is gone (UpdateManager.dialogShown).
        if (handoff) return finish()
        val message = SpannableStringBuilder(buildString {
            appendLine(getString(R.string.update_current_version, BuildConfig.VERSION_NAME))
            val newVersion = if (offer.release.prerelease) R.string.update_new_version_pre else R.string.update_new_version
            appendLine(getString(newVersion, offer.versionName))
            offer.expected?.let { appendLine(getString(R.string.update_size, Formatter.formatShortFileSize(this@UpdateActivity, it.size))) }
            offer.browserReason?.let {
                appendLine()
                appendLine(getString(R.string.update_browser_only, it))
            }
        }.trim())
        if (offer.notes.isNotEmpty()) message.append("\n\n").append(ReleaseNotes.render(offer.notes, binding.message))
        if (offer.installable) message.append("\n\n").append(getString(R.string.update_restart_note))
        show(getString(R.string.update_dialog_title), message)
        val later = getString(R.string.update_action_later) to {
            UpdateManager.dismiss()
            finish()
        }
        if (offer.installable) {
            val ready = UpdateManager.ready.value == offer.key
            buttons(
                neutral = getString(R.string.update_action_browser) to { openReleasePage(offer) },
                negative = later,
                positive = getString(if (ready) R.string.update_action_install else R.string.update_action_update) to {
                    startUpdate(offer, ready)
                },
            )
        } else {
            buttons(
                negative = later,
                positive = getString(R.string.update_action_browser) to {
                    openReleasePage(offer)
                    UpdateManager.dismiss()
                    finish()
                },
            )
        }
    }

    private fun renderPermission(offer: UpdateChecker.Offer) {
        show(getString(R.string.update_permission_title), getString(R.string.update_permission_message))
        buttons(
            negative = getString(android.R.string.cancel) to {
                awaitingPermission = null
                renderOffer(offer)
            },
            positive = getString(R.string.open_settings) to { requestPermission() },
        )
    }

    private fun startUpdate(offer: UpdateChecker.Offer, localOnly: Boolean = UpdateManager.ready.value == offer.key) {
        cacheOnly = localOnly
        if (canInstall()) {
            awaitingPermission = null
            UpdateManager.download(offer, cacheOnly)
        } else {
            awaitingPermission = offer
            renderPermission(offer)
        }
    }

    private fun requestPermission() {
        try {
            unknownSources.launch(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri())
            )
        } catch (e: Exception) {
            Toast.makeText(this, R.string.update_permission_message, Toast.LENGTH_LONG).show()
        }
    }

    private fun openReleasePage(offer: UpdateChecker.Offer?) {
        launchCustomTab(offer?.release?.htmlUrl ?: UpdateChecker.RELEASES_PAGE)
    }

    /** [progress]: null hides the bar, true is indeterminate. */
    private fun show(title: String, message: CharSequence?, progress: Boolean? = null) {
        progressBar(progress)
        binding.title.text = title
        binding.message.text = message ?: ""
        binding.messageScroll.visibility = if (message.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    // The indicator switches mode only while hidden.
    private fun progressBar(indeterminate: Boolean?) {
        val bar = binding.progress
        if (indeterminate == null) {
            bar.visibility = View.GONE
            return
        }
        if (bar.isIndeterminate != indeterminate) {
            bar.visibility = View.GONE
            bar.isIndeterminate = indeterminate
        }
        bar.visibility = View.VISIBLE
    }

    private fun buttons(
        neutral: Pair<String, () -> Unit>? = null,
        negative: Pair<String, () -> Unit>? = null,
        positive: Pair<String, () -> Unit>? = null,
    ) {
        fun Button.bind(action: Pair<String, () -> Unit>?) {
            visibility = if (action == null) View.GONE else View.VISIBLE
            text = action?.first
            setOnClickListener { action?.second?.invoke() }
        }
        binding.neutral.bind(neutral)
        binding.negative.bind(negative)
        binding.positive.bind(positive)
    }
}
