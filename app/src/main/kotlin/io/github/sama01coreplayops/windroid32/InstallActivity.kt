package io.github.sama01coreplayops.windroid32

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.io.File

/**
 * Universal Windows App Installer & Android Share-to-Windows entry point, styled with WinDroid's
 * Windows 10 Mobile [Look].
 *
 * Handles:
 * - Direct launch from Settings / File Transfer ("Install Windows App")
 * - Android `ACTION_VIEW` on `.appx`, `.appxbundle`, `.msix`, `.msixbundle`, `.xap`, `.cer`
 * - Android `ACTION_SEND` / `ACTION_SEND_MULTIPLE` for app packages OR regular files (quick copy into Windows)
 */
class InstallActivity : Activity() {
    private lateinit var session: Session
    private lateinit var look: Look
    private val main = Handler(Looper.getMainLooper())

    private var selectedFile: File? = null
    private var selectedInfo: AppInstaller.PackageInfo? = null
    private val extraDeps = mutableListOf<File>()
    private var extraCert: File? = null
    private var selectedMode = AppInstaller.Mode.AUTO
    private var activeJobId: String? = null
    private var pollActive = false
    private var busy = false
    private var installerMode = false

    // Shared non-app files mode
    private var sharedUris: List<Uri> = emptyList()
    private var selectedTargetFolder = "Downloads"

    // Shared chrome views
    private lateinit var headerTitle: TextView
    private lateinit var busyBar: Bar
    private lateinit var contentHost: LinearLayout

    // App installer mode views
    private var pkgPanel: LinearLayout? = null
    private var pkgTitleView: TextView? = null
    private var pkgBadgeView: TextView? = null
    private var pkgMetaBox: LinearLayout? = null
    private var pkgWarnBox: LinearLayout? = null
    private var pkgWarnView: TextView? = null
    private var pickBtn: Button? = null
    private var browseLink: View? = null
    private var extrasContainer: LinearLayout? = null
    private var modeAutoRow: OptionRow? = null
    private var modeLooseRow: OptionRow? = null
    private var installBtn: Button? = null
    private var openWindowsBtn: Button? = null
    private var statusView: TextView? = null
    private var hasExplicitStatus = false

    private val onSession: (Session.State) -> Unit = {
        if (!isDestroyed) syncSessionUi()
    }

    private fun epx(n: Int) = look.epx(n)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = Session.get(this)
        look = Look(this)
        window.setBackgroundDrawable(ColorDrawable(look.chrome))

