package io.github.sama01coreplayops.windroid32

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files

/**
 * Shared helpers for two-way file transfer between Android and the unpacked Windows drive
 * (`C:\Data\Users\Public\...` and `C:\`).
 */
object WindowsFiles {
    val PUBLIC_FOLDERS = listOf("Downloads", "Documents", "Pictures", "Videos", "Music")

    private val APP_EXTENSIONS = setOf("appx", "appxbundle", "msix", "msixbundle", "xap", "cer", "crt")

    fun isWindowsAppFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in APP_EXTENSIONS
    }

    fun isInstallableCandidate(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in APP_EXTENSIONS || ext == "zip"
    }

    fun findChildIgnoreCase(dir: File, name: String): File? =
        File(dir, name).takeIf { it.exists() }
            ?: dir.listFiles()?.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun ensureChildIgnoreCase(dir: File, name: String): File {
        findChildIgnoreCase(dir, name)?.let { if (it.isDirectory) return it }
        return File(dir, name).apply { mkdirs() }
    }

    /** `C:\Data\Users\Public`, or null if Windows has not been unpacked yet. */
    fun publicRoot(context: Context): File? {
        val drive = Windows(context).drive
        if (!drive.isDirectory) return null
        val data = findChildIgnoreCase(drive, "Data") ?: return null
        val users = findChildIgnoreCase(data, "Users") ?: return null
        val pub = findChildIgnoreCase(users, "Public") ?: File(users, "Public").apply { mkdirs() }
        return pub.takeIf { it.isDirectory }
    }

    fun publicFolder(context: Context, name: String): File? {
        val pub = publicRoot(context) ?: return null
        return ensureChildIgnoreCase(pub, name)
    }

    fun driveRoot(context: Context): File? = Windows(context).drive.takeIf { it.isDirectory }

    fun toWindowsPath(drive: File, file: File): String {
        val base = drive.canonicalPath.trimEnd('/')
        val full = file.canonicalPath
        val rel = if (full == base) "" else full.removePrefix("$base/").replace('/', '\\')
        return if (rel.isEmpty()) "C:\\" else "C:\\$rel"
    }

    fun isInside(base: File, target: File): Boolean {
        val b = base.canonicalPath.trimEnd('/')
        val t = target.canonicalPath
        return t == b || t.startsWith("$b/")
    }

    fun uniqueFile(folder: File, desiredName: String): File {
        folder.mkdirs()
        val clean = SharedFiles.named(desiredName)
        val taken = folder.list().orEmpty().map { it.lowercase() }.toSet()
        val dot = clean.lastIndexOf('.').takeIf { it > 0 } ?: clean.length
        val name = generateSequence(0) { it + 1 }
            .map { if (it == 0) clean else "${clean.substring(0, dot)} ($it)${clean.substring(dot)}" }
            .first { it.lowercase() !in taken }
        return File(folder, name)
    }

    fun displayName(context: Context, uri: Uri): String {
        if (uri.scheme == "content") {
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) c.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
                    }
                }
            }
        }
        val seg = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
        if (!seg.isNullOrBlank()) return seg
        return "file_${System.currentTimeMillis()}"
    }

    fun fileSize(context: Context, uri: Uri): Long {
        if (uri.scheme == "file") return uri.path?.let { File(it).length() } ?: -1L
        if (uri.scheme == "content") {
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx)
                    }
                }
            }
        }
        return -1L
    }

    fun mimeTypeFor(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "appx" -> "application/vnd.ms-appx"
            "appxbundle" -> "application/vnd.ms-appx.bundle"
            "msix" -> "application/vnd.ms-msix"
            "msixbundle" -> "application/vnd.ms-msix.bundle"
            "xap" -> "application/x-silverlight-app"
            "cer", "crt" -> "application/x-x509-ca-cert"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }

    /** Copies a single Android URI into [targetDir], returning the written Windows file. */
    fun importUri(
        context: Context,
        uri: Uri,
        targetDir: File,
        desiredName: String? = null,
        onProgress: ((Long) -> Unit)? = null,
    ): File {
        val name = desiredName ?: displayName(context, uri)
        val out = uniqueFile(targetDir, name)
        val tmp = File(targetDir, ".${out.name}.part")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Could not open source file: $name")
            input.use { src ->
                FileOutputStream(tmp).use { dst ->
                    val buf = ByteArray(128 * 1024)
                    var total = 0L
                    while (true) {
                        val n = src.read(buf)
                        if (n <= 0) break
                        dst.write(buf, 0, n)
                        total += n
                        onProgress?.invoke(total)
                    }
                    dst.flush()
                }
            }
            if (!tmp.renameTo(out)) throw IOException("Could not finalize ${out.name}")
            return out
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    /** Recursively imports a SAF directory tree (`ACTION_OPEN_DOCUMENT_TREE`) into [targetDir]. */
    fun importTree(context: Context, treeUri: Uri, targetDir: File): Int {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootName = queryDocName(context, treeUri, rootDocId) ?: "Imported"
        val destRoot = uniqueFile(targetDir, rootName).apply { mkdirs() }
        return copyDocChildren(context, treeUri, rootDocId, destRoot)
    }

    private fun queryDocName(context: Context, treeUri: Uri, docId: String): String? {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return runCatching {
            context.contentResolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    private fun copyDocChildren(context: Context, treeUri: Uri, parentDocId: String, destDir: File): Int {
        var count = 0
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        context.contentResolver.query(childrenUri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    val sub = File(destDir, SharedFiles.named(name)).apply { mkdirs() }
                    count += copyDocChildren(context, treeUri, id, sub)
                } else {
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                    importUri(context, docUri, destDir, name)
                    count++
                }
            }
        }
        return count
    }

    /** Copies a Windows file into Android's `Downloads/WinDroid/` via MediaStore (no storage permission required on Android 10+). */
    fun exportToAndroidDownloads(context: Context, source: File): Uri {
        val mime = mimeTypeFor(source.name)
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, source.name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/WinDroid")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Could not create entry in Android Downloads")
            try {
                resolver.openOutputStream(uri)?.use { dst ->
                    FileInputStream(source).use { src -> src.copyTo(dst, 128 * 1024) }
                } ?: throw IOException("Could not open Android Downloads output stream")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return uri
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "WinDroid").apply { mkdirs() }
            val dst = uniqueFile(dir, source.name)
            FileInputStream(source).use { s -> FileOutputStream(dst).use { d -> s.copyTo(d, 128 * 1024) } }
            return Uri.fromFile(dst)
        }
    }

    /** Copies a Windows file into a user-chosen Android SAF URI (`ACTION_CREATE_DOCUMENT`). */
    fun exportToUri(context: Context, source: File, destUri: Uri) {
        val out = context.contentResolver.openOutputStream(destUri)
            ?: throw IOException("Could not open destination URI")
        out.use { dst ->
            FileInputStream(source).use { src -> src.copyTo(dst, 128 * 1024) }
        }
    }

    /** Symlink-safe recursive delete (never follows Windows junctions/links). */
    fun deleteRecursivelySafe(file: File): Boolean {
        if (!file.exists() && !Files.isSymbolicLink(file.toPath())) return true
        if (!Files.isSymbolicLink(file.toPath()) && file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursivelySafe(it) }
        }
        return file.delete()
    }

    fun openSystemFilesIntent(context: Context): Intent {
        val rootUri = DocumentsContract.buildRootUri("${context.packageName}.files", "public")
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(rootUri, DocumentsContract.Root.MIME_TYPE_ITEM)
            addCategory(Intent.CATEGORY_DEFAULT)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}

