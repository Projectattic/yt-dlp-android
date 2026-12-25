package dk.benjy.ytdlp

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** What we know about a download beyond the file itself. */
data class StoredInfo(
    val videoId: String?,
    val title: String,
    val channel: String?,
    val duration: Double?,
    val uploadDate: String?, // yyyyMMdd
    val webpageUrl: String?,
    val description: String?,
    val thumbnailFile: String?,
    val downloadedAt: Long,
    /** How much SponsorBlock cut out; null when nothing was. */
    val sponsorSecondsRemoved: Double? = null,
)

/** "1:42" or "1:02:03". */
fun formatDuration(totalSeconds: Double): String {
    val seconds = totalSeconds.toLong()
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

data class MediaItem(
    val uri: Uri,
    val kind: Mode,
    val displayName: String,
    val mimeType: String,
    val size: Long,
    val dateAdded: Long,
    val durationMs: Long?,
    val info: StoredInfo?,
    val thumbnail: File?,
    /** The group (sub-folder) it's in; null when ungrouped. */
    val group: String? = null,
) {
    val title: String get() = info?.title ?: displayName.substringBeforeLast('.')
    val channel: String? get() = info?.channel
    val extension: String get() = displayName.substringAfterLast('.', "").uppercase()
    val durationText: String?
        get() {
            val seconds = info?.duration ?: durationMs?.div(1000.0) ?: return null
            return if (seconds < 1) null else formatDuration(seconds)
        }
}

/**
 * Finished downloads live in shared storage, where VLC and every other player
 * find them: audio in Music/<folder>, video in Movies/<folder>.
 * Groups are sub-folders of those (Music/<folder>/<group>, Movies/<folder>/<group>),
 * so other apps see the same organisation.
 */
object Library {
    private lateinit var app: Context
    private lateinit var dbFile: File
    lateinit var thumbsDir: File
        private set
    private val db = mutableMapOf<String, StoredInfo>()

    private val _items = MutableStateFlow<List<MediaItem>>(emptyList())
    val items: StateFlow<List<MediaItem>> = _items.asStateFlow()

    /** Group names, including empty groups (remembered in groups.json). */
    private val _groups = MutableStateFlow<List<String>>(emptyList())
    val groups: StateFlow<List<String>> = _groups.asStateFlow()
    private lateinit var groupsFile: File
    private val knownGroups = sortedSetOf<String>(String.CASE_INSENSITIVE_ORDER)

    /** Result of a library change. [needsPermission]: files Android wants the user to OK first
     *  (files this app didn't create, e.g. after a reinstall). */
    data class Outcome(val failed: Int = 0, val needsPermission: List<Uri> = emptyList(), val group: String? = null)

    fun init(context: Context) {
        app = context.applicationContext
        dbFile = File(app.filesDir, "library.json")
        groupsFile = File(app.filesDir, "groups.json")
        thumbsDir = File(app.filesDir, "thumbs").apply { mkdirs() }
        loadDb()
        loadGroups()
    }

    private fun folder() = SettingsStore.current.folderName.trim().trim('/').ifEmpty { "yt-dlp" }

    private fun base(kind: Mode) = if (kind == Mode.AUDIO) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES

    private fun relativePath(kind: Mode, group: String?) =
        "${base(kind)}/${folder()}/" + (group?.let { "$it/" } ?: "")

    private fun key(kind: Mode, id: Long) = "${kind.name}:$id"

    // ---- Saving ----

    /** Copies a finished file into Music/ or Movies/ and records its details. */
    suspend fun save(file: File, kind: Mode, info: StoredInfo, thumbnail: File?): Uri =
        withContext(Dispatchers.IO) {
            val resolver = app.contentResolver
            val ext = file.extension.lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: if (kind == Mode.AUDIO) "audio/*" else "video/*"
            val folder = folder()
            val (collection, base) = when (kind) {
                Mode.AUDIO -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    Environment.DIRECTORY_MUSIC
                Mode.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    Environment.DIRECTORY_MOVIES
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$base/$folder")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("Android refused to create the file in $base/$folder")
            try {
                resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }

            var stored = info
            if (thumbnail != null && thumbnail.exists()) {
                val name = (info.videoId ?: System.currentTimeMillis().toString()) + ".jpg"
                thumbnail.copyTo(File(thumbsDir, name), overwrite = true)
                stored = info.copy(thumbnailFile = name)
            }
            synchronized(db) { db[key(kind, ContentUris.parseId(uri))] = stored }
            saveDb()
            refreshNow()
            uri
        }

    // ---- Listing ----

    suspend fun refresh() = withContext(Dispatchers.IO) { refreshNow() }

    private fun refreshNow() {
        val result = mutableListOf<MediaItem>()
        query(Mode.AUDIO, audioCollection(), relativePath(Mode.AUDIO, null), result)
        query(Mode.VIDEO, videoCollection(), relativePath(Mode.VIDEO, null), result)
        _items.value = result.sortedByDescending { it.info?.downloadedAt ?: (it.dateAdded * 1000) }
        // Folders made elsewhere (or by an earlier version) count as groups too.
        val found = result.mapNotNull { it.group }
        val changed = synchronized(knownGroups) { knownGroups.addAll(found) }
        if (changed) saveGroups()
        publishGroups()
    }

    private fun audioCollection() = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private fun videoCollection() = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /** Lists the folder and its group sub-folders. */
    private fun query(kind: Mode, collection: Uri, relativePath: String, into: MutableList<MediaItem>) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.RELATIVE_PATH,
        )
        runCatching {
            app.contentResolver.query(
                collection, projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$relativePath%"),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(6) ?: continue
                    // LIKE also treats _ and % in the folder name as wildcards; check properly.
                    if (!path.startsWith(relativePath, ignoreCase = true)) continue
                    val group = path.substring(relativePath.length).trim('/').substringBefore('/').ifEmpty { null }
                    val id = c.getLong(0)
                    val info = synchronized(db) { db[key(kind, id)] }
                    into += MediaItem(
                        uri = ContentUris.withAppendedId(collection, id),
                        kind = kind,
                        displayName = c.getString(1) ?: "",
                        mimeType = c.getString(2) ?: if (kind == Mode.AUDIO) "audio/*" else "video/*",
                        size = c.getLong(3),
                        dateAdded = c.getLong(4),
                        durationMs = if (c.isNull(5)) null else c.getLong(5),
                        info = info,
                        thumbnail = info?.thumbnailFile?.let { File(thumbsDir, it) }?.takeIf { it.exists() },
                        group = group,
                    )
                }
            }
        }
    }

    // ---- Deleting ----

    suspend fun delete(item: MediaItem): Boolean = withContext(Dispatchers.IO) {
        val ok = runCatching { app.contentResolver.delete(item.uri, null, null) > 0 }.getOrDefault(false)
        if (ok) {
            val removed = synchronized(db) { db.remove(key(item.kind, ContentUris.parseId(item.uri))) }
            val thumb = removed?.thumbnailFile
            val shared = synchronized(db) { db.values.any { it.thumbnailFile == thumb } }
            if (thumb != null && !shared) File(thumbsDir, thumb).delete()
            saveDb()
            refreshNow()
        }
        ok
    }

    // ---- Groups ----

    /** A safe, unused folder name based on what was typed. */
    fun uniqueGroupName(wanted: String, except: String? = null): String {
        val clean = wanted.replace(Regex("[/\\\\:*?\"<>|]"), "-").trim().trim('.').trim().take(80)
            .ifEmpty { "New group" }
        val taken = synchronized(knownGroups) { knownGroups.toSet() }
            .filterNot { except != null && it.equals(except, ignoreCase = true) }
            .map { it.lowercase() }.toSet()
        if (clean.lowercase() !in taken) return clean
        var n = 2
        while ("$clean $n".lowercase() in taken) n++
        return "$clean $n"
    }

    /** Creates an (empty) group and returns its name. */
    fun createGroup(name: String): String {
        val unique = uniqueGroupName(name)
        synchronized(knownGroups) { knownGroups += unique }
        saveGroups()
        publishGroups()
        return unique
    }

    /** Moves files into a group, or out of every group when [group] is null. */
    suspend fun move(items: List<MediaItem>, group: String?): Outcome = withContext(Dispatchers.IO) {
        var failed = 0
        val needsPermission = mutableListOf<Uri>()
        for (item in items) {
            if (item.group == group) continue
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath(item.kind, group))
            }
            try {
                if (app.contentResolver.update(item.uri, values, null, null) == 0) failed++
            } catch (e: SecurityException) {
                needsPermission += item.uri
            } catch (e: Exception) {
                // Most likely a file with the same name is already there: try a new name.
                val ext = item.displayName.substringAfterLast('.', "")
                val stem = item.displayName.substringBeforeLast('.')
                values.put(MediaStore.MediaColumns.DISPLAY_NAME,
                    "$stem (${System.currentTimeMillis() % 100000})" + if (ext.isNotEmpty()) ".$ext" else "")
                val ok = runCatching { app.contentResolver.update(item.uri, values, null, null) > 0 }.getOrDefault(false)
                if (!ok) failed++
            }
        }
        refreshNow()
        Outcome(failed = failed, needsPermission = needsPermission, group = group)
    }

    /** Creates a group and moves the files into it. */
    suspend fun createGroup(name: String, items: List<MediaItem>): Outcome {
        val group = createGroup(name)
        return if (items.isEmpty()) Outcome(group = group) else move(items, group)
    }

    /** Renames a group to [new], a name from [uniqueGroupName]. Safe to repeat if it stopped half-way. */
    suspend fun renameGroup(old: String, new: String): Outcome {
        if (new == old) return Outcome(group = old)
        synchronized(knownGroups) { knownGroups += new }
        val outcome = move(_items.value.filter { it.group == old }, new)
        if (outcome.failed == 0 && outcome.needsPermission.isEmpty()) {
            synchronized(knownGroups) { knownGroups.remove(old); knownGroups.add(new) }
        }
        saveGroups()
        refresh()
        return outcome.copy(group = new)
    }

    /** Deletes a group: its files are deleted too, or moved back out of the group. */
    suspend fun deleteGroup(name: String, deleteFiles: Boolean): Outcome {
        val members = _items.value.filter { it.group == name }
        val outcome = if (deleteFiles) {
            var failed = 0
            for (item in members) if (!delete(item)) failed++
            Outcome(failed = failed)
        } else {
            move(members, null)
        }
        if (outcome.failed == 0 && outcome.needsPermission.isEmpty()) {
            synchronized(knownGroups) { knownGroups.remove(name) }
            saveGroups()
            publishGroups()
        }
        return outcome
    }

    private fun publishGroups() {
        _groups.value = synchronized(knownGroups) { knownGroups.toList() }
    }

    private fun loadGroups() {
        runCatching {
            if (!groupsFile.exists()) return
            val arr = org.json.JSONArray(groupsFile.readText())
            synchronized(knownGroups) { for (i in 0 until arr.length()) knownGroups += arr.getString(i) }
        }
        publishGroups()
    }

    private fun saveGroups() {
        val arr = org.json.JSONArray(synchronized(knownGroups) { knownGroups.toList() })
        val tmp = File(groupsFile.parentFile, "groups.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(groupsFile)
    }

    // ---- Persistence ----

    private fun loadDb() {
        if (!dbFile.exists()) return
        runCatching {
            val root = JSONObject(dbFile.readText())
            for (k in root.keys()) {
                val o = root.getJSONObject(k)
                db[k] = StoredInfo(
                    videoId = o.optString("videoId").ifEmpty { null },
                    title = o.optString("title"),
                    channel = o.optString("channel").ifEmpty { null },
                    duration = if (o.has("duration")) o.optDouble("duration") else null,
                    uploadDate = o.optString("uploadDate").ifEmpty { null },
                    webpageUrl = o.optString("webpageUrl").ifEmpty { null },
                    description = o.optString("description").ifEmpty { null },
                    thumbnailFile = o.optString("thumbnailFile").ifEmpty { null },
                    downloadedAt = o.optLong("downloadedAt"),
                    sponsorSecondsRemoved = if (o.has("sponsorSecondsRemoved")) o.optDouble("sponsorSecondsRemoved") else null,
                )
            }
        }
    }

    private fun saveDb() {
        val root = JSONObject()
        synchronized(db) {
            for ((k, v) in db) {
                root.put(k, JSONObject().apply {
                    put("videoId", v.videoId ?: "")
                    put("title", v.title)
                    put("channel", v.channel ?: "")
                    v.duration?.let { put("duration", it) }
                    put("uploadDate", v.uploadDate ?: "")
                    put("webpageUrl", v.webpageUrl ?: "")
                    put("description", v.description ?: "")
                    put("thumbnailFile", v.thumbnailFile ?: "")
                    put("downloadedAt", v.downloadedAt)
                    v.sponsorSecondsRemoved?.let { put("sponsorSecondsRemoved", it) }
                })
            }
        }
        val tmp = File(dbFile.parentFile, "library.json.tmp")
        tmp.writeText(root.toString())
        tmp.renameTo(dbFile)
    }
}
