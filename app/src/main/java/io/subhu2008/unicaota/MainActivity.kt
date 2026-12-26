package io.subhu2008.unicaota

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private enum class UiState {
        IDLE,
        CHECKING,
        UP_TO_DATE,
        AVAILABLE,
        DOWNLOADING,
        VERIFYING,
        READY,
        INSTALLING,
        ERROR
    }

    private lateinit var contentContainer: LinearLayout
    private lateinit var statusIconBg: FrameLayout
    private lateinit var statusIcon: ImageView
    private lateinit var updateChip: TextView
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var typeToggleContainer: FrameLayout
    private lateinit var typeToggleGroup: MaterialButtonToggleGroup
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var progressText: TextView
    private lateinit var btnCancel: MaterialButton
    private lateinit var changelogSectionLabel: TextView
    private lateinit var changelogCard: MaterialCardView
    private lateinit var changelogText: TextView
    private lateinit var changelogMeta: TextView
    private lateinit var infoLastInstalled: TextView
    private lateinit var rowLastVersion: LinearLayout
    private lateinit var dividerLastVersion: View
    private lateinit var infoLastVersion: TextView
    private lateinit var infoLastChecked: TextView
    private lateinit var dividerLastFlashLog: View
    private lateinit var btnLastFlashLog: LinearLayout
    private lateinit var btnLocalZipRow: LinearLayout
    private lateinit var btnPrimary: MaterialButton
    private lateinit var btnRemove: ImageButton

    private lateinit var deviceInfo: DeviceInfo
    private val checkExecutor = Executors.newSingleThreadExecutor()
    private val dateTimeFormat: DateFormat
        get() = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)

    private var state = UiState.IDLE
    private var availableCandidates: UpdateCandidates? = null
    private var availableUpdate: UpdateEntry? = null
    private var existingUnverifiedFile: File? = null
    private var partialFile: File? = null
    private var verifiedPackage: File? = null
    private var updatingToggle = false
    private var pendingConfirmInstall = false
    private var pendingAfterNotifPerm: (() -> Unit)? = null
    private var cachedHistory: OtaHistory? = null

    private val pickLocalZip =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                ensureNotificationPermission {
                    val (displayName, size) = queryUriMetadata(uri)
                    OtaDownloadService.startVerifyLocal(this, uri, displayName, size)
                }
            }
        }

    private val requestNotifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            val next = pendingAfterNotifPerm
            pendingAfterNotifPerm = null
            next?.invoke()
        }

    private val otaListener: (OtaSnapshot) -> Unit = { snap ->
        applySnapshot(snap)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.rootContainer)
        val appBar = findViewById<AppBarLayout>(R.id.appBar)
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        val bottomBar = findViewById<View>(R.id.bottomBar)
        val baseBottomPad = bottomBar.paddingBottom
        val baseBottomLeft = bottomBar.paddingLeft
        val baseBottomRight = bottomBar.paddingRight
        val baseAppBarTop = appBar.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            appBar.setPadding(bars.left, baseAppBarTop + bars.top, bars.right, 0)
            bottomBar.setPadding(
                baseBottomLeft + bars.left,
                bottomBar.paddingTop,
                baseBottomRight + bars.right,
                baseBottomPad + bars.bottom
            )
            insets
        }

        toolbar.overflowIcon = ContextCompat.getDrawable(this, R.drawable.ic_more_vert)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_check -> {
                    if (!isBusy(state)) checkForUpdates()
                    true
                }
                R.id.menu_local_zip -> {
                    if (!isBusy(state)) {
                        pickLocalZip.launch(arrayOf("application/zip", "application/octet-stream"))
                    }
                    true
                }
                else -> false
            }
        }

        contentContainer = findViewById(R.id.contentContainer)
        statusIconBg = findViewById(R.id.statusIconBg)
        statusIcon = findViewById(R.id.statusIcon)
        updateChip = findViewById(R.id.updateChip)
        statusTitle = findViewById(R.id.statusTitle)
        statusDetail = findViewById(R.id.statusDetail)
        typeToggleContainer = findViewById(R.id.typeToggleContainer)
        typeToggleGroup = findViewById(R.id.typeToggleGroup)
        progressBar = findViewById(R.id.progressBar)
        progressText = findViewById(R.id.progressText)
        btnCancel = findViewById(R.id.btnCancel)
        changelogSectionLabel = findViewById(R.id.changelogSectionLabel)
        changelogCard = findViewById(R.id.changelogCard)
        changelogText = findViewById(R.id.changelogText)
        changelogMeta = findViewById(R.id.changelogMeta)
        infoLastInstalled = findViewById(R.id.infoLastInstalled)
        rowLastVersion = findViewById(R.id.rowLastVersion)
        dividerLastVersion = findViewById(R.id.dividerLastVersion)
        infoLastVersion = findViewById(R.id.infoLastVersion)
        infoLastChecked = findViewById(R.id.infoLastChecked)
        dividerLastFlashLog = findViewById(R.id.dividerLastFlashLog)
        btnLastFlashLog = findViewById(R.id.btnLastFlashLog)
        btnLocalZipRow = findViewById(R.id.btnLocalZipRow)
        btnPrimary = findViewById(R.id.btnPrimary)
        btnRemove = findViewById(R.id.btnRemove)

        typeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingToggle || state != UiState.AVAILABLE) return@addOnButtonCheckedListener
            val candidates = availableCandidates ?: return@addOnButtonCheckedListener
            val chosen = when (checkedId) {
                R.id.btnTypeIncremental -> candidates.incremental
                R.id.btnTypeFull -> candidates.full
                else -> null
            } ?: return@addOnButtonCheckedListener
            renderAvailable(chosen)
        }

        deviceInfo = DeviceInfo.read()
        findViewById<TextView>(R.id.infoDevice).text = "${deviceInfo.device} • ${deviceInfo.model}"
        findViewById<TextView>(R.id.infoVariant).text = deviceInfo.variant.uppercase(Locale.US)
        findViewById<TextView>(R.id.infoVersion).text = deviceInfo.version
        findViewById<TextView>(R.id.infoSpl).text = deviceInfo.securityPatch
        findViewById<TextView>(R.id.infoBuilt).text = if (deviceInfo.timestamp > 0L) {
            dateTimeFormat.format(Date(deviceInfo.timestamp * 1000L))
        } else {
            "Unknown"
        }

        cachedHistory = OtaPrefs.reconcileOnLaunch(this, deviceInfo)
        refreshHistoryCard()

        btnPrimary.setOnClickListener { onPrimaryClick() }
        btnCancel.setOnClickListener { OtaDownloadService.cancelActive(this) }
        btnRemove.setOnClickListener { confirmRemove() }
        btnLastFlashLog.setOnClickListener { showLastFlashLog() }
        btnLocalZipRow.setOnClickListener {
            if (!isBusy(state)) {
                pickLocalZip.launch(arrayOf("application/zip", "application/octet-stream"))
            }
        }

        if (intent?.getBooleanExtra(OtaDownloadService.EXTRA_CONFIRM_INSTALL, false) == true) {
            pendingConfirmInstall = true
            intent.removeExtra(OtaDownloadService.EXTRA_CONFIRM_INSTALL)
        }

        showChangelog(
            heading = getString(R.string.section_changelog_current),
            body = cachedHistory?.lastChangelog.orEmpty(),
            meta = null
        )
        renderState(UiState.IDLE, getString(R.string.status_idle), getString(R.string.status_idle_sub))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(OtaDownloadService.EXTRA_CONFIRM_INSTALL, false)) {
            pendingConfirmInstall = true
            intent.removeExtra(OtaDownloadService.EXTRA_CONFIRM_INSTALL)
            maybeShowInstallConfirmation()
        }
    }

    override fun onStart() {
        super.onStart()
        OtaController.addListener(otaListener)
    }

    override fun onStop() {
        OtaController.removeListener(otaListener)
        super.onStop()
    }

    override fun onDestroy() {
        // Do NOT cancel OtaDownloadService here; downloads continue in the background.
        checkExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun isBusy(s: UiState): Boolean =
        s == UiState.CHECKING ||
            s == UiState.DOWNLOADING ||
            s == UiState.VERIFYING ||
            s == UiState.INSTALLING

    private fun refreshHistoryCard() {
        val h = OtaPrefs.read(this)
        cachedHistory = h
        infoLastInstalled.text = if (h.lastInstalledMs > 0L) {
            dateTimeFormat.format(Date(h.lastInstalledMs))
        } else {
            getString(R.string.value_not_recorded)
        }
        val showLastVer = h.lastInstalledMs > 0L && h.lastInstalledVersion.isNotBlank()
        rowLastVersion.visibility = if (showLastVer) View.VISIBLE else View.GONE
        dividerLastVersion.visibility = if (showLastVer) View.VISIBLE else View.GONE
        if (showLastVer) {
            infoLastVersion.text = buildString {
                append(h.lastInstalledVersion)
                if (h.lastInstalledSize > 0L) {
                    append(" • ${OtaPaths.formatBytes(h.lastInstalledSize)}")
                }
            }
        }
        infoLastChecked.text = if (h.lastCheckedMs > 0L) {
            dateTimeFormat.format(Date(h.lastCheckedMs))
        } else {
            getString(R.string.value_never)
        }
        val hasLog = OtaPaths.LAST_FLASH_LOG.let { it.isFile && it.canRead() && it.length() > 0L }
        dividerLastFlashLog.visibility = if (hasLog) View.VISIBLE else View.GONE
        btnLastFlashLog.visibility = if (hasLog) View.VISIBLE else View.GONE
    }

    private fun showLastFlashLog() {
        val logFile = OtaPaths.LAST_FLASH_LOG
        if (!logFile.isFile || !logFile.canRead()) return
        val text = try {
            val allLines = logFile.readLines()
            val tail = if (allLines.size > 250) allLines.takeLast(250) else allLines
            tail.joinToString("\n").takeLast(48_000)
        } catch (t: Throwable) {
            t.message ?: "Unable to read flash log"
        }
        val tv = TextView(this).apply {
            this.text = text
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.oneui_text_primary))
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val scroll = android.widget.ScrollView(this).apply {
            addView(tv)
            post { fullScroll(View.FOCUS_DOWN) }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.label_last_flash_log)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun ensureNotificationPermission(onReady: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            onReady()
        } else {
            pendingAfterNotifPerm = onReady
            requestNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun onPrimaryClick() {
        when (state) {
            UiState.IDLE, UiState.UP_TO_DATE -> checkForUpdates()
            UiState.ERROR -> {
                val entry = availableUpdate
                if (entry != null && partialFile != null) {
                    ensureNotificationPermission {
                        OtaDownloadService.startDownloadOrVerify(this, entry)
                    }
                } else {
                    checkForUpdates()
                }
            }
            UiState.AVAILABLE -> availableUpdate?.let { entry ->
                ensureNotificationPermission {
                    OtaDownloadService.startDownloadOrVerify(this, entry)
                }
            }
            UiState.READY -> verifiedPackage?.let { showInstallConfirmDialog(it) }
            else -> Unit
        }
    }

    private fun applySnapshot(snap: OtaSnapshot) {
        when (snap.phase) {
            OtaPhase.DOWNLOADING -> {
                showEntryChangelog(snap.entry, getString(R.string.section_changelog))
                renderState(
                    UiState.DOWNLOADING,
                    snap.title ?: getString(R.string.status_downloading),
                    snap.detail,
                    snap.chipText,
                    progress = snap.progress,
                    progressLabel = snap.progressText
                )
            }

            OtaPhase.VERIFYING -> {
                showEntryChangelog(snap.entry, getString(R.string.section_changelog))
                renderState(
                    UiState.VERIFYING,
                    snap.title ?: getString(R.string.status_verifying),
                    snap.detail,
                    snap.chipText,
                    progress = snap.progress,
                    progressLabel = snap.progressText
                )
            }

            OtaPhase.READY -> {
                verifiedPackage = snap.packageFile?.takeIf { it.isFile && it.length() > 0L }
                existingUnverifiedFile = null
                partialFile = null
                if (verifiedPackage != null) {
                    showEntryChangelog(snap.entry, getString(R.string.section_changelog))
                    val summary = if (snap.entry != null && snap.entry.version.isNotBlank()) {
                        buildString {
                            append(snap.entry.version)
                            val sz = verifiedPackage!!.length()
                            if (sz > 0L) append(" • ${OtaPaths.formatBytes(sz)}")
                        }
                    } else {
                        snap.detail
                    }
                    renderState(
                        UiState.READY,
                        snap.title ?: getString(R.string.status_ready),
                        summary,
                        snap.chipText
                    )
                    maybeShowInstallConfirmation()
                } else {
                    renderState(
                        UiState.IDLE,
                        getString(R.string.status_idle),
                        getString(R.string.status_idle_sub)
                    )
                }
            }

            OtaPhase.INSTALLING -> {
                renderState(
                    UiState.INSTALLING,
                    snap.title ?: getString(R.string.status_installing),
                    snap.detail,
                    snap.chipText,
                    progress = -1
                )
            }

            OtaPhase.ERROR -> {
                verifiedPackage = null
                existingUnverifiedFile = null
                partialFile = snap.packageFile?.takeIf { it.isFile && it.name.endsWith(".part") && it.length() > 0L }
                if (snap.entry != null) {
                    availableUpdate = snap.entry
                }
                renderState(
                    UiState.ERROR,
                    snap.title ?: getString(R.string.notif_error_title),
                    snap.detail,
                    snap.chipText,
                    progress = snap.progress,
                    progressLabel = snap.progressText
                )
            }

            OtaPhase.CANCELLED -> {
                verifiedPackage = null
                val entry = snap.entry ?: availableUpdate
                if (entry != null) {
                    availableUpdate = entry
                    renderAvailable(entry, snap.title ?: getString(R.string.status_cancelled))
                } else {
                    partialFile = null
                    renderState(UiState.IDLE, snap.title ?: getString(R.string.status_cancelled), null)
                }
            }

            OtaPhase.IDLE -> {
                if (state == UiState.CHECKING || state == UiState.UP_TO_DATE || state == UiState.AVAILABLE) {
                    if (snap.title != null) {
                        verifiedPackage = null
                        existingUnverifiedFile = null
                        partialFile = null
                        val entry = availableUpdate
                        if (entry != null && availableCandidates?.hasAny == true) {
                            renderAvailable(entry, snap.title)
                        } else {
                            renderState(UiState.IDLE, snap.title, snap.detail)
                        }
                    }
                    return
                }
                verifiedPackage = null
                existingUnverifiedFile = null
                partialFile = null
                renderState(
                    UiState.IDLE,
                    snap.title ?: getString(R.string.status_idle),
                    snap.detail ?: getString(R.string.status_idle_sub)
                )
            }
        }
    }

    private fun maybeShowInstallConfirmation() {
        if (!pendingConfirmInstall) return
        val file = verifiedPackage ?: OtaController.snapshot.packageFile
            ?.takeIf { it.isFile && it.length() > 0L }
            ?: return
        pendingConfirmInstall = false
        showInstallConfirmDialog(file)
    }

    private fun showInstallConfirmDialog(file: File) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm_install_title)
            .setMessage("Your device will restart into recovery (TWRP) to install:\n\n${file.name}\n\nMake sure your battery is charged.")
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.confirm_install_positive) { _, _ ->
                OtaDownloadService.installPackage(this, file)
            }
            .show()
    }

    private fun confirmRemove() {
        val file = verifiedPackage ?: existingUnverifiedFile ?: partialFile ?: OtaController.snapshot.packageFile
        val label = file?.name ?: "downloaded update"
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm_remove_title)
            .setMessage("Delete $label from storage?")
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.confirm_remove_positive) { _, _ ->
                OtaDownloadService.removePackage(this, file)
            }
            .show()
    }

    private fun checkForUpdates() {
        if (OtaController.snapshot.isBusy) return
        availableCandidates = null
        availableUpdate = null
        existingUnverifiedFile = null
        verifiedPackage = null
        val baseUrl = getString(R.string.manifest_base_url).trimEnd('/')
        val url = "$baseUrl/${deviceInfo.variant}.json"
        renderState(UiState.CHECKING, getString(R.string.status_checking), url, progress = -1)

        checkExecutor.execute {
            try {
                val body = httpGetString(url)
                val entries = UpdateManifest.parse(body)
                val candidates = UpdateManifest.findCandidates(entries, deviceInfo)
                val currentEntry = entries.firstOrNull {
                    deviceInfo.timestamp > 0L && it.datetime == deviceInfo.timestamp
                }
                OtaPrefs.recordChecked(this)
                if (currentEntry != null && currentEntry.changelog.isNotBlank()) {
                    OtaPrefs.recordCurrentChangelog(this, currentEntry.changelog)
                }
                runOnUiThread {
                    refreshHistoryCard()
                    if (!candidates.hasAny) {
                        val notes = currentEntry?.changelog?.takeIf { it.isNotBlank() }
                            ?: cachedHistory?.lastChangelog.orEmpty()
                        showChangelog(
                            heading = getString(R.string.section_changelog_current),
                            body = notes,
                            meta = currentEntry?.let {
                                buildMetaLine(it.patch, it.size, null)
                            }
                        )
                        renderState(
                            UiState.UP_TO_DATE,
                            getString(R.string.status_up_to_date),
                            "No newer ${deviceInfo.variant.uppercase(Locale.US)} build available."
                        )
                    } else {
                        availableCandidates = candidates
                        val initial = candidates.incremental ?: candidates.full!!
                        updatingToggle = true
                        typeToggleGroup.check(
                            if (initial.incremental) R.id.btnTypeIncremental else R.id.btnTypeFull
                        )
                        updatingToggle = false
                        renderAvailable(initial)
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    renderState(
                        UiState.ERROR,
                        "Update check failed",
                        t.message ?: t.javaClass.simpleName
                    )
                }
            }
        }
    }

    private fun renderAvailable(entry: UpdateEntry, title: String = getString(R.string.status_available)) {
        availableUpdate = entry
        val chip = getString(
            if (entry.incremental) R.string.update_type_incremental
            else R.string.update_type_full
        )
        val snap = OtaController.snapshot
        val existing = OtaPaths.findExistingZip(this, entry)
        val existingPart = if (existing == null) {
            OtaPaths.findExistingPart(this, entry)?.takeIf {
                OtaPrefs.matchesPartMeta(this, it, entry.urls.first(), entry.size)
            }
        } else {
            null
        }

        showEntryChangelog(entry, getString(R.string.section_changelog))

        if (snap.phase == OtaPhase.READY && snap.packageFile != null &&
            existing != null && snap.packageFile.absolutePath == existing.absolutePath
        ) {
            verifiedPackage = existing
            existingUnverifiedFile = null
            partialFile = null
            val summary = buildString {
                if (entry.version.isNotBlank()) append(entry.version)
                if (entry.size > 0L) {
                    if (isNotEmpty()) append(" • ")
                    append(OtaPaths.formatBytes(entry.size))
                }
            }
            renderState(UiState.READY, snap.title ?: getString(R.string.status_ready), summary, chip)
            return
        }

        verifiedPackage = null
        existingUnverifiedFile = existing
        partialFile = existingPart

        val partBytes = existingPart?.length() ?: 0L
        val partPct = if (partBytes > 0L && entry.size > 0L) {
            ((partBytes * 100L) / entry.size).toInt().coerceIn(0, 100)
        } else {
            -1
        }
        val partLabel = if (partBytes > 0L && entry.size > 0L) {
            "$partPct%  •  ${OtaPaths.formatBytes(partBytes)} / ${OtaPaths.formatBytes(entry.size)} • Paused"
        } else if (partBytes > 0L) {
            "${OtaPaths.formatBytes(partBytes)} downloaded • Paused"
        } else {
            null
        }

        val detail = buildString {
            append(entry.version)
            if (entry.size > 0L) append(" • ${OtaPaths.formatBytes(entry.size)}")
            if (existing != null) {
                append("\nDownloaded in ${existing.parentFile?.path}")
            }
        }.trim()
        renderState(
            UiState.AVAILABLE,
            title,
            detail,
            chipText = chip,
            progress = partPct,
            progressLabel = partLabel
        )
    }

    private fun showEntryChangelog(entry: UpdateEntry?, heading: String) {
        if (entry == null) return
        val meta = buildMetaLine(
            patch = entry.patch,
            size = entry.size,
            extra = if (entry.filename.isNotBlank()) entry.filename else null
        )
        showChangelog(heading, entry.changelog, meta)
    }

    private fun buildMetaLine(patch: String, size: Long, extra: String?): String? {
        val parts = mutableListOf<String>()
        if (patch.isNotBlank()) parts.add("Patch $patch")
        if (size > 0L) parts.add(OtaPaths.formatBytes(size))
        if (!extra.isNullOrBlank()) parts.add(extra)
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" • ")
    }

    private fun showChangelog(heading: String, body: String, meta: String?) {
        val formatted = formatChangelog(body)
        if (formatted.isBlank()) {
            changelogSectionLabel.visibility = View.GONE
            changelogCard.visibility = View.GONE
            return
        }
        changelogSectionLabel.text = heading
        changelogText.text = formatted
        changelogSectionLabel.visibility = View.VISIBLE
        changelogCard.visibility = View.VISIBLE
        if (meta.isNullOrBlank()) {
            changelogMeta.visibility = View.GONE
        } else {
            changelogMeta.text = meta
            changelogMeta.visibility = View.VISIBLE
        }
    }

    private fun formatChangelog(raw: String): String {
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return ""
        return lines.joinToString("\n") { line ->
            if (line.startsWith("•") || line.startsWith("-") || line.startsWith("*")) {
                "• ${line.drop(1).trim()}"
            } else if (lines.size > 1) {
                "• $line"
            } else {
                line
            }
        }
    }

    private fun queryUriMetadata(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "local_update.zip"
        var size = 0L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        cursor.getString(nameIdx).takeIf { it.isNotBlank() }?.let { name = it }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                    }
                }
            }
        return name to size
    }

    private fun httpGetString(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code from manifest URL")
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun setBadge(iconRes: Int, fgColorRes: Int, bgColorRes: Int) {
        statusIcon.setImageResource(iconRes)
        ImageViewCompat.setImageTintList(
            statusIcon,
            ColorStateList.valueOf(ContextCompat.getColor(this, fgColorRes))
        )
        ViewCompat.setBackgroundTintList(
            statusIconBg,
            ColorStateList.valueOf(ContextCompat.getColor(this, bgColorRes))
        )
    }

    private fun renderState(
        newState: UiState,
        title: String,
        detail: String?,
        chipText: String? = null,
        progress: Int = -1,
        progressLabel: String? = null
    ) {
        if (newState != state) {
            TransitionManager.beginDelayedTransition(
                contentContainer,
                AutoTransition().apply { duration = 200L }
            )
        }
        state = newState
        statusTitle.text = title
        if (detail.isNullOrBlank()) {
            statusDetail.visibility = View.GONE
        } else {
            statusDetail.text = detail
            statusDetail.visibility = View.VISIBLE
        }

        if (chipText.isNullOrBlank()) {
            updateChip.visibility = View.GONE
        } else {
            updateChip.text = chipText
            updateChip.visibility = View.VISIBLE
        }

        when (newState) {
            UiState.UP_TO_DATE, UiState.READY ->
                setBadge(R.drawable.ic_status_ok, R.color.oneui_green, R.color.oneui_badge_bg_green)
            UiState.ERROR ->
                setBadge(R.drawable.ic_status_error, R.color.oneui_red, R.color.oneui_badge_bg_red)
            else ->
                setBadge(R.drawable.ic_status_update, R.color.oneui_accent, R.color.oneui_badge_bg_blue)
        }

        val busy = isBusy(newState)
        val hasPausedProgress = (newState == UiState.AVAILABLE || newState == UiState.ERROR) &&
            partialFile != null && progress in 0..100
        val showBar = busy || hasPausedProgress
        progressBar.visibility = if (showBar) View.VISIBLE else View.GONE
        if (showBar) {
            if (progress in 0..100) {
                progressBar.isIndeterminate = false
                progressBar.setProgressCompat(progress, true)
            } else {
                progressBar.isIndeterminate = true
            }
        }

        val showProgressText = (newState == UiState.DOWNLOADING || newState == UiState.VERIFYING || hasPausedProgress) &&
            !progressLabel.isNullOrBlank()
        progressText.visibility = if (showProgressText) View.VISIBLE else View.GONE
        if (showProgressText) {
            progressText.text = progressLabel
        }

        typeToggleContainer.visibility =
            if (newState == UiState.AVAILABLE && availableCandidates?.hasBoth == true) {
                View.VISIBLE
            } else {
                View.GONE
            }

        btnCancel.visibility = if (newState == UiState.DOWNLOADING || newState == UiState.VERIFYING) {
            View.VISIBLE
        } else {
            View.GONE
        }

        val canRemove = newState == UiState.READY ||
            ((newState == UiState.AVAILABLE || newState == UiState.ERROR) &&
                (existingUnverifiedFile != null || partialFile != null))
        btnRemove.visibility = if (canRemove) View.VISIBLE else View.GONE

        btnLocalZipRow.isEnabled = !busy
        btnLocalZipRow.alpha = if (busy) 0.5f else 1.0f
        btnPrimary.isEnabled = !busy
        btnPrimary.text = when (newState) {
            UiState.AVAILABLE -> getString(
                when {
                    existingUnverifiedFile != null -> R.string.btn_verify_existing
                    partialFile != null -> R.string.btn_resume
                    else -> R.string.btn_download
                }
            )
            UiState.ERROR -> getString(
                if (partialFile != null && availableUpdate != null) R.string.btn_resume
                else R.string.btn_check
            )
            UiState.READY -> getString(R.string.btn_install)
            else -> getString(R.string.btn_check)
        }
    }
}