/**
 * Read-only [ContentProvider] exposing files on the unpacked Windows drive so the user can
 * share or open Windows files directly with any Android app (WeChat, Photos, PDF viewers, etc.).
 */
class WindowsFileProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun resolve(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("no context")
        val drive = Windows(ctx).drive.canonicalFile
        val rel = uri.encodedPath?.removePrefix("/")?.let { Uri.decode(it) }
            ?.takeIf { it.isNotEmpty() && !it.contains("..") }
            ?: throw FileNotFoundException("invalid path: $uri")
        val file = File(drive, rel).canonicalFile
        if (!WindowsFiles.isInside(drive, file) || !file.isFile) throw FileNotFoundException(rel)
        return file
    }

    override fun getType(uri: Uri): String =
        runCatching { WindowsFiles.mimeTypeFor(resolve(uri).name) }.getOrDefault("application/octet-stream")

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor {
        val file = resolve(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val outCols = ArrayList<String>(cols.size)
        val outVals = ArrayList<Any?>(cols.size)
        for (c in cols) {
            when (c) {
                OpenableColumns.DISPLAY_NAME -> {
                    outCols += c
                    outVals += file.name
                }
                OpenableColumns.SIZE -> {
                    outCols += c
                    outVals += file.length()
                }
            }
        }
        return MatrixCursor(outCols.toTypedArray(), 1).apply { addRow(outVals.toTypedArray()) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read-only provider")
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0

    companion object {
        fun uriFor(context: Context, file: File): Uri {
            val drive = Windows(context).drive.canonicalFile
            val real = file.canonicalFile
            require(WindowsFiles.isInside(drive, real)) { "File outside Windows drive" }
            val rel = real.path.removePrefix(drive.path).trimStart('/')
            return Uri.Builder()
                .scheme("content")
                .authority("${context.packageName}.share")
                .apply { rel.split('/').forEach { appendPath(it) } }
                .build()
        }
    }
}
