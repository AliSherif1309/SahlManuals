package com.sahl.manuals.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.text.HtmlCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sahl.manuals.R
import com.sahl.manuals.data.FtsSearchResult
import com.sahl.manuals.databinding.ItemFtsResultBinding
import com.sahl.manuals.databinding.ItemManualBinding
import com.sahl.manuals.databinding.ItemSectionHeaderBinding
import com.sahl.manuals.model.ManualCatalogScanner
import com.sahl.manuals.model.ManualItem

sealed class ManualListRow {
    data class Manual(val item: ManualItem) : ManualListRow()
    data class Header(val title: String) : ManualListRow()
    data class FtsHit(val result: FtsSearchResult) : ManualListRow()
}

class ManualAdapter(
    private val onManualClick: (ManualItem) -> Unit,
    private val onFtsClick: (FtsSearchResult) -> Unit,
) : ListAdapter<ManualListRow, RecyclerView.ViewHolder>(DiffCallback) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is ManualListRow.Manual -> TYPE_MANUAL
        is ManualListRow.Header -> TYPE_HEADER
        is ManualListRow.FtsHit -> TYPE_FTS_HIT
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> HeaderViewHolder(
                ItemSectionHeaderBinding.inflate(inflater, parent, false)
            )
            TYPE_FTS_HIT -> FtsViewHolder(
                ItemFtsResultBinding.inflate(inflater, parent, false),
                onFtsClick,
            )
            else -> ManualViewHolder(
                ItemManualBinding.inflate(inflater, parent, false),
                onManualClick,
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is ManualListRow.Manual -> (holder as ManualViewHolder).bind(row.item)
            is ManualListRow.Header -> (holder as HeaderViewHolder).bind(row.title)
            is ManualListRow.FtsHit -> (holder as FtsViewHolder).bind(row.result)
        }
    }

    class ManualViewHolder(
        private val binding: ItemManualBinding,
        private val onItemClick: (ManualItem) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ManualItem) {
            binding.itemIcon.setImageResource(if (item.isPdf) R.drawable.ic_pdf else R.drawable.ic_book)
            binding.titleText.text = item.title
            binding.sizeText.text = ManualCatalogScanner.formatFileSize(item.fileSizeBytes)

            val vendorMachine = item.vendorMachineLabel
            if (vendorMachine.isNotBlank()) {
                binding.vendorMachineBadge.visibility = View.VISIBLE
                binding.vendorMachineBadge.text = vendorMachine
            } else {
                binding.vendorMachineBadge.visibility = View.GONE
            }

            if (item.version.isNotBlank()) {
                binding.versionBadge.visibility = View.VISIBLE
                binding.versionBadge.text = item.version
            } else if (item.isPdf) {
                binding.versionBadge.visibility = View.VISIBLE
                binding.versionBadge.setText(R.string.pdf_badge)
            } else {
                binding.versionBadge.visibility = View.GONE
            }

            val metaParts = mutableListOf<String>()
            if (item.category.isNotBlank()) metaParts.add(item.category)
            metaParts.add(item.fileName)
            binding.categoryText.text = metaParts.joinToString(" • ")

            binding.resumeBadge.visibility =
                if (!item.lastVisitedRelativePath.isNullOrBlank()) View.VISIBLE else View.GONE
            binding.resumeBadge.setText(
                if (item.isPdf) R.string.recent_badge else R.string.resume_badge
            )

            binding.root.setOnClickListener { onItemClick(item) }
        }
    }

    class HeaderViewHolder(
        private val binding: ItemSectionHeaderBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(title: String) {
            binding.sectionHeaderText.text = title
        }
    }

    class FtsViewHolder(
        private val binding: ItemFtsResultBinding,
        private val onFtsClick: (FtsSearchResult) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(result: FtsSearchResult) {
            binding.ftsManualBadge.text = result.manual.title
            binding.ftsVendorText.text = result.manual.vendorMachineLabel
            binding.ftsVendorText.visibility =
                if (result.manual.vendorMachineLabel.isNotBlank()) View.VISIBLE else View.GONE
            binding.ftsPageTitle.text = result.pageTitle
            binding.ftsSnippetText.text = HtmlCompat.fromHtml(
                result.snippetHtml,
                HtmlCompat.FROM_HTML_MODE_COMPACT
            )
            binding.ftsPathText.text = result.path
            binding.root.setOnClickListener { onFtsClick(result) }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<ManualListRow>() {
        override fun areItemsTheSame(oldItem: ManualListRow, newItem: ManualListRow): Boolean {
            return when {
                oldItem is ManualListRow.Manual && newItem is ManualListRow.Manual ->
                    oldItem.item.zipUriString == newItem.item.zipUriString && oldItem.item.id == newItem.item.id
                oldItem is ManualListRow.Header && newItem is ManualListRow.Header ->
                    oldItem.title == newItem.title
                oldItem is ManualListRow.FtsHit && newItem is ManualListRow.FtsHit ->
                    oldItem.result.manual.id == newItem.result.manual.id &&
                        oldItem.result.path == newItem.result.path &&
                        oldItem.result.query == newItem.result.query
                else -> false
            }
        }

        override fun areContentsTheSame(oldItem: ManualListRow, newItem: ManualListRow): Boolean {
            return oldItem == newItem
        }
    }

    companion object {
        private const val TYPE_MANUAL = 0
        private const val TYPE_HEADER = 1
        private const val TYPE_FTS_HIT = 2
    }
}
