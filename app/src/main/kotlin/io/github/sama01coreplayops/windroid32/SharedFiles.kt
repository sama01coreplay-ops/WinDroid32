package io.github.sama01coreplayops.windroid32

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files

/**
 * Windows' public folders (Documents, Downloads, Music ...) in Android's own Files app, to bring files in and out. Only
 * Android asks here (MANAGE_DOCUMENTS), and other apps get what the user has picked for them. A document's id is its path
 * below the public folder.
 */
class SharedFiles : DocumentsProvider() {
    override fun onCreate() = true

    /** C:\Data\Users\Public. Null as long as Windows has not been set up: its first start may still be undone. */
    private fun public(): File? {
        val windows = Windows(context!!)
        if (windows.firstStart() != Windows.FirstStart.DONE) return null
        // Windows does not care about upper and lower case, and has written names in either.
        return listOf("Data", "Users", "Public").fold(windows.drive as File?) { at, name -> at?.let { find(it, name) } }?.takeIf { it.isDirectory }
    }

    private fun find(folder: File, name: String): File? =
        File(folder, name).takeIf { it.exists() } ?: folder.listFiles()?.firstOrNull { it.name.equals(name, ignoreCase = true) }

    private fun file(id: String): File {
        val base = public() ?: throw FileNotFoundException("Windows has not been set up")
        val file = if (id == TOP) base else File(base, id)
        // No way out of the folder, neither by .. nor by a link.
        val real = file.canonicalPath
        if (real != base.canonicalPath && !real.startsWith(base.canonicalPath + "/")) throw FileNotFoundException(id)
        if (!file.exists()) throw FileNotFoundException(id)
        return file
    }

    private fun id(file: File, base: File) = file.path.removePrefix(base.path).trim('/').ifEmpty { TOP }

    override fun queryRoots(projection: Array<String>?): Cursor {
        val rows = MatrixCursor(projection ?: ROOT)
        val base = public() ?: return rows
        rows.newRow()
            .add(Root.COLUMN_ROOT_ID, "public")
            .add(Root.COLUMN_DOCUMENT_ID, TOP)
            .add(Root.COLUMN_TITLE, context!!.getString(R.string.app_name))
            .add(Root.COLUMN_SUMMARY, context!!.getString(R.string.files))
            .add(Root.COLUMN_ICON, context!!.applicationInfo.icon)
            .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_LOCAL_ONLY)
            .add(Root.COLUMN_AVAILABLE_BYTES, base.usableSpace)
        return rows
    }

    private fun MatrixCursor.add(file: File, base: File) {
        val top = file == base
        val folder = file.isDirectory
        var flags = if (folder) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE
        // Documents, Music and so on belong to Windows.
        if (!top && file.parentFile != base) flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        newRow()
            .add(Document.COLUMN_DOCUMENT_ID, id(file, base))
            .add(Document.COLUMN_DISPLAY_NAME, if (top) context!!.getString(R.string.app_name) else file.name)
            .add(Document.COLUMN_MIME_TYPE, if (folder) Document.MIME_TYPE_DIR else type(file.name))
            .add(Document.COLUMN_SIZE, if (folder) null else file.length())
            .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            .add(Document.COLUMN_FLAGS, flags)
    }

    private fun type(name: String) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor =
        MatrixCursor(projection ?: DOCUMENT).apply { add(file(documentId), public()!!) }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?): Cursor {
        val base = public()!!
        return MatrixCursor(projection ?: DOCUMENT).apply {
            file(parentDocumentId).listFiles()?.filterNot { it.name.equals("desktop.ini", ignoreCase = true) }?.forEach { add(it, base) }
            setNotificationUri(context!!.contentResolver, uri(parentDocumentId))
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = file(parentDocumentId).canonicalPath
        return file(documentId).canonicalPath.startsWith("$parent/")
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode))

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val folder = file(parentDocumentId)
        val file = free(folder, displayName)
        if (!(if (mimeType == Document.MIME_TYPE_DIR) file.mkdir() else file.createNewFile())) throw FileNotFoundException(file.name)
        changed(parentDocumentId)
        return id(file, public()!!)
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val file = own(documentId)
        val to = if (named(displayName).equals(file.name, ignoreCase = true)) File(file.parentFile, named(displayName)) else free(file.parentFile!!, displayName)
        if (!file.renameTo(to)) throw FileNotFoundException(file.name)
        val base = public()!!
        changed(id(file.parentFile!!, base))
        return id(to, base)
    }

    override fun deleteDocument(documentId: String) {
        val file = own(documentId)
        val parent = id(file.parentFile!!, public()!!)
        remove(file)
        revokeDocumentPermission(documentId)
        changed(parent)
    }

    /** With all that is in it. Not Kotlin's deleteRecursively(), which goes through links and would empty what they lead to. */
    private fun remove(file: File) {
        if (!Files.isSymbolicLink(file.toPath())) file.listFiles()?.forEach(::remove)
        if (!file.delete()) throw FileNotFoundException(file.name)
    }

    /** A file that the user may take away: not one of Windows' folders. */
    private fun own(id: String) = file(id).also { if (it == public() || it.parentFile == public()) throw FileNotFoundException(id) }

    /** A name in the folder that is not taken yet, in no mixture of upper and lower case. */
    private fun free(folder: File, wish: String): File {
        val name = named(wish)
        val taken = folder.list().orEmpty().map { it.lowercase() }.toSet()
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        return File(folder, generateSequence(0) { it + 1 }.map { if (it == 0) name else "${name.substring(0, dot)} ($it)${name.substring(dot)}" }.first { it.lowercase() !in taken })
    }

    private fun changed(folder: String) = context!!.contentResolver.notifyChange(uri(folder), null)

    private fun uri(id: String) = DocumentsContract.buildChildDocumentsUri("${context!!.packageName}.files", id)

    companion object {
        private const val TOP = "."
        private val ROOT = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_ICON, Root.COLUMN_FLAGS, Root.COLUMN_AVAILABLE_BYTES)
        private val DOCUMENT = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
        private val DEVICES = Regex("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\\..*)?")

        /** The name as Windows can have it. */
        fun named(wish: String): String {
            val name = wish.map { if (it < ' ' || it in "<>:\"/\\|?*") '_' else it }.joinToString("").trimEnd('.', ' ').ifEmpty { "_" }
            return if (DEVICES.matches(name)) "_$name" else name
        }
    }
}
