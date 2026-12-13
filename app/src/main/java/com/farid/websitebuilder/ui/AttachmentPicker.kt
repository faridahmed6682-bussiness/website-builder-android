package com.farid.websitebuilder.ui

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.farid.websitebuilder.R
import com.farid.websitebuilder.core.Attachment
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Composer "+" attachment picker: photo picker + file picker, preview
 * chips above the composer, remove per chip, send with the turn.
 *
 * Permission-free by construction: the system photo picker
 * ([ActivityResultContracts.PickMultipleVisualMedia]) and the Storage
 * Access Framework ([ActivityResultContracts.OpenMultipleDocuments])
 * grant access to exactly the files the user picks — no storage or
 * media permission is ever requested.
 *
 * Flow: a picked file is copied at once into `cacheDir/pending-attachments`
 * (so the pick survives the picker closing and needs no lingering URI
 * grant), shown as a chip, and on send copied into the current chat's
 * project folder under `attachments/`. The turn prompt then references
 * those project-relative paths, so the agent can `read_file` them or use
 * them as website assets.
 *
 * Vision honesty: the on-device wire ([com.farid.websitebuilder.net]
 * chat messages are text-only) has no image part yet, so an attached
 * photo reaches the model as a workspace file, NOT as pixels it can see.
 * The prompt note says exactly that and tells the model not to pretend
 * it saw the image. When a vision lane lands, [Pending] already carries
 * the local file + mime needed to build the image part.
 *
 * Guards: at most [MAX_ATTACHMENTS] files, [MAX_FILE_BYTES] each,
 * [MAX_TOTAL_BYTES] in total; secret files (.env, keys, credentials…)
 * and executables are refused outright — an attachment must never become
 * a way to smuggle a key into the project folder or the prompt.
 *
 * Construct in `onCreate` (before STARTED) so the activity-result
 * launchers register in time, like [AvatarPickerController].
 */
