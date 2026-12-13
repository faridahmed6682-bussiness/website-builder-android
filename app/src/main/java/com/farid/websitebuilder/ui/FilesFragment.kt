package com.farid.websitebuilder.ui

import android.app.AlertDialog
import android.os.Bundle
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
import androidx.fragment.app.Fragment
import com.farid.websitebuilder.R
import java.io.File

/**
 * প্রজেক্টের ফাইল ট্রি: ফোল্ডার ট্যাপে খোলে/বন্ধ হয়, টেক্সট ফাইল ট্যাপে
 * এডিটরে খোলে এবং সংরক্ষণ করা যায়।
 *
 * Host usage:
 *   FilesFragment.newInstance(projectDir.absolutePath)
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

    private data class Row(val file: File, val depth: Int, val expanded: Boolean)

    private var listView: ListView? = null
    private var emptyView: TextView? = null
    private var pathView: TextView? = null
    private var editorPanel: View? = null
    private var editorTitle: TextView? = null
    private var editor: EditText? = null
    private var btnSave: Button? = null

    private var rootDir: File? = null
    private val expandedDirs = mutableSetOf<String>()
    private var rows: List<Row> = emptyList()
    private val adapter = TreeAdapter()

    private var editingFile: File? = null
    private var originalContent: String = ""
    private var loadingEditor = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_files, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        listView = view.findViewById(R.id.listFiles)
        emptyView = view.findViewById(R.id.tvFilesEmpty)
        pathView = view.findViewById(R.id.tvCurrentPath)
        editorPanel = view.findViewById(R.id.editorPanel)
        editorTitle = view.findViewById(R.id.tvEditorTitle)
        editor = view.findViewById(R.id.etEditor)
        btnSave = view.findViewById(R.id.btnSave)

        rootDir = resolveProjectDir(arguments?.getString(ARG_PROJECT_DIR))

        listView?.adapter = adapter
        listView?.setOnItemClickListener { _, _, position, _ ->
            rows.getOrNull(position)?.let { onRowClicked(it) }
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
    }

    override fun onDestroyView() {
        listView = null
        emptyView = null
        pathView = null
        editorPanel = null
        editorTitle = null
        editor = null
        btnSave = null
        super.onDestroyView()
    }

    /** Re-reads the tree from disk; call after the agent rewrites files. */
    fun refresh() {
        rootDir = resolveProjectDir(arguments?.getString(ARG_PROJECT_DIR))
        pathView?.text = rootDir?.let { "প্রজেক্ট: ${it.name}" }
            ?: "প্রজেক্ট ফোল্ডার পাওয়া যায়নি"
        rebuildRows()
    }

    // ---- Tree ---------------------------------------------------------------

    private fun rebuildRows() {
        val root = rootDir
        rows = if (root != null && root.isDirectory) {
            val out = mutableListOf<Row>()
            appendChildren(root, depth = 0, out)
            out
        } else {
            emptyList()
        }
        adapter.notifyDataSetChanged()
        val showEmpty = rows.isEmpty() && editingFile == null
        emptyView?.visibility = if (showEmpty) View.VISIBLE else View.GONE
        listView?.visibility = if (editingFile != null) View.GONE else View.VISIBLE
    }

    private fun appendChildren(dir: File, depth: Int, out: MutableList<Row>) {
        if (out.size >= MAX_ROWS) return
        val children = dir.listFiles()
            ?.filter { it.name != ".git" && isInsideRoot(it) }
            ?.sortedWith(
                compareByDescending<File> { it.isDirectory }
                    .thenBy { it.name.lowercase() }
            )
            ?: return
        for (child in children) {
            if (out.size >= MAX_ROWS) return
            val expanded = child.isDirectory && child.canonicalPath in expandedDirs
            out.add(Row(child, depth, expanded))
            if (expanded) appendChildren(child, depth + 1, out)
        }
    }

    private fun onRowClicked(row: Row) {
        val file = row.file
        if (!isInsideRoot(file)) {
            toast("প্রজেক্টের বাইরের ফাইল খোলা যাবে না।")
            return
        }
        if (file.isDirectory) {
            val path = file.canonicalPath
            if (!expandedDirs.remove(path)) expandedDirs.add(path)
            rebuildRows()
        } else {
            confirmDiscardIfDirty { openInEditor(file) }
        }
    }

    private inner class TreeAdapter : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Row = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = rows[position]
            val textView = (convertView as? TextView) ?: TextView(parent.context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setTextAppearance(android.R.style.TextAppearance_Medium)
                val pad = (12 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
                background = context.obtainStyledAttributes(
                    intArrayOf(android.R.attr.selectableItemBackground)
                ).let { attrs ->
                    val drawable = attrs.getDrawable(0)
                    attrs.recycle()
                    drawable
                }
            }
            val density = textView.resources.displayMetrics.density
            val basePad = (12 * density).toInt()
            textView.setPadding(
                basePad + (row.depth * 24 * density).toInt(),
                basePad, basePad, basePad
            )
            textView.text = if (row.file.isDirectory) {
                (if (row.expanded) "▾ " else "▸ ") + row.file.name + "/"
            } else {
                "• " + row.file.name + "  (" + formatSize(row.file.length()) + ")"
            }
            return textView
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    }

    // ---- Editor -------------------------------------------------------------

    private fun openInEditor(file: File) {
        if (!isInsideRoot(file) || !file.isFile) {
            toast("ফাইলটি খোলা গেল না।")
            return
        }
        if (!isTextFile(file)) {
            toast("এটি টেক্সট ফাইল নয়, তাই এখানে সম্পাদনা করা যাবে না।")
            return
        }
        if (file.length() > MAX_EDIT_BYTES) {
            toast("ফাইলটি অনেক বড়, এখানে সম্পাদনা করা যাবে না।")
            return
        }
        Thread {
            val content = try {
                val text = file.readText(Charsets.UTF_8)
                if (text.contains('\u0000')) null else text
            } catch (_: Exception) {
                null
            }
            view?.post {
                if (content == null) {
                    toast("ফাইলটি পড়া গেল না।")
                } else {
                    editingFile = file
                    originalContent = content
                    loadingEditor = true
                    editor?.setText(content)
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

    private fun saveEditingFile() {
        val file = editingFile ?: return
        val content = editor?.text?.toString() ?: return
        if (!isInsideRoot(file)) {
            toast("প্রজেক্টের বাইরে সংরক্ষণ করা যাবে না।")
            return
        }
        btnSave?.isEnabled = false
        Thread {
            val ok = try {
                writeAtomically(file, content)
                true
            } catch (_: Exception) {
                false
            }
            view?.post {
                if (ok) {
                    originalContent = content
                    toast("সংরক্ষিত হয়েছে।")
                    rebuildRows()
                } else {
                    toast("সংরক্ষণ করা গেল না।")
                }
                updateSaveEnabled()
            }
        }.start()
    }

    /** Writes via a temp file in the same folder, then renames over the target. */
    private fun writeAtomically(file: File, content: String) {
        val parent = file.canonicalFile.parentFile
            ?: throw IllegalStateException("no parent dir")
        if (!isInsideRoot(parent)) throw IllegalStateException("outside project")
        val temp = File(parent, ".${file.name}.tmp-${System.currentTimeMillis()}")
        try {
            temp.writeText(content, Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                // Rename can fail on some filesystems; fall back to direct write.
                file.writeText(content, Charsets.UTF_8)
                temp.delete()
            }
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    private fun closeEditor() {
        editingFile = null
        originalContent = ""
        loadingEditor = true
        editor?.setText("")
        loadingEditor = false
        editorPanel?.visibility = View.GONE
        rebuildRows()
    }

    private fun isDirty(): Boolean =
        editingFile != null && editor?.text?.toString() != originalContent

    private fun updateSaveEnabled() {
        btnSave?.isEnabled = isDirty()
    }

    private fun confirmDiscardIfDirty(action: () -> Unit) {
        if (!isDirty()) {
            action()
            return
        }
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setTitle("অসংরক্ষিত পরিবর্তন")
            .setMessage("পরিবর্তনগুলো সংরক্ষণ করা হয়নি। ফেলে দিয়ে এগিয়ে যাবেন?")
            .setPositiveButton("ফেলে যান") { _, _ -> action() }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun isTextFile(file: File): Boolean {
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
        private const val MAX_ROWS = 2000
        private const val MAX_EDIT_BYTES = 512L * 1024L

        private val TEXT_EXTENSIONS = setOf(
            "html", "htm", "css", "js", "mjs", "ts", "tsx", "jsx", "json",
            "txt", "md", "xml", "svg", "csv", "yml", "yaml", "toml", "ini",
            "env", "gitignore", "sh", "kt", "java", "py", "php", "rb", "go",
            "rs", "c", "h", "cpp", "sql", "properties", "gradle"
        )
        private val TEXT_FILENAMES = setOf(
            "readme", "license", "dockerfile", "makefile", ".gitignore", ".env"
        )

        fun newInstance(projectDir: String? = null): FilesFragment =
            FilesFragment().apply {
                arguments = Bundle().apply { putString(ARG_PROJECT_DIR, projectDir) }
            }
    }
}
