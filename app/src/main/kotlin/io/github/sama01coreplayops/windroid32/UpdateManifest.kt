package io.github.sama01coreplayops.windroid32

import org.json.JSONObject

/**
 * An app update as published by `.github/workflows/apk.yml` in `update.json`:
 * the version, APK size and SHA-256, optional matching Windows image tag, and release notes.
 *
 * Adapted from WindySha/Ditto (`UpdateManifest`):
 * [LATEST_TAG] holds the newest version's `update.json`, and each version's release (`v<versionName>`)
 * holds `WinDroid-<versionName>.apk` beside a copy of `update.json`. The release tag and APK filename
 * are derived from [versionName] here rather than trusted arbitrarily, so a misbehaving proxy cannot
 * redirect downloads to an unrelated URL.
 */
data class UpdateManifest(
    val versionName: String,
    val versionCode: Long,
    val size: Long,
    val sha256: String,
    /** Matching `windows.w10p` release tag for this APK (e.g. `v0.7.6`), or empty if unspecified. */
    val imageTag: String,
    /** What's new; may be empty. The app shows [brief]. */
    val notes: String,
) {
    /** [notes] short enough for a dialog, whatever was published. */
    val brief: String
        get() {
            val lines = notes.lines().map(String::trim).filter(String::isNotEmpty)
            val shown = lines.take(BRIEF_LINES).map { if (it.length <= BRIEF_CHARS) it else it.take(BRIEF_CHARS - 1).trimEnd() + "…" }
            return (if (lines.size > BRIEF_LINES) shown + "…" else shown).joinToString("\n")
        }

    val tag: String get() = tagOf(versionName)
    val apkName: String get() = apkNameOf(versionName)

    /** Path under a GitHub repo base URL (`https://github.com/<owner>/<repo>`). */
    val apkPath: String get() = "releases/download/$tag/$apkName"

    fun toJson(): String = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("versionName", versionName)
        .put("versionCode", versionCode)
        .put("tag", tag)
        .put("apk", apkName)
        .put("size", size)
        .put("sha256", sha256)
        .put("imageTag", imageTag)
        .put("notes", notes)
        .toString()

    companion object {
        const val SCHEMA_VERSION = 1
        const val LATEST_TAG = "app-latest"
        const val FILE_NAME = "update.json"

        /** Path under a GitHub repo base URL for the latest published manifest. */
        const val LATEST_PATH = "releases/download/$LATEST_TAG/$FILE_NAME"
        const val MAX_BYTES = 64 * 1024
        const val MAX_APK_BYTES = 512L shl 20
        const val MAX_NOTES_CHARS = 4000
        private const val BRIEF_LINES = 5
        private const val BRIEF_CHARS = 100

        private const val MAX_VERSION_CODE = 2_100_000_000L
        private val VERSION_NAME = Regex("[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}")
        private val IMAGE_TAG = Regex("[A-Za-z0-9._-]{1,64}")
        private val SHA256 = Regex("[0-9a-f]{64}")

        fun tagOf(versionName: String) = "v$versionName"
        fun apkNameOf(versionName: String) = "WinDroid-$versionName.apk"

        /** Parses [text] as an [UpdateManifest]; throws on invalid or tampered data. */
        fun parse(text: String): UpdateManifest {
            val json = JSONObject(text)
            val schema = json.getInt("schemaVersion")
            require(schema == SCHEMA_VERSION) { "unsupported schemaVersion $schema" }
            val name = json.getString("versionName")
            require(VERSION_NAME.matches(name)) { "bad versionName $name" }
            val code = json.getLong("versionCode")
            require(code in 1..MAX_VERSION_CODE) { "bad versionCode $code" }
            require(json.getString("tag") == tagOf(name)) { "tag isn't ${tagOf(name)}" }
            require(json.getString("apk") == apkNameOf(name)) { "apk isn't ${apkNameOf(name)}" }
            val size = json.getLong("size")
            require(size in 1..MAX_APK_BYTES) { "bad size $size" }
            val sha256 = json.getString("sha256").lowercase()
            require(SHA256.matches(sha256)) { "bad sha256" }
            val imageTag = if (json.isNull("imageTag")) "" else json.optString("imageTag").trim()
            if (imageTag.isNotEmpty()) require(IMAGE_TAG.matches(imageTag)) { "bad imageTag $imageTag" }
            val notes = if (json.isNull("notes")) "" else json.optString("notes").trim().take(MAX_NOTES_CHARS)
            return UpdateManifest(name, code, size, sha256, imageTag, notes)
        }

        fun parseOrNull(text: String): UpdateManifest? = try {
            parse(text)
        } catch (_: Exception) {
            null
        }
    }
}
