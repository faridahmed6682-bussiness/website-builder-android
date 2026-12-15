package com.farid.websitebuilder.ui

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.farid.websitebuilder.R
import com.farid.websitebuilder.chat.ChatWorkspaceStore
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.scanProjectTree
import com.farid.websitebuilder.connectors.ConnectorConfig
import com.farid.websitebuilder.connectors.ConnectorStatus
import com.farid.websitebuilder.connectors.ConnectorStore
import com.farid.websitebuilder.connectors.Connectors
import com.farid.websitebuilder.connectors.GitHubClient
import com.farid.websitebuilder.connectors.GitHubOAuth
import com.farid.websitebuilder.connectors.GitHubRepo
import com.farid.websitebuilder.connectors.gitHubConnectedToast
import com.farid.websitebuilder.connectors.gitHubDeviceInstallButtonVisible
import com.farid.websitebuilder.connectors.isExecutableConfigPath
import com.farid.websitebuilder.connectors.isValidGitRefName
import com.farid.websitebuilder.connectors.oneLineGitHubText
import com.farid.websitebuilder.connectors.redactSecrets
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Host contract implemented by MainActivity so the GitHub sync sheet can
 * read the active project session and jump cleanly between GitHub / Integrations / Files.
 */
interface GitHubSyncHost {
    fun currentGitHubSyncSession(): Pair<String, String>?
    fun openIntegrationsFromGitHubSync()
    fun openFilesFromGitHubSync()
    fun onGitHubSynced() {}
}

/**
 * Entry point for the Google AI Studio-style GitHub sync sheet.
 */
object GitHubSyncUi {
    private const val TAG = "GitHubSyncDialog"

    fun show(
        activity: FragmentActivity,
        sessionId: String,
        projectName: String,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val fm = activity.supportFragmentManager
        if (fm.isStateSaved) return
        (fm.findFragmentByTag(TAG) as? DialogFragment)?.dismissAllowingStateLoss()
        GitHubSyncDialogFragment.newInstance(sessionId, projectName)
            .show(fm, TAG)
    }

    fun showFromHost(activity: FragmentActivity) {
        val session = (activity as? GitHubSyncHost)?.currentGitHubSyncSession()
        if (session == null || session.first.isBlank()) {
            show(activity, "", "Project")
        } else {
            show(activity, session.first, session.second)
        }
    }
}

internal enum class GitHubFileChangeKind { ADDED, MODIFIED, DELETED }

internal data class GitHubFileChange(
    val path: String,
    val kind: GitHubFileChangeKind,
    val sizeBytes: Long,
)

internal data class GitHubSyncDiff(
    val changes: List<GitHubFileChange>,
    val currentBlobShas: Map<String, String>,
    val truncated: Boolean = false,
)

internal fun computeGitHubSyncDiff(
    currentEntries: Map<String, Pair<String, Long>>,
    baselineHashes: Map<String, String>,
    remoteTreeTruncated: Boolean = false,
): GitHubSyncDiff {
    val changes = ArrayList<GitHubFileChange>()
    val currentShas = LinkedHashMap<String, String>(currentEntries.size)
    for ((path, pair) in currentEntries) {
        val (sha, size) = pair
        currentShas[path] = sha
        val prevSha = baselineHashes[path]
        when {
            prevSha == null -> changes += GitHubFileChange(path, GitHubFileChangeKind.ADDED, size)
            prevSha != sha -> changes += GitHubFileChange(path, GitHubFileChangeKind.MODIFIED, size)
        }
    }
    for (path in baselineHashes.keys) {
        if (path !in currentEntries) {
            changes += GitHubFileChange(path, GitHubFileChangeKind.DELETED, 0L)
        }
    }
    changes.sortBy { it.path }
    return GitHubSyncDiff(
        changes = changes,
        currentBlobShas = currentShas,
        truncated = remoteTreeTruncated,
    )
}

internal fun gitHubSyncTargetKey(
    owner: String,
    repo: String,
    branch: String,
    sourceSubdir: String?,
): String = "$owner/$repo@$branch|${sourceSubdir.orEmpty()}"

internal fun sanitizeGitHubRepoSlug(projectName: String): String =
    projectName.lowercase(Locale.US)
        .replace(Regex("[^a-z0-9._-]+"), "-")
        .trim('-', '.', '_')
        .take(60)
        .ifBlank { "my-website" }

class GitHubSyncDialogFragment : DialogFragment() {

    private var sessionId: String = ""
    private var projectName: String = "Project"

    private lateinit var store: ConnectorStore
    private lateinit var config: ConnectorConfig
    private lateinit var settingsStore: DeploySettingsStore

    private var projectRoot: File? = null
    private var currentStatus: ConnectorStatus = ConnectorStatus(Connectors.GITHUB.id, false)
    private var linkedTarget: GitHubDeployTarget? = null
    private var syncMeta: GitHubSyncMetadata? = null

    private var commitMessage: String = GitHubSyncMetadata.DEFAULT_SYNC_COMMIT_MESSAGE
    private var enablePages: Boolean = false
    private var sourceSubdir: String? = null
    private var includeWorkflows: Boolean = false

    private var diffLoading: Boolean = false
    private var diffError: String? = null
    private var currentDiff: GitHubSyncDiff? = null
    private var diffGeneration: Int = 0
    private var diffJob: Job? = null

    private var commitExpanded: Boolean = false
    private var changedFilesExpanded: Boolean = false
    private var optionsExpanded: Boolean = false

    private var pushing: Boolean = false
    private var verifyingApp: Boolean = false
    private var pendingInstallVerification: Boolean = false
    private var lastKnownDefaultBranch: String? = null