class AttachmentPicker(
    private val activity: ComponentActivity,
    private val chipRow: LinearLayout,
    private val chipScroll: View,
    private val onToast: (String) -> Unit,
) {

    /** One picked-but-unsent file, copied into the pending cache. */
    private data class Pending(
        val attachment: Attachment,
        val file: File,
        val isImage: Boolean,
        /** Pre-decoded on IO at pick time; chip rendering never decodes. */
        val thumbnail: android.graphics.Bitmap? = null,
    )

    private val pending = mutableListOf<Pending>()
    private var chatVisible = true
    private var preparing = false
    private var importing = false

    val hasPending: Boolean get() = pending.isNotEmpty()

    private val photoLauncher = activity.registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_ATTACHMENTS),
    ) { uris -> onPicked(uris) }

    private val fileLauncher = activity.registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> onPicked(uris) }

    init {
        // Orphans from a killed process: chips did not survive, so the
        // cached copies are useless. Only stale ones — a fresh pick in
        // a recreated activity must not be wiped under its own chip.
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val dir = pendingDir()
            val cutoff = System.currentTimeMillis() - STALE_PENDING_MS
            dir.listFiles()?.forEach { file ->
                if (file.lastModified() < cutoff) runCatching { file.delete() }
            }
        }
        renderChips()
    }

    /** Bengali chooser behind the composer "+" button. */
    fun showChooser() {
        if (preparing || importing) {
            onToast("একটু অপেক্ষা করুন — ফাইল তৈরি হচ্ছে।")
            return
        }
        if (pending.size >= MAX_ATTACHMENTS) {
            onToast("একবারে সর্বোচ্চ ${MAX_ATTACHMENTS}টি ফাইল যোগ করা যায়।")
            return
        }
        AlertDialog.Builder(activity)
            .setTitle("কী যোগ করবেন?")
            .setItems(arrayOf("🖼  ছবি যোগ করুন", "📄  ফাইল যোগ করুন")) { _, which ->
                try {
                    if (which == 0) {
                        photoLauncher.launch(
                            PickVisualMediaRequest(
                                ActivityResultContracts.PickVisualMedia.ImageOnly,
                            ),
                        )
                    } else {
                        fileLauncher.launch(arrayOf("*/*"))
                    }
                } catch (_: ActivityNotFoundException) {
                    onToast("এই ফোনে ফাইল বাছাইয়ের অ্যাপ পাওয়া যায়নি।")
                }
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    /** The chip strip only shows on the chat tab, like the composer. */
    fun setChatVisible(visible: Boolean) {
        chatVisible = visible
        renderChips()
    }

    /**
     * Copy every pending file into `<projectRoot>/attachments/` and hand
     * back the prompt/display notes plus the stored [Attachment]s.
     * On failure nothing is consumed: chips and composer text stay, so
     * the user can simply retry. With nothing pending this is a no-op
     * success with empty notes.
     */
    fun prepareForSend(
        projectRoot: File?,
        onReady: (promptNote: String, displayNote: String, attachments: List<Attachment>) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (pending.isEmpty()) {
            onReady("", "", emptyList())
            return
        }
        if (preparing) return
        if (projectRoot == null) {
            onError("চ্যাটের ফোল্ডার পাওয়া যায়নি — আবার চেষ্টা করুন।")
            return
        }
        preparing = true
        val snapshot = pending.toList()
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { copyIntoProject(projectRoot, snapshot) }
            }
            preparing = false
            result.onSuccess { stored ->
                // Consumed: drop the pending copies and chips.
                snapshot.forEach { runCatching { it.file.delete() } }
                pending.removeAll(snapshot.toSet())
                renderChips()
                onReady(promptNote(stored), displayNote(stored), stored.map { it.first })
            }.onFailure {
                onError("ফাইলটি চ্যাটে রাখা যায়নি — আবার চেষ্টা করুন।")
            }
        }
    }

    // ------------------------------------------------------------ picking

    private fun onPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return // user backed out — silent
        importing = true
        activity.lifecycleScope.launch {
            var firstError: String? = null
            var skipped = 0
            for (uri in uris) {
                // Count/total snapshot on Main: importOne runs on IO and
                // must never iterate `pending` while chips mutate it.
                val countBefore = pending.size
                val totalBefore = pending.sumOf { it.attachment.sizeBytes }
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { importOne(uri, countBefore, totalBefore) }
                }
                outcome.onSuccess { item ->
                    if (item == null) {
                        skipped++
                        if (firstError == null) {
                            firstError = "একবারে সর্বোচ্চ ${MAX_ATTACHMENTS}টি ফাইল, " +
                                "মোট ${formatSize(MAX_TOTAL_BYTES)} পর্যন্ত যোগ করা যায়।"
                        }
                    } else {
                        pending.add(item)
                    }
                }.onFailure { error ->
                    skipped++
                    if (firstError == null) {
                        firstError = (error as? AttachmentException)?.message
                            ?: "ফাইলটি যোগ করা যায়নি।"
                    }
                }
            }
            importing = false
            renderChips()
            if (skipped > 0 && firstError != null) {
                onToast(
                    if (skipped == 1) firstError!!
                    else "$firstError (${skipped}টি ফাইল বাদ গেছে)"
                )
            }
        }
    }

    /**
     * Validate + copy one picked [uri] into the pending cache.
     * Returns null when a count/total cap is already full (the caller
     * shows the cap message); throws [AttachmentException] with a
     * Bengali reason for a refused file.
     */
    private fun importOne(uri: Uri, countBefore: Int, totalBefore: Long): Pending? {
        if (countBefore >= MAX_ATTACHMENTS) return null
        val resolver = activity.contentResolver
        var displayName = ""
        var declaredSize = -1L
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0) displayName = cursor.getString(nameIdx).orEmpty()
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    declaredSize = cursor.getLong(sizeIdx)
                }
            }
        }
        // Blocked check on the RAW name too: sanitising strips the
        // leading dot, so ".env" would otherwise slip through as "env".
        val rawBase = displayName.substringAfterLast('/').substringAfterLast('\\')
        val safeName = sanitizeFileName(displayName)
        val mime = resolver.getType(uri)?.lowercase()
            ?: mimeForExtension(safeName.substringAfterLast('.', "").lowercase())
        if (isBlockedName(rawBase) || isBlockedName(safeName) || mime in BLOCKED_MIMES) {
            throw AttachmentException(
                "“$safeName” যোগ করা যাবে না — চাবি/গোপন ফাইল বা অ্যাপ ফাইল পাঠানো যায় না।"
            )
        }
        if (declaredSize > MAX_FILE_BYTES) {
            throw AttachmentException(
                "“$safeName” অনেক বড় (${formatSize(declaredSize)}) — " +
                    "সর্বোচ্চ ${formatSize(MAX_FILE_BYTES)}।"
            )
        }
        val totalSoFar = totalBefore
        if (declaredSize > 0 && totalSoFar + declaredSize > MAX_TOTAL_BYTES) return null

        val id = UUID.randomUUID().toString()
        val dest = File(pendingDir(), "$id-$safeName")
        var copied = 0L
        try {
            val input = resolver.openInputStream(uri)
                ?: throw AttachmentException("“$safeName” খোলা যায়নি।")
            input.use { stream ->
                dest.outputStream().use { out ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        copied += read
                        // Declared size can lie; the stream is the truth.
                        if (copied > MAX_FILE_BYTES) {
                            throw AttachmentException(
                                "“$safeName” অনেক বড় — সর্বোচ্চ ${formatSize(MAX_FILE_BYTES)}।"
                            )
                        }
                        out.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: Exception) {
            runCatching { dest.delete() }
            if (e is AttachmentException) throw e
            throw AttachmentException("“$safeName” যোগ করা যায়নি।")
        }
        if (copied == 0L) {
            runCatching { dest.delete() }
            throw AttachmentException("“$safeName” খালি ফাইল — যোগ করা যায়নি।")
        }
        if (totalSoFar + copied > MAX_TOTAL_BYTES) {
            runCatching { dest.delete() }
            return null
        }
        val isImage = mime.startsWith("image/") ||
            safeName.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS
        return Pending(
            attachment = Attachment(
                id = id,
                name = safeName,
                mimeType = mime,
                uri = dest.absolutePath,
                sizeBytes = copied,
            ),
            file = dest,
            isImage = isImage,
            thumbnail = if (isImage) decodeThumbnail(dest) else null,
        )
    }

    private fun pendingDir(): File =
        File(activity.cacheDir, "pending-attachments").apply { mkdirs() }

    // ------------------------------------------------------------ sending

    /** Copy pending files into the project; returns (attachment, relative path, isImage). */
    private fun copyIntoProject(
        projectRoot: File,
        items: List<Pending>,
    ): List<Triple<Attachment, String, Boolean>> {
        val root = projectRoot.canonicalFile
        val dir = File(root, "attachments")
        if (!dir.exists()) dir.mkdirs()
        if (!dir.isDirectory) throw IOException("attachments is not a folder")
        val stored = mutableListOf<Triple<Attachment, String, Boolean>>()
        val written = mutableListOf<File>()
        try {
            for (item in items) {
                val unique = item.attachment.id.take(8) + "-" + item.attachment.name
                val dest = File(dir, unique).canonicalFile
                // The name is already sanitised to one segment; this is
                // the belt-and-braces check that it stays in the project.
                if (!dest.path.startsWith(root.path + File.separator)) {
                    throw IOException("attachment escapes project folder")
                }
                item.file.inputStream().use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                written.add(dest)
                stored.add(
                    Triple(
                        item.attachment.copy(uri = dest.absolutePath),
                        "attachments/$unique",
                        item.isImage,
                    )
                )
            }
        } catch (e: Exception) {
            written.forEach { runCatching { it.delete() } }
            throw e
        }
        return stored
    }

    /** Note appended to the prompt the model receives. */
    private fun promptNote(stored: List<Triple<Attachment, String, Boolean>>): String {
        if (stored.isEmpty()) return ""
        return buildString {
            append("\n\n📎 সংযুক্ত ফাইল (এই চ্যাটের প্রজেক্ট ফোল্ডারে রাখা আছে):\n")
            for ((attachment, relativePath, isImage) in stored) {
                append("- ").append(relativePath)
                    .append(" (").append(if (isImage) "ছবি" else "ফাইল")
                    .append(", ").append(formatSize(attachment.sizeBytes)).append(")\n")
            }
            append(
                "ফাইলের লেখা দরকার হলে read_file দিয়ে এই পথ থেকে পড়ুন; " +
                    "ওয়েবসাইটে লাগলে এই পথটাই ব্যবহার করুন। "
            )
            if (stored.any { it.third }) {
                append(
                    "ছবিটি ফাইল হিসেবে দেওয়া আছে — সরাসরি ছবি দেখার (vision) " +
                        "পথ এই অ্যাপে এখনো যুক্ত নয়, তাই ছবিতে কী আছে তা " +
                        "অনুমান করে বলবেন না; দরকার হলে ব্যবহারকারীকে জিজ্ঞেস করুন।"
                )
            }
        }
    }

    /** Short note shown in the user's own chat bubble. */
    private fun displayNote(stored: List<Triple<Attachment, String, Boolean>>): String {
        if (stored.isEmpty()) return ""
        return buildString {
            append("\n\n📎 ")
            append(
                stored.joinToString(", ") { (attachment, _, isImage) ->
                    (if (isImage) "🖼 " else "📄 ") + attachment.name +
                        " (" + formatSize(attachment.sizeBytes) + ")"
                }
            )
        }
    }

    // ------------------------------------------------------------ chips UI

    private fun renderChips() {
        chipRow.removeAllViews()
        chipScroll.visibility =
            if (chatVisible && pending.isNotEmpty()) View.VISIBLE else View.GONE
        for (item in pending) {
            chipRow.addView(chipView(item))
        }
    }

    private fun chipView(item: Pending): View {
        val ctx = activity
        val chip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(4), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(ContextCompat.getColor(ctx, R.color.surface_container))
                setStroke(dp(1), ContextCompat.getColor(ctx, R.color.outline_variant))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        }
        if (item.isImage) {
            val thumb = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = item.attachment.name
            }
            val bitmap = item.thumbnail
            if (bitmap != null) {
                thumb.setImageBitmap(bitmap)
            } else {
                thumb.setImageResource(android.R.drawable.ic_menu_gallery)
            }
            chip.addView(thumb)
        } else {
            chip.addView(TextView(ctx).apply {
                text = "📄"
                textSize = 20f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            })
        }
        chip.addView(TextView(ctx).apply {
            text = item.attachment.name + "\n" + formatSize(item.attachment.sizeBytes)
            textSize = 11f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(140)
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            setPadding(dp(8), 0, dp(4), 0)
        })
        chip.addView(Button(ctx).apply {
            text = "✕"
            textSize = 14f
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = "সংযুক্তি সরান: " + item.attachment.name
            setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            background = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener {
                if (preparing) return@setOnClickListener
                pending.remove(item)
                runCatching { item.file.delete() }
                renderChips()
            }
        })
        return chip
    }

    /** Small sampled decode for the chip; null for undecodable images. */
    private fun decodeThumbnail(file: File): android.graphics.Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= THUMB_PX &&
                bounds.outHeight / (sample * 2) >= THUMB_PX
            ) {
                sample *= 2
            }
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample },
            )
        }.getOrNull()
    }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private class AttachmentException(message: String) : Exception(message)

    companion object {
        const val MAX_ATTACHMENTS = 6
        const val MAX_FILE_BYTES = 10L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 20L * 1024 * 1024
        private const val STALE_PENDING_MS = 24L * 60 * 60 * 1000
        private const val THUMB_PX = 96

        private val IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp", "svg",
        )

        private val BLOCKED_MIMES = setOf(
            "application/vnd.android.package-archive",
            "application/x-msdownload",
            "application/x-executable",
            "application/x-mach-binary",
        )

        /** Extensions that are credential material or runnable binaries. */
        private val BLOCKED_EXTENSIONS = setOf(
            "env", "key", "pem", "p12", "pfx", "keystore", "jks", "ppk",
            "kdbx", "apk", "aab", "exe", "dll", "so", "dex", "msi", "dmg",
        )

        private val BLOCKED_BASENAMES = setOf(
            "credentials", ".credentials", ".netrc", ".npmrc", ".pypirc",
            ".git-credentials", ".dockercfg", "auth.json",
            "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519",
        )

        /**
         * One safe path segment: no separators, no leading dot (hidden /
         * secret files), Bengali and other letters kept, length capped
         * with the extension preserved.
         */
        internal fun sanitizeFileName(raw: String): String {
            val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
            val cleaned = base.replace(Regex("[^\\p{L}\\p{N}._-]"), "_")
                .trim('.', '_', ' ')
            val name = cleaned.ifEmpty { "file" }
            if (name.length <= 80) return name
            val ext = name.substringAfterLast('.', "")
            val stem = name.removeSuffix(".$ext")
            return if (ext.isEmpty() || ext.length > 10) {
                name.take(80)
            } else {
                stem.take(79 - ext.length) + "." + ext
            }
        }

        /** Secret/executable names, mirroring ProjectFiles' refusals. */
        internal fun isBlockedName(safeName: String): Boolean {
            val lower = safeName.lowercase()
            if (lower in BLOCKED_BASENAMES) return true
            if (lower == ".env" || lower.startsWith(".env.") || lower.endsWith(".env")) {
                return true
            }
            val stem = lower.substringBeforeLast('.', lower)
            // "env" / "env.local": a sanitised ".env" / ".env.local".
            if (lower == "env" || stem == "env" || stem.startsWith("env.")) return true
            if (stem == "credentials" || stem == "secrets" ||
                stem.startsWith("credentials.") || stem.startsWith("secrets.")
            ) {
                return true
            }
            val ext = lower.substringAfterLast('.', "")
            return ext in BLOCKED_EXTENSIONS
        }

        internal fun formatSize(bytes: Long): String = when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "${bytes / 1024} KB"
            else -> String.format(
                java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0),
            )
        }

        private fun mimeForExtension(ext: String): String = when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "pdf" -> "application/pdf"
            "txt", "md", "log" -> "text/plain"
            "json" -> "application/json"
            "csv" -> "text/csv"
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js", "mjs" -> "text/javascript"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }
}
