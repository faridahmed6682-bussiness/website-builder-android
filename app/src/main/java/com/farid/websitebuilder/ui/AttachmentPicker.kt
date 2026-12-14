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
 * Per-chat ownership: pending files are bucketed by chat id
 * ([AttachmentBuckets]), exactly like the composer text drafts.
 * [switchChat] stashes the outgoing chat's chips and restores the
 * incoming chat's; a file picked in chat A can never show in, or be
 * sent into, chat B. Async import/send work captures its chat id up
 * front, so finishing after a switch still lands in the right bucket
 * (send is the one exception: if the user switched away mid-copy the
 * copy is rolled back and the chips stay in their chat for a resend,
 * rather than firing a turn into a chat the user is no longer looking
 * at). [discardChat] drops a deleted chat's pending files.
 * In-memory only, like the text drafts: process death loses unsent
 * chips (the cached copies are swept as orphans on next launch).
 *
 * Vision honesty: the on-device wire ([com.farid.websitebuilder.net]
 * chat messages are text-only) has no image part yet, so an attached
 * photo reaches the model as a workspace file, NOT as pixels it can see.
 * The prompt note says exactly that and tells the model not to pretend
 * it saw the image. When a vision lane lands, [Pending] already carries
 * the local file + mime needed to build the image part.
 *
 * Guards: at most [MAX_ATTACHMENTS] files, [MAX_FILE_BYTES] each,
 * [MAX_TOTAL_BYTES] in total; known secret-file names (.env, keys,
 * credentials, service accounts…) and known executable/script types
 * are refused — an attachment must never become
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

    /** Pending files per chat; chips always show [AttachmentBuckets.currentChatId]. */
    private val buckets = AttachmentBuckets<Pending>()

    /** Chats deleted this process: late async work must not resurrect them. */
    private val discardedChatIds = mutableSetOf<String>()

    private var chatVisible = true

    /** Chat whose send-copy is running (one at a time), or null. */
    private var preparingChatId: String? = null

    /** Snapshot being copied, so [discardChat] does not delete files mid-copy. */
    private var preparingItems: List<Pending> = emptyList()

    /** Chats with a pick import running; other chats may still pick. */
    private val importingChatIds = mutableSetOf<String>()

    /** True when the *visible* chat has unsent attachments. */
    val hasPending: Boolean get() = buckets.hasPending()

    fun hasPendingFor(chatId: String): Boolean = buckets.hasPending(chatId)

    /** True while a pick for the visible chat is still importing. */
    val isImportingCurrentChat: Boolean
        get() = buckets.currentChatId in importingChatIds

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
            // 1h, not 24h: repeated process kills otherwise pile up
            // 20MB per dead session. A live recreated activity's fresh
            // pick is minutes old at most, so 1h cannot wipe it.
            val cutoff = System.currentTimeMillis() - STALE_PENDING_MS
            dir.listFiles()?.forEach { file ->
                if (file.lastModified() < cutoff) runCatching { file.delete() }
            }
        }
        renderChips()
    }

    /** Bengali chooser behind the composer "+" button. */
    fun showChooser() {
        val chatId = buckets.currentChatId
        if (chatId.isBlank() || chatId in discardedChatIds) {
            onToast("একটু অপেক্ষা করুন — চ্যাট তৈরি হচ্ছে।")
            return
        }
        if (preparingChatId == chatId || chatId in importingChatIds) {
            onToast("একটু অপেক্ষা করুন — ফাইল তৈরি হচ্ছে।")
            return
        }
        if (buckets.peek(chatId).size >= MAX_ATTACHMENTS) {
            onToast("একবারে সর্বোচ্চ " + WorkingPanelData.bnNumber(MAX_ATTACHMENTS) +
                "টি ফাইল যোগ করা যায়।")
            return
        }
        if (activity.isFinishing || activity.isDestroyed) return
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
                } catch (_: IllegalStateException) {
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
     * Bind the chips to [chatId]: the outgoing chat's pending files
     * stay stashed under its id and come back when it is reopened,
     * the incoming chat's (if any) show at once. Call on every chat
     * selection, including the first bind and same-chat reselection
     * (idempotent). Blank ids are ignored — there is no chat to own
     * attachments yet.
     */
    fun switchChat(chatId: String) {
        if (chatId.isBlank()) return
        buckets.switchTo(chatId)
        renderChips()
    }

    /**
     * Drop [chatId]'s pending files (chat deleted): chips and cached
     * copies go, and any import/send still running for that chat is
     * told not to resurrect its bucket when it finishes. Files in a
     * running send-copy are left for that copy's own cleanup.
     */
    fun discardChat(chatId: String) {
        if (chatId.isBlank()) return
        discardedChatIds.add(chatId)
        val inFlight = if (preparingChatId == chatId) preparingItems else emptyList()
        buckets.discard(chatId)
            .filter { it !in inFlight }
            .forEach { safeDeletePending(it.file) }
        if (buckets.currentChatId == chatId) renderChips()
    }

    /**
     * Put already-copied attachments back as pending chips for
     * [chatId] — the send was refused after [prepareForSend] consumed
     * them (e.g. another turn started meanwhile), so the user keeps
     * their files instead of losing them. The pending file is the
     * project copy itself; re-sending detects that and does not
     * truncate it (see copyIntoProject), removing the chip deletes it.
     * Returns how many were restored.
     */
    fun restorePending(chatId: String, attachments: List<Attachment>): Int {
        if (chatId.isBlank() || chatId in discardedChatIds) return 0
        val bucket = buckets.forChat(chatId)
        var restored = 0
        for (attachment in attachments) {
            if (bucket.size >= MAX_ATTACHMENTS) break
            if (bucket.any { it.attachment.id == attachment.id }) continue
            val file = File(attachment.uri)
            // Re-validate like a fresh pick: a persisted/future caller
            // must not smuggle a secret name, an oversize file, or a
            // path outside our pending/project-attachments dirs (chip
            // remove deletes this file).
            if (!file.isFile || !isOwnedAttachmentPath(file)) continue
            if (isBlockedName(attachment.name) ||
                isBlockedName(file.name)
            ) {
                continue
            }
            val size = file.length()
            if (size <= 0L || size > MAX_FILE_BYTES) continue
            if (bucket.sumOf { it.attachment.sizeBytes } + size >
                MAX_TOTAL_BYTES
            ) {
                continue
            }
            val isImage = attachment.mimeType.startsWith("image/") ||
                attachment.name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS
            bucket.add(
                Pending(
                    attachment = attachment.copy(sizeBytes = size),
                    file = file,
                    isImage = isImage,
                    thumbnail = null,
                )
            )
            restored++
        }
        if (restored > 0) {
            renderChips()
            // Thumbnails decode off the main thread, then chips repaint
            // if this chat is still the visible one.
            val items = bucket.toList()
            activity.lifecycleScope.launch {
                val thumbs = withContext(Dispatchers.IO) {
                    items.filter { it.isImage && it.thumbnail == null }
                        .associateWith { decodeThumbnail(it.file) }
                }
                if (thumbs.isEmpty()) return@launch
                val live = buckets.forChat(chatId)
                thumbs.forEach { (item, bitmap) ->
                    val index = live.indexOf(item)
                    if (index >= 0 && bitmap != null) {
                        live[index] = item.copy(thumbnail = bitmap)
                    }
                }
                if (buckets.currentChatId == chatId) renderChips()
            }
        }
        return restored
    }

    /**
     * Copy the visible chat's pending files into
     * `<projectRoot>/attachments/` (verified byte-for-byte by size)
     * and hand back the prompt/display notes plus the stored
     * [Attachment]s. On failure nothing is consumed: chips and
     * composer text stay, so the user can simply retry. The same
     * holds if the user switches chat mid-copy — the project copies
     * are rolled back and the chips stay in their own chat, instead
     * of the turn firing into whichever chat is now open. With
     * nothing pending this is a no-op success with empty notes.
     */
    fun prepareForSend(
        projectRoot: File?,
        onReady: (promptNote: String, displayNote: String, attachments: List<Attachment>) -> Unit,
        onError: (String) -> Unit,
    ) {
        val chatId = buckets.currentChatId
        val snapshot = buckets.peek(chatId).toList()
        // Importing/preparing check FIRST: an empty bucket with a
        // first file still importing must not send without it.
        if (preparingChatId != null || chatId in importingChatIds) {
            // Also covers send tapped while a pick is still importing:
            // sending only the older chips would silently leave the
            // new file behind for a turn the user did not plan.
            onError("একটু অপেক্ষা করুন — ফাইল তৈরি হচ্ছে।")
            return
        }
        if (snapshot.isEmpty()) {
            onReady("", "", emptyList())
            return
        }
        if (projectRoot == null) {
            onError("চ্যাটের ফোল্ডার পাওয়া যায়নি — আবার চেষ্টা করুন।")
            return
        }
        preparingChatId = chatId
        preparingItems = snapshot
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { copyIntoProject(projectRoot, snapshot) }
            }
            preparingChatId = null
            preparingItems = emptyList()
            val stored = result.getOrNull()
            when {
                stored == null -> {
                    // Copy failed: pending stays for a retry, unless the
                    // chat was deleted meanwhile — then clean up.
                    if (chatId in discardedChatIds) {
                        snapshot.forEach { runCatching { it.file.delete() } }
                    }
                    onError("ফাইলটি চ্যাটে রাখা যায়নি — আবার চেষ্টা করুন।")
                }
                chatId in discardedChatIds -> {
                    withContext(Dispatchers.IO) {
                        stored.forEach { runCatching { File(it.first.uri).delete() } }
                        snapshot.forEach { runCatching { it.file.delete() } }
                    }
                    onError("চ্যাটটি মুছে গেছে — ফাইল পাঠানো হয়নি।")
                }
                buckets.currentChatId != chatId -> {
                    // Switched away mid-copy: roll the project copies
                    // back, keep the chips in their own chat. A restored
                    // item's stored file is its pending file — keep it.
                    val pendingPaths = snapshot.map { it.file.absolutePath }.toSet()
                    withContext(Dispatchers.IO) {
                        stored.filter { it.first.uri !in pendingPaths }
                            .forEach { runCatching { File(it.first.uri).delete() } }
                    }
                    onError(
                        "চ্যাট বদলে গেছে — ফাইলগুলো আগের চ্যাটেই আছে, " +
                            "সেখানে ফিরে আবার পাঠান।"
                    )
                }
                else -> {
                    // Consumed: drop the pending copies and chips. A
                    // restored item's file IS its project copy — never
                    // delete the stored file out from under the turn.
                    val storedPaths = stored.map { it.first.uri }.toSet()
                    snapshot.filter { it.file.absolutePath !in storedPaths }
                        .forEach { runCatching { it.file.delete() } }
                    buckets.removeFrom(chatId, snapshot)
                    renderChips()
                    onReady(promptNote(stored), displayNote(stored), stored.map { it.first })
                }
            }
        }
    }

    // ------------------------------------------------------------ picking

    private fun onPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return // user backed out — silent
        // The chat that opened the picker owns the picks, even if the
        // user switches chat while the import copy runs.
        val chatId = buckets.currentChatId
        if (chatId.isBlank() || chatId in discardedChatIds) return
        importingChatIds.add(chatId)
        activity.lifecycleScope.launch {
            var firstError: String? = null
            var skipped = 0
            for (uri in uris) {
                // Count/total snapshot on Main: importOne runs on IO and
                // must never iterate the bucket while chips mutate it.
                // Caps are per chat — this chat's bucket only.
                val bucketNow = buckets.peek(chatId)
                val countBefore = bucketNow.size
                val totalBefore = bucketNow.sumOf { it.attachment.sizeBytes }
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { importOne(uri, countBefore, totalBefore) }
                }
                outcome.onSuccess { item ->
                    if (item == null) {
                        skipped++
                        if (firstError == null) {
                            firstError = "একবারে সর্বোচ্চ " +
                                WorkingPanelData.bnNumber(MAX_ATTACHMENTS) +
                                "টি ফাইল, মোট " + formatSize(MAX_TOTAL_BYTES) +
                                " পর্যন্ত যোগ করা যায়।"
                        }
                    } else if (chatId in discardedChatIds) {
                        // Chat deleted mid-import: no bucket to land in.
                        runCatching { item.file.delete() }
                    } else {
                        buckets.forChat(chatId).add(item)
                    }
                }.onFailure { error ->
                    skipped++
                    if (firstError == null) {
                        firstError = (error as? AttachmentException)?.message
                            ?: "ফাইলটি যোগ করা যায়নি।"
                    }
                }
            }
            importingChatIds.remove(chatId)
            // Renders the visible chat's chips; if the user switched
            // away, the new chips wait in their own chat.
            renderChips()
            if (skipped > 0 && firstError != null) {
                onToast(
                    if (skipped == 1) firstError!!
                    else firstError + " (" +
                        WorkingPanelData.bnNumber(skipped) + "টি ফাইল বাদ গেছে)"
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

    /**
     * Copy pending files into the project; returns (attachment,
     * relative path, isImage). Every copy is verified: the source
     * must still hold exactly the bytes counted at pick time and the
     * destination must end up the same size — a truncated copy must
     * fail the send (chips stay for a retry), never reach the agent
     * as a silently damaged file. Any failure rolls back the files
     * written by this call.
     */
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
                val unique = item.attachment.id + "-" + item.attachment.name
                val dest = File(dir, unique).canonicalFile
                // The name is already sanitised to one segment; these
                // are the belt-and-braces checks that it stays inside
                // this chat's attachments folder (a symlinked
                // attachments/ pointing out of the project fails the
                // root check).
                if (!dest.path.startsWith(root.path + File.separator) ||
                    dest.parentFile != dir.canonicalFile
                ) {
                    throw IOException("attachment escapes project folder")
                }
                if (!item.file.isFile ||
                    item.file.length() != item.attachment.sizeBytes
                ) {
                    throw IOException("pending attachment changed size")
                }
                if (item.file.canonicalFile == dest) {
                    // Restored after a refused send: the pending file
                    // already IS the project copy. Copying it onto
                    // itself would truncate it to zero.
                } else {
                    // Temp file + verify + rename: never truncate a
                    // pre-existing file at dest, and a mid-copy failure
                    // leaves only the tracked temp (rolled back below).
                    val temp = File.createTempFile(".att-", ".part", dir)
                    written.add(temp)
                    item.file.inputStream().use { input ->
                        temp.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (temp.length() != item.attachment.sizeBytes) {
                        throw IOException("attachment copy truncated")
                    }
                    if (!temp.renameTo(dest)) {
                        throw IOException("attachment copy rename failed")
                    }
                    written.remove(temp)
                    written.add(dest)
                }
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

    /** Chips for the visible chat only; other chats' files stay stashed. */
    private fun renderChips() {
        val visible = buckets.peek(buckets.currentChatId)
        chipRow.removeAllViews()
        chipScroll.visibility =
            if (chatVisible && visible.isNotEmpty()) View.VISIBLE else View.GONE
        for (item in visible) {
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
                // Chips only render for the visible chat, so this
                // removes from that chat's bucket — never another's.
                if (preparingChatId == buckets.currentChatId) {
                    onToast("একটু অপেক্ষা করুন — ফাইল তৈরি হচ্ছে।")
                    return@setOnClickListener
                }
                buckets.removeFrom(buckets.currentChatId, listOf(item))
                safeDeletePending(item.file)
                renderChips()
            }
        })
        return chip
    }

    /**
     * Small sampled decode for the chip; null for undecodable images.
     * Samples on the LONGEST edge and caps total pixels: a 100000x191
     * panorama PNG (under the byte cap) must not decode ~76MB just
     * because its short edge is already small.
     */
    private fun decodeThumbnail(file: File): android.graphics.Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            if (bounds.outWidth.toLong() * bounds.outHeight.toLong() >
                MAX_THUMB_PIXELS
            ) {
                return null
            }
            var sample = 1
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest / (sample * 2) >= THUMB_PX) sample *= 2
            val decoded = BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return null
            // Downscale to <=192px longest edge before retaining per chip.
            val decodedLongest = maxOf(decoded.width, decoded.height)
            if (decodedLongest <= THUMB_MAX_PX) {
                decoded
            } else {
                val scale = THUMB_MAX_PX.toFloat() / decodedLongest.toFloat()
                val scaled = android.graphics.Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
                if (scaled !== decoded) decoded.recycle()
                scaled
            }
        }.getOrNull()
    }

    /** True only for our pending cache or a project attachments/ dir. */
    private fun isOwnedAttachmentPath(file: File): Boolean = runCatching {
        val canonical = file.canonicalFile
        val pending = pendingDir().canonicalFile
        if (canonical.parentFile == pending) return@runCatching true
        val parent = canonical.parentFile
        parent?.name == "attachments" &&
            canonical.path.contains(File.separator + "projects" + File.separator)
    }.getOrDefault(false)

    /** Delete only paths we own; anything else is left untouched. */
    private fun safeDeletePending(file: File) {
        if (isOwnedAttachmentPath(file)) runCatching { file.delete() }
    }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private class AttachmentException(message: String) : Exception(message)

    companion object {
        const val MAX_ATTACHMENTS = 6
        const val MAX_FILE_BYTES = 10L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 20L * 1024 * 1024
        private const val STALE_PENDING_MS = 60L * 60 * 1000
        private const val THUMB_PX = 96
        private const val THUMB_MAX_PX = 192
        private const val MAX_THUMB_PIXELS = 50_000_000L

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
            "ovpn", "sh", "bash", "bat", "cmd", "ps1", "jar", "com", "scr",
            "vbs", "wasm",
        )

        private val BLOCKED_BASENAMES = setOf(
            "credentials", ".credentials", ".netrc", ".npmrc", ".pypirc",
            ".git-credentials", ".dockercfg", "auth.json",
            "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519",
            ".envrc", "envrc", "google-services.json", "wallet.dat",
            ".aws", "service-account.json",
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
                truncateGraphemes(name, 80)
            } else {
                truncateGraphemes(stem, 79 - ext.length) + "." + ext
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
            if (lower == ".envrc" || lower == "envrc") return true
            if (lower == "google-services.json" || lower == "wallet.dat") {
                return true
            }
            // service-account*.json / my-credentials.txt / id_rsa.txt:
            // the stem carries the secret marker whatever the extension.
            if (stem.contains("service-account") ||
                stem.contains("service_account") ||
                stem == "credentials" || stem.endsWith("-credentials") ||
                stem.endsWith("_credentials") ||
                stem.startsWith("credentials.") || stem.startsWith("secrets.") ||
                stem == "secrets" ||
                stem in setOf("id_rsa", "id_dsa", "id_ecdsa", "id_ed25519")
            ) {
                return true
            }
            val ext = lower.substringAfterLast('.', "")
            return ext in BLOCKED_EXTENSIONS
        }

        /** Truncate without splitting a surrogate pair or a Bengali
         *  combining/virama/ZWJ cluster at the cut. */
        internal fun truncateGraphemes(text: String, maxChars: Int): String {
            if (text.length <= maxChars) return text
            var cut = maxChars.coerceAtLeast(0)
            if (cut > 0 && Character.isHighSurrogate(text[cut - 1])) cut--
            // Back off while the next char belongs to the last cluster
            // (combining mark / ZWJ) or the last char joins forward
            // (virama U+09CD / ZWJ), so no dangling half-letter remains.
            while (cut > 0) {
                val lastCp = text.codePointBefore(cut)
                val nextCp = if (cut < text.length) text.codePointAt(cut) else -1
                val nextType = if (nextCp >= 0) Character.getType(nextCp) else -1
                val nextIsMark = nextType == Character.NON_SPACING_MARK.toInt() ||
                    nextType == Character.COMBINING_SPACING_MARK.toInt() ||
                    nextType == Character.ENCLOSING_MARK.toInt()
                if (nextIsMark || nextCp == 0x200D ||
                    lastCp == 0x09CD || lastCp == 0x200D
                ) {
                    cut -= Character.charCount(lastCp)
                } else {
                    break
                }
            }
            return text.substring(0, cut)
        }

        internal fun formatSize(bytes: Long): String =
            WorkingPanelData.bnDigits(
                when {
                    bytes < 1024 -> "$bytes B"
                    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
                    else -> String.format(
                        java.util.Locale.US, "%.1f MB",
                        bytes / (1024.0 * 1024.0),
                    )
                },
            )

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
