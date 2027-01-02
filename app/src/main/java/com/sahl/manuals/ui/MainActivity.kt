package com.sahl.manuals.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.sahl.manuals.R
import com.sahl.manuals.data.FtsSearchEngine
import com.sahl.manuals.data.FtsSearchResult
import com.sahl.manuals.data.ManualBookmark
import com.sahl.manuals.data.ManualPrefs
import com.sahl.manuals.databinding.ActivityMainBinding
import com.sahl.manuals.databinding.SheetBookmarksBinding
import com.sahl.manuals.model.ManualCatalogScanner
import com.sahl.manuals.model.ManualItem
import com.sahl.manuals.server.ManualServerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: ManualPrefs
    private lateinit var adapter: ManualAdapter

    private var allManuals: List<ManualItem> = emptyList()
    private var ftsResults: List<FtsSearchResult> = emptyList()
    private var selectedVendor: String = VENDOR_ALL
    private var searchQuery: String = ""
    private var ftsSearchJob: Job? = null

    private val pickFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
            }
            prefs.folderUri = uri.toString()
            scanLibrary()
        }
    }

    private val pickFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
            }
            lifecycleScope.launch {
                val added = withContext(Dispatchers.IO) {
                    val doc = DocumentFile.fromSingleUri(this@MainActivity, uri)
                    val name = doc?.name ?: "manual"
                    val lower = name.lowercase(Locale.ROOT)
                    val size = doc?.length() ?: 0L
                    when {
                        lower.endsWith(".pdf") -> true
                        else -> try {
                            ManualServerManager.openZipFromUri(this@MainActivity, uri).use { reader ->
                                ManualCatalogScanner.buildManualItem(uri.toString(), name, size, reader) != null
                            }
                        } catch (_: Exception) {
                            false
                        }
                    }
                }
                if (added) {
                    prefs.addIndividualZipUri(uri.toString())
                    Toast.makeText(this@MainActivity, R.string.added_zip, Toast.LENGTH_SHORT).show()
                    scanLibrary()
                } else {
                    Toast.makeText(this@MainActivity, R.string.invalid_zip, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()

        prefs = ManualPrefs(this)
        adapter = ManualAdapter(
            onManualClick = { item -> openManual(item) },
            onFtsClick = { result -> openFtsResult(result) },
        )

        binding.manualsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.manualsRecyclerView.adapter = adapter

        binding.toolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_bookmarks -> {
                    showBookmarksSheet()
                    true
                }
                R.id.action_pick_folder -> {
                    pickFolderLauncher.launch(null)
                    true
                }
                R.id.action_add_zip -> {
                    pickFileLauncher.launch(
                        arrayOf("application/zip", "application/x-zip-compressed", "application/pdf", "*/*")
                    )
                    true
                }
                R.id.action_refresh -> {
                    scanLibrary()
                    true
                }
                else -> false
            }
        }

        binding.emptySelectFolderButton.setOnClickListener {
            pickFolderLauncher.launch(null)
        }

        binding.searchEditText.doAfterTextChanged { text ->
            searchQuery = text?.toString().orEmpty()
            applyFilters()
            scheduleFtsSearch()
        }

        // Clean up cached PDFs older than 24h in background
        lifecycleScope.launch(Dispatchers.IO) {
            ManualServerManager.cleanupOldPdfCache(this@MainActivity)
        }

        scanLibrary()
    }

    override fun onResume() {
        super.onResume()
        // Refresh resume/recent badges without full disk re-scan if manuals are already loaded
        if (allManuals.isNotEmpty()) {
            allManuals = allManuals.map { item ->
                item.copy(lastVisitedRelativePath = prefs.getLastVisitedPath(item.id))
            }
            applyFilters()
        }
    }

    private fun applyWindowInsets() {
        val baseListBottom = binding.manualsRecyclerView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.appBarLayout.updatePadding(
                top = bars.top,
                left = bars.left,
                right = bars.right
            )
            binding.contentContainer.updatePadding(
                left = bars.left,
                right = bars.right
            )
            val bottomInset = maxOf(bars.bottom, ime.bottom)
            binding.manualsRecyclerView.updatePadding(bottom = baseListBottom + bottomInset)
            binding.emptyStateLayout.updatePadding(bottom = bottomInset)
            insets
        }
    }

    private fun scanLibrary() {
        val folderUriStr = prefs.folderUri
        val individualUris = prefs.getIndividualZipUris()

        if (folderUriStr.isNullOrBlank() && individualUris.isEmpty()) {
            allManuals = emptyList()
            ftsResults = emptyList()
            binding.filterContainer.visibility = View.GONE
            binding.scanProgress.visibility = View.GONE
            binding.loadingOverlay.visibility = View.GONE
            binding.toolbar.subtitle = null
            showEmptyState(noSourcesConfigured = true)
            return
        }

        binding.scanProgress.visibility = View.VISIBLE
        if (allManuals.isEmpty()) {
            binding.loadingOverlay.visibility = View.VISIBLE
        }

        lifecycleScope.launch {
            var folderAccessError = false
            val scanned = withContext(Dispatchers.IO) {
                val results = mutableListOf<ManualItem>()
                val seenUris = mutableSetOf<String>()

                if (!folderUriStr.isNullOrBlank()) {
                    try {
                        val treeDoc = DocumentFile.fromTreeUri(this@MainActivity, Uri.parse(folderUriStr))
                        if (treeDoc != null && treeDoc.canRead()) {
                            collectLibraryDocuments(
                                dir = treeDoc,
                                pathHint = treeDoc.name.orEmpty(),
                                depth = 0,
                                maxDepth = 3
                            ) { docFile, folderHint ->
                                val uriStr = docFile.uri.toString()
                                if (seenUris.add(uriStr)) {
                                    scanSingleDocument(docFile, folderHint)?.let { results.add(it) }
                                }
                            }
                        } else {
                            folderAccessError = true
                        }
                    } catch (_: Exception) {
                        folderAccessError = true
                    }
                }

                for (uriStr in individualUris) {
                    if (seenUris.add(uriStr)) {
                        try {
                            val docFile = DocumentFile.fromSingleUri(this@MainActivity, Uri.parse(uriStr))
                            if (docFile != null && docFile.exists()) {
                                scanSingleDocument(docFile, "")?.let { results.add(it) }
                            }
                        } catch (_: Exception) {
                        }
                    }
                }

                results.sortWith(
                    compareBy<ManualItem>(
                        { it.vendor.lowercase(Locale.ROOT) },
                        { it.title.lowercase(Locale.ROOT) }
                    )
                )
                results
            }

            binding.scanProgress.visibility = View.GONE
            binding.loadingOverlay.visibility = View.GONE

            if (folderAccessError) {
                Toast.makeText(this@MainActivity, R.string.error_folder_access, Toast.LENGTH_LONG).show()
            }

            allManuals = scanned
            binding.filterContainer.visibility = if (scanned.isNotEmpty()) View.VISIBLE else View.GONE
            binding.toolbar.subtitle = when (scanned.size) {
                0 -> null
                1 -> getString(R.string.manual_count_one)
                else -> getString(R.string.manual_count_many, scanned.size)
            }
            rebuildVendorChips()
            applyFilters()
            scheduleFtsSearch()
        }
    }

    private fun collectLibraryDocuments(
        dir: DocumentFile,
        pathHint: String,
        depth: Int,
        maxDepth: Int,
        onDocumentFound: (DocumentFile, String) -> Unit,
    ) {
        if (depth > maxDepth) return
        val children = try {
            dir.listFiles()
        } catch (_: Exception) {
            return
        }
        for (child in children) {
            val name = child.name.orEmpty()
            if (child.isDirectory) {
                // Skip hidden/system folders like .stfolder
                if (!name.startsWith(".")) {
                    val nextHint = if (pathHint.isBlank()) name else "$pathHint/$name"
                    collectLibraryDocuments(child, nextHint, depth + 1, maxDepth, onDocumentFound)
                }
            } else if (child.isFile) {
                val lower = name.lowercase(Locale.ROOT)
                if (lower.endsWith(".zip") || lower.endsWith(".pdf")) {
                    onDocumentFound(child, pathHint)
                }
            }
        }
    }

    private fun scanSingleDocument(docFile: DocumentFile, folderHint: String): ManualItem? {
        val name = docFile.name ?: return null
        val size = docFile.length()
        val mtime = docFile.lastModified()
        val uri = docFile.uri
        val lower = name.lowercase(Locale.ROOT)

        if (lower.endsWith(".pdf")) {
            val item = ManualCatalogScanner.buildPdfManualItem(
                pdfUriString = uri.toString(),
                fileName = name,
                fileSizeBytes = size,
                lastModifiedMs = mtime,
                folderPathHint = folderHint,
            )
            return item.copy(lastVisitedRelativePath = prefs.getLastVisitedPath(item.id))
        }

        return try {
            ManualServerManager.openZipFromUri(this, uri).use { reader ->
                val item = ManualCatalogScanner.buildManualItem(
                    zipUriString = uri.toString(),
                    fileName = name,
                    fileSizeBytes = size,
                    reader = reader,
                    lastModifiedMs = mtime,
                )
                item?.copy(lastVisitedRelativePath = prefs.getLastVisitedPath(item.id))
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun rebuildVendorChips() {
        val vendors = allManuals
            .map { it.vendor.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .sortedBy { it.lowercase(Locale.ROOT) }

        if (vendors.isEmpty()) {
            binding.vendorChipScroll.visibility = View.GONE
            selectedVendor = VENDOR_ALL
            return
        }

        binding.vendorChipScroll.visibility = View.VISIBLE
        binding.vendorChipGroup.setOnCheckedStateChangeListener(null)
        binding.vendorChipGroup.removeAllViews()

        val allLabels = listOf(VENDOR_ALL) + vendors
        if (allLabels.none { it.equals(selectedVendor, ignoreCase = true) }) {
            selectedVendor = VENDOR_ALL
        }

        for (label in allLabels) {
            val chip = Chip(this, null, 0).apply {
                id = View.generateViewId()
                text = if (label == VENDOR_ALL) getString(R.string.filter_all) else label
                isCheckable = true
                isChecked = label.equals(selectedVendor, ignoreCase = true)
                checkedIcon = null
                isCheckedIconVisible = false
                chipCornerRadius = 20f * resources.displayMetrics.density
                chipStrokeWidth = 1f * resources.displayMetrics.density
                setChipBackgroundColorResource(R.color.sahl_chip_bg)
                setChipStrokeColorResource(R.color.sahl_chip_stroke)
                setTextColor(
                    androidx.core.content.ContextCompat.getColorStateList(
                        this@MainActivity,
                        R.color.sahl_chip_text
                    )
                )
                tag = label
            }
            binding.vendorChipGroup.addView(chip)
        }

        binding.vendorChipGroup.setOnCheckedStateChangeListener { group, checkedIds ->
            val checkedId = checkedIds.firstOrNull()
            val chip = checkedId?.let { group.findViewById<Chip>(it) }
            selectedVendor = (chip?.tag as? String) ?: VENDOR_ALL
            applyFilters()
            scheduleFtsSearch()
        }
    }

    private fun scheduleFtsSearch() {
        ftsSearchJob?.cancel()
        val query = searchQuery.trim()
        if (query.length < 2 || allManuals.isEmpty()) {
            binding.ftsSearchProgress.visibility = View.GONE
            if (ftsResults.isNotEmpty()) {
                ftsResults = emptyList()
                applyFilters()
            }
            return
        }

        val scopeManuals = allManuals.filter { item ->
            !item.isPdf && (selectedVendor == VENDOR_ALL || item.vendor.equals(selectedVendor, ignoreCase = true))
        }
        if (scopeManuals.isEmpty()) {
            binding.ftsSearchProgress.visibility = View.GONE
            ftsResults = emptyList()
            applyFilters()
            return
        }

        ftsSearchJob = lifecycleScope.launch {
            delay(280L)
            binding.ftsSearchProgress.visibility = View.VISIBLE
            val hits = withContext(Dispatchers.IO) {
                FtsSearchEngine.searchAcrossManuals(
                    context = this@MainActivity,
                    manuals = scopeManuals,
                    rawQuery = query,
                )
            }
            binding.ftsSearchProgress.visibility = View.GONE
            ftsResults = hits
            applyFilters()
        }
    }

    private fun applyFilters() {
        val filteredManuals = allManuals.filter { item ->
            val vendorMatches = selectedVendor == VENDOR_ALL ||
                item.vendor.equals(selectedVendor, ignoreCase = true)
            vendorMatches && item.matchesQuery(searchQuery)
        }

        val rows = mutableListOf<ManualListRow>()
        filteredManuals.forEach { rows.add(ManualListRow.Manual(it)) }

        if (searchQuery.trim().length >= 2 && ftsResults.isNotEmpty()) {
            rows.add(ManualListRow.Header(getString(R.string.fts_results_header, ftsResults.size)))
            ftsResults.forEach { rows.add(ManualListRow.FtsHit(it)) }
        }

        adapter.submitList(rows)

        if (rows.isEmpty()) {
            val noSources = prefs.folderUri.isNullOrBlank() && prefs.getIndividualZipUris().isEmpty()
            showEmptyState(noSourcesConfigured = noSources || allManuals.isEmpty())
        } else {
            binding.emptyStateLayout.visibility = View.GONE
            binding.manualsRecyclerView.visibility = View.VISIBLE
        }
    }

    private fun showEmptyState(noSourcesConfigured: Boolean) {
        binding.manualsRecyclerView.visibility = View.GONE
        binding.emptyStateLayout.visibility = View.VISIBLE
        if (noSourcesConfigured) {
            binding.emptyTitleText.setText(R.string.empty_title)
            binding.emptyMessageText.setText(R.string.empty_message)
            binding.emptySelectFolderButton.visibility = View.VISIBLE
        } else {
            binding.emptyTitleText.setText(R.string.empty_filtered_title)
            binding.emptyMessageText.setText(R.string.empty_filtered_message)
            binding.emptySelectFolderButton.visibility = View.GONE
        }
    }

    private fun openManual(item: ManualItem) {
        if (item.isPdf) {
            openStandalonePdf(item)
            return
        }
        prefs.recordRecent(item.id)
        val intent = Intent(this, ManualViewerActivity::class.java).apply {
            putExtra(ManualViewerActivity.EXTRA_MANUAL_ID, item.id)
            putExtra(ManualViewerActivity.EXTRA_TITLE, item.title)
            putExtra(ManualViewerActivity.EXTRA_ZIP_URI, item.zipUriString)
            putExtra(ManualViewerActivity.EXTRA_ENTRY_PATH, item.entryPath)
            putExtra(ManualViewerActivity.EXTRA_RESUME_PATH, item.lastVisitedRelativePath)
        }
        startActivity(intent)
    }

    private fun openFtsResult(result: FtsSearchResult) {
        prefs.recordRecent(result.manual.id)
        val intent = Intent(this, ManualViewerActivity::class.java).apply {
            putExtra(ManualViewerActivity.EXTRA_MANUAL_ID, result.manual.id)
            putExtra(ManualViewerActivity.EXTRA_TITLE, result.manual.title)
            putExtra(ManualViewerActivity.EXTRA_ZIP_URI, result.manual.zipUriString)
            putExtra(ManualViewerActivity.EXTRA_ENTRY_PATH, result.manual.entryPath)
            putExtra(ManualViewerActivity.EXTRA_RESUME_PATH, result.path)
            putExtra(ManualViewerActivity.EXTRA_INITIAL_FIND_QUERY, result.query)
        }
        startActivity(intent)
    }

    private fun openStandalonePdf(item: ManualItem) {
        Toast.makeText(this, R.string.extracting_pdf, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val pdfFile = withContext(Dispatchers.IO) {
                try {
                    ManualServerManager.copyStandalonePdfToCache(
                        this@MainActivity,
                        Uri.parse(item.zipUriString),
                        item.fileName,
                        item.fileSizeBytes,
                    )
                } catch (_: Exception) {
                    null
                }
            }
            if (pdfFile == null || !pdfFile.exists()) {
                Toast.makeText(this@MainActivity, R.string.error_open_pdf, Toast.LENGTH_LONG).show()
                return@launch
            }
            try {
                val contentUri = FileProvider.getUriForFile(
                    this@MainActivity,
                    "$packageName.fileprovider",
                    pdfFile
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(contentUri, "application/pdf")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                prefs.setLastVisitedPath(item.id, "pdf_opened")
                prefs.recordRecent(item.id)
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this@MainActivity, R.string.no_pdf_viewer, Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
                Toast.makeText(this@MainActivity, R.string.error_open_pdf, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showBookmarksSheet() {
        val dialog = BottomSheetDialog(this)
        val sheetBinding = SheetBookmarksBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)

        val currentBookmarks = prefs.getBookmarks()
        lateinit var bookmarkAdapter: BookmarkAdapter
        bookmarkAdapter = BookmarkAdapter(
            items = currentBookmarks,
            onOpen = { bookmark ->
                dialog.dismiss()
                openBookmark(bookmark)
            },
            onDelete = { bookmark ->
                prefs.removeBookmark(bookmark.manualId, bookmark.pagePath)
                val refreshed = prefs.getBookmarks()
                bookmarkAdapter.submitList(refreshed)
                sheetBinding.bookmarksEmptyText.visibility =
                    if (refreshed.isEmpty()) View.VISIBLE else View.GONE
            }
        )

        sheetBinding.bookmarksRecyclerView.layoutManager = LinearLayoutManager(this)
        sheetBinding.bookmarksRecyclerView.adapter = bookmarkAdapter
        sheetBinding.bookmarksEmptyText.visibility =
            if (currentBookmarks.isEmpty()) View.VISIBLE else View.GONE

        dialog.show()
    }

    private fun openBookmark(bookmark: ManualBookmark) {
        prefs.recordRecent(bookmark.manualId)
        val intent = Intent(this, ManualViewerActivity::class.java).apply {
            putExtra(ManualViewerActivity.EXTRA_MANUAL_ID, bookmark.manualId)
            putExtra(ManualViewerActivity.EXTRA_TITLE, bookmark.manualTitle)
            putExtra(ManualViewerActivity.EXTRA_ZIP_URI, bookmark.zipUriString)
            putExtra(ManualViewerActivity.EXTRA_ENTRY_PATH, bookmark.entryPath.ifBlank { bookmark.pagePath })
            putExtra(ManualViewerActivity.EXTRA_RESUME_PATH, bookmark.pagePath)
        }
        startActivity(intent)
    }

    companion object {
        private const val VENDOR_ALL = "__ALL__"
    }
}
