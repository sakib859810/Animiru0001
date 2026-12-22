package eu.kanade.tachiyomi.util.storage

import com.hippo.unifile.UniFile
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.common.storage.displayablePath

/**
 * Renames [source] to [newName], returning true on success.
 *
 * On Android 9 external-SD/SAF storage [UniFile.renameTo] is unreliable: it can return false,
 * or throw (e.g. IllegalStateException from the DocumentsProvider). When the rename fails,
 * this helper falls back to streaming the file/directory into a fresh target in the same parent
 * directory and then deleting the source. The final file must be complete and flushed before the
 * caller reports the download as finished.
 *
 * Returns false when neither the rename nor the copy fallback could produce a usable target.
 */
fun renameOrCopyTo(source: UniFile, newName: String): Boolean {
    val renamed = try {
        source.renameTo(newName)
    } catch (e: Throwable) {
        source.logcat(LogPriority.WARN, e) { "renameTo('$newName') threw, copying instead" }
        false
    }
    if (renamed) return true

    val parent = source.parentFile
    if (parent == null) {
        source.logcat(LogPriority.ERROR) { "renameTo('$newName') failed and the source has no parent directory" }
        return false
    }

    val target = try {
        if (source.isDirectory) {
            parent.createDirectory(newName)
        } else {
            parent.createFile(newName)
        }
    } catch (e: Throwable) {
        source.logcat(LogPriority.ERROR, e) { "Failed to create rename target '$newName'" }
        null
    }
    if (target == null) return false

    try {
        copyUniFile(source, target)
    } catch (e: Throwable) {
        source.logcat(LogPriority.ERROR, e) { "Failed to copy '${source.displayablePath}' to '$newName'" }
        runCatching { target.delete() }
        return false
    }

    if (!source.delete()) {
        // The copy is complete; a lingering source is noise, not data loss.
        source.logcat(LogPriority.WARN) { "Could not delete source '${source.displayablePath}' after copy" }
    }
    return true
}

private fun copyUniFile(source: UniFile, target: UniFile) {
    if (source.isDirectory) {
        source.listFiles()?.forEach { child ->
            val childName = child.name ?: return@forEach
            val childTarget = if (child.isDirectory) {
                target.createDirectory(childName)
            } else {
                target.createFile(childName)
            } ?: return@forEach
            copyUniFile(child, childTarget)
        }
    } else {
        source.openInputStream().use { input ->
            target.openOutputStream().use { output ->
                input.copyTo(output, bufferSize = 256 * 1024)
            }
        }
    }
}
