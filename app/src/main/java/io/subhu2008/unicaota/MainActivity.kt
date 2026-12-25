package io.subhu2008.unicaota

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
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

    private lateinit var statusIconBg: FrameLayout
    private lateinit var statusIcon: ImageView
    private lateinit var updateChip: TextView
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var progressText: TextView
    private lateinit var typeToggleGroup: MaterialButtonToggleGroup
    private lateinit var btnPrimary: MaterialButton
    private lateinit var btnCancel: MaterialButton
    private lateinit var btnRemove: MaterialButton
    private lateinit var btnLocalZip: MaterialButton

    private lateinit var deviceInfo: DeviceInfo
    private val checkExecutor = Executors.newSingleThreadExecutor()

    private var state = UiState.IDLE
    private var availableCandidates: UpdateCandidates? = null
    private var availableUpdate: UpdateEntry? = null
    private var existingUnverifiedFile: File? = null
    private var verifiedPackage: File? = null
    private var updatingToggle = false
    private var pendingConfirmInstall = false
    private var pendingAfterNotifPerm: (() -> Unit)? = null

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
        val bottomBar = findViewById<View>(R.id.bottomBar)
        val baseBottomPad = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, 0)
            bottomBar.setPadding(
                bottomBar.paddingLeft,
                bottomBar.paddingTop,
                bottomBar.paddingRight,
                baseBottomPad + bars.bottom
            )
            insets
        }

        statusIconBg = findViewById(R.id.statusIconBg)
        statusIcon = findViewById(R.id.statusIcon)
        updateChip = findViewById(R.id.updateChip)
        statusTitle = findViewById(R.id.statusTitle)
        statusDetail = findViewById(R.id.statusDetail)
        progressBar = findViewById(R.id.progressBar)
        progressText = findViewById(R.id.progressText)
        typeToggleGroup = findViewById(R.id.typeToggleGroup)
        btnPrimary = findViewById(R.id.btnPrimary)
        btnCancel = findViewById(R.id.btnCancel)
        btnRemove = findViewById(R.id.btnRemove)
        btnLocalZip = findViewById(R.id.btnLocalZip)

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
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                .format(Date(deviceInfo.timestamp * 1000L))
        } else {
            "Unknown"
        }

        btnPrimary.setOnClickListener { onPrimaryClick() }
        btnCancel.setOnClickListener { OtaDownloadService.cancelActive(this) }
        btnRemove.setOnClickListener { confirmRemove() }
        btnLocalZip.setOnClickListener {
            pickLocalZip.launch(arrayOf("application/zip", "application/octet-stream"))
        }

        if (intent?.getBooleanExtra(OtaDownloadService.EXTRA_CONFIRM_INSTALL, false) == true) {
            pendingConfirmInstall = true
            intent.removeExtra(OtaDownloadService.EXTRA_CONFIRM_INSTALL)
        }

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
            UiState.IDLE, UiState.UP_TO_DATE, UiState.ERROR -> checkForUpdates()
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
                if (verifiedPackage != null) {
                    renderState(
                        UiState.READY,
                        snap.title ?: getString(R.string.status_ready),
                        snap.detail,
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
                renderState(
                    UiState.ERROR,
                    snap.title ?: getString(R.string.notif_error_title),
                    snap.detail,
                    snap.chipText
                )
            }

            OtaPhase.CANCELLED -> {
                verifiedPackage = null
                val entry = snap.entry ?: availableUpdate
                if (entry != null) {
                    availableUpdate = entry
                    renderAvailable(entry, getString(R.string.status_cancelled))
                } else {
                    renderState(UiState.IDLE, getString(R.string.status_cancelled), null)
                }
            }

            OtaPhase.IDLE -> {
                // Only override local check states when the service explicitly cleared/removed a package.
                if (state == UiState.CHECKING || state == UiState.UP_TO_DATE || state == UiState.AVAILABLE) {
                    if (snap.title != null) {
                        verifiedPackage = null
                        existingUnverifiedFile = null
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
        val file = verifiedPackage ?: existingUnverifiedFile ?: OtaController.snapshot.packageFile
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
                runOnUiThread {
                    if (!candidates.hasAny) {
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

        if (snap.phase == OtaPhase.READY && snap.packageFile != null &&
            existing != null && snap.packageFile.absolutePath == existing.absolutePath
        ) {
            verifiedPackage = existing
            existingUnverifiedFile = null
            renderState(UiState.READY, snap.title ?: getString(R.string.status_ready), snap.detail, chip)
            return
        }

        verifiedPackage = null
        existingUnverifiedFile = existing
        val detail = buildString {
            appendLine(entry.version)
            if (entry.patch.isNotBlank()) appendLine("Security patch: ${entry.patch}")
            if (entry.size > 0L) appendLine("Size: ${OtaPaths.formatBytes(entry.size)}")
            if (existing != null) {
                appendLine("Already downloaded in ${existing.parentFile?.path}")
            }
            if (entry.changelog.isNotBlank()) {
                appendLine()
                append(entry.changelog)
            }
        }.trim()
        renderState(UiState.AVAILABLE, title, detail, chipText = chip)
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

        val busy = newState == UiState.CHECKING ||
            newState == UiState.DOWNLOADING ||
            newState == UiState.VERIFYING ||
            newState == UiState.INSTALLING

        progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy) {
            if (progress in 0..100) {
                progressBar.isIndeterminate = false
                progressBar.progress = progress
            } else {
                progressBar.isIndeterminate = true
            }
        }

        val showProgressText = (newState == UiState.DOWNLOADING || newState == UiState.VERIFYING) &&
            !progressLabel.isNullOrBlank()
        progressText.visibility = if (showProgressText) View.VISIBLE else View.GONE
        if (showProgressText) {
            progressText.text = progressLabel
        }

        typeToggleGroup.visibility = if (newState == UiState.AVAILABLE && availableCandidates?.hasBoth == true) {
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
            (newState == UiState.AVAILABLE && existingUnverifiedFile != null)
        btnRemove.visibility = if (canRemove) View.VISIBLE else View.GONE

        btnLocalZip.isEnabled = !busy
        btnPrimary.isEnabled = !busy
        btnPrimary.text = when (newState) {
            UiState.AVAILABLE -> getString(
                if (existingUnverifiedFile != null) R.string.btn_verify_existing
                else R.string.btn_download
            )
            UiState.READY -> getString(R.string.btn_install)
            else -> getString(R.string.btn_check)
        }
    }
}
