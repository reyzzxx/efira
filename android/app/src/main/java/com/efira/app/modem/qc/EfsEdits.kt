package com.efira.app.modem.qc

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** The modem access the editor needs: file system and numbered NV items (QualcommSource; a fake in tests). */
interface EfsStore {
    fun list(path: String): EfsListing
    fun stat(path: String): EfsStat?
    fun read(path: String, max: Int, listed: Int?): ByteArray?
    fun write(path: String, content: ByteArray, item: Boolean)
    fun delete(path: String, directory: Boolean)
    fun mkdir(path: String)
    fun chmod(path: String, mode: Int)
    fun nvRead(item: Int, slot: Int): NvItem
    fun nvWrite(item: Int, slot: Int, content: ByteArray): Int

    /** Whether [path] is a directory: false when absent, throws when it is something else. */
    fun directoryAt(path: String): Boolean {
        val now = stat(path) ?: return false
        if (!now.directory) throw IOException("$path is a file")
        return true
    }

    /**
     * Writes [content] and leaves [mode] on the file when the backend can do both; true when the permissions are
     * already [mode]. False when the caller has to restore them ([write] has been done).
     */
    fun writeKeeping(path: String, content: ByteArray, item: Boolean, mode: Int): Boolean {
        write(path, content, item)
        return false
    }
}

/**
 * What was at a place before the editor first changed it: a file or NV item file with its content, a directory,
 * nothing, a SIM's numbered NV item ([number], [slot]) with its 128 bytes (none if the modem never set it), or just
 * the permissions where only those changed (MODE). [target] is the path or "nv:<number>:<slot>"; [mode] the file's or
 * directory's permission bits (-1: not kept).
 */
class EfsKept(val target: String, val kind: Kind, val at: Long, val size: Int, internal val blob: String?, val mode: Int = -1) {
    enum class Kind { ABSENT, FILE, ITEM, FOLDER, NV, MODE }

    val number: Int get() = target.split(':').getOrNull(1)?.toIntOrNull() ?: -1
    val slot: Int get() = target.split(':').getOrNull(2)?.toIntOrNull() ?: 0

    /** The place as text: the path, or "NV 550 · SIM 2". */
    val label: String get() = if (kind == Kind.NV) "NV $number" + if (slot > 0) " · SIM ${slot + 1}" else "" else target

    internal val depth: Int get() = target.count { it == '/' }

    companion object {
        fun nvTarget(item: Int, slot: Int) = "nv:$item:$slot"
    }
}

/**
 * Editor for the modem's file system (root, Qualcomm): writes and deletes files anywhere, creates directories and
 * writes numbered NV items. Before first changing a place it saves what was there ([dir]: an index plus contents), so
 * every change can be undone, even after the app restarts. Nothing changes unless everything it replaces was saved: a
 * directory is deleted only once every file in it was read. Links are never written through or deleted; open the
 * target instead.
 */
class EfsEdits(private val dir: File, private val store: EfsStore, private val clock: () -> Long = System::currentTimeMillis) {
    private val indexFile get() = File(dir, "index.json")
    private var index: MutableList<EfsKept>? = null
    /** Directories already seen to exist, so repeated writes do not stat every parent again. */
    private val foldersKnown = HashSet<String>()

    /** Saved originals, newest first. */
    @Synchronized
    fun kept(): List<EfsKept> = loaded().sortedByDescending { it.at }

    /** A saved file's content or NV item's bytes; null where there was none. */
    fun content(kept: EfsKept): ByteArray? = kept.blob?.let { runCatching { File(dir, it).readBytes() }.getOrNull() }

    /** Writes [content] to [path] as an NV item file or a regular file, saving what is there first. */
    @Synchronized
    fun write(path: String, content: ByteArray, item: Boolean) {
        val now = store.stat(path)
        if (now?.directory == true) throw IOException("$path is a directory")
        if (now?.link != null) throw IOException("$path is a link to ${now.link}: open that file")
        keepAbove(path)
        if (now == null) keepAbsent(path) else keepFile(path, now.size, now.item, now.permissions)
        // Rewriting resets permissions; restore them if the file keeps its kind (item or regular).
        if (now != null && now.item == item) {
            if (!store.writeKeeping(path, content, item, now.permissions)) permit(path, now.permissions)
        } else {
            store.write(path, content, item)
        }
    }

    /** Sets the permission bits of the file or directory at [path], saving the current ones first. */
    @Synchronized
    fun chmod(path: String, mode: Int) {
        val now = store.stat(path) ?: throw IOException("$path is not there")
        if (now.link != null) throw IOException("$path is a link to ${now.link}: open that file")
        val wanted = mode and EfsEntry.PERMISSIONS
        if (now.permissions == wanted) return
        val fresh = loaded().none { it.target == path }
        if (fresh) keep(EfsKept(path, EfsKept.Kind.MODE, clock(), 0, null, now.permissions))
        try {
            store.chmod(path, wanted)
        } catch (error: Exception) {
            if (fresh) loaded().firstOrNull { it.target == path }?.let(::drop)
            throw error
        }
        // A MODE-only entry whose permissions are back to the saved ones: nothing left to undo.
        loaded().firstOrNull { it.target == path && it.kind == EfsKept.Kind.MODE && it.mode == wanted }?.let(::drop)
    }

