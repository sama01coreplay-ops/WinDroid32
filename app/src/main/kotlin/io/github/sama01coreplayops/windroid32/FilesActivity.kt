package io.github.sama01coreplayops.windroid32

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.io.File

/**
 * Two-way Android <-> Windows file transfer hub, styled with WinDroid's Windows 10 Mobile [Look].
 *
 * Lets users browse Windows Public folders (`Downloads`, `Documents`, `Pictures`, `Videos`, `Music`)
 * and `C:\` with clickable breadcrumbs, instant filtering, sorting, single/multi-file and folder import,
 * export to Android Downloads (`Downloads/WinDroid/`) or any Android app, on-demand LAN Web Portal,
 * and one-tap `.appx` / `.appxbundle` / `.msix` / `.xap` / `.cer` / `.zip` installation.
 */
class FilesActivity : Activity() {
    private enum class SortMode(val labelRes: Int) {
        NAME(R.string.files_sort_name),
        NEWEST(R.string.files_sort_newest),
        SIZE(R.string.files_sort_size),
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var session: Session
    private lateinit var portal: WebPortal
    private lateinit var look: Look

    private var rootDir: File? = null
    private var currentDir: File? = null
    private var activeTab: String = "Downloads"
    private var sortMode: SortMode = SortMode.NAME
    private var filterQuery: String = ""
    private var pendingExportFile: File? = null
    private var transferring: Boolean = false
    private var portalSyncing: Boolean = false

    private lateinit var busyBar: Bar
    private lateinit var tabViews: LinkedHashMap<String, LinearLayout>
    private lateinit var filterBar: LinearLayout
    private lateinit var filterInput: EditText
    private lateinit var breadcrumbScroll: HorizontalScrollView
    private lateinit var breadcrumbRow: LinearLayout
    private lateinit var summaryView: TextView
    private lateinit var listScroll: ScrollView
    private lateinit var listContainer: LinearLayout
    private lateinit var emptyBox: LinearLayout
    private lateinit var emptyView: TextView
    private lateinit var emptyActionBtn: Button
    private lateinit var portalToggle: Toggle
    private lateinit var portalUrlView: TextView

    private val portalListener: () -> Unit = {
        main.post { if (!isDestroyed) renderPortalBar() }
    }

    private fun epx(n: Int) = look.epx(n)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = Session.get(this)
        portal = WebPortal.get(this)
        look = Look(this)
        window.setBackgroundDrawable(ColorDrawable(look.chrome))

