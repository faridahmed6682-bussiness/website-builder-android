package com.farid.websitebuilder.ui

import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.farid.websitebuilder.R
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Project file tree: tapping a folder expands/collapses it; tapping a
 * text file opens it in the editor, where it can be saved.
 *
 * Host usage:
 *   FilesFragment.newInstance(projectDir.absolutePath)
 * Per-chat switching: call [setProjectDir] with the incoming chat's
 * project folder; an unsaved editor draft is stashed per file (never
 * silently dropped, never shown under another chat) and restored when
 * that file is reopened.
 * [ARG_PROJECT_DIR] may be an absolute path under a `projects/` folder in
 * the app sandbox (filesDir / cacheDir / external files dir) or a bare
 * project id / relative path, resolved under filesDir/projects/. Anything
 * else is refused — in particular the sandbox root itself, which would
 * expose shared_prefs/, the cookie vault and chat history (audit A5) —
 * for the root, every listed entry, and again before reading/writing.
 * With no argument the default is filesDir/projects/current, else the first
 * project folder under filesDir/projects/.
 */
class FilesFragment : Fragment() {

    /** Precomputed on IO so row binding does zero filesystem work. */
    private data class Row(
        val file: File,
        val depth: Int,
        val expanded: Boolean,
        val name: String = file.name,
        val isDirectory: Boolean = false,
        val sizeBytes: Long = 0L,
        val isProtected: Boolean = false,
        val canonicalPath: String = "",
        val isTruncationNote: Boolean = false,
    )

    private var listView: ListView? = null
    private var emptyView: TextView? = null
    private var pathView: TextView? = null
    private var editorPanel: View? = null
    private var editorTitle: TextView? = null
    private var editor: EditText? = null
    private var btnSave: Button? = null

    private var rootDir: File? = null
    // Per-chat override set via setProjectDir(); wins over the argument.
    private var projectDirOverride: String? = null
    private var hasProjectDirOverride = false

    private fun effectiveProjectArg(): String? =
        if (hasProjectDirOverride) projectDirOverride
        else arguments?.getString(ARG_PROJECT_DIR)
    private val expandedDirs = mutableSetOf<String>()
    private var rows: List<Row> = emptyList()
    private val adapter = TreeAdapter()

    private var editingFile: File? = null
    // Baseline the editor opened against. Null = no readable disk
    // version is known (deleted / non-UTF-8 / oversize at the last
    // conflict check, or a stashed draft whose baseline was dropped
    // to cap memory): a save then conflicts against any readable
    // disk content, but a still-missing disk version lets the
    // Bengali conflict card's positive button re-baseline and
    // recreate instead of conflicting forever (wave-3 M).
    private var originalContent: String? = null
    private var editorDraft: String? = null
    private var loadingEditor = false
    // True while a save write is in flight (pass-4 M6): typing
    // during the write must not re-enable Save and race a second
    // temp+rename against the first.
    private var saving = false
    // Bumped on every open/close/root switch so a slow background read
    // can never overwrite a newer editor (or another chat's editor).
    private var loadGeneration = 0
    // Unsaved drafts stashed on chat switch, by canonical file path:
    // path -> (content on disk when stashed, or null when that
    // baseline was dropped/unknown, draft text). The baseline is
    // restored with the draft so a disk change made while stashed
    // still conflicts on save instead of being silently overwritten.
    // LRU (access-ordered), capped in trimDraftStash: unbounded stash
    // retained tens of MB across chats on a 4GB phone.
    private val draftStash =
        LinkedHashMap<String, Pair<String?, String>>(16, 0.75f, true)
    @Volatile
    private var treeGeneration = 0
    // Conflated single-thread tree walk (pass-3 M5): expand/collapse
    // taps and refreshes coalesce into one running walk + the
    // newest pending request instead of a raw Thread per rebuild.
    private data class TreeRequest(
        val root: File?,
        val generation: Int,
        val expandedSnapshot: Set<String>,
    )
    private val treeLock = Any()
    private var treeExecutor: ExecutorService? = null
    private var treeRunning = false
    private var pendingTreeRequest: TreeRequest? = null
    private var viewDestroyed = false
    // True when editingFile came from savedInstanceState (process
    // death): originalContent is unknown and must be re-read.
    private var restoredEditorPending = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_files, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        synchronized(treeLock) { viewDestroyed = false }
        listView = view.findViewById(R.id.listFiles)
        emptyView = view.findViewById(R.id.tvFilesEmpty)
        pathView = view.findViewById(R.id.tvCurrentPath)
        editorPanel = view.findViewById(R.id.editorPanel)
        editorTitle = view.findViewById(R.id.tvEditorTitle)
        editor = view.findViewById(R.id.etEditor)
        btnSave = view.findViewById(R.id.btnSave)

        if (savedInstanceState != null &&
            savedInstanceState.containsKey(STATE_PROJECT_DIR)
        ) {
            hasProjectDirOverride = true
            projectDirOverride = savedInstanceState.getString(STATE_PROJECT_DIR)
        }
        if (savedInstanceState != null && editingFile == null) {
            savedInstanceState.getString(STATE_EDITING_PATH)?.let { path ->
                editingFile = File(path)
                editorDraft = savedInstanceState.getString(STATE_EDITOR_DRAFT)
                originalContent = null
                restoredEditorPending = true
            }
        }
        rootDir = resolveProjectDir(effectiveProjectArg())