    /** Creates the directory [path] and any missing parents. */
    @Synchronized
    fun makeFolder(path: String) {
        val now = store.stat(path)
        if (now != null) throw IOException(if (now.directory) "$path is there already" else "$path is a file")
        keepAbove(path)
        keepAbsent(path)
        store.mkdir(path)
        foldersKnown.clear()
    }

    /** Deletes the file or whole directory at [path]; returns the number of files deleted (0: nothing was there). */
    @Synchronized
    fun remove(path: String): Int {
        val now = store.stat(path) ?: return 0
        if (now.link != null) throw IOException("$path is a link to ${now.link}: open that file")
        if (!now.directory) {
            keepFile(path, now.size, now.item, now.permissions)
            store.delete(path, false)
            asBefore(path)
            return 1
        }
        // A directory: list and save all of it before deleting anything.
        val files = ArrayList<Pair<String, EfsEntry>>()
        val folders = ArrayList<Pair<String, Int>>()
        fun walk(folder: String, depth: Int, permissions: Int) {
            if (depth > MAX_DEPTH) throw IOException("$folder lies too deep")
            val listing = store.list(folder)
            if (listing.cut) throw IOException("$folder could not be listed whole")
            for (entry in listing.entries) {
                if (entry.name == "." || entry.name == "..") continue
                val full = "$folder/${entry.name}"
                when {
                    entry.linked -> throw IOException("$full is a link: remove nothing through it")
                    entry.directory -> walk(full, depth + 1, entry.permissions)
                    else -> files += full to entry
                }
            }
            folders += folder to permissions
        }
        walk(path.trimEnd('/'), 0, now.permissions)
        if (files.sumOf { it.second.size.toLong() } > TREE_MAX) throw IOException("more in $path than can be kept to put back")
        for ((file, entry) in files) keepFile(file, entry.size, entry.item, entry.permissions)
        for ((folder, permissions) in folders) keep(EfsKept(folder, EfsKept.Kind.FOLDER, clock(), 0, null, permissions))
        for ((file, _) in files) {
            store.delete(file, false)
            asBefore(file)
        }
        for ((folder, _) in folders) {
            store.delete(folder, true)
            asBefore(folder)
        }
        foldersKnown.clear()
        return files.size
    }

    /** A place the editor created that is gone again is back to its original state: nothing to undo. */
    private fun asBefore(path: String) {
        loaded().firstOrNull { it.target == path && it.kind == EfsKept.Kind.ABSENT }?.let(::drop)
    }

    /** Writes a SIM's numbered NV item, saving its old content first; returns the modem's status (0: accepted). */
    @Synchronized
    fun writeNv(item: Int, slot: Int, content: ByteArray): Int {
        val target = EfsKept.nvTarget(item, slot)
        val fresh = loaded().none { it.target == target }
        if (fresh) {
            val now = store.nvRead(item, slot)
            when (now.status) {
                0 -> keep(EfsKept(target, EfsKept.Kind.NV, clock(), now.content.size, save(now.content)))
                NV_NEVER_SET -> keep(EfsKept(target, EfsKept.Kind.NV, clock(), 0, null))
                else -> throw IOException("NV $item cannot be read (status ${now.status}): not written")
            }
        }
        // A rejected write changed nothing: nothing to undo.
        val status = runCatching { store.nvWrite(item, slot, content) }
        if (status.getOrNull() != 0 && fresh) loaded().firstOrNull { it.target == target }?.let(::drop)
        return status.getOrThrow()
    }

    /**
     * Restores [list] and forgets the restored entries: directories first, then files and items with their content and
     * permissions, then places that did not exist are deleted, deepest first. Null if all succeeded, else the first
     * failure.
     */
    @Synchronized
    fun restore(list: List<EfsKept>): String? {
        val order = list.sortedWith(compareBy<EfsKept>({ rank(it.kind) }, { if (it.kind == EfsKept.Kind.ABSENT) -it.depth else it.depth }))
        var failure: String? = null
        for (kept in order) {
            try {
                putBack(kept)
                drop(kept)
            } catch (error: Exception) {
                failure = failure ?: "${kept.label}: ${error.message ?: error.javaClass.simpleName}"
            }
        }
        foldersKnown.clear()
        return failure
    }

    /** Forgets the saved state of [list] without restoring it, making the change permanent. */
    @Synchronized
    fun forget(list: List<EfsKept>) = list.forEach(::drop)

    private fun rank(kind: EfsKept.Kind) = when (kind) {
        EfsKept.Kind.FOLDER -> 0
        EfsKept.Kind.FILE, EfsKept.Kind.ITEM, EfsKept.Kind.MODE -> 1
        EfsKept.Kind.NV -> 2
        EfsKept.Kind.ABSENT -> 3
    }