        val body = look.column().apply {
            setBackgroundColor(look.back)
            addView(buildHeader())
            addView(buildFolderTabs())
            addView(buildFilterBar())
            addView(buildPathStrip())
            addView(buildPortalBar())
            addView(buildListArea(), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(buildCommandBar())
        }
        val foot = buildFoot()
        val root = look.column().apply {
            setBackgroundColor(look.chrome)
            addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(foot, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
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
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::handleBack)
        }

        val initialTab = savedInstanceState?.getString(STATE_TAB)
            ?: intent.getStringExtra(EXTRA_OPEN_TAB)?.takeIf { it == "C:\\" || it in WindowsFiles.PUBLIC_FOLDERS }
            ?: "Downloads"
        savedInstanceState?.getString(STATE_SORT)?.let { runCatching { sortMode = SortMode.valueOf(it) } }
        openTab(initialTab)
        savedInstanceState?.getString(STATE_DIR)?.let { saved ->
            val f = File(saved)
            val base = rootDir
            if (base != null && f.isDirectory && WindowsFiles.isInside(base, f)) {
                currentDir = f
                refreshList()
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString(STATE_TAB, activeTab)
        out.putString(STATE_SORT, sortMode.name)
        currentDir?.absolutePath?.let { out.putString(STATE_DIR, it) }
    }

    override fun onResume() {
        super.onResume()
        if (look.old()) return recreate()
        portal.addListener(portalListener)
        renderPortalBar()
        refreshList()
    }

    override fun onPause() {
        portal.removeListener(portalListener)
        super.onPause()
    }

    private fun handleBack() {
        if (filterBar.visibility == View.VISIBLE) {
            toggleFilter(false)
            return
        }
        val cur = currentDir
        val base = rootDir
        if (cur != null && base != null && cur.canonicalFile != base.canonicalFile) {
            cur.parentFile?.let { parent ->
                if (WindowsFiles.isInside(base, parent)) {
                    currentDir = parent
                    refreshList()
                    return
                }
            }
        }
        finish()
    }

    @Deprecated("Only called before Android 13")
    override fun onBackPressed() = handleBack()

    private fun openWindows(startScreen: Boolean = false) {
        session.stayOff = false
        if (startScreen && session.state == Session.State.Running) {
            session.link?.key(0x5B, true)
            session.link?.key(0x5B, false)
        }
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        finish()
    }

    // ── Chrome, Pivot Tabs, Filter & Breadcrumbs ─────────────────────────────

    private fun buildHeader(): View = look.row().apply {
        setBackgroundColor(look.chrome)
        minimumHeight = epx(48)
        addView(look.icon(R.drawable.ic_files, look.colors.accent), LinearLayout.LayoutParams(epx(24), epx(24)).apply { marginStart = epx(12) })
        addView(look.text(face = Look.Face.SEMIBOLD).apply {
            setText(R.string.files_title)
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(11) })
        addView(look.iconButton(R.drawable.ic_search, R.string.files_search) {
            toggleFilter(filterBar.visibility != View.VISIBLE)
        }, LinearLayout.LayoutParams(epx(44), epx(48)))
        addView(look.iconButton(R.drawable.ic_sort, R.string.files_sort) { showSortMenu() }, LinearLayout.LayoutParams(epx(44), epx(48)))
    }

    private fun buildFolderTabs(): View {
        tabViews = LinkedHashMap()
        val row = look.row().apply {
            setPadding(epx(4), 0, epx(4), 0)
        }
        val tabs = WindowsFiles.PUBLIC_FOLDERS + listOf("C:\\")
        for (name in tabs) {
            val tab = look.column().apply {
                background = look.pressed()
                addView(look.text(14f).apply {
                    text = name
                    gravity = Gravity.CENTER
                    setPadding(epx(12), 0, epx(12), 0)
                }, LinearLayout.LayoutParams(WRAP_CONTENT, epx(40)))
                addView(View(context), LinearLayout.LayoutParams(MATCH_PARENT, epx(4)))
                setOnClickListener { openTab(name) }
            }
            tabViews[name] = tab
            row.addView(tab, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(look.band)
            addView(row)
        }
    }

    private fun buildFilterBar(): View {
        val like = look.text(14f)
        filterInput = EditText(this).apply {
            setHint(R.string.files_search_hint)
            setTextColor(look.fore)
            setHintTextColor(look.soft)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, like.textSize)
            typeface = like.typeface
            isSingleLine = true
            background = GradientDrawable().apply {
                setColor(look.back)
                setStroke(epx(1), look.colors.accent)
            }
            setPadding(epx(10), epx(6), epx(10), epx(6))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString()?.trim().orEmpty()
                    if (q != filterQuery) {
                        filterQuery = q
                        refreshList()
                    }
                }
            })
        }
        val clearBtn = look.iconButton(R.drawable.ic_close, R.string.files_clear) {
            if (filterInput.text.isNotEmpty()) filterInput.setText("") else toggleFilter(false)
        }
        filterBar = look.row().apply {
            setBackgroundColor(look.chrome)
            setPadding(epx(12), epx(6), epx(4), epx(6))
            visibility = View.GONE
            addView(filterInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(clearBtn, LinearLayout.LayoutParams(epx(40), epx(40)))
        }
        return filterBar
    }

    private fun toggleFilter(show: Boolean) {
        val imm = getSystemService(InputMethodManager::class.java)
        if (show) {
            filterBar.visibility = View.VISIBLE
            filterInput.requestFocus()
            imm?.showSoftInput(filterInput, InputMethodManager.SHOW_IMPLICIT)
        } else {
            filterBar.visibility = View.GONE
            if (filterInput.text.isNotEmpty()) filterInput.setText("")
            filterQuery = ""
            imm?.hideSoftInputFromWindow(filterInput.windowToken, 0)
            refreshList()
        }
    }