        busyBar = Bar(this, look).apply { visibility = View.GONE }
        contentHost = look.column().apply {
            setPadding(epx(12), 0, epx(12), epx(32))
        }
        val body = look.column().apply {
            setBackgroundColor(look.back)
            addView(buildHeader())
            addView(FrameLayout(context).apply {
                addView(look.scroll(contentHost).apply { isFillViewport = false })
                addView(busyBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        val foot = buildFoot()
        val root = look.column().apply {
            setBackgroundColor(look.chrome)
            addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(foot, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                body.setPadding(bars.left, bars.top, bars.right, 0)
                foot.setPadding(bars.left + epx(12), 0, bars.right + epx(12), bars.bottom)
                insets
            }
        }
        setContentView(root)
        Look.bars(this)
        Look.dress(this, look.colors.light)
        window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.navigationBars())
        }
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::finish)
        }

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (look.old()) return recreate()
        session.watch(onSession)
        syncSessionUi()
    }

    override fun onPause() {
        session.unwatch(onSession)
        super.onPause()
    }

    override fun onDestroy() {
        pollActive = false
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ── Chrome & Helpers ─────────────────────────────────────────────────────

    private fun buildHeader(): View = look.row().apply {
        setBackgroundColor(look.chrome)
        minimumHeight = epx(48)
        addView(look.icon(R.drawable.ic_package, look.colors.accent), LinearLayout.LayoutParams(epx(24), epx(24)).apply { marginStart = epx(12) })
        headerTitle = look.text(face = Look.Face.SEMIBOLD).apply {
            setText(R.string.installer_title)
            isAccessibilityHeading = true
        }
        addView(headerTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(11) })
    }

    private fun buildFoot(): View = look.row().apply {
        setBackgroundColor(look.foot)
        val color = if (look.colors.light) look.fore else look.part(0.75f)
        fun cell(what: View) = addView(what, LinearLayout.LayoutParams(0, epx(48), 1f))
        cell(look.iconButton(R.drawable.ic_back, R.string.back, color, ::finish))
        cell(look.iconButton(R.drawable.ic_tiles, R.string.key_start, color) { openWindows(startScreen = true) })
        cell(View(context))
    }

    private fun stylePrimaryButton(button: Button, enabled: Boolean) {
        button.isEnabled = enabled
        if (enabled) {
            button.background = look.pressed(ColorDrawable(look.colors.accent), look.part(0.4f))
            button.setTextColor(Color.WHITE)
        } else {
            button.background = ColorDrawable(look.part(0.15f))
            button.setTextColor(look.part(0.4f))
        }
    }

    private fun setBusy(active: Boolean) {
        busy = active
        busyBar.visibility = if (active) View.VISIBLE else View.GONE
        busyBar.done = null
    }

    private fun handleIncomingIntent(intent: Intent?) {
        contentHost.removeAllViews()
        pollActive = false
        activeJobId = null
        selectedFile = null
        selectedInfo = null
        extraDeps.clear()
        extraCert = null
        hasExplicitStatus = false
        setBusy(false)

        val localPath = intent?.getStringExtra(EXTRA_LOCAL_FILE)
        if (!localPath.isNullOrBlank()) {
            buildInstallerUi()
            val f = File(localPath)
            if (f.isFile) loadPackageFile(f) else showStatus(getString(R.string.installer_file_missing), isError = true)
            return
        }

        when (intent?.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data
                buildInstallerUi()
                if (uri != null) importUriForInstall(uri)
            }
            Intent.ACTION_SEND -> {
                val uri = extractStreamUri(intent)
                if (uri != null) {
                    val name = WindowsFiles.displayName(this, uri)
                    if (WindowsFiles.isWindowsAppFile(name)) {
                        buildInstallerUi()
                        importUriForInstall(uri)
                    } else {
                        sharedUris = listOf(uri)
                        buildQuickSendUi(showInstallButton = WindowsFiles.isInstallableCandidate(name))
                    }
                } else {
                    buildInstallerUi()
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = extractMultipleStreamUris(intent)
                if (uris.size == 1 && WindowsFiles.isWindowsAppFile(WindowsFiles.displayName(this, uris[0]))) {
                    buildInstallerUi()
                    importUriForInstall(uris[0])
                } else if (uris.isNotEmpty()) {
                    sharedUris = uris
                    buildQuickSendUi(showInstallButton = false)
                } else {
                    buildInstallerUi()
                }
            }
            else -> buildInstallerUi()
        }
    }

    @Suppress("DEPRECATION")
    private fun extractStreamUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun extractMultipleStreamUris(intent: Intent): List<Uri> =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()

    // ── Mode A: Universal Windows App Installer ──────────────────────────────

    private fun buildInstallerUi() {
        installerMode = true
        headerTitle.setText(R.string.installer_title)
        contentHost.removeAllViews()

        // 1. Package section
        contentHost.addView(look.heading(getString(R.string.installer_section_package)), look.full(20))
        contentHost.addView(look.text(13f, look.soft).apply {
            setText(R.string.installer_subtitle)
        }, look.full(8))

        val titleTv = look.text(16f, look.fore, Look.Face.SEMIBOLD).apply {
            setText(R.string.installer_no_package)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val badgeTv = look.text(11f, Color.WHITE, Look.Face.SEMIBOLD).apply {
            setBackgroundColor(look.colors.accent)
            setPadding(epx(8), epx(2), epx(8), epx(2))
            visibility = View.GONE
        }
        val metaBox = look.column()
        val warnTv = look.text(13f, if (look.colors.light) WARN_LIGHT else WARN_DARK)
        val warnBox = look.column().apply {
            background = GradientDrawable().apply {
                setColor(if (look.colors.light) 0x1AF59E0B else 0x22FBBF24)
                setStroke(epx(1), if (look.colors.light) WARN_LIGHT else WARN_DARK)
            }
            setPadding(epx(10), epx(8), epx(10), epx(8))
            visibility = View.GONE
            addView(warnTv)
        }
        val accentStripe = View(this).apply { setBackgroundColor(look.colors.accent) }
        val innerCol = look.column().apply {
            setPadding(epx(12), epx(10), epx(12), epx(10))
            addView(look.row().apply {
                addView(titleTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(badgeTv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = epx(8) })
            })
            addView(metaBox, look.full(6))
            addView(warnBox, look.full(8))
        }
        val panel = look.row().apply {
            setBackgroundColor(look.band)
            gravity = Gravity.FILL_VERTICAL
            addView(accentStripe, LinearLayout.LayoutParams(epx(3), MATCH_PARENT))
            addView(innerCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        pkgPanel = panel
        pkgTitleView = titleTv
        pkgBadgeView = badgeTv
        pkgMetaBox = metaBox
        pkgWarnBox = warnBox
        pkgWarnView = warnTv
        contentHost.addView(panel, look.full(12))

        val pick = look.button(R.string.installer_pick_package) { pickFile(REQ_PICK_PKG, multiple = false) }
        val addDep = look.button(R.string.installer_add_dep) { pickFile(REQ_PICK_DEP, multiple = true) }
        val addCert = look.button(R.string.installer_add_cert) { pickFile(REQ_PICK_CERT, multiple = false) }
        pickBtn = pick
        contentHost.addView(pick, look.full(10))
        contentHost.addView(look.pair(addDep, addCert), look.full(6))

        val browse = look.link(R.string.installer_browse_files) {
            startActivity(Intent(this, FilesActivity::class.java))
        }
        browseLink = browse
        contentHost.addView(browse, look.own(4))

        val extras = look.column().apply { visibility = View.GONE }
        extrasContainer = extras
        contentHost.addView(extras, look.full(8))

        // 2. Installation method section
        contentHost.addView(look.heading(getString(R.string.installer_mode_label)), look.full(26))
        val autoRow = OptionRow(
            this, look,
            getString(R.string.installer_mode_auto_title),
            getString(R.string.installer_mode_auto_desc),
            initialChecked = selectedMode == AppInstaller.Mode.AUTO,
        ) { selectMode(AppInstaller.Mode.AUTO) }
        val looseRow = OptionRow(
            this, look,
            getString(R.string.installer_mode_loose_title),
            getString(R.string.installer_mode_loose_desc),
            initialChecked = selectedMode == AppInstaller.Mode.LOOSE_DEV,
        ) { selectMode(AppInstaller.Mode.LOOSE_DEV) }
        modeAutoRow = autoRow
        modeLooseRow = looseRow
        contentHost.addView(autoRow, look.full(8))
        contentHost.addView(looseRow, look.full(4))

        // 3. Action & live status section
        contentHost.addView(look.heading(getString(R.string.installer_section_status)), look.full(26))
        val status = look.text(13f, look.soft).apply {
            setTextIsSelectable(true)
        }
        statusView = status
        contentHost.addView(status, look.full(8))

        val install = look.button(R.string.installer_install_now) { startInstall() }
        val openWin = look.button(R.string.installer_open_windows) { openWindows() }.apply {
            visibility = View.GONE
        }
        installBtn = install
        openWindowsBtn = openWin
        stylePrimaryButton(install, enabled = false)
        contentHost.addView(install, look.full(14))
        contentHost.addView(openWin, look.full(8))

        syncSessionUi()
    }

    private fun selectMode(mode: AppInstaller.Mode) {
        selectedMode = mode
        modeAutoRow?.checked = mode == AppInstaller.Mode.AUTO
        modeLooseRow?.checked = mode == AppInstaller.Mode.LOOSE_DEV
    }

    private fun syncSessionUi() {
        if (!installerMode) return
        val running = session.state == Session.State.Running
        val starting = session.state == Session.State.Starting
        val canInstall = !busy && !pollActive && selectedInfo != null && selectedInfo?.format != AppInstaller.Format.UNKNOWN

        installBtn?.let { btn ->
            btn.setText(if (running) R.string.installer_install_now else R.string.installer_start_and_install)
            stylePrimaryButton(btn, enabled = canInstall)
        }
        if (running) openWindowsBtn?.visibility = View.VISIBLE

        if (!hasExplicitStatus) {
            val res = when {
                running -> R.string.installer_windows_running
                starting -> R.string.installer_windows_starting
                else -> R.string.installer_windows_off_hint
            }
            statusView?.setTextColor(look.soft)
            statusView?.setText(res)
        }
    }

    private fun pickFile(requestCode: Int, multiple: Boolean) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        runCatching { startActivityForResult(i, requestCode) }
            .onFailure { Toast.makeText(this, it.message ?: "$it", Toast.LENGTH_LONG).show() }
    }

    @Deprecated("Uses standard Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris += it }
        }
        if (uris.isEmpty()) data.data?.let { uris += it }
        if (uris.isEmpty()) return

        when (requestCode) {
            REQ_PICK_PKG -> importUriForInstall(uris.first())
            REQ_PICK_DEP -> importExtraFiles(uris, isCert = false)
            REQ_PICK_CERT -> importExtraFiles(listOf(uris.first()), isCert = true)
        }
    }

    private fun importUriForInstall(uri: Uri) {
        setBusy(true)
        syncSessionUi()
        showStatus(getString(R.string.installer_reading))
        Thread({
            try {
                val cacheDir = File(cacheDir, "install_pick").apply { mkdirs() }
                val copied = WindowsFiles.importUri(this, uri, cacheDir)
                main.post {
                    if (isDestroyed) return@post
                    setBusy(false)
                    loadPackageFile(copied)
                }
            } catch (e: Exception) {
                main.post {
                    if (isDestroyed) return@post
                    setBusy(false)
                    showStatus(e.message ?: "$e", isError = true)
                    syncSessionUi()
                }
            }
        }, "inspect-pkg").start()
    }

    private fun importExtraFiles(uris: List<Uri>, isCert: Boolean) {
        setBusy(true)
        Thread({
            try {
                val cacheDir = File(cacheDir, "install_extras").apply { mkdirs() }
                val imported = uris.map { WindowsFiles.importUri(this, it, cacheDir) }
                main.post {
                    if (isDestroyed) return@post
                    setBusy(false)
                    if (isCert) {
                        extraCert = imported.firstOrNull()
                    } else {
                        for (f in imported) {
                            if (extraDeps.none { it.absolutePath == f.absolutePath }) extraDeps += f
                        }
                    }
                    renderExtras()
                    syncSessionUi()
                }
            } catch (e: Exception) {
                main.post {
                    if (isDestroyed) return@post
                    setBusy(false)
                    Toast.makeText(this, e.message ?: "$e", Toast.LENGTH_LONG).show()
                }
            }
        }, "extra-pkg").start()
    }

    private fun loadPackageFile(file: File) {
        selectedFile = file
        val info = AppInstaller.inspect(file)
        selectedInfo = info
        hasExplicitStatus = false

        pkgTitleView?.text = info.displayName
        pkgBadgeView?.apply {
            text = info.format.label
            visibility = View.VISIBLE
        }
        pickBtn?.setText(R.string.installer_change_package)
        browseLink?.visibility = View.GONE

        val metaBox = pkgMetaBox ?: return
        metaBox.removeAllViews()
        fun addMeta(labelRes: Int, value: String, valueColor: Int = look.fore) {
            metaBox.addView(look.row().apply {
                gravity = Gravity.TOP
                addView(look.text(13f, look.soft).apply {
                    text = getString(labelRes)
                }, LinearLayout.LayoutParams(epx(92), WRAP_CONTENT))
                addView(look.text(13f, valueColor).apply {
                    text = value
                    setTextIsSelectable(true)
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(8) })
            }, look.full(3))
        }

        addMeta(R.string.installer_file_label, "${file.name} (${Formatter.formatShortFileSize(this, file.length())})")
        if (info.version.isNotBlank()) addMeta(R.string.installer_version_label, info.version)
        if (info.architecture.isNotBlank()) addMeta(R.string.installer_arch_label, info.architecture)
        if (info.publisher.isNotBlank()) addMeta(R.string.installer_publisher_label, info.publisher)
        if (info.format != AppInstaller.Format.CERT && info.format != AppInstaller.Format.XAP && info.format != AppInstaller.Format.UNKNOWN) {
            val sigText = if (info.isSigned) getString(R.string.installer_signed_yes) else getString(R.string.installer_signed_no)
            val sigColor = if (info.isSigned) successColor() else warnColor()
            addMeta(R.string.installer_signature_label, sigText, sigColor)
        }
        if (info.dependencies.isNotEmpty()) {
            addMeta(R.string.installer_deps_label, info.dependencies.joinToString(", "))
        }
        if (info.bundledDepsCount > 0) {
            metaBox.addView(look.text(13f, look.colors.accent).apply {
                text = getString(R.string.installer_bundled_deps, info.bundledDepsCount)
            }, look.full(4))
        }
        if (info.sidecarCertName != null && info.format == AppInstaller.Format.ZIP) {
            metaBox.addView(look.text(13f, look.colors.accent).apply {
                text = getString(R.string.installer_sidecar_cert, info.sidecarCertName)
            }, look.full(4))
        }

        if (info.warnings.isNotEmpty()) {
            pkgWarnView?.text = info.warnings.joinToString("\n") { "• $it" }
            pkgWarnBox?.visibility = View.VISIBLE
        } else {
            pkgWarnBox?.visibility = View.GONE
        }

        if (info.format == AppInstaller.Format.UNKNOWN) {
            showStatus(getString(R.string.installer_unknown_package), isError = true)
        }
        renderExtras()
        syncSessionUi()
    }

    private fun renderExtras() {
        val box = extrasContainer ?: return
        box.removeAllViews()
        if (extraDeps.isEmpty() && extraCert == null) {
            box.visibility = View.GONE
            return
        }
        box.visibility = View.VISIBLE

        fun addChipRow(badgeRes: Int, file: File, onRemove: () -> Unit) {
            val row = look.row().apply {
                setBackgroundColor(look.band)
                setPadding(epx(10), epx(4), epx(4), epx(4))
                addView(look.text(11f, look.colors.accent, Look.Face.SEMIBOLD).apply {
                    setText(badgeRes)
                })
                addView(look.text(13f, look.fore).apply {
                    text = file.name
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(8) })
                addView(look.iconButton(R.drawable.ic_close, R.string.files_clear, look.soft) {
                    onRemove()
                    renderExtras()
                }.apply {
                    contentDescription = getString(R.string.installer_remove_extra, file.name)
                }, LinearLayout.LayoutParams(epx(36), epx(36)))
            }
            box.addView(row, look.full(4))
        }

        extraDeps.toList().forEach { dep ->
            addChipRow(R.string.installer_dep_badge, dep) { extraDeps.remove(dep) }
        }
        extraCert?.let { cert ->
            addChipRow(R.string.installer_cert_badge, cert) { extraCert = null }
        }
    }

    private fun startInstall() {
        val file = selectedFile ?: return
        if (busy || pollActive) return
        if (WindowsFiles.driveRoot(this) == null) {
            showStatus(getString(R.string.installer_drive_not_ready), isError = true)
            return
        }
        setBusy(true)
        syncSessionUi()
        showStatus(getString(R.string.installer_preparing))

        val depsCopy = extraDeps.toList()
        val certCopy = extraCert
        val mode = selectedMode
        Thread({
            try {
                val jobId = AppInstaller.prepareAndQueue(this, file, mode, depsCopy, certCopy)
                main.post {
                    if (isDestroyed) return@post
                    activeJobId = jobId
                    if (session.state != Session.State.Running) {
                        session.start()
                        openWindowsBtn?.visibility = View.VISIBLE
                        showStatus(getString(R.string.installer_queued_starting))
                    } else {
                        showStatus(getString(R.string.installer_running))
                    }
                    startPolling(jobId)
                }
            } catch (e: Exception) {
                main.post {
                    if (isDestroyed) return@post
                    setBusy(false)
                    showStatus(e.message ?: "$e", isError = true)
                    syncSessionUi()
                }
            }
        }, "queue-install").start()
    }

    private fun startPolling(jobId: String) {
        pollActive = true
        syncSessionUi()
        val runnable = object : Runnable {
            override fun run() {
                if (!pollActive || isDestroyed || activeJobId != jobId) return
                val st = AppInstaller.readStatus(this@InstallActivity, jobId)
                if (st != null) {
                    if (st.isSuccess) {
                        pollActive = false
                        setBusy(false)
                        openWindowsBtn?.visibility = View.VISIBLE
                        val methodTag = if (st.method.isNotBlank()) " (${st.method})" else ""
                        showStatus(getString(R.string.installer_done) + methodTag, isSuccess = true)
                        syncSessionUi()
                        return
                    }
                    if (st.state == "error") {
                        pollActive = false
                        setBusy(false)
                        showStatus(AppInstaller.explainError(this@InstallActivity, st), isError = true)
                        syncSessionUi()
                        return
                    }
                    showStatus("${st.step}: ${st.message}")
                }
                main.postDelayed(this, 800L)
            }
        }
        main.postDelayed(runnable, 500L)
    }

    private fun showStatus(text: String, isError: Boolean = false, isSuccess: Boolean = false) {
        hasExplicitStatus = true
        statusView?.text = text
        statusView?.setTextColor(
            when {
                isError -> dangerColor()
                isSuccess -> successColor()
                else -> look.fore
            },
        )
    }

    // ── Mode B: Quick Send-to-Windows for Shared Android Files ───────────────

    private fun buildQuickSendUi(showInstallButton: Boolean) {
        installerMode = false
        headerTitle.setText(R.string.send_to_windows_title)
        contentHost.removeAllViews()

        val names = sharedUris.map { WindowsFiles.displayName(this, it) }
        val totalBytes = sharedUris.sumOf { WindowsFiles.fileSize(this, it).coerceAtLeast(0L) }

        contentHost.addView(look.heading(getString(R.string.send_to_windows_section)), look.full(20))
        contentHost.addView(look.text(14f, look.fore).apply {
            text = getString(
                R.string.send_to_windows_summary,
                names.size,
                if (totalBytes > 0L) " (${Formatter.formatShortFileSize(this@InstallActivity, totalBytes)})" else "",
            )
        }, look.full(8))

        val filesPanel = look.column().apply {
            setBackgroundColor(look.band)
            setPadding(epx(12), epx(8), epx(12), epx(8))
            for (name in names.take(8)) {
                val isApp = WindowsFiles.isInstallableCandidate(name)
                addView(look.row().apply {
                    setPadding(0, epx(4), 0, epx(4))
                    addView(look.icon(if (isApp) R.drawable.ic_package else R.drawable.ic_file_doc, if (isApp) look.colors.accent else look.soft), LinearLayout.LayoutParams(epx(18), epx(18)))
                    addView(look.text(13f, look.fore).apply {
                        text = name
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(8) })
                })
            }
            if (names.size > 8) {
                addView(look.text(12f, look.soft).apply {
                    text = "… (+${names.size - 8})"
                }, look.full(4))
            }
        }
        contentHost.addView(filesPanel, look.full(10))

        contentHost.addView(look.heading(getString(R.string.send_to_windows_dest)), look.full(24))
        val folderRow = look.row()
        val chips = mutableListOf<TextView>()
        fun styleChips() {
            chips.forEach { tv ->
                val active = tv.text.toString() == selectedTargetFolder
                tv.setTextColor(if (active) Color.WHITE else look.fore)
                tv.background = look.pressed(ColorDrawable(if (active) look.colors.accent else look.band))
            }
        }
        for (folder in WindowsFiles.PUBLIC_FOLDERS) {
            val tv = look.text(14f).apply {
                text = folder
                maxLines = 1
                setPadding(epx(14), epx(8), epx(14), epx(8))
                setOnClickListener {
                    selectedTargetFolder = folder
                    styleChips()
                }
            }
            chips += tv
            folderRow.addView(tv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = epx(6) })
        }
        styleChips()
        contentHost.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(folderRow)
        }, look.full(10))

        val sendStatus = look.text(13f, look.soft).apply {
            visibility = View.GONE
        }
        val sendBtn = look.button(R.string.send_to_windows_action)
        stylePrimaryButton(sendBtn, enabled = true)

        val openFilesBtn = look.button(R.string.send_to_windows_open_folder) {
            startActivity(
                Intent(this, FilesActivity::class.java)
                    .putExtra(FilesActivity.EXTRA_OPEN_TAB, selectedTargetFolder),
            )
            finish()
        }

        sendBtn.setOnClickListener {
            if (busy) return@setOnClickListener
            val destDir = WindowsFiles.publicFolder(this, selectedTargetFolder)
            if (destDir == null) {
                sendStatus.visibility = View.VISIBLE
                sendStatus.setTextColor(dangerColor())
                sendStatus.setText(R.string.installer_drive_not_ready)
                return@setOnClickListener
            }
            setBusy(true)
            stylePrimaryButton(sendBtn, enabled = false)
            sendStatus.visibility = View.VISIBLE
            sendStatus.setTextColor(look.fore)
            sendStatus.setText(R.string.files_importing)
            val target = selectedTargetFolder
            Thread({
                try {
                    var count = 0
                    for (u in sharedUris) {
                        WindowsFiles.importUri(this, u, destDir)
                        count++
                    }
                    main.post {
                        if (isDestroyed) return@post
                        setBusy(false)
                        sendStatus.setTextColor(successColor())
                        sendStatus.text = getString(R.string.files_imported_to, count, target)
                        Toast.makeText(this, sendStatus.text, Toast.LENGTH_LONG).show()
                    }
                } catch (e: Exception) {
                    main.post {
                        if (isDestroyed) return@post
                        setBusy(false)
                        stylePrimaryButton(sendBtn, enabled = true)
                        sendStatus.setTextColor(dangerColor())
                        sendStatus.text = e.message ?: "$e"
                    }
                }
            }, "send-to-win").start()
        }

        contentHost.addView(sendBtn, look.full(20))
        if (showInstallButton && sharedUris.size == 1) {
            val asAppBtn = look.button(R.string.installer_install_as_app) {
                val u = sharedUris.first()
                buildInstallerUi()
                importUriForInstall(u)
            }
            contentHost.addView(look.pair(asAppBtn, openFilesBtn), look.full(8))
        } else {
            contentHost.addView(openFilesBtn, look.full(8))
        }
        contentHost.addView(sendStatus, look.full(12))
    }

    private fun openWindows(startScreen: Boolean = false) {
        session.stayOff = false
        if (startScreen && session.state == Session.State.Running) {
            session.link?.key(0x5B, true)
            session.link?.key(0x5B, false)
        }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
        )
        finish()
    }

    private fun successColor() = if (look.colors.light) SUCCESS_LIGHT else SUCCESS_DARK
    private fun warnColor() = if (look.colors.light) WARN_LIGHT else WARN_DARK
    private fun dangerColor() = if (look.colors.light) DANGER_LIGHT else DANGER_DARK

    /** Windows 10 Mobile radio option row with custom Canvas indicator matching [Toggle]. */
    @SuppressLint("ViewConstructor")
    private class OptionRow(
        context: android.content.Context,
        private val look: Look,
        title: CharSequence,
        desc: CharSequence,
        initialChecked: Boolean,
        onSelect: () -> Unit,
    ) : LinearLayout(context) {
        var checked: Boolean = initialChecked
            set(value) {
                field = value
                isSelected = value
                dot.invalidate()
            }

        private val dot = object : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(look.epx(20), look.epx(20))
            override fun onDraw(canvas: Canvas) {
                val r = width / 2f
                val stroke = look.epx(2f)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = stroke
                paint.color = if (checked) look.colors.accent else look.part(0.75f)
                canvas.drawCircle(r, r, r - stroke / 2f, paint)
                if (checked) {
                    paint.style = Paint.Style.FILL
                    paint.color = look.colors.accent
                    canvas.drawCircle(r, r, look.epx(4.5f), paint)
                }
            }
        }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
            background = look.pressed()
            setPadding(look.epx(6), look.epx(10), look.epx(8), look.epx(10))
            isSelected = initialChecked
            addView(dot, LayoutParams(look.epx(20), look.epx(20)).apply { topMargin = look.epx(2) })
            addView(look.column().apply {
                addView(look.text(15f, look.fore).apply { text = title })
                addView(look.text(13f, look.soft).apply { text = desc }, look.full(3))
            }, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = look.epx(12) })
            setOnClickListener { onSelect() }
        }
    }

    companion object {
        const val EXTRA_LOCAL_FILE = "local_file"
        private const val REQ_PICK_PKG = 101
        private const val REQ_PICK_DEP = 102
        private const val REQ_PICK_CERT = 103

        private const val SUCCESS_DARK = 0xFF4ADE80.toInt()
        private const val SUCCESS_LIGHT = 0xFF107C10.toInt()
        private const val WARN_DARK = 0xFFFBBF24.toInt()
        private const val WARN_LIGHT = 0xFFB45309.toInt()
        private const val DANGER_DARK = 0xFFFF5C5C.toInt()
        private const val DANGER_LIGHT = 0xFFC50F1F.toInt()
    }
}