        listView?.adapter = adapter
        listView?.setOnItemClickListener { _, _, position, _ ->
            rows.getOrNull(position)?.let { onRowClicked(it) }
        }
        view.findViewById<Button>(R.id.btnFilesGitHub)?.setOnClickListener {
            activity?.let { act -> GitHubSyncUi.showFromHost(act) }
        }
        view.findViewById<Button>(R.id.btnRefresh).setOnClickListener { refresh() }
        view.findViewById<Button>(R.id.btnCollapseAll).setOnClickListener {
            expandedDirs.clear()
            rebuildRows()
        }
        btnSave?.setOnClickListener { saveEditingFile() }
        view.findViewById<Button>(R.id.btnCloseEditor).setOnClickListener {
            confirmDiscardIfDirty { closeEditor() }
        }
        editor?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!loadingEditor) updateSaveEnabled()
            }
        })

        refresh()
        // View recreation (font-scale change / process death) while
        // editing: rebuildRows() hides the list because editingFile is
        // set, but the fresh layout has editorPanel GONE — that left a
        // blank tab. Restore the editor with its unsaved draft.
        val pendingFile = editingFile
        if (pendingFile != null &&
            (!isInsideRoot(pendingFile) || isProtectedEnvFile(pendingFile))
        ) {
            // Restored editor points outside this chat's project (or at a
            // protected .env file, e.g. saved by an older version): drop it.
            editingFile = null
            editorDraft = null
            restoredEditorPending = false
            rebuildRows()
        } else if (pendingFile != null && restoredEditorPending) {
            // Process death: re-read from disk, then overlay the saved
            // draft (capped in onSaveInstanceState) if there was one.
            val draft = editorDraft
            editingFile = null
            editorDraft = null
            restoredEditorPending = false
            rebuildRows()
            openInEditor(pendingFile, restoreDraft = draft)
        } else editingFile?.let { file ->
            editorTitle?.text = relativePath(file)
            loadingEditor = true
            editor?.setText(editorDraft ?: originalContent ?: "")
            loadingEditor = false
            editorPanel?.visibility = View.VISIBLE
            listView?.visibility = View.GONE
            emptyView?.visibility = View.GONE
            updateSaveEnabled()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (hasProjectDirOverride) {
            outState.putString(STATE_PROJECT_DIR, projectDirOverride)
        }
        val file = editingFile ?: return
        // Never persist a protected .env file's path/draft in saved state.
        if (isProtectedEnvFile(file)) return
        outState.putString(STATE_EDITING_PATH, file.canonicalPath)
        // Only the unsaved draft, and only when small: saved state has
        // a ~1 MB process-wide budget and originalContent (re-readable
        // from disk) plus a 512 KB draft would risk
        // TransactionTooLargeException on process death.
        val draft = editor?.text?.toString() ?: editorDraft
        if (draft != null && draft != originalContent &&
            draft.length <= MAX_SAVED_DRAFT_CHARS
        ) {
            outState.putString(STATE_EDITOR_DRAFT, draft)
        }
    }

    override fun onDestroyView() {
        synchronized(treeLock) {
            viewDestroyed = true
            pendingTreeRequest = null
            treeExecutor?.shutdown()
            treeExecutor = null
        }
        editorDraft = editor?.text?.toString()
        listView = null
        emptyView = null
        pathView = null
        editorPanel = null
        editorTitle = null
        editor = null
        btnSave = null
        super.onDestroyView()
    }

    /**
     * Per-chat hook: point the file list at [path] (the incoming
     * chat's project folder). An open editor's unsaved draft is
     * stashed, not dropped and not carried into the other chat.
     */
    fun setProjectDir(path: String?) {
        if (hasProjectDirOverride && projectDirOverride == path) {
            refresh()
            return
        }
        hasProjectDirOverride = true
        projectDirOverride = path
        if (context == null) {
            // Applied on view creation; make sure no stale editor from
            // the previous chat is restored under the new root.
            stashDraftAndCloseEditor()
            rootDir = null
            return
        }
        refresh()
    }

    /** Re-reads the tree from disk; call after the agent rewrites files. */
    fun refresh() {
        if (context == null) return // detached: keep state for re-attach
        val newRoot = resolveProjectDir(effectiveProjectArg())
        if (rootDir?.canonicalPath != newRoot?.canonicalPath &&
            editingFile != null
        ) {
            // Root changed under an open editor (chat switch): stash
            // the draft and close rather than saving into the wrong
            // project or showing one chat's file in another.
            stashDraftAndCloseEditor()
        }
        rootDir = newRoot
        // Pass-4 L7: expanded paths from other chats/projects must
        // not accumulate forever (or resurrect when a path is
        // reused by different content).
        val newRootPath = newRoot?.canonicalPath
        if (newRootPath == null) {
            expandedDirs.clear()
        } else {
            expandedDirs.retainAll {
                it == newRootPath ||
                    it.startsWith(newRootPath + File.separator)
            }
        }
        pathView?.text = rootDir?.let { "Project: ${it.name}" }
            ?: "Project folder not found"
        rebuildRows()
    }

    // ---- Tree ---------------------------------------------------------------

    private fun rebuildRows() {
        val request = TreeRequest(
            root = rootDir,
            generation = ++treeGeneration,
            expandedSnapshot = expandedDirs.toSet(),
        )
        // Visibility now; rows arrive from IO (tree walk off main).
        // Previous rows stay visible until the new walk lands.
        listView?.visibility = if (editingFile != null) View.GONE else View.VISIBLE
        if (editingFile == null) emptyView?.visibility = View.GONE
        val executor = synchronized(treeLock) {
            when {
                viewDestroyed -> return
                treeRunning -> {
                    pendingTreeRequest = request
                    return
                }
                else -> {
                    treeRunning = true
                    treeExecutor?.takeUnless { it.isShutdown }
                        ?: Executors.newSingleThreadExecutor { runnable ->
                            Thread(runnable, "files-tree")
                                .apply { isDaemon = true }
                        }.also { treeExecutor = it }
                }
            }
        }
        try {
            executor.execute { runTreeRequest(request) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(treeLock) { treeRunning = false }
        }
    }

    private fun runTreeRequest(request: TreeRequest) {
        val root = request.root
        val built = if (root != null && root.isDirectory) {
            val out = mutableListOf<Row>()
            val truncated = booleanArrayOf(false)
            appendChildren(
                root, root, depth = 0, out,
                ancestors = emptySet(),
                expandedSnapshot = request.expandedSnapshot,
                truncated = truncated,
                generation = request.generation,
            )
            if (truncated[0] &&
                request.generation == treeGeneration
            ) {
                out.add(
                    Row(
                        file = root,
                        depth = 0,
                        expanded = false,
                        name = "More files exist — showing a " +
                            "shortened list",
                        isTruncationNote = true,
                    ),
                )
            }
            out
        } else {
            emptyList()
        }
        listView?.post {
            if (request.generation != treeGeneration) return@post
            rows = built
            adapter.notifyDataSetChanged()
            val showEmpty = rows.isEmpty() && editingFile == null
            emptyView?.visibility =
                if (showEmpty) View.VISIBLE else View.GONE
            listView?.visibility =
                if (editingFile != null) View.GONE else View.VISIBLE
        }
        // Conflation: run only the newest pending request, if any.
        val next = synchronized(treeLock) {
            val pending = pendingTreeRequest
            pendingTreeRequest = null
            if (pending == null || viewDestroyed) treeRunning = false
            pending?.takeUnless { viewDestroyed }
        }
        if (next != null) {
            val executor = synchronized(treeLock) {
                if (viewDestroyed) {
                    treeRunning = false
                    return
                }
                treeExecutor?.takeUnless { it.isShutdown }
                    ?: Executors.newSingleThreadExecutor { runnable ->
                        Thread(runnable, "files-tree")
                            .apply { isDaemon = true }
                    }.also { treeExecutor = it }
            }
            try {
                executor.execute { runTreeRequest(next) }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                synchronized(treeLock) { treeRunning = false }
            }
        }
    }

    private fun appendChildren(
        root: File,
        dir: File,
        depth: Int,
        out: MutableList<Row>,
        ancestors: Set<String>,
        expandedSnapshot: Set<String>,
        truncated: BooleanArray,
        generation: Int,
    ) {
        // Superseded by a newer rebuild: abandon this walk early
        // instead of finishing a tree nobody will render.
        if (generation != treeGeneration) return
        // Depth cap + ancestor set: a symlinked dir pointing at an
        // ancestor (still inside the root) would otherwise recurse
        // exponentially until MAX_ROWS.
        if (depth > MAX_DEPTH) {
            truncated[0] = true
            return
        }
        if (out.size >= MAX_ROWS) {
            truncated[0] = true
            return
        }
        val dirPath = dir.canonicalPath
        if (dirPath in ancestors) return
        val children = dir.listFiles()
            ?.filter {
                // Pass-4 L7: abandon a superseded walk inside the
                // per-child canonical filter, not only at entry —
                // one huge directory otherwise pays full cost.
                if (generation != treeGeneration) return@filter false
                // Same heavy/VCS dirs the agent's list_files skips
                // (node_modules alone would fill MAX_ROWS and hide the
                // project's own files); dist/ stays visible so a built
                // site can be inspected. Atomic-write temp files are
                // not project files.
                // Pass-5 L3: a symlinked dir with an innocent name
                // pointing at .git/node_modules must not list its
                // contents — check the canonical name too.
                !(it.isDirectory && (it.name in SKIPPED_UI_DIRS ||
                    it.canonicalFile.name in SKIPPED_UI_DIRS)) &&
                    !isTempFile(it.name) && isInside(root, it)
            }
            ?.sortedWith(
                compareByDescending<File> { it.isDirectory }
                    .thenBy { it.name.lowercase() }
            )
            ?: return
        for (child in children) {
            if (generation != treeGeneration) return
            if (out.size >= MAX_ROWS) {
                truncated[0] = true
                return
            }
            val childPath = child.canonicalPath
            val isDir = child.isDirectory
            val expanded = isDir && childPath in expandedSnapshot
            out.add(
                Row(
                    file = child,
                    depth = depth,
                    expanded = expanded,
                    name = child.name,
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else child.length(),
                    isProtected = !isDir && isProtectedEnvFile(child),
                    canonicalPath = childPath,
                ),
            )
            if (expanded) {
                appendChildren(
                    root, child, depth + 1, out, ancestors + dirPath,
                    expandedSnapshot, truncated, generation,
                )
            }
        }
    }

    private fun onRowClicked(row: Row) {
        if (row.isTruncationNote) return
        val file = row.file
        if (!isInsideRoot(file)) {
            toast("Files outside the project can't be opened.")
            return
        }
        if (row.isDirectory) {
            val path = row.canonicalPath.ifBlank { file.canonicalPath }
            if (!expandedDirs.remove(path)) expandedDirs.add(path)
            rebuildRows()
        } else if (isProtectedEnvFile(file)) {
            toast("This is a protected secret file — it can't be opened or edited here.")
        } else {
            confirmDiscardIfDirty { openInEditor(file) }
        }
    }

    private inner class TreeAdapter : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Row = rows[position]
        override fun getItemId(position: Int): Long =
            rows[position].canonicalPath.hashCode().toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = rows[position]
            val textView = (convertView as? TextView) ?: TextView(parent.context).apply {
                gravity = Gravity.CENTER_VERTICAL
                textSize = 14f
                val density = resources.displayMetrics.density
                minHeight = (48 * density).toInt()
                background = context.obtainStyledAttributes(
                    intArrayOf(android.R.attr.selectableItemBackground)
                ).let { attrs ->
                    val drawable = attrs.getDrawable(0)
                    attrs.recycle()
                    drawable
                }
            }
            textView.maxLines = 1
            textView.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            val density = textView.resources.displayMetrics.density
            val basePadH = (14 * density).toInt()
            val basePadV = (10 * density).toInt()
            // Cap indent so deep trees still fit a 360dp screen.
            val indentDepth = row.depth.coerceAtMost(6)
            textView.setPadding(
                basePadH + (indentDepth * 20 * density).toInt(),
                basePadV, basePadH, basePadV
            )
            val ctx = textView.context
            textView.setTypeface(
                null,
                if (row.isDirectory) android.graphics.Typeface.BOLD
                else android.graphics.Typeface.NORMAL,
            )
            textView.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    when {
                        row.isTruncationNote -> R.color.text_hint
                        row.isDirectory -> R.color.primary
                        row.isProtected -> R.color.warning
                        else -> R.color.text_primary
                    },
                ),
            )
            textView.text = when {
                row.isTruncationNote -> "… " + row.name
                row.isDirectory ->
                    (if (row.expanded) "▾ " else "▸ ") + row.name + "/"
                row.isProtected ->
                    // Shown so the user knows it exists, marked
                    // protected: tapping explains, never opens.
                    "🔒 " + row.name + "  ·  " + formatSize(row.sizeBytes) +
                        " · protected"
                else ->
                    "• " + row.name + "  ·  " + formatSize(row.sizeBytes)
            }
            return textView
        }
    }

    private fun formatSize(bytes: Long): String =
        when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "${bytes / 1024} KB"
            else -> String.format(
                java.util.Locale.US, "%.1f MB",
                bytes / (1024.0 * 1024.0),
            )
        }

    // ---- Editor -------------------------------------------------------------

    private fun openInEditor(file: File, restoreDraft: String? = null) {
        if (!isInsideRoot(file) || !file.isFile) {
            toast("Couldn't open the file.")
            return
        }
        if (isProtectedEnvFile(file)) {
            toast("This is a protected secret file — it can't be opened or edited here.")
            return
        }
        if (!isTextFile(file)) {
            toast("This isn't a text file, so it can't be edited here.")
            return
        }
        if (file.length() > MAX_EDIT_BYTES) {
            toast("This file is too large to edit here.")
            return
        }
        val generation = ++loadGeneration
        val rootAtStart = rootDir?.canonicalPath
        Thread {
            val content = readTextBounded(file)
            view?.post {
                // A newer tap / close / chat switch supersedes this
                // read; never let it overwrite the current editor.
                if (generation != loadGeneration ||
                    rootDir?.canonicalPath != rootAtStart
                ) {
                    return@post
                }
                if (isProtectedEnvFile(file)) {
                    // Swapped for a symlink to a secret while reading.
                    toast("This is a protected secret file — it can't be opened or edited here.")
                } else if (content == null) {
                    toast("Couldn't read the file (not UTF-8 text, or too large).")
                } else {
                    // A draft stashed on chat switch comes back WITH
                    // its stash-time baseline (wave-3 M): if the file
                    // changed on disk meanwhile, the draft still wins
                    // on screen, but saving conflicts against the new
                    // disk version instead of silently overwriting a
                    // change the user never saw.
                    val stashed = draftStash.remove(file.canonicalPath)
                    val (baseline, shown) =
                        resolveEditorOpen(content, stashed, restoreDraft)
                    editingFile = file
                    originalContent = baseline
                    editorDraft = null
                    loadingEditor = true
                    editor?.setText(shown)
                    editor?.setSelection(0)
                    loadingEditor = false
                    editorTitle?.text = relativePath(file)
                    editorPanel?.visibility = View.VISIBLE
                    listView?.visibility = View.GONE
                    emptyView?.visibility = View.GONE
                    updateSaveEnabled()
                }
            }
        }.start()
    }

    /**
     * Bounded strict-UTF-8 read: the length check in [openInEditor]
     * races a concurrent agent write, and lenient decoding would
     * silently mangle non-UTF-8 bytes that a later save then destroys.
     */
    private fun readTextBounded(
        file: File,
        maxBytes: Long = MAX_EDIT_BYTES,
    ): String? = readTextBoundedFile(file, maxBytes)

    private fun saveEditingFile() {
        if (saving) return
        val file = editingFile ?: return
        val content = editor?.text?.toString() ?: return
        if (!isInsideRoot(file)) {
            toast("Can't save outside the project.")
            return
        }
        if (isProtectedEnvFile(file)) {
            toast("This is a protected secret file — it can't be saved here.")
            return
        }
        if (content.toByteArray(Charsets.UTF_8).size > MAX_SAVE_BYTES) {
            toast("The file has become too large and can't be saved.")
            return
        }
        // Baseline the editor was opened against (slice M): if the
        // agent rewrote the file on disk meanwhile, saving must not
        // silently overwrite that newer version.
        val baseline = originalContent
        saving = true
        btnSave?.isEnabled = false
        Thread {
            var conflictDisk: String? = null
            var conflict = false
            val ok = try {
                writeAtomically(file, content, baseline)
                true
            } catch (e: SaveConflictException) {
                conflict = true
                conflictDisk = e.currentDisk
                false
            } catch (_: Exception) {
                false
            }
            // Main looper, not view.post: a destroyed view would
            // never run the runnable and `saving` would stick.
            Handler(Looper.getMainLooper()).post {
                saving = false
                // The editor may have been closed / switched to another
                // file while saving; only the still-open same file gets
                // its baseline updated.
                val stillOpen =
                    editingFile?.canonicalPath == file.canonicalPath
                if (conflict) {
                    // Nothing was written; the draft stays on screen.
                    // Overwriting/recreating is destructive, so the
                    // decision is a Bengali card, never an English
                    // toast arming a repeat Save tap: the baseline
                    // is NOT touched here. Only the dialog's
                    // positive Bengali button re-baselines onto the
                    // disk version (including null: deleted /
                    // non-UTF-8 / oversize) and re-saves; cancel /
                    // dismiss keeps the old baseline, so the next
                    // Save tap conflicts and asks again instead of
                    // silently overwriting (wave-3 M save trap,
                    // Bengali destructive-card rule). A normal,
                    // non-conflicting save stays cardless.
                    if (stillOpen) {
                        showSaveConflictDialog(file, content, conflictDisk)
                    } else {
                        // Editor closed/switched mid-save: no card
                        // for a file that is not open, and no
                        // re-baseline — the stashed draft keeps its
                        // old baseline and asks on its next save.
                        toast("The file changed on disk — it was not saved.")
                    }
                    rebuildRows()
                } else if (ok) {
                    if (stillOpen) originalContent = content
                    // Pass-5 M5: only drop the stash when it still
                    // holds exactly what was saved. A newer draft
                    // stashed by a chat switch during the write is
                    // preserved, re-baselined onto the saved content.
                    val path = file.canonicalPath
                    val remaining = stashAfterSave(draftStash[path], content)
                    if (remaining == null) {
                        draftStash.remove(path)
                    } else {
                        draftStash[path] = remaining
                    }
                    toast(
                        if (remaining != null) {
                            "Saved — the newer draft has been kept."
                        } else {
                            "Saved."
                        },
                    )
                    rebuildRows()
                } else {
                    toast("Couldn't save.")
                }
                updateSaveEnabled()
            }
        }.start()
    }

    /**
     * Bengali destructive card for a save conflict: the disk
     * version moved under the open editor and nothing was
     * written. Positive = overwrite (or recreate, when the disk
     * version is gone/unreadable) with the draft; negative =
     * cancel and keep editing the draft against the old baseline;
     * neutral = throw the draft away and reload the disk version
     * (or close, when there is no disk version to reload). The
     * baseline moves only inside these explicit choices — never
     * on conflict detection, cancel, or dismiss.
     */
    private fun showSaveConflictDialog(
        file: File,
        content: String,
        conflictDisk: String?,
    ) {
        val ctx = context ?: return
        val activity = ctx as? android.app.Activity
        if (activity != null &&
            (activity.isFinishing || activity.isDestroyed)
        ) {
            // No card can be shown; baseline stays put, so the
            // next Save tap conflicts and asks again.
            return
        }
        // The editor may have been closed/switched (chat switch)
        // while the card was up: only act on the still-open same
        // file with the same draft the card was shown for.
        fun stillSameDraft(): Boolean =
            editingFile?.canonicalPath == file.canonicalPath &&
                editor?.text?.toString() == content
        AlertDialog.Builder(ctx)
            .setTitle(
                if (conflictDisk == null) {
                    "ফাইলটি ডিস্কে নেই"
                } else {
                    "ফাইলটি ডিস্কে বদলে গেছে"
                },
            )
            .setMessage(
                if (conflictDisk == null) {
                    "ফাইলটি ডিস্ক থেকে ডিলিট হয়ে গেছে বা পড়া " +
                        "যাচ্ছে না, তাই সেভ করা হয়নি। আপনার " +
                        "ড্রাফ্ট দিয়ে ফাইলটি আবার তৈরি করবেন? " +
                        "বাতিল করলে ড্রাফ্ট এখানেই থাকবে; বন্ধ " +
                        "করলে ড্রাফ্ট ফেলে দেওয়া হবে।"
                } else {
                    "আপনি এডিট করার সময় ফাইলটি ডিস্কে বদলে " +
                        "গেছে, তাই সেভ করা হয়নি। আপনার ড্রাফ্ট " +
                        "দিয়ে ডিস্কের নতুন লেখাটি ওভাররাইট " +
                        "করবেন? ওভাররাইট করলে ডিস্কের লেখাটি " +
                        "মুছে যাবে। বাতিল করলে আপনার ড্রাফ্ট " +
                        "এখানেই থাকবে; রিলোড করলে ড্রাফ্ট ফেলে " +
                        "ডিস্কের লেখাটি আসবে।"
                },
            )
            .setPositiveButton(
                if (conflictDisk == null) {
                    "হ্যাঁ, আবার তৈরি করুন"
                } else {
                    "হ্যাঁ, ওভাররাইট করুন"
                },
            ) { _, _ ->
                if (stillSameDraft()) {
                    // The explicit Bengali decision: re-baseline
                    // onto the disk version the card described,
                    // then save. writeAtomically re-checks, so a
                    // disk change since the card conflicts and
                    // asks again instead of being overwritten.
                    originalContent = conflictDisk
                    saveEditingFile()
                }
            }
            .setNegativeButton("না, বাতিল করুন", null)
            .setNeutralButton(
                if (conflictDisk == null) {
                    "বন্ধ করুন"
                } else {
                    "ডিস্কেরটি রিলোড করুন"
                },
            ) { _, _ ->
                if (stillSameDraft()) {
                    if (conflictDisk == null) {
                        closeEditor()
                    } else {
                        originalContent = conflictDisk
                        draftStash.remove(file.canonicalPath)
                        loadingEditor = true
                        editor?.setText(conflictDisk)
                        editor?.setSelection(0)
                        loadingEditor = false
                        updateSaveEnabled()
                    }
                }
            }
            .show()
    }

    /** Disk no longer matches the editor baseline; nothing written. */
    private class SaveConflictException(
        val currentDisk: String?,
    ) : Exception("save conflict")

    /**
     * Writes via a temp file in the same folder, then renames over
     * the CANONICAL target (pass-5 L3): saving a file reached
     * through a symlink must update the real file and keep the
     * link, not rename over the link itself and silently fork the
     * content. Refuses (SaveConflictException) when the disk no
     * longer matches [baseline], the content the editor opened.
     */
    private fun writeAtomically(
        file: File,
        content: String,
        baseline: String?,
    ) {
        val target = file.canonicalFile
        val parent = target.parentFile
            ?: throw IllegalStateException("no parent dir")
        if (!isInsideRoot(parent) || !isInsideRoot(target)) {
            throw IllegalStateException("outside project")
        }
        if (isProtectedEnvFile(target)) {
            throw IllegalStateException("protected target")
        }
        // Conflict check (slice M): the file must still hold exactly
        // what the editor opened. A deleted / non-UTF-8 / oversize
        // disk version reads as null and also conflicts — unless the
        // baseline is already null, which only the Bengali conflict
        // card's positive button (or a dropped stash baseline) sets:
        // that explicit choice is the overwrite/recreate decision.
        // The read bound is MAX_SAVE_BYTES, not the smaller edit
        // bound (wave-3 M): the editor may legitimately save a file
        // grown past MAX_EDIT_BYTES up to MAX_SAVE_BYTES, and
        // re-reading that saved file with the edit bound returned
        // null, trapping every later save in a false conflict.
        val currentDisk = if (target.isFile) {
            readTextBounded(target, MAX_SAVE_BYTES)
        } else {
            null
        }
        if (filesSaveConflict(currentDisk, baseline)) {
            throw SaveConflictException(currentDisk)
        }
        if (target.exists() && !target.isFile) {
            // Replaced by a directory/other node: never delete it to
            // recreate the file.
            throw IllegalStateException("target is not a file")
        }
        if (!parent.isDirectory) {
            // Card-approved recreate after the folder was deleted too.
            // Parent/target canonical paths were checked inside the
            // root above; re-check after creating so a swapped
            // symlink component is never written through.
            if (!parent.mkdirs() && !parent.isDirectory) {
                throw IllegalStateException("no parent dir")
            }
            if (!isInsideRoot(parent) || !isInsideRoot(target) ||
                isProtectedEnvFile(target)
            ) {
                throw IllegalStateException("outside project")
            }
        }
        // createTempFile is O_EXCL: a predictable name could be
        // pre-planted as a symlink out of the project and writeText
        // would follow it.
        val temp = File.createTempFile(".${target.name}.tmp-", ".part", parent)
        try {
            FileOutputStream(temp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (target.canExecute()) temp.setExecutable(true, false)
            // Re-check at the last moment: an agent write landing
            // while the temp file was written still conflicts
            // instead of being renamed over.
            val diskNow = if (target.isFile) {
                readTextBounded(target, MAX_SAVE_BYTES)
            } else {
                null
            }
            if (filesSaveConflict(diskNow, baseline)) {
                throw SaveConflictException(diskNow)
            }
            // Publish by rename only. The old rename-failure
            // fallback wrote straight into the live target
            // (writeText truncates first, no fsync), so a crash
            // or full disk mid-fallback destroyed the previous
            // content and left a torn file. Files.move with
            // REPLACE_EXISTING is the same atomic same-folder
            // rename; if it fails it throws and the catch below
            // removes the temp, leaving the target untouched.
            // A target swapped to a symlink/protected path since
            // the checks above is still refused, never followed
            // (pass-4 H1).
            if (target.canonicalPath != target.path ||
                isProtectedEnvFile(target)
            ) {
                throw IllegalStateException("protected target")
            }
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    /** Chat switch: keep the unsaved draft for this file, then close. */
    private fun stashDraftAndCloseEditor() {
        val file = editingFile
        val draft = editor?.text?.toString() ?: editorDraft
        if (file != null && draft != null && draft != originalContent &&
            !isProtectedEnvFile(file)
        ) {
            draftStash[file.canonicalPath] = originalContent to draft
            trimDraftStash()
        }
        closeEditor(removeStash = false)
    }

    /** Cap stash at 5 entries / ~1M chars total, evicting oldest. */
    private fun trimDraftStash() {
        fun totalChars(): Int =
            draftStash.values.sumOf { (it.first?.length ?: 0) + it.second.length }
        while (draftStash.size > MAX_STASH_ENTRIES ||
            (draftStash.size > 1 && totalChars() > MAX_STASH_CHARS)
        ) {
            val eldest = draftStash.keys.firstOrNull() ?: break
            draftStash.remove(eldest)
        }
        if (draftStash.size == 1 && totalChars() > MAX_STASH_CHARS) {
            // One huge draft: keep the draft, drop the baseline copy
            // to halve retention. Null (unknown), not "": restoring
            // "" as the baseline would fake an empty-file baseline
            // and misreport dirty/conflict state; null makes the
            // first save after restore warn before overwriting.
            val key = draftStash.keys.first()
            draftStash[key] = null to draftStash.getValue(key).second
        }
    }

    private fun closeEditor(removeStash: Boolean = true) {
        loadGeneration++ // cancel any pending open
        if (removeStash) {
            editingFile?.let { draftStash.remove(it.canonicalPath) }
        }
        editingFile = null
        originalContent = null
        editorDraft = null
        loadingEditor = true
        editor?.setText("")
        loadingEditor = false
        editorPanel?.visibility = View.GONE
        rebuildRows()
    }

    private fun isDirty(): Boolean =
        editingFile != null && editor?.text?.toString() != originalContent

    private fun updateSaveEnabled() {
        btnSave?.isEnabled = isDirty() && !saving
        val file = editingFile ?: return
        val draftLength = editor?.text?.length ?: 0
        editorTitle?.text = relativePath(file) + if (
            isDirty() && draftLength > MAX_SAVED_DRAFT_CHARS
        ) {
            "  •  Large draft — it won't survive closing the app, please save"
        } else {
            ""
        }
    }

    private fun confirmDiscardIfDirty(action: () -> Unit) {
        // Pass-5 M5: discarding/closing/opening another file while
        // a save write is in flight would let the discarded
        // content land on disk anyway. Block the exit until the
        // write settles (chat switch still stashes safely).
        if (saving) {
            toast("Saving in progress — please try again when it finishes.")
            return
        }
        if (!isDirty()) {
            action()
            return
        }
        val ctx = context ?: return
        val activity = ctx as? android.app.Activity
        if (activity != null &&
            (activity.isFinishing || activity.isDestroyed)
        ) {
            return
        }
        AlertDialog.Builder(ctx)
            .setTitle("সেভ না করা পরিবর্তন ডিলিট করবেন?")
            .setMessage(
                "আপনার পরিবর্তনগুলো সেভ করা হয়নি। " +
                    "সেগুলো ফেলে দিয়ে এগিয়ে যাবেন?",
            )
            .setPositiveButton("হ্যাঁ, ফেলে দিন") { _, _ -> action() }
            .setNegativeButton("না", null)
            .show()
    }

    private fun isTempFile(name: String): Boolean =
        name.startsWith(".") && ".tmp-" in name

    /**
     * Secret files are never editable or viewable here, whatever
     * their extension — .env-style names, key material,
     * credentials/secret/token files, and anything under .git/.
     * Canonical (pass-4 H1): a symlink with an innocent text name
     * (`notes.txt -> .env`) is protected exactly like its target,
     * in the tree row, the editor, the draft stash and saved
     * state. `.gitignore` / `.github/` stay editable.
     */
    private fun isProtectedEnvFile(file: File): Boolean {
        if (isProtectedName(file.name)) return true
        val canonical = runCatching { file.canonicalFile }.getOrNull()
            ?: return true
        if (isProtectedName(canonical.name)) return true
        val rootPath = rootDir?.canonicalPath ?: return false
        val path = canonical.path
        if (!path.startsWith(rootPath + File.separator)) return false
        val segments = path.removePrefix(rootPath + File.separator)
            .split(File.separatorChar)
        // Pass-5 L3: protect by basename (checked above for both
        // the link name and the canonical name) plus any .git
        // segment. A secret/ or credentials/ DIRECTORY no longer
        // makes every site asset under it unopenable; a data-shaped
        // secret file inside it is still caught by its basename.
        return segments.dropLast(1).any { segment ->
            segment.equals(".git", ignoreCase = true)
        }
    }

    private fun isProtectedName(rawName: String): Boolean =
        filesProtectedName(rawName)

    private fun isTextFile(file: File): Boolean {
        if (isProtectedEnvFile(file)) return false
        val ext = file.extension.lowercase()
        if (ext.isEmpty()) return file.name.lowercase() in TEXT_FILENAMES
        return ext in TEXT_EXTENSIONS
    }

    private fun relativePath(file: File): String {
        val root = rootDir ?: return file.name
        val rootPath = root.canonicalPath
        val path = file.canonicalPath
        return if (path.startsWith(rootPath + File.separator)) {
            path.removePrefix(rootPath + File.separator)
        } else {
            file.name
        }
    }

    private fun toast(message: String) {
        context?.let { Toast.makeText(it, message, Toast.LENGTH_SHORT).show() }
    }

    // ---- Sandbox / path-traversal guard ------------------------------------

    /** Only `<sandbox>/projects/<project>/...` may ever be a project root. */
    private fun projectBases(): List<File> {
        val ctx = context ?: return emptyList()
        return listOfNotNull(
            ctx.filesDir,
            ctx.cacheDir,
            ctx.getExternalFilesDir(null),
            ctx.externalCacheDir
        ).map { File(it, "projects").canonicalFile }
    }

    private fun isInside(root: File, candidate: File): Boolean {
        val rootPath = root.canonicalPath
        val path = candidate.canonicalPath
        return path == rootPath || path.startsWith(rootPath + File.separator)
    }

    private fun isInsideRoot(candidate: File): Boolean {
        val root = rootDir ?: return false
        return isInside(root, candidate)
    }

    private fun resolveProjectDir(raw: String?): File? {
        val ctx = context ?: return null
        val candidate = if (raw.isNullOrBlank()) {
            defaultProjectDir()
        } else {
            val rawFile = File(raw)
            if (rawFile.isAbsolute) rawFile
            else File(File(ctx.filesDir, "projects"), raw)
        }
        val dir = if (candidate.isFile) candidate.parentFile ?: candidate else candidate
        val canonical = dir.canonicalFile
        // Refuse anything that is not strictly inside a projects/ folder
        // (../ escapes, symlinks out, and the sandbox root itself, which
        // holds shared_prefs/ + cookie vault + chat files — audit A5).
        if (projectBases().none { base ->
                canonical.path.startsWith(base.path + File.separator)
            }
        ) return null
        return canonical
    }

    private fun defaultProjectDir(): File {
        val ctx = requireContext()
        val projects = File(ctx.filesDir, "projects")
        val current = File(projects, "current")
        if (current.isDirectory) return current
        return projects.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedBy { it.name.lowercase() }
            ?.firstOrNull()
            ?: current
    }

    companion object {
        const val ARG_PROJECT_DIR = "arg_project_dir"
        private const val STATE_PROJECT_DIR = "state_project_dir"
        private const val STATE_EDITING_PATH = "state_editing_path"
        private const val STATE_EDITOR_DRAFT = "state_editor_draft"
        private const val MAX_ROWS = 2000
        private const val MAX_DEPTH = 32
        private const val MAX_EDIT_BYTES = FILES_MAX_EDIT_BYTES
        // Matches ProjectFiles.MAX_WRITE_BYTES so the editor cannot
        // save a file the agent's own tools would refuse to write.
        private const val MAX_SAVE_BYTES = FILES_MAX_SAVE_BYTES
        private const val MAX_SAVED_DRAFT_CHARS = 30_000
        private const val MAX_STASH_ENTRIES = 5
        private const val MAX_STASH_CHARS = 1_000_000
        private val SKIPPED_UI_DIRS = setOf(".git", "node_modules", ".gradle")

        // NOTE: no "env" extension / ".env" filename here on purpose —
        // .env files are protected (see isProtectedEnvFile), not editable.
        private val TEXT_EXTENSIONS = setOf(
            "html", "htm", "css", "js", "mjs", "ts", "tsx", "jsx", "json",
            "txt", "md", "xml", "svg", "csv", "yml", "yaml", "toml", "ini",
            "gitignore", "sh", "kt", "java", "py", "php", "rb", "go",
            "rs", "c", "h", "cpp", "sql", "properties", "gradle"
        )
        private val TEXT_FILENAMES = setOf(
            "readme", "license", "dockerfile", "makefile", ".gitignore"
        )

        fun newInstance(projectDir: String? = null): FilesFragment =
            FilesFragment().apply {
                arguments = Bundle().apply { putString(ARG_PROJECT_DIR, projectDir) }
            }
    }
}

private val FILES_PROTECTED_FILENAMES = setOf(
    "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519",
    "credentials.json", ".npmrc", ".pypirc", ".netrc",
    "auth.json", "env.json", "secrets.json", "secrets.yaml",
    "secrets.yml", "keystore",
)
private val FILES_PROTECTED_BASE_NAMES = setOf(
    "secret", "secrets", "token", "tokens", "credentials",
)
private val FILES_PROTECTED_EXTENSIONS = setOf(
    "key", "pem", "p12", "pfx", "jks", "keystore",
)
// Pass-5 L3: secret/token/credentials basenames only protect
// data-shaped files; secret.html / token.js are site assets.
private val FILES_SECRET_DATA_EXTENSIONS = setOf(
    "", "json", "yaml", "yml", "toml", "ini", "properties",
    "txt", "env", "xml", "csv",
)

/**
 * Protected basename rule for the Files editor (pass-4 H1,
 * pass-5 L3). Pure; unit-tested. Mirrors
 * [PreviewFilePolicy.isProtectedRelativePath]'s basename half.
 */
internal fun filesProtectedName(rawName: String): Boolean {
    val name = rawName.lowercase()
    if (name == ".env" || name == ".envrc" ||
        name.startsWith(".env.") || name.startsWith(".env-") ||
        name.endsWith(".env") || ".env." in name
    ) {
        return true
    }
    if (name in FILES_PROTECTED_FILENAMES) return true
    val ext = name.substringAfterLast('.', "")
    if (name.startsWith("service-account") &&
        ext in FILES_SECRET_DATA_EXTENSIONS
    ) {
        return true
    }
    if (name.substringBefore('.') in FILES_PROTECTED_BASE_NAMES &&
        ext in FILES_SECRET_DATA_EXTENSIONS
    ) {
        return true
    }
    if ("private" in name && "key" in name &&
        ext in FILES_SECRET_DATA_EXTENSIONS + FILES_PROTECTED_EXTENSIONS
    ) {
        return true
    }
    return ext in FILES_PROTECTED_EXTENSIONS
}

/**
 * Editor open bound: files larger than this are not opened for
 * editing. Save bound is larger (matches
 * ProjectFiles.MAX_WRITE_BYTES): an opened file may grow past the
 * edit bound while editing and still save, so every save-time
 * re-read must use the save bound or the just-saved file reads as
 * null and traps later saves in a false conflict (wave-3 M).
 */
internal const val FILES_MAX_EDIT_BYTES = 512L * 1024L
internal const val FILES_MAX_SAVE_BYTES = 2L * 1024 * 1024

/**
 * Bounded strict-UTF-8 file read (wave-3 M). Returns null when the
 * file is missing/unreadable, larger than [maxBytes], contains a
 * NUL byte, or is not strict UTF-8 — lenient decoding would
 * silently mangle bytes that a later save then destroys. Pure IO;
 * unit-tested.
 */
internal fun readTextBoundedFile(file: File, maxBytes: Long): String? = try {
    val bytes = file.inputStream().use { input ->
        val buffer = ByteArray((maxBytes + 1).toInt())
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        if (total > maxBytes) return null
        buffer.copyOf(total)
    }
    if (bytes.contains(0.toByte())) {
        null
    } else {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }
} catch (_: Exception) {
    null
}

/**
 * What the editor shows and what baseline it saves against when a
 * file is opened (wave-3 M): returns (baseline, shownText). A
 * stashed draft comes back with its stash-time baseline — not the
 * current disk content — so if the agent rewrote the file while
 * the draft was stashed, the first save conflicts and warns
 * instead of silently overwriting the unseen change. A
 * process-death [restoreDraft] has no known baseline and keeps the
 * freshly read disk content as its baseline, as before. Pure;
 * unit-tested.
 */
internal fun resolveEditorOpen(
    diskContent: String,
    stashed: Pair<String?, String>?,
    restoreDraft: String?,
): Pair<String?, String> = when {
    restoreDraft != null -> diskContent to restoreDraft
    stashed != null -> stashed.first to stashed.second
    else -> diskContent to diskContent
}

/**
 * Draft-stash entry after a save completes (pass-5 M5). The stash
 * holds (baseline on disk when stashed, draft). Returns null when
 * there is nothing left to keep — no entry, or the draft is
 * exactly what was just saved. A NEWER draft typed during the
 * write is preserved, re-baselined onto the saved content so it
 * still shows as unsaved against the new disk state. Pure;
 * unit-tested.
 */
internal fun stashAfterSave(
    entry: Pair<String?, String>?,
    savedContent: String,
): Pair<String?, String>? {
    val draft = entry?.second ?: return null
    if (draft == savedContent) return null
    return savedContent to draft
}

/**
 * Save-conflict rule for the Files editor (slice M, wave-3 M).
 * Pure; unit-tested. [currentDisk] is the save-bound strict-UTF-8
 * re-read of the file at save time (null when deleted / non-UTF-8
 * / oversize); [baseline] is the content the editor opened, or
 * null when no readable disk version is known (the Bengali
 * conflict card was approved, or a restored stash whose baseline
 * was dropped). Any
 * difference means someone else (the agent) rewrote the file
 * under the open editor and the save must not silently win.
 * Null-vs-null is NOT a conflict: the file is still missing/
 * unreadable exactly as the Bengali card described, so the
 * card-approved re-save recreates instead of trapping.
 * Readable-disk-vs-null-baseline IS a conflict: the Bengali card
 * asks first, and only its positive button re-baselines.
 */
internal fun filesSaveConflict(
    currentDisk: String?,
    baseline: String?,
): Boolean = currentDisk != baseline