    private fun buildPathStrip(): View {
        breadcrumbRow = look.row().apply {
            setPadding(epx(12), epx(6), epx(12), epx(2))
        }
        breadcrumbScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(breadcrumbRow)
        }
        summaryView = look.text(12f, look.soft).apply {
            setPadding(epx(12), 0, epx(12), epx(6))
        }
        return look.column().apply {
            setBackgroundColor(look.back)
            addView(breadcrumbScroll)
            addView(summaryView)
            addView(hairline())
        }
    }

    private fun buildPortalBar(): View {
        val title = look.text(13f, look.fore, Look.Face.SEMIBOLD).apply {
            setText(R.string.portal_title)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        portalUrlView = look.text(12f, look.soft).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener {
                if (!portal.running) return@setOnClickListener
                val url = portal.primaryUrl()
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Web Portal", url))
                if (Build.VERSION.SDK_INT < 33) Toast.makeText(this@FilesActivity, R.string.copied, Toast.LENGTH_SHORT).show()
            }
        }
        portalToggle = Toggle(this, look, R.string.portal_title, portal.running) { on ->
            if (portalSyncing) return@Toggle
            if (on) {
                if (!portal.start()) {
                    Toast.makeText(this, R.string.portal_start_failed, Toast.LENGTH_SHORT).show()
                }
            } else {
                portal.stop()
            }
            renderPortalBar()
        }
        val content = look.row().apply {
            setBackgroundColor(look.chrome)
            setPadding(epx(12), epx(8), epx(6), epx(8))
            addView(look.column().apply {
                addView(title)
                addView(portalUrlView, look.full(2))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = epx(8) })
            addView(portalToggle, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        return look.column().apply {
            addView(content)
            addView(hairline())
        }
    }

    private fun buildListArea(): View {
        busyBar = Bar(this, look).apply { visibility = View.GONE }
        listContainer = look.column().apply {
            setPadding(0, epx(2), 0, epx(20))
        }
        emptyView = look.text(14f, look.soft).apply {
            gravity = Gravity.CENTER
        }
        emptyActionBtn = look.button(R.string.files_import_files) {
            if (filterQuery.isNotEmpty()) toggleFilter(false) else startImportFiles()
        }
        emptyBox = look.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(epx(24), epx(44), epx(24), epx(32))
            visibility = View.GONE
            addView(emptyView)
            addView(emptyActionBtn, look.own(16))
        }
        val scrollBody = look.column().apply {
            addView(listContainer)
            addView(emptyBox)
        }
        listScroll = look.scroll(scrollBody)
        return FrameLayout(this).apply {
            addView(listScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(busyBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    /** Windows 10 Mobile command bar: icon + concise label for core actions, plus overflow for extra commands. */
    private fun buildCommandBar(): View = look.row().apply {
        setBackgroundColor(look.band)
        fun cmd(iconRes: Int, labelRes: Int, tap: () -> Unit) {
            addView(look.column().apply {
                gravity = Gravity.CENTER
                background = look.pressed()
                setPadding(epx(4), epx(6), epx(4), epx(6))
                contentDescription = getString(labelRes)
                addView(look.icon(iconRes, look.fore), LinearLayout.LayoutParams(epx(20), epx(20)))
                addView(look.text(11f, look.fore).apply {
                    setText(labelRes)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = epx(3) })
                setOnClickListener { tap() }
            }, LinearLayout.LayoutParams(0, epx(52), 1f))
        }
        cmd(R.drawable.ic_import, R.string.files_cmd_import, ::startImportFiles)
        cmd(R.drawable.ic_folder_add, R.string.files_cmd_folder, ::startImportFolder)
        cmd(R.drawable.ic_package, R.string.files_cmd_install) {
            startActivity(Intent(this@FilesActivity, InstallActivity::class.java))
        }
        cmd(R.drawable.ic_more, R.string.more, ::showMoreMenu)
    }

    private fun buildFoot(): View = look.row().apply {
        setBackgroundColor(look.foot)
        val color = if (look.colors.light) look.fore else look.part(0.75f)
        fun cell(what: View) = addView(what, LinearLayout.LayoutParams(0, epx(48), 1f))
        cell(look.iconButton(R.drawable.ic_back, R.string.back, color, ::handleBack))
        cell(look.iconButton(R.drawable.ic_tiles, R.string.key_start, color) { openWindows(startScreen = true) })
        cell(View(context))
    }

    private fun hairline() = View(this).apply {
        setBackgroundColor(look.part(0.12f))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, epx(1).coerceAtLeast(1))
    }

    // ── State Rendering ──────────────────────────────────────────────────────

    private fun renderPortalBar() {
        portalSyncing = true
        portalToggle.isChecked = portal.running
        portalSyncing = false
        if (portal.running) {
            portalUrlView.text = getString(R.string.portal_running_url, portal.urls().joinToString(" · "))
            portalUrlView.setTextColor(look.colors.accent)
        } else {
            portalUrlView.setText(R.string.portal_stopped_hint)
            portalUrlView.setTextColor(look.soft)
        }
    }

    private fun openTab(name: String) {
        activeTab = name
        tabViews.forEach { (tabName, tab) ->
            val on = tabName == name
            tab.isSelected = on
            (tab.getChildAt(0) as TextView).setTextColor(if (on) look.colors.accent else look.soft)
            tab.getChildAt(1).setBackgroundColor(if (on) look.colors.accent else Color.TRANSPARENT)
        }
        rootDir = if (name == "C:\\") WindowsFiles.driveRoot(this) else WindowsFiles.publicFolder(this, name)
        currentDir = rootDir
        if (filterBar.visibility == View.VISIBLE) {
            filterInput.setText("")
            filterQuery = ""
        }
        refreshList()
    }

    private fun renderBreadcrumbs(drive: File, base: File, cur: File) {
        breadcrumbRow.removeAllViews()
        val chain = mutableListOf<File>()
        var node: File? = cur.canonicalFile
        val baseCanon = base.canonicalFile
        while (node != null && WindowsFiles.isInside(baseCanon, node)) {
            chain += node
            if (node == baseCanon) break
            node = node.parentFile?.canonicalFile
        }
        chain.reverse()

        chain.forEachIndexed { idx, dir ->
            if (idx > 0) {
                breadcrumbRow.addView(look.text(12f, look.soft).apply {
                    text = " › "
                })
            }
            val isLast = idx == chain.lastIndex
            val label = if (idx == 0) {
                if (activeTab == "C:\\") "C:\\" else WindowsFiles.toWindowsPath(drive, dir).substringAfterLast('\\').ifEmpty { activeTab }
            } else {
                dir.name
            }
            breadcrumbRow.addView(look.text(13f, if (isLast) look.fore else look.colors.accent, if (isLast) Look.Face.SEMIBOLD else Look.Face.REGULAR).apply {
                text = label
                background = look.pressed()
                setPadding(epx(4), epx(3), epx(4), epx(3))
                if (!isLast) {
                    setOnClickListener {
                        currentDir = dir
                        refreshList()
                    }
                }
            })
        }
        breadcrumbScroll.post { breadcrumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun refreshList() {
        listContainer.removeAllViews()
        val cur = currentDir
        val base = rootDir
        val drive = WindowsFiles.driveRoot(this)
        if (cur == null || base == null || drive == null || !cur.isDirectory) {
            breadcrumbRow.removeAllViews()
            summaryView.text = ""
            emptyView.setText(R.string.installer_drive_not_ready)
            emptyActionBtn.visibility = View.GONE
            emptyBox.visibility = View.VISIBLE
            return
        }

        renderBreadcrumbs(drive, base, cur)

        val allEntries = cur.listFiles()
            ?.filterNot { it.name.equals("desktop.ini", ignoreCase = true) || it.name.startsWith('.') }
            .orEmpty()

        val filtered = if (filterQuery.isEmpty()) {
            allEntries
        } else {
            allEntries.filter { it.name.contains(filterQuery, ignoreCase = true) }
        }

        val comparator = when (sortMode) {
            SortMode.NAME -> compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })
            SortMode.NEWEST -> compareBy<File>({ !it.isDirectory }, { -it.lastModified() }, { it.name.lowercase() })
            SortMode.SIZE -> compareBy<File>({ !it.isDirectory }, { -it.length() }, { it.name.lowercase() })
        }
        val entries = filtered.sortedWith(comparator)

        val sortLabel = getString(sortMode.labelRes)
        summaryView.text = if (filterQuery.isEmpty()) {
            getString(R.string.files_summary, entries.size, sortLabel)
        } else {
            getString(R.string.files_summary_filtered, entries.size, allEntries.size, sortLabel)
        }

        if (cur.canonicalFile != base.canonicalFile) {
            listContainer.addView(buildParentRow())
        }

        if (entries.isEmpty()) {
            emptyBox.visibility = View.VISIBLE
            if (filterQuery.isNotEmpty()) {
                emptyView.text = getString(R.string.files_empty_filter, filterQuery)
                emptyActionBtn.setText(R.string.files_clear)
                emptyActionBtn.visibility = View.VISIBLE
            } else {
                emptyView.setText(R.string.files_empty)
                emptyActionBtn.setText(R.string.files_import_files)
                emptyActionBtn.visibility = View.VISIBLE
            }
        } else {
            emptyBox.visibility = View.GONE
            for (f in entries) listContainer.addView(buildFileRow(f))
        }
        listScroll.scrollTo(0, 0)
    }

    private fun buildParentRow(): View = look.row().apply {
        minimumHeight = epx(48)
        setPadding(epx(12), epx(8), epx(12), epx(8))
        background = look.pressed()
        addView(look.icon(R.drawable.ic_back, look.soft), LinearLayout.LayoutParams(epx(20), epx(20)))
        addView(look.text(14f, look.soft).apply {
            text = ".. (${getString(R.string.files_parent)})"
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(12) })
        setOnClickListener { handleBack() }
    }

    private fun buildFileRow(file: File): View {
        val installable = !file.isDirectory && WindowsFiles.isInstallableCandidate(file.name)
        val iconRes = when {
            file.isDirectory -> R.drawable.ic_files
            installable -> R.drawable.ic_package
            else -> R.drawable.ic_file_doc
        }
        val iconColor = if (file.isDirectory || installable) look.colors.accent else look.soft

        val row = look.row().apply {
            minimumHeight = epx(60)
            setPadding(epx(12), epx(8), epx(12), epx(8))
            background = look.pressed()
        }
        row.addView(look.icon(iconRes, iconColor), LinearLayout.LayoutParams(epx(24), epx(24)))

        val nameTv = look.text(15f, look.fore).apply {
            text = file.name
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val time = DateUtils.getRelativeTimeSpanString(file.lastModified(), System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        val metaText = if (file.isDirectory) {
            "${getString(R.string.files_folder_items, file.list()?.size ?: 0)} · $time"
        } else {
            "${Formatter.formatShortFileSize(this, file.length())} · $time"
        }
        val metaTv = look.text(13f, look.soft).apply {
            text = metaText
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(look.column().apply {
            addView(nameTv)
            addView(metaTv, look.full(2))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(12) })

        if (installable) {
            val installAction = look.button(R.string.files_install_badge) { openInstallerFor(file) }.apply {
                background = look.pressed(ColorDrawable(look.colors.accent), look.part(0.4f))
                setTextColor(Color.WHITE)
                minHeight = epx(30)
                setPadding(epx(12), epx(4), epx(12), epx(4))
            }
            row.addView(installAction, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = epx(8) })
        }

        row.setOnClickListener {
            if (file.isDirectory) {
                currentDir = file
                refreshList()
            } else {
                showFileActions(file)
            }
        }
        row.setOnLongClickListener {
            showFileActions(file)
            true
        }
        return row
    }

    // ── Menus & Dialogs (Windows 10 Mobile Ask / AskChoice / AskText) ────────

    private fun showSortMenu() {
        val actions = SortMode.entries.map { mode ->
            val prefix = if (mode == sortMode) "✓  " else ""
            (prefix + getString(mode.labelRes)) to {
                sortMode = mode
                refreshList()
            }
        }
        AskChoice(this, getString(R.string.files_sort), actions = actions).show()
    }

    private fun showMoreMenu() {
        val actions = listOf<Pair<CharSequence, () -> Unit>>(
            getString(R.string.files_new_folder) to { showNewFolderDialog() },
            getString(R.string.files_sort) to { showSortMenu() },
            getString(R.string.files_action_refresh) to { refreshList() },
            getString(R.string.files_system_app) to {
                runCatching { startActivity(WindowsFiles.openSystemFilesIntent(this)) }
                    .onFailure { Toast.makeText(this, R.string.files_system_app_missing, Toast.LENGTH_SHORT).show() }
            },
        )
        AskChoice(this, getString(R.string.files_title), actions = actions).show()
    }

    private fun showFileActions(file: File) {
        val actions = mutableListOf<Pair<CharSequence, () -> Unit>>()
        if (!file.isDirectory && WindowsFiles.isInstallableCandidate(file.name)) {
            actions += getString(R.string.files_action_install) to { openInstallerFor(file) }
        }
        if (!file.isDirectory) {
            actions += getString(R.string.files_action_export_downloads) to { exportToDownloads(file) }
            actions += getString(R.string.files_action_save_as) to { startSaveAs(file) }
            actions += getString(R.string.files_action_share) to { shareFile(file) }
            actions += getString(R.string.files_action_open_android) to { openInAndroid(file) }
        }
        val canModify = activeTab != "C:\\" || !WindowsFiles.PUBLIC_FOLDERS.any { it.equals(file.name, ignoreCase = true) }
        if (canModify) {
            actions += getString(R.string.files_action_rename) to { showRenameDialog(file) }
            actions += getString(R.string.files_action_delete) to { confirmDelete(file) }
        }
        if (actions.isEmpty()) return

        val subtitle = if (file.isDirectory) {
            getString(R.string.files_folder_items, file.list()?.size ?: 0)
        } else {
            Formatter.formatShortFileSize(this, file.length())
        }
        AskChoice(this, file.name, subtitle, actions).show()
    }

    private fun showNewFolderDialog() {
        val cur = currentDir ?: return
        AskText(this, getString(R.string.files_new_folder), getString(R.string.files_new_folder_hint)) { raw ->
            val name = SharedFiles.named(raw)
            if (name.isBlank() || name == "_") return@AskText
            val dst = File(cur, name)
            if (dst.exists()) {
                Toast.makeText(this, R.string.files_folder_exists, Toast.LENGTH_SHORT).show()
            } else if (dst.mkdirs()) {
                Toast.makeText(this, getString(R.string.files_folder_created, name), Toast.LENGTH_SHORT).show()
                refreshList()
            }
        }.show()
    }

    private fun showRenameDialog(file: File) {
        AskText(this, getString(R.string.files_action_rename), initial = file.name) { raw ->
            val name = SharedFiles.named(raw)
            if (name.isBlank() || name == file.name) return@AskText
            val dst = File(file.parentFile, name)
            if (file.renameTo(dst)) refreshList()
            else Toast.makeText(this, R.string.files_rename_failed, Toast.LENGTH_SHORT).show()
        }.show()
    }

    private fun confirmDelete(file: File) {
        Ask(
            this,
            getString(R.string.files_action_delete),
            getString(R.string.files_delete_confirm, file.name),
            yes = R.string.files_action_delete,
        ) {
            WindowsFiles.deleteRecursivelySafe(file)
            refreshList()
        }.show()
    }

    // ── File Transfer Operations ─────────────────────────────────────────────

    private fun setBusy(busy: Boolean) {
        transferring = busy
        busyBar.visibility = if (busy) View.VISIBLE else View.GONE
        busyBar.done = null
    }

    private fun startImportFiles() {
        if (transferring) {
            Toast.makeText(this, R.string.files_busy, Toast.LENGTH_SHORT).show()
            return
        }
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        runCatching { startActivityForResult(i, REQ_IMPORT_FILES) }
    }

    private fun startImportFolder() {
        if (transferring) {
            Toast.makeText(this, R.string.files_busy, Toast.LENGTH_SHORT).show()
            return
        }
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        runCatching { startActivityForResult(i, REQ_IMPORT_FOLDER) }
    }

    private fun openInstallerFor(file: File) {
        startActivity(
            Intent(this, InstallActivity::class.java)
                .putExtra(InstallActivity.EXTRA_LOCAL_FILE, file.absolutePath),
        )
    }

    private fun exportToDownloads(file: File) {
        if (transferring) {
            Toast.makeText(this, R.string.files_busy, Toast.LENGTH_SHORT).show()
            return
        }
        setBusy(true)
        Thread({
            try {
                WindowsFiles.exportToAndroidDownloads(this, file)
                main.post {
                    if (isDestroyed) return@post
                    setBusy(false)
                    Toast.makeText(this, getString(R.string.files_exported_downloads, file.name), Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                main.post {
                    if (isDestroyed) return@post
                    setBusy(false)
                    Toast.makeText(this, e.message ?: "$e", Toast.LENGTH_LONG).show()
                }
            }
        }, "export-dl").start()
    }

    private fun startSaveAs(file: File) {
        pendingExportFile = file
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = WindowsFiles.mimeTypeFor(file.name)
            putExtra(Intent.EXTRA_TITLE, file.name)
        }
        runCatching { startActivityForResult(i, REQ_EXPORT_FILE) }
    }

    private fun shareFile(file: File) {
        val uri = WindowsFileProvider.uriFor(this, file)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = WindowsFiles.mimeTypeFor(file.name)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(i, file.name))
    }

    private fun openInAndroid(file: File) {
        val uri = WindowsFileProvider.uriFor(this, file)
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, WindowsFiles.mimeTypeFor(file.name))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(i, file.name)) }
            .onFailure { Toast.makeText(this, it.message ?: "$it", Toast.LENGTH_LONG).show() }
    }

    @Deprecated("Uses standard Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        val cur = currentDir ?: return

        when (requestCode) {
            REQ_IMPORT_FILES -> {
                val uris = mutableListOf<Uri>()
                data.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris += it }
                }
                if (uris.isEmpty()) data.data?.let { uris += it }
                if (uris.isEmpty()) return
                setBusy(true)
                Toast.makeText(this, R.string.files_importing, Toast.LENGTH_SHORT).show()
                Thread({
                    try {
                        var imported = 0
                        for (u in uris) {
                            WindowsFiles.importUri(this, u, cur)
                            imported++
                        }
                        main.post {
                            if (isDestroyed) return@post
                            setBusy(false)
                            Toast.makeText(this, getString(R.string.files_imported_count, imported), Toast.LENGTH_SHORT).show()
                            refreshList()
                        }
                    } catch (e: Exception) {
                        main.post {
                            if (isDestroyed) return@post
                            setBusy(false)
                            Toast.makeText(this, e.message ?: "$e", Toast.LENGTH_LONG).show()
                        }
                    }
                }, "import-files").start()
            }
            REQ_IMPORT_FOLDER -> {
                val tree = data.data ?: return
                setBusy(true)
                Toast.makeText(this, R.string.files_importing, Toast.LENGTH_SHORT).show()
                Thread({
                    try {
                        val n = WindowsFiles.importTree(this, tree, cur)
                        main.post {
                            if (isDestroyed) return@post
                            setBusy(false)
                            Toast.makeText(this, getString(R.string.files_imported_count, n), Toast.LENGTH_LONG).show()
                            refreshList()
                        }
                    } catch (e: Exception) {
                        main.post {
                            if (isDestroyed) return@post
                            setBusy(false)
                            Toast.makeText(this, e.message ?: "$e", Toast.LENGTH_LONG).show()
                        }
                    }
                }, "import-folder").start()
            }
            REQ_EXPORT_FILE -> {
                val src = pendingExportFile ?: return
                val dst = data.data ?: return
                setBusy(true)
                Thread({
                    try {
                        WindowsFiles.exportToUri(this, src, dst)
                        main.post {
                            if (isDestroyed) return@post
                            setBusy(false)
                            Toast.makeText(this, R.string.files_saved, Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: Exception) {
                        main.post {
                            if (isDestroyed) return@post
                            setBusy(false)
                            Toast.makeText(this, e.message ?: "$e", Toast.LENGTH_LONG).show()
                        }
                    }
                }, "export-uri").start()
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_TAB = "open_tab"
        private const val STATE_TAB = "tab"
        private const val STATE_DIR = "dir"
        private const val STATE_SORT = "sort"

        private const val REQ_IMPORT_FILES = 201
        private const val REQ_IMPORT_FOLDER = 202
        private const val REQ_EXPORT_FILE = 203
    }
}
