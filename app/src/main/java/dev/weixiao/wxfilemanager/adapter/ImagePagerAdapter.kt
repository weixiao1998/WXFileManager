package dev.weixiao.wxfilemanager.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import dev.weixiao.wxfilemanager.databinding.ItemImageViewerBinding
import dev.weixiao.wxfilemanager.model.FileModel
import dev.weixiao.wxfilemanager.utils.SafManager

class ImagePagerAdapter(private val onItemClick: () -> Unit) : ListAdapter<FileModel, ImagePagerAdapter.ViewHolder>(DiffCallback()) {

    private val attachedHolders = mutableSetOf<ViewHolder>()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemImageViewerBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onViewAttachedToWindow(holder: ViewHolder) {
        super.onViewAttachedToWindow(holder)
        attachedHolders.add(holder)
    }

    override fun onViewDetachedFromWindow(holder: ViewHolder) {
        attachedHolders.remove(holder)
        holder.resetZoom()
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: ViewHolder) {
        attachedHolders.remove(holder)
        holder.resetZoom()
        super.onViewRecycled(holder)
    }

    fun resetAllZoom() {
        attachedHolders.forEach { it.resetZoom() }
    }

    inner class ViewHolder(private val binding: ItemImageViewerBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.imageView.setOnClickListener { onItemClick() }
        }

        fun bind(file: FileModel) {
            binding.imageView.resetZoom()

            val loadModel: Any = if (file.isSmb) {
                file
            } else {
                if (SafManager.isRestrictedPath(file.path)) {
                    SafManager.getFileUri(binding.root.context, file.path) ?: file.path
                } else {
                    file.path
                }
            }

            Glide.with(binding.imageView)
                .load(loadModel)
                .placeholder(android.R.drawable.ic_menu_gallery)
                .error(android.R.drawable.ic_menu_close_clear_cancel)
                .into(binding.imageView)
        }

        fun resetZoom() {
            binding.imageView.resetZoom()
        }
    }

    class DiffCallback : DiffUtil.ItemCallback<FileModel>() {
        override fun areItemsTheSame(oldItem: FileModel, newItem: FileModel): Boolean {
            return oldItem.path == newItem.path
        }

        override fun areContentsTheSame(oldItem: FileModel, newItem: FileModel): Boolean {
            return oldItem == newItem
        }
    }
}
