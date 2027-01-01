package com.sahl.manuals.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.sahl.manuals.R
import com.sahl.manuals.data.ManualPrefs
import com.sahl.manuals.databinding.ActivityMainBinding
import com.sahl.manuals.model.ManualCatalogScanner
import com.sahl.manuals.model.ManualItem
import com.sahl.manuals.server.ManualServerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: ManualPrefs
    private lateinit var adapter: ManualAdapter

    private var allManuals: List<ManualItem> = emptyList()
    private var selectedVendor: String = VENDOR_ALL
    private var searchQuery: String = ""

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

    private val pickZipLauncher = registerForActivityResult(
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
                    val name = doc?.name ?: "manual.zip"
                    val size = doc?.length() ?: 0L
                    try {
                        ManualServerManager.openZipFromUri(this@MainActivity, uri).use { reader ->
                            ManualCatalogScanner.buildManualItem(uri.toString(), name, size, reader) != null
                        }
                    } catch (_: Exception) {
                        false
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
        adapter = ManualAdapter { item -> openManual(item) }

        binding.manualsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.manualsRecyclerView.adapter = adapter

        binding.toolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_pick_folder -> {
                    pickFolderLauncher.launch(null)
                    true
                }
                R.id.action_add_zip -> {
                    pickZipLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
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
        }

        // Clean up cached PDFs older than 24h in background
        lifecycleScope.launch(Dispatchers.IO) {
            ManualServerManager.cleanupOldPdfCache(this@MainActivity)
        }

        scanLibrary()
    }

    override fun onResume() {
        super.onResume()
        // Refresh resume badges without full disk re-scan if manuals are already loaded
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
                            collectZipDocuments(treeDoc, depth = 0, maxDepth = 3) { docFile ->
                                val uriStr = docFile.uri.toString()
                                if (seenUris.add(uriStr)) {
                                    scanSingleDocument(docFile)?.let { results.add(it) }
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
                                scanSingleDocument(docFile)?.let { results.add(it) }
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
        }
    }

    private fun collectZipDocuments(
        dir: DocumentFile,
        depth: Int,
        maxDepth: Int,
        onZipFound: (DocumentFile) -> Unit,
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
                    collectZipDocuments(child, depth + 1, maxDepth, onZipFound)
                }
            } else if (child.isFile && name.lowercase(Locale.ROOT).endsWith(".zip")) {
                onZipFound(child)
            }
        }
    }

    private fun scanSingleDocument(docFile: DocumentFile): ManualItem? {
        val name = docFile.name ?: return null
        val size = docFile.length()
        val uri = docFile.uri
        return try {
            ManualServerManager.openZipFromUri(this, uri).use { reader ->
                val item = ManualCatalogScanner.buildManualItem(
                    zipUriString = uri.toString(),
                    fileName = name,
                    fileSizeBytes = size,
                    reader = reader,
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
                setTextColor(androidx.core.content.ContextCompat.getColorStateList(this@MainActivity, R.color.sahl_chip_text))
                tag = label
            }
            binding.vendorChipGroup.addView(chip)
        }

        binding.vendorChipGroup.setOnCheckedStateChangeListener { group, checkedIds ->
            val checkedId = checkedIds.firstOrNull()
            val chip = checkedId?.let { group.findViewById<Chip>(it) }
            selectedVendor = (chip?.tag as? String) ?: VENDOR_ALL
            applyFilters()
        }
    }

    private fun applyFilters() {
        val filtered = allManuals.filter { item ->
            val vendorMatches = selectedVendor == VENDOR_ALL ||
                item.vendor.equals(selectedVendor, ignoreCase = true)
            vendorMatches && item.matchesQuery(searchQuery)
        }
        adapter.submitList(filtered)

        if (filtered.isEmpty()) {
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
        val intent = Intent(this, ManualViewerActivity::class.java).apply {
            putExtra(ManualViewerActivity.EXTRA_MANUAL_ID, item.id)
            putExtra(ManualViewerActivity.EXTRA_TITLE, item.title)
            putExtra(ManualViewerActivity.EXTRA_ZIP_URI, item.zipUriString)
            putExtra(ManualViewerActivity.EXTRA_ENTRY_PATH, item.entryPath)
            putExtra(ManualViewerActivity.EXTRA_RESUME_PATH, item.lastVisitedRelativePath)
        }
        startActivity(intent)
    }

    companion object {
        private const val VENDOR_ALL = "__ALL__"
    }
}
