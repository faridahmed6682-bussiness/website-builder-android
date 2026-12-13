package com.farid.websitebuilder.ui

/**
 * Pending composer attachments, bucketed by chat id.
 *
 * The composer text already swaps per chat (MainActivity's draft map);
 * attachments must do the same, or a file picked in chat A would show
 * as a chip in chat B and be copied into B's project folder on send.
 * This class is the whole swap rule, kept pure Kotlin (no Android
 * types) so it is unit-testable on the JVM:
 *
 *  - [switchTo] only moves the "current" pointer. The outgoing chat's
 *    list stays stashed under its id; switching back restores it
 *    exactly, in pick order.
 *  - Async work (importing a pick, copying on send) captures its chat
 *    id up front and reads/writes that chat's bucket via [forChat] /
 *    [peek], never [current] — so finishing after a chat switch still
 *    lands in the chat the user picked/sent from.
 *  - [discard] drops one chat's bucket (chat deleted) and hands the
 *    items back so the caller can delete their cached files.
 *
 * Not thread-safe by design: every call happens on the main thread
 * (picker callbacks, chip clicks, send completion); only the file IO
 * itself runs on a background dispatcher, on snapshots.
 */
internal class AttachmentBuckets<T> {

    private val byChat = mutableMapOf<String, MutableList<T>>()

    /** Chat whose bucket the chips currently show; "" before binding. */
    var currentChatId: String = ""
        private set

    /** Make [chatId]'s bucket the visible one; other buckets stay. */
    fun switchTo(chatId: String) {
        currentChatId = chatId
    }

    /** The visible chat's bucket (created empty on first use). */
    fun current(): MutableList<T> = forChat(currentChatId)

    /** [chatId]'s bucket (created empty on first use). */
    fun forChat(chatId: String): MutableList<T> =
        byChat.getOrPut(chatId) { mutableListOf() }

    /** [chatId]'s items without creating a bucket for an empty chat. */
    fun peek(chatId: String): List<T> = byChat[chatId] ?: emptyList()

    fun hasPending(chatId: String = currentChatId): Boolean =
        byChat[chatId]?.isNotEmpty() == true

    /** Remove [items] from [chatId]'s bucket; empty buckets are dropped. */
    fun removeFrom(chatId: String, items: Collection<T>) {
        val bucket = byChat[chatId] ?: return
        bucket.removeAll(items.toSet())
        if (bucket.isEmpty()) byChat.remove(chatId)
    }

    /**
     * Drop [chatId]'s whole bucket and return its items (empty when
     * the chat had nothing pending). The current pointer is untouched:
     * the caller switches to another chat right after a delete.
     */
    fun discard(chatId: String): List<T> = byChat.remove(chatId) ?: emptyList()
}