    private fun putBack(kept: EfsKept) {
        when (kept.kind) {
            EfsKept.Kind.FOLDER -> {
                store.mkdir(kept.target)
                permit(kept.target, kept.mode)
            }
            // No-op if the place has gone since.
            EfsKept.Kind.MODE -> permit(kept.target, kept.mode)
            EfsKept.Kind.FILE, EfsKept.Kind.ITEM -> {
                val content = content(kept) ?: throw IOException("its kept content is gone")
                if (store.stat(kept.target)?.directory == true) throw IOException("a directory is there now")
                store.write(kept.target, content, kept.kind == EfsKept.Kind.ITEM)
                permit(kept.target, kept.mode)
            }
            EfsKept.Kind.NV -> {
                val content = content(kept) ?: throw IOException("it was never set, and an item cannot be unset")
                val status = store.nvWrite(kept.number, kept.slot, content)
                if (status != 0) throw IOException("the modem did not take it (status $status)")
            }
            EfsKept.Kind.ABSENT -> store.stat(kept.target)?.let { now -> store.delete(kept.target, now.directory) }
        }
    }

    /** Sets the permissions [wanted] on [path] unless it has them already or none were saved (negative). */
    private fun permit(path: String, wanted: Int) {
        if (wanted < 0) return
        val now = store.stat(path) ?: return
        if (now.permissions != wanted) store.chmod(path, wanted)
    }

    /** Saves the missing parent directories of [path] as absent, highest first, since they get created with it. */
    private fun keepAbove(path: String) {
        val parts = path.trim('/').split('/').dropLast(1)
        var folder = ""
        var missing = false
        for (part in parts) {
            folder += "/$part"
            if (loaded().any { it.target == folder }) continue
            if (!missing && folder !in foldersKnown) {
                val directory = store.directoryAt(folder)
                missing = !directory
                if (directory) foldersKnown += folder
            }
            if (missing) keepAbsent(folder)
        }
    }

    private fun keepAbsent(path: String) = keep(EfsKept(path, EfsKept.Kind.ABSENT, clock(), 0, null))

    /** Saves the file at [path] ([size] bytes) with content and permissions, unless the place is already saved. */
    private fun keepFile(path: String, size: Int, item: Boolean, permissions: Int) {
        if (loaded().any { it.target == path && it.kind != EfsKept.Kind.MODE }) return
        if (size > FILE_MAX) throw IOException("$path is too long to keep ($size bytes): not changed")
        val content = store.read(path, FILE_MAX + 1, size.takeIf { it >= 0 }) ?: throw IOException("$path could not be read to keep it: not changed")
        if (content.size > FILE_MAX) throw IOException("$path is too long to keep: not changed")
        keep(EfsKept(path, if (item) EfsKept.Kind.ITEM else EfsKept.Kind.FILE, clock(), content.size, save(content), permissions))
    }

    private fun keep(kept: EfsKept) {
        val list = loaded()
        val there = list.firstOrNull { it.target == kept.target }
        if (there == null) {
            list += kept
        } else if (there.kind == EfsKept.Kind.MODE && kept.kind != EfsKept.Kind.MODE) {
            // Only permissions were saved so far: save the whole file now, with those original permissions.
            list.remove(there)
            list += EfsKept(kept.target, kept.kind, there.at, kept.size, kept.blob, there.mode)
        } else {
            return
        }
        store()
    }

    private fun drop(kept: EfsKept) {
        val list = loaded()
        if (!list.removeAll { it.target == kept.target }) return
        kept.blob?.let { File(dir, it).delete() }
        store()
    }

    private fun save(content: ByteArray): String {
        dir.mkdirs()
        var number = (dir.list()?.size ?: 0)
        while (File(dir, "$number.bin").exists()) number++
        File(dir, "$number.bin").writeBytes(content)
        return "$number.bin"
    }

    private fun loaded(): MutableList<EfsKept> = index ?: ArrayList<EfsKept>().also { list ->
        runCatching {
            val array = JSONArray(indexFile.readText())
            for (position in 0 until array.length()) {
                val entry = array.getJSONObject(position)
                val kind = EfsKept.Kind.entries.firstOrNull { it.name == entry.optString("kind") } ?: continue
                list += EfsKept(entry.getString("target"), kind, entry.optLong("at"), entry.optInt("size"), entry.optString("blob").ifEmpty { null }, entry.optInt("mode", -1))
            }
        }
        index = list
    }

    private fun store() {
        dir.mkdirs()
        val array = JSONArray()
        for (kept in loaded()) {
            array.put(JSONObject().put("target", kept.target).put("kind", kept.kind.name).put("at", kept.at).put("size", kept.size).put("blob", kept.blob ?: "").put("mode", kept.mode))
        }
        val part = File(dir, indexFile.name + ".part")
        part.writeText(array.toString())
        if (!part.renameTo(indexFile)) part.delete()
    }

    companion object {
        /** Largest file the editor saves (and so changes), bytes; [TREE_MAX] caps a whole directory. */
        const val FILE_MAX = 4 * 1024 * 1024
        const val TREE_MAX = 32L * 1024 * 1024
        private const val MAX_DEPTH = 24
        private const val NV_NEVER_SET = 5
    }
}
