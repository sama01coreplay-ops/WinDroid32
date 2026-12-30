package io.github.sama01coreplayops.windroid32

import android.app.Activity
import android.app.Instrumentation
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.nio.file.Files

/**
 * Checks [SharedFiles] the way Android's Files app uses it. Only for a drive nobody needs: it makes and deletes files in
 * Documents. Run by hand, `am instrument -w`; prints one line for each check.
 */
class FilesCheck : Instrumentation() {
    private val out = StringBuilder()
    private var failed = 0

    override fun onCreate(arguments: Bundle?) = start()

    private fun check(what: String, good: Boolean, seen: Any? = null) {
        if (!good) failed++
        out.append(if (good) "ok    " else "WRONG ").append(what).append(if (good || seen == null) "" else ": $seen").append('\n')
    }

    private fun refused(what: String, act: () -> Any?) = check(what, runCatching(act).let { it.isFailure || it.getOrNull() == null || it.getOrNull() == false }, "was done")

    override fun onStart() {
        runCatching(::all).onFailure { check("no exception", false, it.stackTraceToString().take(600)) }
        finish(if (failed == 0) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "\n$out${if (failed == 0) "all good" else "$failed wrong"}\n") })
    }

    private fun all() {
        val app = targetContext
        val at = "${app.packageName}.files"
        val r = app.contentResolver
        fun doc(id: String): Uri = DocumentsContract.buildDocumentUri(at, id)
        fun names(id: String): List<String> = r.query(DocumentsContract.buildChildDocumentsUri(at, id), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null)!!.use { c -> List(c.count) { c.moveToNext(); c.getString(0) } }
        fun roots() = r.query(DocumentsContract.buildRootsUri(at), null, null, null)!!.use { it.count }
        fun make(folder: String, name: String, type: String = "text/plain") = DocumentsContract.createDocument(r, doc(folder), type, name)
        fun id(u: Uri?) = u?.let(DocumentsContract::getDocumentId)

        val drive = Windows(app).drive
        val done = File(drive, "Windows/System32/config/POCKETNT.SETUP")
        val aside = File(done.path + ".aside")
        done.renameTo(aside)
        check("no place before Windows is set up", roots() == 0, roots())
        aside.renameTo(done)
        check("one place afterwards", roots() == 1, roots())
        check("the folders", names(".").any { it.equals("Documents", true) }, names("."))
        val documents = names(".").first { it.equals("Documents", true) }

        val folder = id(make(documents, "FilesCheck", Document.MIME_TYPE_DIR))!!
        val base = drive.walk().maxDepth(5).first { it.name == "FilesCheck" }
        val a = make(folder, "A letter.txt")!!
        r.openOutputStream(a, "w")!!.use { it.write("hello".toByteArray()) }
        check("written", File(base, "A letter.txt").readText() == "hello")
        r.openOutputStream(a, "wt")!!.use { it.write("ho".toByteArray()) }
        check("written again, shorter", r.openInputStream(a)!!.use { it.readBytes().decodeToString() } == "ho")
        check("the same name again", id(make(folder, "A letter.txt")) == "$folder/A letter (1).txt", names(folder))
        check("differs in case only", id(make(folder, "a LETTER.TXT")) == "$folder/a LETTER (2).TXT", names(folder))
        check("letters Windows does not have", id(make(folder, "a:b*c?.txt. ")) == "$folder/a_b_c_.txt", names(folder))
        check("a device's name", id(make(folder, "con.txt")) == "$folder/_con.txt", names(folder))
        check("a path as a name stays here", id(make(folder, "../../x")) == "$folder/.._.._x", names(folder))
        check("a new name", id(DocumentsContract.renameDocument(r, a, "B.txt")) == "$folder/B.txt", names(folder))
        check("a new name, case only", id(DocumentsContract.renameDocument(r, doc("$folder/B.txt"), "b.TXT")) == "$folder/b.TXT", names(folder))

        val outside = File(app.filesDir, "outside").apply { mkdirs() }
        val kept = File(outside, "kept.txt").apply { writeText("mine") }
        Files.createSymbolicLink(File(base, "link").toPath(), outside.toPath())
        refused("out by ..") { r.openInputStream(doc("$documents/../../../../Windows/System32/config/POCKETNT.SETUP")) }
        refused("out by a link") { r.openInputStream(doc("$folder/link/kept.txt")) }
        refused("make through a link") { make("$folder/link", "new.txt") }
        refused("delete Documents") { DocumentsContract.deleteDocument(r, doc(documents)) }
        refused("rename Documents") { DocumentsContract.renameDocument(r, doc(documents), "Other") }
        refused("delete all") { DocumentsContract.deleteDocument(r, doc(".")) }
        DocumentsContract.deleteDocument(r, doc(folder))
        check("deleted with all in it", !base.exists())
        check("but not what the link led to", kept.isFile && kept.readText() == "mine")
        outside.deleteRecursively()
    }
}
