package dev.weixiao.wxfilemanager.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import dev.weixiao.wxfilemanager.databinding.ItemImageViewerBinding
import dev.weixiao.wxfilemanager.model.FileModel
import dev.weixiao.wxfilemanager.utils.ImageDecodePolicy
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
        holder.clearImage()
        holder.resetZoom()
        super.onViewRecycled(holder)
    }

    fun resetAllZoom() {
        attachedHolders.forEach { it.resetZoom() }
    }

    /** 屏幕尺寸变化后按新视口重新计算目标尺寸并刷新图片。 */
    fun refreshViewport() {
        notifyItemRangeChanged(0, itemCount)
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

            val displayMetrics = binding.root.resources.displayMetrics
            val decodeSize = ImageDecodePolicy.calculate(
                viewportWidth = displayMetrics.widthPixels,
                viewportHeight = displayMetrics.heightPixels,
                maxMemoryBytes = Runtime.getRuntime().maxMemory()
            )

            Glide.with(binding.imageView)
                .load(loadModel)
                .override(decodeSize.width, decodeSize.height)
                .downsample(DownsampleStrategy.CENTER_INSIDE)
                .placeholder(android.R.drawable.ic_menu_gallery)
                .error(android.R.drawable.ic_menu_close_clear_cancel)
                .into(binding.imageView)
        }

        fun clearImage() {
            Glide.with(binding.imageView).clear(binding.imageView)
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
