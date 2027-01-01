package com.sahl.manuals.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sahl.manuals.databinding.ItemManualBinding
import com.sahl.manuals.model.ManualCatalogScanner
import com.sahl.manuals.model.ManualItem

class ManualAdapter(
    private val onItemClick: (ManualItem) -> Unit,
) : ListAdapter<ManualItem, ManualAdapter.ManualViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ManualViewHolder {
        val binding = ItemManualBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ManualViewHolder(binding, onItemClick)
    }

    override fun onBindViewHolder(holder: ManualViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class ManualViewHolder(
        private val binding: ItemManualBinding,
        private val onItemClick: (ManualItem) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ManualItem) {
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
            } else {
                binding.versionBadge.visibility = View.GONE
            }

            val metaParts = mutableListOf<String>()
            if (item.category.isNotBlank()) metaParts.add(item.category)
            metaParts.add(item.fileName)
            binding.categoryText.text = metaParts.joinToString(" • ")

            binding.resumeBadge.visibility =
                if (!item.lastVisitedRelativePath.isNullOrBlank()) View.VISIBLE else View.GONE

            binding.root.setOnClickListener { onItemClick(item) }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<ManualItem>() {
        override fun areItemsTheSame(oldItem: ManualItem, newItem: ManualItem): Boolean {
            return oldItem.zipUriString == newItem.zipUriString && oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: ManualItem, newItem: ManualItem): Boolean {
            return oldItem == newItem
        }
    }
}