    // Dynamic UI containers rebuilt on state transitions
    private lateinit var bodyContainer: LinearLayout
    private lateinit var githubTabDot: View
    private lateinit var primaryButton: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionId = arguments?.getString(ARG_SESSION_ID).orEmpty()
        projectName = arguments?.getString(ARG_PROJECT_NAME).orEmpty().ifBlank { "Project" }
        setStyle(STYLE_NO_TITLE, R.style.Theme_WebsiteBuilder)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        return dialog
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.let { win ->
            val maxW = dp(600)
            val width = resources.displayMetrics.widthPixels.coerceAtMost(maxW)
            win.setLayout(width, ViewGroup.LayoutParams.MATCH_PARENT)
            win.setBackgroundDrawableResource(android.R.color.transparent)
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        store = ConnectorStore(ctx)
        config = ConnectorConfig(ctx)
        settingsStore = DeploySettingsStore(ctx)
        loadPersistedState()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(color(R.color.surface))
            }
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime(),
            )
            v.setPadding(0, sys.top, 0, sys.bottom)
            insets
        }

        // Top pill strip (< | • GitHub | Integrations | Files | ✕)
        root.addView(buildTopNavBar(ctx))

        // Scrollable content body
        bodyContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(20))
        }
        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
            addView(bodyContainer)
        }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        // Sticky footer CTA
        root.addView(buildFooter(ctx))

        renderBody()
        triggerDiffRefresh()
        return root
    }

    override fun onResume() {
        super.onResume()
        val prevStatus = currentStatus
        currentStatus = store.status(Connectors.GITHUB.id)
        if (currentStatus != prevStatus) {
            renderBody()
        }
        if (currentStatus.connected && !currentStatus.verified &&
            (pendingInstallVerification || !verifyingApp)
        ) {
            pendingInstallVerification = false
            runSilentAppVerify()
        }
    }

    private fun loadPersistedState() {
        val ctx = requireContext()
        currentStatus = store.status(Connectors.GITHUB.id)
        if (sessionId.isNotBlank()) {
            projectRoot = runCatching {
                ChatWorkspaceStore(ctx).ensureWorkspace(sessionId).projectDir
            }.getOrNull()
            linkedTarget = runCatching { settingsStore.gitHubTarget(sessionId) }.getOrNull()
            syncMeta = runCatching { settingsStore.gitHubSyncState(sessionId) }.getOrNull()
            syncMeta?.let { meta ->
                commitMessage = meta.commitMessage
                enablePages = meta.enablePages
                sourceSubdir = meta.sourceSubdir
            }
        }
    }

    // --------------------------------------------------------- Top Strip & Footer

    private fun buildTopNavBar(ctx: Context): View {
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        val backBtn = ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_chevron_right)
            rotation = 180f
            imageTintList = ColorStateList.valueOf(color(R.color.text_primary))
            contentDescription = getString(R.string.back)
            background = pillDrawable(color(R.color.surface), color(R.color.transparent), 24)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setOnClickListener { dismissAllowingStateLoss() }
        }
        bar.addView(backBtn, LinearLayout.LayoutParams(dp(48), dp(48)))

        val stripScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
        }
        val stripRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }

        // Active "• GitHub" pill
        val githubPill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            minimumHeight = dp(40)
            background = pillDrawable(
                color(R.color.surface_container_low),
                color(R.color.outline_variant),
                20,
            )
        }
        githubTabDot = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColorForStatus())
            }
        }
        githubPill.addView(
            githubTabDot,
            LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) },
        )
        githubPill.addView(TextView(ctx).apply {
            text = "GitHub"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
        })
        stripRow.addView(githubPill)

        stripRow.addView(navPill(ctx, "Integrations") {
            dismissAllowingStateLoss()
            (activity as? GitHubSyncHost)?.openIntegrationsFromGitHubSync()
        })
        stripRow.addView(navPill(ctx, "Files") {
            dismissAllowingStateLoss()
            (activity as? GitHubSyncHost)?.openFilesFromGitHubSync()
        })

        stripScroll.addView(stripRow)
        bar.addView(
            stripScroll,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        val closeBtn = ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(color(R.color.text_primary))
            contentDescription = getString(R.string.close)
            background = pillDrawable(color(R.color.surface), color(R.color.transparent), 24)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setOnClickListener { dismissAllowingStateLoss() }
        }
        bar.addView(closeBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        return bar
    }

    private fun navPill(ctx: Context, label: String, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 14f
            setTextColor(color(R.color.text_primary))
            gravity = Gravity.CENTER
            minHeight = dp(40)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = pillDrawable(
                color(R.color.surface),
                color(R.color.outline_variant),
                20,
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) }
            setOnClickListener { onClick() }
        }

    private fun buildFooter(ctx: Context): View {
        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.surface))
        }
        footer.addView(View(ctx).apply {
            setBackgroundColor(color(R.color.divider))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1),
            )
        })
        val btnWrap = FrameLayout(ctx).apply {
            setPadding(dp(20), dp(12), dp(20), dp(16))
        }
        primaryButton = MaterialButton(ctx).apply {
            isAllCaps = false
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            cornerRadius = dp(26)
            minHeight = dp(52)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = dp(8)
        }
        btnWrap.addView(
            primaryButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        footer.addView(btnWrap)
        return footer
    }

    // --------------------------------------------------------- Body Rendering

    private fun renderBody() {
        val ctx = context ?: return
        currentStatus = store.status(Connectors.GITHUB.id)
        if (::githubTabDot.isInitialized) {
            (githubTabDot.background as? GradientDrawable)?.setColor(dotColorForStatus())
        }

        bodyContainer.removeAllViews()

        // Heading: GitHub sync
        bodyContainer.addView(TextView(ctx).apply {
            text = "GitHub sync"
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
            setPadding(0, dp(4), 0, dp(18))
        })

        // GitHub account label + pill
        bodyContainer.addView(sectionLabel(ctx, "GitHub account"))
        bodyContainer.addView(buildAccountPill(ctx))

        // App installation prompt when connected but unverified
        if (currentStatus.connected && !currentStatus.verified) {
            bodyContainer.addView(buildInstallVerifyBanner(ctx))
        }

        // Repository section
        bodyContainer.addView(sectionLabel(ctx, "Repository", topMarginDp = 22))
        bodyContainer.addView(buildRepositorySection(ctx))

        // Sync status section
        bodyContainer.addView(buildSyncStatusHeader(ctx))
        bodyContainer.addView(buildSyncStatusCard(ctx))

        // Divider + Accordions
        bodyContainer.addView(hairlineDivider(ctx, topMarginDp = 20))
        bodyContainer.addView(buildCommitMessageAccordion(ctx))

        bodyContainer.addView(hairlineDivider(ctx))
        bodyContainer.addView(buildChangedFilesAccordion(ctx))

        bodyContainer.addView(hairlineDivider(ctx))
        bodyContainer.addView(buildOptionsAccordion(ctx))

        bodyContainer.addView(hairlineDivider(ctx))

        updatePrimaryButton()
    }

    private fun buildAccountPill(ctx: Context): View {
        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(12), dp(8), dp(14), dp(8))
            background = pillDrawable(
                color(R.color.surface_container_low),
                color(R.color.outline_variant),
                24,
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { showAccountActionsDialog() }
        }

        val badge = FrameLayout(ctx).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(color(R.color.primary_container))
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                marginEnd = dp(10)
            }
        }
        badge.addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_github_mark)
            imageTintList = ColorStateList.valueOf(color(R.color.on_primary_container))
            setPadding(dp(4), dp(4), dp(4), dp(4))
            contentDescription = null
        }, FrameLayout.LayoutParams(dp(28), dp(28)))
        pill.addView(badge)

        val accountText = when {
            !currentStatus.connected -> "Connect GitHub account"
            currentStatus.expired && !currentStatus.expiredButRefreshable ->
                "${currentStatus.accountLabel ?: "GitHub"} (expired)"
            !currentStatus.accountLabel.isNullOrBlank() ->
                oneLineGitHubText(currentStatus.accountLabel!!, 60)
            else -> "Connected (account unknown)"
        }
        pill.addView(TextView(ctx).apply {
            text = accountText
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })

        pill.addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_expand_more)
            imageTintList = ColorStateList.valueOf(color(R.color.text_secondary))
            contentDescription = "Account options"
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                marginStart = dp(8)
            }
        })
        return pill
    }

    private fun buildInstallVerifyBanner(ctx: Context): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(color(R.color.warning_container))
                setStroke(dp(1), color(R.color.warning))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
        val reason = currentStatus.verifyErrorBn
            ?.takeIf { it.isNotBlank() }
            ?: GitHubOAuth.APP_NOT_INSTALLED_REASON
        card.addView(TextView(ctx).apply {
            text = "Install the Nexus Agent 6682 GitHub App on your repositories to grant push access. $reason"
            textSize = 13f
            setTextColor(color(R.color.on_warning_container))
            setLineSpacing(0f, 1.3f)
        })

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        row.addView(MaterialButton(ctx).apply {
            text = "Install app"
            isAllCaps = false
            minHeight = dp(48)
            cornerRadius = dp(20)
            backgroundTintList = ColorStateList.valueOf(color(R.color.primary))
            setTextColor(color(R.color.on_primary))
            setOnClickListener {
                pendingInstallVerification = true
                openExternalUrl(GitHubOAuth.INSTALL_URL)
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        row.addView(MaterialButton(ctx).apply {
            text = if (verifyingApp) "Verifying…" else "Verify now"
            isEnabled = !verifyingApp
            isAllCaps = false
            minHeight = dp(48)
            cornerRadius = dp(20)
            backgroundTintList = ColorStateList.valueOf(color(R.color.surface))
            setTextColor(color(R.color.on_warning_container))
            strokeColor = ColorStateList.valueOf(color(R.color.warning))
            strokeWidth = dp(1)
            setOnClickListener { runSilentAppVerify(showSuccessToast = true) }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        card.addView(row)
        return card
    }

    private fun buildRepositorySection(ctx: Context): View {
        val target = linkedTarget
        if (!currentStatus.connected || !currentStatus.verified) {
            return TextView(ctx).apply {
                text = if (!currentStatus.connected) {
                    "Connect your GitHub account first to link or create a repository."
                } else {
                    "Finish installing & verifying the GitHub App above to select a repository."
                }
                textSize = 14f
                setTextColor(color(R.color.text_secondary))
                setLineSpacing(0f, 1.3f)
            }
        }

        if (target == null) {
            val wrap = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
            }
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            row.addView(MaterialButton(ctx).apply {
                text = "Select repo"
                isAllCaps = false
                minHeight = dp(48)
                cornerRadius = dp(14)
                backgroundTintList = ColorStateList.valueOf(color(R.color.secondary_container))
                setTextColor(color(R.color.on_secondary_container))
                setOnClickListener { openRepositoryPicker() }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            row.addView(MaterialButton(ctx).apply {
                text = "Create repo"
                isAllCaps = false
                minHeight = dp(48)
                cornerRadius = dp(14)
                backgroundTintList = ColorStateList.valueOf(color(R.color.primary_container))
                setTextColor(color(R.color.on_primary_container))
                setOnClickListener { showCreateRepoDialog() }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            wrap.addView(row)

            wrap.addView(TextView(ctx).apply {
                text = "Or enter owner/repo manually"
                textSize = 13f
                setTextColor(color(R.color.primary))
                setPadding(0, dp(10), 0, dp(4))
                minHeight = dp(48)
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener { showManualRepoDialog() }
            })
            return wrap
        }

        // Linked repository row (exact AI Studio layout)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val repoLabel = TextView(ctx).apply {
            text = "${target.owner}/${target.repo}"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
            setLineSpacing(0f, 1.25f)
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { openRepositoryPicker() }
        }
        row.addView(
            repoLabel,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            },
        )

        // Branch pill (• main)
        val branchPill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = pillDrawable(
                color(R.color.surface_container_low),
                color(R.color.outline_variant),
                21,
            )
            setOnClickListener { showBranchPickerDialog(target) }
        }
        branchPill.addView(View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.info))
            }
        }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) })
        branchPill.addView(TextView(ctx).apply {
            text = target.branch
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(
            branchPill,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) },
        )

        // Unlink icon button (48dp)
        val unlinkBtn = ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_link_off)
            imageTintList = ColorStateList.valueOf(color(R.color.text_primary))
            contentDescription = "Unlink repository"
            background = pillDrawable(
                color(R.color.surface),
                color(R.color.outline_variant),
                24,
            )
            setOnClickListener { confirmUnlinkRepository(target) }
        }
        row.addView(unlinkBtn, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
            marginEnd = dp(6)
        })

        // Open on GitHub icon button (48dp)
        val openBtn = ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_open_external)
            imageTintList = ColorStateList.valueOf(color(R.color.text_primary))
            contentDescription = "Open repository on GitHub"
            background = pillDrawable(
                color(R.color.surface),
                color(R.color.outline_variant),
                24,
            )
            setOnClickListener {
                openExternalUrl("https://github.com/${target.owner}/${target.repo}/tree/${target.branch}")
            }
        }
        row.addView(openBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        return row
    }

    private fun buildSyncStatusHeader(ctx: Context): View {
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(22)
                bottomMargin = dp(10)
            }
        }
        header.addView(TextView(ctx).apply {
            text = "Sync status"
            textSize = 14f
            setTextColor(color(R.color.text_secondary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        header.addView(TextView(ctx).apply {
            text = formatLastSynced(syncMeta?.lastSyncedAtMs ?: 0L)
            textSize = 13f
            setTextColor(color(R.color.text_secondary))
        })
        return header
    }

    private fun buildSyncStatusCard(ctx: Context): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(8), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(color(R.color.surface_container_lowest))
                setStroke(dp(1), color(R.color.outline_variant))
            }
        }
        if (diffLoading || pushing || verifyingApp) {
            card.addView(ProgressBar(ctx).apply {
                isIndeterminate = true
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
        }
        card.addView(TextView(ctx).apply {
            text = syncStatusSummaryText()
            textSize = 15f
            setTextColor(color(R.color.text_primary))
            setLineSpacing(0f, 1.35f)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        card.addView(ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_info_outline)
            imageTintList = ColorStateList.valueOf(color(R.color.text_secondary))
            contentDescription = "Sync status details"
            background = pillDrawable(color(R.color.transparent), color(R.color.transparent), 24)
            setOnClickListener { showSyncInfoDialog() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        return card
    }

    private fun buildCommitMessageAccordion(ctx: Context): View {
        val section = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        section.addView(accordionHeader(ctx, "Commit message", commitExpanded) {
            commitExpanded = !commitExpanded
            renderBody()
        })
        if (commitExpanded) {
            val edit = EditText(ctx).apply {
                setText(commitMessage)
                hint = GitHubSyncMetadata.DEFAULT_SYNC_COMMIT_MESSAGE
                textSize = 14f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                setTextColor(color(R.color.text_primary))
                setHintTextColor(color(R.color.text_hint))
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(color(R.color.surface_container_low))
                    setStroke(dp(1), color(R.color.outline_variant))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(14) }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        commitMessage = s?.toString().orEmpty()
                    }
                })
            }
            section.addView(edit)
        }
        return section
    }

    private fun buildChangedFilesAccordion(ctx: Context): View {
        val section = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val diff = currentDiff
        val title = when {
            diffLoading -> "Checking changed files…"
            diff == null -> "Changed files"
            diff.changes.isEmpty() -> "0 changed files"
            diff.changes.size == 1 -> "1 changed file"
            else -> "${diff.changes.size} changed files"
        }
        section.addView(accordionHeader(ctx, title, changedFilesExpanded) {
            changedFilesExpanded = !changedFilesExpanded
            renderBody()
        })
        if (changedFilesExpanded) {
            val listWrap = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(12))
            }
            when {
                diffError != null -> listWrap.addView(TextView(ctx).apply {
                    text = diffError
                    textSize = 13f
                    setTextColor(color(R.color.error))
                })
                diff == null || diff.changes.isEmpty() -> listWrap.addView(TextView(ctx).apply {
                    text = if (linkedTarget == null) {
                        "Local project files will be compared once a repository is linked."
                    } else {
                        "Working files match the last synced snapshot."
                    }
                    textSize = 13f
                    setTextColor(color(R.color.text_secondary))
                })
                else -> {
                    val shown = diff.changes.take(80)
                    for (change in shown) {
                        listWrap.addView(changedFileRow(ctx, change))
                    }
                    if (diff.changes.size > shown.size) {
                        listWrap.addView(TextView(ctx).apply {
                            text = "+${diff.changes.size - shown.size} more file(s)"
                            textSize = 12f
                            setTextColor(color(R.color.text_secondary))
                            setPadding(dp(8), dp(6), dp(8), 0)
                        })
                    }
                }
            }
            section.addView(listWrap)
        }
        return section
    }

    private fun changedFileRow(ctx: Context, change: GitHubFileChange): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        val (badgeChar, bgColor, fgColor) = when (change.kind) {
            GitHubFileChangeKind.ADDED -> Triple("A", R.color.success_container, R.color.on_success_container)
            GitHubFileChangeKind.MODIFIED -> Triple("M", R.color.info_container, R.color.on_info_container)
            GitHubFileChangeKind.DELETED -> Triple("D", R.color.error_container, R.color.on_error_container)
        }
        row.addView(TextView(ctx).apply {
            text = badgeChar
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(color(fgColor))
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(color(bgColor))
            }
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) })

        row.addView(TextView(ctx).apply {
            text = change.path
            textSize = 13f
            setTextColor(color(R.color.text_primary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (change.sizeBytes > 0L) {
            row.addView(TextView(ctx).apply {
                text = formatBytes(change.sizeBytes)
                textSize = 12f
                setTextColor(color(R.color.text_secondary))
                setPadding(dp(8), 0, 0, 0)
            })
        }
        return row
    }

    private fun buildOptionsAccordion(ctx: Context): View {
        val section = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        section.addView(accordionHeader(ctx, "Deploy & folder options", optionsExpanded) {
            optionsExpanded = !optionsExpanded
            renderBody()
        })
        if (optionsExpanded) {
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(4), 0, dp(14))
            }
            val pagesRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
            }
            pagesRow.addView(TextView(ctx).apply {
                text = "Enable GitHub Pages after push"
                textSize = 14f
                setTextColor(color(R.color.text_primary))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            pagesRow.addView(Switch(ctx).apply {
                isChecked = enablePages
                setOnCheckedChangeListener { _, checked ->
                    enablePages = checked
                }
            })
            box.addView(pagesRow)

            val folderRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
            }
            folderRow.addView(TextView(ctx).apply {
                text = "Source folder: ${sourceSubdir?.let { "$it/" } ?: "Project root (/)"}"
                textSize = 14f
                setTextColor(color(R.color.text_primary))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            folderRow.addView(MaterialButton(ctx).apply {
                text = if (sourceSubdir == null) "Use dist/" else "Use /"
                isAllCaps = false
                minHeight = dp(40)
                cornerRadius = dp(16)
                backgroundTintList = ColorStateList.valueOf(color(R.color.surface_container_low))
                setTextColor(color(R.color.text_primary))
                strokeColor = ColorStateList.valueOf(color(R.color.outline_variant))
                strokeWidth = dp(1)
                setOnClickListener {
                    sourceSubdir = if (sourceSubdir == null) "dist" else null
                    renderBody()
                    triggerDiffRefresh(forceRemote = true)
                }
            })
            box.addView(folderRow)

            box.addView(CheckBox(ctx).apply {
                text = "Include workflow files (.github/workflows)"
                textSize = 13f
                setTextColor(color(R.color.text_secondary))
                isChecked = includeWorkflows
                minHeight = dp(48)
                setOnCheckedChangeListener { _, checked -> includeWorkflows = checked }
            })
            section.addView(box)
        }
        return section
    }

    private fun accordionHeader(
        ctx: Context,
        title: String,
        expanded: Boolean,
        onToggle: () -> Unit,
    ): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(52)
        setOnClickListener { onToggle() }
        addView(TextView(ctx).apply {
            text = title
            textSize = 15f
            setTextColor(color(R.color.text_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_chevron_right)
            rotation = if (expanded) 90f else 0f
            imageTintList = ColorStateList.valueOf(color(R.color.text_secondary))
            contentDescription = if (expanded) "Collapse $title" else "Expand $title"
        }, LinearLayout.LayoutParams(dp(20), dp(20)))
    }

    // --------------------------------------------------------- CTA & State Logic

    private fun updatePrimaryButton() {
        if (!::primaryButton.isInitialized) return
        val busy = pushing || verifyingApp
        primaryButton.isEnabled = !busy
        when {
            !currentStatus.connected ||
                (currentStatus.expired && !currentStatus.expiredButRefreshable) -> {
                primaryButton.text = "Connect GitHub account"
                primaryButton.setIconResource(R.drawable.ic_github_mark)
                styleFilledPrimaryButton()
                primaryButton.setOnClickListener { showAccountActionsDialog() }
            }
            !currentStatus.verified -> {
                primaryButton.text = if (verifyingApp) "Verifying…" else "Install GitHub App"
                primaryButton.setIconResource(R.drawable.ic_open_external)
                styleFilledPrimaryButton()
                primaryButton.setOnClickListener {
                    pendingInstallVerification = true
                    openExternalUrl(GitHubOAuth.INSTALL_URL)
                }
            }
            linkedTarget == null -> {
                primaryButton.text = "Select or create repository"
                primaryButton.setIconResource(R.drawable.ic_upload)
                styleFilledPrimaryButton()
                primaryButton.setOnClickListener { openRepositoryPicker() }
            }
            pushing -> {
                primaryButton.text = "Pushing changes to GitHub…"
                primaryButton.setIconResource(R.drawable.ic_upload)
                styleOutlinedPrimaryButton()
            }
            else -> {
                primaryButton.text = "Push changes to GitHub"
                primaryButton.setIconResource(R.drawable.ic_upload)
                val hasChanges = (currentDiff?.changes?.isNotEmpty() == true) ||
                    (syncMeta == null)
                if (hasChanges) styleFilledPrimaryButton() else styleOutlinedPrimaryButton()
                primaryButton.setOnClickListener { onPushClicked() }
            }
        }
    }

    private fun styleFilledPrimaryButton() {
        primaryButton.backgroundTintList = ColorStateList.valueOf(color(R.color.primary))
        primaryButton.setTextColor(color(R.color.on_primary))
        primaryButton.iconTint = ColorStateList.valueOf(color(R.color.on_primary))
        primaryButton.strokeWidth = 0
    }

    private fun styleOutlinedPrimaryButton() {
        primaryButton.backgroundTintList = ColorStateList.valueOf(color(R.color.surface))
        primaryButton.setTextColor(color(R.color.text_primary))
        primaryButton.iconTint = ColorStateList.valueOf(color(R.color.text_primary))
        primaryButton.strokeColor = ColorStateList.valueOf(color(R.color.outline_variant))
        primaryButton.strokeWidth = dp(1)
    }

    private fun syncStatusSummaryText(): String {
        val target = linkedTarget
        val diff = currentDiff
        return when {
            pushing -> "Pushing changes to ${target?.owner}/${target?.repo}…"
            verifyingApp -> "Checking GitHub App installation…"
            !currentStatus.connected -> "Connect your GitHub account to sync this project"
            !currentStatus.verified -> "Install the GitHub App and verify to sync with repositories"
            target == null -> "Choose or create a repository to push your project"
            sessionId.isBlank() || projectRoot == null -> "Open a project chat to push project files"
            diffLoading -> "Checking local files against ${target.owner}/${target.repo}…"
            diffError != null -> diffError!!
            diff == null -> "Changes in Website Builder are ready to be pushed"
            diff.changes.isEmpty() && syncMeta != null ->
                "All changes are synced with GitHub"
            else -> "Changes in Website Builder are ready to be pushed"
        }
    }

    private fun dotColorForStatus(): Int = when {
        currentStatus.connected && currentStatus.verified -> color(R.color.success)
        currentStatus.connected -> color(R.color.warning)
        else -> color(R.color.outline)
    }

    // --------------------------------------------------------- Diff & Refresh

    private fun triggerDiffRefresh(forceRemote: Boolean = false) {
        val root = projectRoot ?: return
        val target = linkedTarget
        val myGen = ++diffGeneration
        diffJob?.cancel()
        diffLoading = true
        diffError = null
        renderBody()

        diffJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val sourceRoot = resolveDiffRoot(root, sourceSubdir)
                    val skipped = if (sourceSubdir == null) {
                        ProjectFiles.SKIPPED_DIRS
                    } else {
                        ProjectFiles.SKIPPED_DIRS - "dist"
                    }
                    val scan = scanProjectTree(
                        rootDir = sourceRoot,
                        includeSecrets = false,
                        skippedDirNames = skipped,
                        maxFiles = ProjectDeployer.MAX_DEPLOY_FILES,
                        maxTotalBytes = ProjectDeployer.MAX_DEPLOY_BYTES,
                    )
                    val currentEntries = LinkedHashMap<String, Pair<String, Long>>(scan.entries.size)
                    for (entry in scan.entries) {
                        ensureActive()
                        if (!isCanonicalEntryPath(sourceRoot, entry.relPath, entry.file)) continue
                        val sha = computeGitBlobSha1(entry.file, entry.sizeBytes) ?: continue
                        currentEntries[entry.relPath] = sha to entry.sizeBytes
                    }

                    var baseline: Map<String, String> = emptyMap()
                    var truncated = false
                    if (target != null && currentStatus.connected && currentStatus.verified) {
                        val expectedKey = gitHubSyncTargetKey(
                            target.owner, target.repo, target.branch, sourceSubdir,
                        )
                        val saved = syncMeta
                        if (!forceRemote && saved != null &&
                            saved.targetKey == expectedKey &&
                            saved.syncedBlobShas.isNotEmpty()
                        ) {
                            baseline = saved.syncedBlobShas
                        } else {
                            val remote = runCatching {
                                GitHubClient(store).repoTreeBlobShas(
                                    target.owner, target.repo, target.branch,
                                )
                            }.getOrNull()
                            if (remote != null) {
                                baseline = remote.first
                                truncated = remote.second
                            }
                        }
                    }
                    computeGitHubSyncDiff(currentEntries, baseline, truncated)
                }
                if (myGen == diffGeneration && isAdded) {
                    currentDiff = result
                    diffLoading = false
                    renderBody()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (myGen == diffGeneration && isAdded) {
                    diffLoading = false
                    diffError = redactSecrets(e.message ?: "Could not scan project files.")
                    renderBody()
                }
            }
        }
    }

    // --------------------------------------------------------- Account Actions

    private fun showAccountActionsDialog() {
        val ctx = context ?: return
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (!currentStatus.connected || (currentStatus.expired && !currentStatus.expiredButRefreshable)) {
            actions += "One-click GitHub sign-in (Device flow)" to { launchDeviceFlowDialog() }
            actions += "Install Nexus Agent 6682 GitHub App" to {
                pendingInstallVerification = true
                openExternalUrl(GitHubOAuth.INSTALL_URL)
            }
            actions += "Connect with Personal Access Token" to { showPatInputDialog() }
            actions += "Set OAuth Client ID" to { showClientIdInputDialog() }
        } else {
            actions += "Re-verify & check App installation" to {
                runSilentAppVerify(showSuccessToast = true)
            }
            actions += "Install / manage App repositories" to {
                pendingInstallVerification = true
                openExternalUrl(GitHubOAuth.INSTALL_URL)
            }
            actions += "Switch GitHub account (sign in again)" to { launchDeviceFlowDialog() }
            actions += "Connect with Personal Access Token" to { showPatInputDialog() }
            actions += "Change OAuth Client ID" to { showClientIdInputDialog() }
            actions += "Disconnect GitHub" to { confirmDisconnectGitHub() }
        }

        AlertDialog.Builder(ctx)
            .setTitle("GitHub account")
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second.invoke()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runSilentAppVerify(showSuccessToast: Boolean = false) {
        val ctx = context ?: return
        if (verifyingApp) return
        verifyingApp = true
        renderBody()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val updated = GitHubOAuth(ctx.applicationContext, store, config).reverify()
                if (isAdded) {
                    currentStatus = updated
                    if (showSuccessToast || updated.verified) {
                        toast(gitHubConnectedToast(updated))
                    }
                    triggerDiffRefresh(forceRemote = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isAdded && showSuccessToast) {
                    toast("Verification failed: ${oneLineGitHubText(e.message ?: "error", 200)}")
                }
            } finally {
                if (isAdded) {
                    verifyingApp = false
                    renderBody()
                }
            }
        }
    }

    private fun launchDeviceFlowDialog() {
        val ctx = context ?: return
        val oauth = GitHubOAuth(ctx.applicationContext, store, config)
        val codeText = TextView(ctx).apply {
            text = "Getting code…"
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(color(R.color.text_primary))
            setPadding(0, dp(12), 0, dp(12))
        }
        var verificationUrl: String? = null
        var userCode: String? = null
        val appClient = gitHubDeviceInstallButtonVisible(
            config.clientId(Connectors.GITHUB.id) ?: GitHubOAuth.DEFAULT_CLIENT_ID,
        )
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
            addView(TextView(ctx).apply {
                text = if (appClient) {
                    "First install Nexus Agent 6682 on your repositories (button below), " +
                        "then enter this code on GitHub and approve."
                } else {
                    "When GitHub opens, enter this code and approve."
                }
                textSize = 13f
                setTextColor(color(R.color.text_secondary))
            })
            if (appClient) {
                addView(MaterialButton(ctx).apply {
                    text = "Install app on repositories"
                    isAllCaps = false
                    minHeight = dp(48)
                    setOnClickListener {
                        pendingInstallVerification = true
                        openExternalUrl(GitHubOAuth.INSTALL_URL)
                    }
                })
            }
            addView(codeText)
            addView(MaterialButton(ctx).apply {
                text = "Copy code"
                isAllCaps = false
                minHeight = dp(48)
                setOnClickListener {
                    val code = userCode ?: return@setOnClickListener
                    val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cb?.setPrimaryClip(ClipData.newPlainText("GitHub code", code))
                    toast("Code copied")
                }
            })
        }

        var job: Job? = null
        var settled = false
        val dlg = AlertDialog.Builder(ctx)
            .setTitle("GitHub — one-click connect")
            .setView(box)
            .setPositiveButton("Open GitHub page", null)
            .setNegativeButton("Cancel", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                verificationUrl?.let { openExternalUrl(it) }
                    ?: toast("Waiting for code…")
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                job?.cancel()
                dlg.dismiss()
            }
        }
        dlg.setOnCancelListener { job?.cancel() }
        dlg.setOnDismissListener { if (!settled) job?.cancel() }
        dlg.show()

        job = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val device = oauth.startDeviceFlow(GitHubOAuth.DEFAULT_SCOPES)
                ensureActive()
                if (!dlg.isShowing) {
                    oauth.markCancelled()
                    return@launch
                }
                userCode = device.userCode
                verificationUrl = device.verificationUriComplete ?: device.verificationUri
                codeText.text = device.userCode
                openExternalUrl(verificationUrl!!)
                val status = oauth.pollForToken(device)
                settled = true
                dlg.dismiss()
                if (isAdded) {
                    currentStatus = status
                    toast(gitHubConnectedToast(status))
                    renderBody()
                    triggerDiffRefresh(forceRemote = true)
                }
            } catch (e: CancellationException) {
                oauth.markCancelled()
                throw e
            } catch (e: Exception) {
                settled = true
                dlg.dismiss()
                if (isAdded) {
                    toast("Could not connect: ${oneLineGitHubText(e.message ?: "error", 200)}")
                }
            }
        }
    }

    private fun showPatInputDialog() {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = "Paste Personal Access Token"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setSingleLine(true)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
            addView(TextView(ctx).apply {
                text = "Grant repo, read:user permissions (stored encrypted on device)."
                textSize = 13f
                setTextColor(color(R.color.text_secondary))
            })
            addView(input)
        }
        AlertDialog.Builder(ctx)
            .setTitle("Connect GitHub token")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                val token = input.text?.toString()?.trim().orEmpty()
                input.text?.clear()
                if (token.isEmpty()) {
                    toast("Token is empty")
                    return@setPositiveButton
                }
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val st = GitHubOAuth(ctx.applicationContext, store, config)
                            .connectWithPat(token)
                        if (isAdded) {
                            currentStatus = st
                            toast(gitHubConnectedToast(st))
                            renderBody()
                            triggerDiffRefresh(forceRemote = true)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (isAdded) {
                            toast("Could not connect: ${oneLineGitHubText(e.message ?: "error", 200)}")
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showClientIdInputDialog() {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = "GitHub OAuth Client ID (optional)"
            setText(config.pastedClientId(Connectors.GITHUB.id).orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setSingleLine(true)
        }
        AlertDialog.Builder(ctx)
            .setTitle("GitHub OAuth Client ID")
            .setView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(10), dp(20), 0)
                addView(input)
            })
            .setPositiveButton("Save") { _, _ ->
                GitHubOAuth(ctx.applicationContext, store, config)
                    .setClientId(input.text?.toString()?.trim()?.ifBlank { null })
                toast("Client ID updated")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDisconnectGitHub() {
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setTitle("GitHub — সংযোগ ডিলিট করবেন?")
            .setMessage(
                "সেভ করা টোকেনটি এই ফোন থেকে ডিলিট করা হবে। আবার সংযোগ করতে নতুন টোকেন/সাইন-ইন লাগবে।",
            )
            .setPositiveButton("হ্যাঁ, ডিলিট করুন") { _, _ ->
                GitHubOAuth(ctx.applicationContext, store, config).disconnect()
                currentStatus = store.status(Connectors.GITHUB.id)
                currentDiff = null
                renderBody()
                toast("GitHub disconnected")
            }
            .setNegativeButton("না", null)
            .show()
    }

    // --------------------------------------------------------- Repository & Branch Pickers

    private fun openRepositoryPicker() {
        val ctx = context ?: return
        if (!currentStatus.connected || !currentStatus.verified) {
            showAccountActionsDialog()
            return
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), 0)
        }
        val searchInput = EditText(ctx).apply {
            hint = "Filter repositories…"
            setSingleLine(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(color(R.color.surface_container_low))
                setStroke(dp(1), color(R.color.outline_variant))
            }
        }
        box.addView(searchInput)

        val statusLabel = TextView(ctx).apply {
            text = "Loading repositories…"
            textSize = 13f
            setTextColor(color(R.color.text_secondary))
            setPadding(0, dp(10), 0, dp(8))
        }
        box.addView(statusLabel)

        val listLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(ctx).apply {
            addView(listLayout)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(280),
            )
        }
        box.addView(scroll)

        val dlg = AlertDialog.Builder(ctx)
            .setTitle("Select repository")
            .setView(box)
            .setPositiveButton("Create new repo") { _, _ -> showCreateRepoDialog() }
            .setNeutralButton("Manual / App repos") { _, _ ->
                AlertDialog.Builder(ctx)
                    .setItems(
                        arrayOf(
                            "Enter owner/repo manually",
                            "Install / select repos on GitHub App",
                        ),
                    ) { _, w ->
                        if (w == 0) showManualRepoDialog()
                        else {
                            pendingInstallVerification = true
                            openExternalUrl(GitHubOAuth.INSTALL_URL)
                        }
                    }
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .create()

        var allRepos: List<GitHubRepo> = emptyList()
        fun renderRepos(query: String) {
            listLayout.removeAllViews()
            val q = query.trim().lowercase(Locale.US)
            val filtered = allRepos.filter {
                q.isEmpty() || it.fullName.lowercase(Locale.US).contains(q)
            }
            if (filtered.isEmpty()) {
                statusLabel.text = if (allRepos.isEmpty()) {
                    "No repositories accessible to this token. Tap 'Install / select repos' or 'Create new repo'."
                } else {
                    "No repositories match '$query'."
                }
                return
            }
            statusLabel.text = "${filtered.size} repository(s) — tap to select:"
            for (repo in filtered) {
                val item = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    minimumHeight = dp(48)
                    setOnClickListener {
                        dlg.dismiss()
                        linkRepository(repo.owner, repo.name, repo.defaultBranch, repo.defaultBranch)
                    }
                }
                item.addView(TextView(ctx).apply {
                    text = repo.fullName
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(color(R.color.text_primary))
                })
                item.addView(TextView(ctx).apply {
                    text = "${repo.defaultBranch} · ${if (repo.private) "Private" else "Public"}"
                    textSize = 12f
                    setTextColor(color(R.color.text_secondary))
                })
                listLayout.addView(item)
                listLayout.addView(hairlineDivider(ctx))
            }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                renderRepos(s?.toString().orEmpty())
            }
        })

        dlg.show()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    GitHubClient(store).listReposPage(page = 1, perPage = 100)
                }
                if (dlg.isShowing) {
                    allRepos = page.items
                    renderRepos(searchInput.text?.toString().orEmpty())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (dlg.isShowing) {
                    statusLabel.text = "Could not load repos: ${oneLineGitHubText(e.message ?: "error", 160)}"
                }
            }
        }
    }

    private fun showCreateRepoDialog() {
        val ctx = context ?: return
        val nameInput = EditText(ctx).apply {
            setText(sanitizeGitHubRepoSlug(projectName))
            hint = "Repository name (e.g. my-website)"
            setSingleLine(true)
        }
        val descInput = EditText(ctx).apply {
            setText("Website built with Website Builder")
            hint = "Description"
            setSingleLine(true)
        }
        val privateSwitch = Switch(ctx).apply {
            text = "Private repository"
            isChecked = false
            minHeight = dp(48)
        }
        val note = TextView(ctx).apply {
            text = "Requires 'Repository creation: Read and write' on Nexus Agent 6682 App (or classic repo scope)."
            textSize = 12f
            setTextColor(color(R.color.text_secondary))
            setPadding(0, dp(6), 0, 0)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
            addView(nameInput)
            addView(descInput)
            addView(privateSwitch)
            addView(note)
        }
        AlertDialog.Builder(ctx)
            .setTitle("Create GitHub repository")
            .setView(box)
            .setPositiveButton("Create & link") { _, _ ->
                val name = nameInput.text?.toString()?.trim().orEmpty()
                if (name.isBlank()) {
                    toast("Enter a repository name")
                    return@setPositiveButton
                }
                val isPrivate = privateSwitch.isChecked
                val desc = descInput.text?.toString()?.trim().orEmpty()
                    .ifBlank { "Website built with Website Builder" }
                toast("Creating $name…")
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val created = withContext(Dispatchers.IO) {
                            GitHubClient(store).createRepository(name, isPrivate, desc)
                        }
                        if (isAdded) {
                            linkRepository(
                                created.owner,
                                created.name,
                                created.defaultBranch,
                                created.defaultBranch,
                            )
                            toast("Created ${created.fullName} ✓")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (isAdded) {
                            toast("Create failed: ${oneLineGitHubText(e.message ?: "error", 220)}")
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManualRepoDialog() {
        val ctx = context ?: return
        val existing = linkedTarget
        val ownerInput = EditText(ctx).apply {
            hint = "GitHub username / owner"
            setText(existing?.owner ?: currentStatus.accountLabel.orEmpty())
            setSingleLine(true)
        }
        val repoInput = EditText(ctx).apply {
            hint = "Repository name"
            setText(existing?.repo ?: sanitizeGitHubRepoSlug(projectName))
            setSingleLine(true)
        }
        val branchInput = EditText(ctx).apply {
            hint = "Branch (e.g. main or gh-pages)"
            setText(existing?.branch ?: "main")
            setSingleLine(true)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
            addView(ownerInput)
            addView(repoInput)
            addView(branchInput)
        }
        AlertDialog.Builder(ctx)
            .setTitle("Link repository")
            .setView(box)
            .setPositiveButton("Link") { _, _ ->
                val o = ownerInput.text?.toString()?.trim().orEmpty()
                val r = repoInput.text?.toString()?.trim().orEmpty()
                val b = branchInput.text?.toString()?.trim().orEmpty().ifBlank { "main" }
                if (o.isBlank() || r.isBlank() || !isValidGitRefName(b)) {
                    toast("Enter valid owner, repository, and branch")
                    return@setPositiveButton
                }
                linkRepository(o, r, b, null)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showBranchPickerDialog(target: GitHubDeployTarget) {
        val ctx = context ?: return
        val items = linkedSetOf(target.branch, "main", "gh-pages").toMutableList()
        var shownDialog: AlertDialog? = null
        val placeholder = arrayOf("Loading branches…", "main", "gh-pages", "+ Create new branch…")
        shownDialog = AlertDialog.Builder(ctx)
            .setTitle("Switch branch (${target.owner}/${target.repo})")
            .setItems(placeholder) { _, which ->
                val choice = placeholder[which]
                if (choice == "+ Create new branch…") {
                    showCreateBranchDialog(target)
                } else if (choice != "Loading branches…") {
                    linkRepository(target.owner, target.repo, choice, lastKnownDefaultBranch)
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        shownDialog.show()

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (branches, defBranch) = withContext(Dispatchers.IO) {
                    val client = GitHubClient(store)
                    val list = runCatching { client.listBranches(target.owner, target.repo) }
                        .getOrDefault(emptyList())
                    val def = runCatching { client.defaultBranch(target.owner, target.repo) }
                        .getOrNull()
                    list to def
                }
                lastKnownDefaultBranch = defBranch
                if (shownDialog.isShowing && isAdded) {
                    shownDialog.dismiss()
                    items.addAll(branches)
                    val finalChoices = items.toList() + "+ Create new branch…"
                    AlertDialog.Builder(ctx)
                        .setTitle("Switch branch (${target.owner}/${target.repo})")
                        .setItems(finalChoices.toTypedArray()) { _, which ->
                            val picked = finalChoices[which]
                            if (picked == "+ Create new branch…") {
                                showCreateBranchDialog(target)
                            } else {
                                linkRepository(target.owner, target.repo, picked, defBranch)
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } catch (_: CancellationException) {
            }
        }
    }

    private fun showCreateBranchDialog(target: GitHubDeployTarget) {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = "New branch name (e.g. gh-pages or feature/ui)"
            setSingleLine(true)
        }
        AlertDialog.Builder(ctx)
            .setTitle("Create branch in ${target.owner}/${target.repo}")
            .setView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(10), dp(20), 0)
                addView(input)
            })
            .setPositiveButton("Create") { _, _ ->
                val newBranch = input.text?.toString()?.trim().orEmpty()
                if (!isValidGitRefName(newBranch)) {
                    toast("Invalid branch name")
                    return@setPositiveButton
                }
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val client = GitHubClient(store)
                        val from = lastKnownDefaultBranch ?: withContext(Dispatchers.IO) {
                            client.defaultBranch(target.owner, target.repo)
                        }
                        withContext(Dispatchers.IO) {
                            client.createBranch(target.owner, target.repo, newBranch, from)
                        }
                        if (isAdded) {
                            linkRepository(target.owner, target.repo, newBranch, from)
                            toast("Branch '$newBranch' ready ✓")
                        }
                    } catch (e: Exception) {
                        if (isAdded) {
                            toast("Branch error: ${oneLineGitHubText(e.message ?: "error", 200)}")
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun linkRepository(
        owner: String,
        repo: String,
        branch: String,
        defaultBranchHint: String?,
    ) {
        val next = GitHubDeployTarget(owner, repo, branch)
        linkedTarget = next
        if (defaultBranchHint != null) lastKnownDefaultBranch = defaultBranchHint
        if (sessionId.isNotBlank()) {
            settingsStore.setGitHubTarget(sessionId, next)
        }
        renderBody()
        triggerDiffRefresh(forceRemote = true)
    }

    private fun confirmUnlinkRepository(target: GitHubDeployTarget) {
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setTitle("রিপোজিটরি আনলিংক করবেন?")
            .setMessage(
                "${target.owner}/${target.repo} (${target.branch}) এই প্রজেক্ট থেকে আনলিংক করা হবে। GitHub-এর কোনো ফাইল মুছবে না।",
            )
            .setPositiveButton("হ্যাঁ, আনলিংক করুন") { _, _ ->
                linkedTarget = null
                syncMeta = null
                currentDiff = null
                lastKnownDefaultBranch = null
                if (sessionId.isNotBlank()) {
                    settingsStore.clearGitHubTarget(sessionId)
                }
                renderBody()
                toast("Repository unlinked")
            }
            .setNegativeButton("না", null)
            .show()
    }

    // --------------------------------------------------------- Push Action

    private fun onPushClicked() {
        val ctx = context ?: return
        val target = linkedTarget ?: return
        val root = projectRoot
        if (sessionId.isBlank() || root == null) {
            toast("Open a project chat first to push files.")
            return
        }
        val msg = commitMessage.trim().ifBlank { GitHubSyncMetadata.DEFAULT_SYNC_COMMIT_MESSAGE }

        viewLifecycleOwner.lifecycleScope.launch {
            val defaultBranch = lastKnownDefaultBranch ?: runCatching {
                withContext(Dispatchers.IO) {
                    GitHubClient(store).defaultBranch(target.owner, target.repo)
                }
            }.getOrNull().also { lastKnownDefaultBranch = it }

            val hasWorkflows = withContext(Dispatchers.IO) {
                runCatching {
                    val src = resolveDiffRoot(root, sourceSubdir)
                    scanProjectTree(
                        rootDir = src,
                        includeSecrets = false,
                        skippedDirNames = if (sourceSubdir == null) {
                            ProjectFiles.SKIPPED_DIRS
                        } else {
                            ProjectFiles.SKIPPED_DIRS - "dist"
                        },
                        maxFiles = ProjectDeployer.MAX_DEPLOY_FILES,
                        maxTotalBytes = ProjectDeployer.MAX_DEPLOY_BYTES,
                    ).entries.any { isExecutableConfigPath(it.relPath) }
                }.getOrDefault(false)
            }
            if (!isAdded) return@launch

            if (hasWorkflows && !includeWorkflows) {
                AlertDialog.Builder(ctx)
                    .setTitle("Workflow files found")
                    .setMessage(
                        "This project contains .github/workflows files. Turn on " +
                            "'Include workflow files' under Deploy & folder options if you want to push them.",
                    )
                    .setPositiveButton("OK", null)
                    .show()
                return@launch
            }

            if (defaultBranch != null && target.branch == defaultBranch) {
                AlertDialog.Builder(ctx)
                    .setTitle("${target.owner}/${target.repo}-এ পুশ করবেন?")
                    .setMessage(
                        "'${target.branch}' এই রিপোজিটরির ডিফল্ট ব্রাঞ্চ। পুশ করলে ব্রাঞ্চের ফাইলগুলো এই প্রজেক্টের ফাইল দিয়ে আপডেট হবে।",
                    )
                    .setPositiveButton("হ্যাঁ, পুশ করুন") { _, _ ->
                        executePush(
                            target = target,
                            root = root,
                            commitMsg = msg,
                            confirmDefaultBranch = true,
                            confirmExec = includeWorkflows,
                        )
                    }
                    .setNegativeButton("না", null)
                    .show()
            } else {
                executePush(
                    target = target,
                    root = root,
                    commitMsg = msg,
                    confirmDefaultBranch = false,
                    confirmExec = includeWorkflows,
                )
            }
        }
    }

    private fun executePush(
        target: GitHubDeployTarget,
        root: File,
        commitMsg: String,
        confirmDefaultBranch: Boolean,
        confirmExec: Boolean,
    ) {
        val ctx = context ?: return
        pushing = true
        renderBody()

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (result, snapshotShas) = withContext(Dispatchers.IO) {
                    val deployer = ProjectDeployer(ctx.applicationContext, root)
                    val res = deployer.deployToGitHubPages(
                        owner = target.owner,
                        repo = target.repo,
                        branch = target.branch,
                        sourceSubdir = sourceSubdir,
                        createRepoIfMissing = false,
                        confirmPublicRepo = false,
                        confirmReplaceDefaultBranch = confirmDefaultBranch,
                        confirmExecutableConfig = confirmExec,
                        commitMessage = commitMsg,
                        enablePages = enablePages,
                    )
                    val hashes = if (res is DeployResult.GitHubSynced ||
                        res is DeployResult.GitHubPagesDeployed
                    ) {
                        val src = resolveDiffRoot(root, sourceSubdir)
                        val scan = scanProjectTree(
                            rootDir = src,
                            includeSecrets = false,
                            skippedDirNames = if (sourceSubdir == null) {
                                ProjectFiles.SKIPPED_DIRS
                            } else {
                                ProjectFiles.SKIPPED_DIRS - "dist"
                            },
                            maxFiles = ProjectDeployer.MAX_DEPLOY_FILES,
                            maxTotalBytes = ProjectDeployer.MAX_DEPLOY_BYTES,
                        )
                        val map = LinkedHashMap<String, String>(scan.entries.size)
                        for (e in scan.entries) {
                            computeGitBlobSha1(e.file, e.sizeBytes)?.let { map[e.relPath] = it }
                        }
                        map
                    } else {
                        emptyMap()
                    }
                    res to hashes
                }
                if (!isAdded) return@launch
                pushing = false

                when (result) {
                    is DeployResult.GitHubSynced, is DeployResult.GitHubPagesDeployed -> {
                        val commitSha = (result as? DeployResult.GitHubSynced)?.commitSha
                            ?: (result as? DeployResult.GitHubPagesDeployed)?.commitSha
                        val openUrl = (result as? DeployResult.GitHubPagesDeployed)?.url
                            ?: (result as? DeployResult.GitHubSynced)?.repoUrl
                        val now = System.currentTimeMillis()
                        val newMeta = GitHubSyncMetadata(
                            targetKey = gitHubSyncTargetKey(
                                target.owner, target.repo, target.branch, sourceSubdir,
                            ),
                            lastSyncedAtMs = now,
                            lastCommitSha = commitSha,
                            enablePages = enablePages,
                            sourceSubdir = sourceSubdir,
                            commitMessage = commitMsg,
                            syncedBlobShas = snapshotShas,
                        )
                        syncMeta = newMeta
                        settingsStore.setGitHubTarget(sessionId, target)
                        settingsStore.setGitHubSyncState(sessionId, newMeta)
                        currentDiff = GitHubSyncDiff(
                            changes = emptyList(),
                            currentBlobShas = snapshotShas,
                            truncated = false,
                        )
                        (activity as? GitHubSyncHost)?.onGitHubSynced()
                        renderBody()

                        AlertDialog.Builder(ctx)
                            .setTitle("GitHub sync complete")
                            .setMessage(result.message)
                            .setPositiveButton("OK", null)
                            .apply {
                                if (openUrl != null) {
                                    setNeutralButton(
                                        if (result is DeployResult.GitHubPagesDeployed) "Open live site"
                                        else "Open on GitHub",
                                    ) { _, _ -> openExternalUrl(openUrl) }
                                }
                            }
                            .show()
                    }
                    is DeployResult.NeedsSetup -> {
                        renderBody()
                        AlertDialog.Builder(ctx)
                            .setTitle("Setup needed")
                            .setMessage("${result.message}\n\n${result.setupHint}")
                            .setPositiveButton("OK", null)
                            .show()
                    }
                    else -> {
                        renderBody()
                        AlertDialog.Builder(ctx)
                            .setTitle("Push failed")
                            .setMessage(result.message)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isAdded) {
                    pushing = false
                    renderBody()
                    toast("Push failed: ${redactSecrets(e.message ?: "unknown error")}")
                }
            }
        }
    }

    // --------------------------------------------------------- Info & Helpers

    private fun showSyncInfoDialog() {
        val ctx = context ?: return
        val target = linkedTarget
        val meta = syncMeta
        val msg = buildString {
            if (target != null) {
                append("Repository: ${target.owner}/${target.repo}\n")
                append("Branch: ${target.branch}\n")
                append("Folder: ${sourceSubdir?.let { "$it/" } ?: "Project root (/)"}\n")
                if (enablePages) {
                    append("Pages URL: ${ProjectDeployer.pagesUrl(target.owner, target.repo)}\n")
                }
            } else {
                append("No repository linked yet.\n")
            }
            if (meta != null) {
                append("Last synced: ${formatLastSynced(meta.lastSyncedAtMs)}\n")
                meta.lastCommitSha?.let { append("Last commit: ${it.take(7)}\n") }
            }
            append("\nSecret files (.env, keys, credentials) and files containing API tokens are automatically excluded before pushing.")
        }
        AlertDialog.Builder(ctx)
            .setTitle("GitHub sync details")
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun resolveDiffRoot(root: File, subdir: String?): File {
        if (subdir.isNullOrBlank()) return root.canonicalFile
        val sub = File(root.canonicalFile, subdir)
        return if (sub.isDirectory) sub.canonicalFile else root.canonicalFile
    }

    private fun computeGitBlobSha1(file: File, expectedSize: Long): String? {
        return try {
            val md = MessageDigest.getInstance("SHA-1")
            md.update("blob $expectedSize\u0000".toByteArray(Charsets.US_ASCII))
            val buf = ByteArray(32 * 1024)
            var total = 0L
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > ProjectDeployer.MAX_DEPLOY_FILE_BYTES) return null
                    md.update(buf, 0, read)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun formatLastSynced(tsMs: Long): String {
        if (tsMs <= 0L) return "Never synced"
        val fmt = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())
        return "Last synced ${fmt.format(Date(tsMs))}"
    }

    private fun sectionLabel(
        ctx: Context,
        label: String,
        topMarginDp: Int = 0,
    ): TextView = TextView(ctx).apply {
        text = label
        textSize = 14f
        setTextColor(color(R.color.text_secondary))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(topMarginDp)
            bottomMargin = dp(8)
        }
    }

    private fun hairlineDivider(ctx: Context, topMarginDp: Int = 0): View = View(ctx).apply {
        setBackgroundColor(color(R.color.divider))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(1).coerceAtLeast(1),
        ).apply { topMargin = dp(topMarginDp) }
    }

    private fun pillDrawable(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    private fun openExternalUrl(url: String) {
        val ctx = context ?: return
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                if (ctx !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            toast("No browser found")
        }
    }

    private fun color(resId: Int): Int = ContextCompat.getColor(requireContext(), resId)

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        context?.let { Toast.makeText(it, message, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val ARG_SESSION_ID = "session_id"
        private const val ARG_PROJECT_NAME = "project_name"

        fun newInstance(sessionId: String, projectName: String): GitHubSyncDialogFragment =
            GitHubSyncDialogFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_SESSION_ID, sessionId)
                    putString(ARG_PROJECT_NAME, projectName)
                }
            }
    }
}
