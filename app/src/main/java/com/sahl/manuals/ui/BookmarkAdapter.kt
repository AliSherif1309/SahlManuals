package com.sahl.manuals.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.sahl.manuals.data.ManualBookmark
import com.sahl.manuals.databinding.ItemBookmarkBinding

class BookmarkAdapter(
    private var items: List<ManualBookmark>,
    private val onOpen: (ManualBookmark) -> Unit,
    private val onDelete: (ManualBookmark) -> Unit,
) : RecyclerView.Adapter<BookmarkAdapter.BookmarkViewHolder>() {

    fun submitList(updated: List<ManualBookmark>) {
        items = updated
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BookmarkViewHolder {
        val binding = ItemBookmarkBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return BookmarkViewHolder(binding, onOpen, onDelete)
    }

    override fun onBindViewHolder(holder: BookmarkViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    class BookmarkViewHolder(
        private val binding: ItemBookmarkBinding,
        private val onOpen: (ManualBookmark) -> Unit,
        private val onDelete: (ManualBookmark) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(bookmark: ManualBookmark) {
            binding.bookmarkPageTitle.text = bookmark.pageTitle.ifBlank {
                bookmark.pagePath.substringAfterLast('/')
            }
            binding.bookmarkManualTitle.text = bookmark.manualTitle
            if (bookmark.note.isNotBlank()) {
                binding.bookmarkNoteText.visibility = View.VISIBLE
                binding.bookmarkNoteText.text = bookmark.note
            } else {
                binding.bookmarkNoteText.visibility = View.GONE
            }
            binding.root.setOnClickListener { onOpen(bookmark) }
            binding.bookmarkDeleteButton.setOnClickListener { onDelete(bookmark) }
        }
    }
}
