package com.farid.websitebuilder.chat

import java.io.File
import java.nio.file.Files
import java.util.Base64

/**
 * Collect project files for the site worker build verify
 * (POST /api/verify/build). Mirrors the route caps (400 files,
 * 6 MiB decoded) and never ships secret paths, symlinks, or build
 * output/dependency dirs. Returns null when the project cannot be
 * worker-verified (no package.json, over caps) — the caller then
 * reports the on-device static check, labelled as such.
 */
object WorkerVerifyFiles {

    const val MAX_FILES = 400
    const val MAX_DECODED_BYTES = 6L * 1024L * 1024L

    private val SKIPPED_DIRS = setOf(
        "node_modules", "dist", "build", ".git", ".next", "coverage",
        ".gradle", ".kotlin",
    )

    data class Collected(val path: String, val contentB64: String)

    fun collect(root: File): List<Collected>? {
        if (!root.isDirectory) return null
        if (!File(root, "package.json").isFile) return null
        val out = mutableListOf<Collected>()
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = dir.listFiles()?.sortedBy { it.name }
                ?: continue
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                val relative = child.relativeTo(root).path
                    .replace(File.separatorChar, '/')
                if (child.isDirectory) {
                    if (child.name !in SKIPPED_DIRS) stack.add(child)
                    continue
                }
                if (!child.isFile) continue
                if (ProjectFiles.isSecretPath(relative)) continue
                if (relative.split('/').any { it in SKIPPED_DIRS }) {
                    continue
                }
                val length = child.length()
                total += length
                if (total > MAX_DECODED_BYTES) return null
                if (out.size >= MAX_FILES) return null
                val bytes = runCatching { child.readBytes() }
                    .getOrNull() ?: return null
                if (bytes.size.toLong() != length) {
                    // Changed under us: refuse rather than ship a
                    // torn snapshot the build verdict would blame.
                    return null
                }
                out += Collected(
                    path = relative,
                    contentB64 = Base64.getEncoder()
                        .encodeToString(bytes),
                )
            }
        }
        return out.takeIf { files ->
            files.any { it.path == "package.json" }
        }
    }
}
