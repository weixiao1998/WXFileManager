package dev.weixiao.wxfilemanager.adapter

import android.content.res.ColorStateList
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.databinding.ItemFileGridBinding
import dev.weixiao.wxfilemanager.databinding.ItemFileListBinding
import dev.weixiao.wxfilemanager.model.FileKind
import dev.weixiao.wxfilemanager.model.FileModel
import dev.weixiao.wxfilemanager.utils.StorageAccessPolicy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class FileAdapter(
    private val onItemClick: (FileModel) -> Unit,
    private val onItemLongClick: ((FileModel) -> Unit)? = null,
    private val onItemActionClick: ((FileModel) -> Unit)? = null
) :
    ListAdapter<FileModel, FileAdapter.FileViewHolder>(FileDiffCallback()) {

    private var currentViewMode: FileModel.ViewMode = FileModel.ViewMode.LIST_MEDIUM

    fun setViewMode(viewMode: FileModel.ViewMode) {
        if (this.currentViewMode == viewMode) return
        val previousIsGrid = this.currentViewMode.isGrid
        this.currentViewMode = viewMode

        // 仅当 list/grid 类别切换时，需要重新创建 ViewHolder（因为 itemViewType 变了）；
        // 否则只需通过 payload 调整图标尺寸，避免重新加载缩略图。
        if (previousIsGrid != viewMode.isGrid) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_VIEW_MODE)
        } else {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_ICON_SIZE)
        }
    }

    override fun getItemViewType(position: Int): Int =
        if (currentViewMode.isGrid) VIEW_TYPE_GRID else VIEW_TYPE_LIST

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_GRID) {
            GridViewHolder(ItemFileGridBinding.inflate(inflater, parent, false))
        } else {
            ListViewHolder(ItemFileListBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
        holder.bind(getItem(position), currentViewMode)
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int, payloads: List<Any>) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(holder, position, payloads)
            return
        }
        // 仅调整图标尺寸，不重新加载缩略图，保证切换视图模式时不闪烁
        if (payloads.contains(PAYLOAD_ICON_SIZE) || payloads.contains(PAYLOAD_VIEW_MODE)) {
            holder.updateIconSize(currentViewMode)
        }
    }

    abstract class FileViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        abstract val iconView: ImageView
        abstract val nameView: TextView
        abstract val infoView: TextView
        abstract val actionView: View

        abstract fun bind(file: FileModel, viewMode: FileModel.ViewMode)

        fun updateIconSize(viewMode: FileModel.ViewMode) {
            val density = itemView.context.resources.displayMetrics.density
            val pixelSize = (viewMode.iconSizeDp * density).toInt()
            val lp = iconView.layoutParams
            if (lp.width != pixelSize || lp.height != pixelSize) {
                lp.width = pixelSize
                lp.height = pixelSize
                iconView.layoutParams = lp
            }
        }
    }

    inner class ListViewHolder(private val binding: ItemFileListBinding) :
        FileViewHolder(binding.root) {
        override val iconView: ImageView get() = binding.fileIcon
        override val nameView: TextView get() = binding.fileName
        override val infoView: TextView get() = binding.fileInfo
        override val actionView: View get() = binding.fileAction

        override fun bind(file: FileModel, viewMode: FileModel.ViewMode) {
            bindCommon(this, file, viewMode, onItemClick, onItemLongClick, onItemActionClick)
            bindListInfo(binding, file)
        }
    }

    inner class GridViewHolder(private val binding: ItemFileGridBinding) :
        FileViewHolder(binding.root) {
        override val iconView: ImageView get() = binding.fileIcon
        override val nameView: TextView get() = binding.fileName
        override val infoView: TextView get() = binding.fileInfo
        override val actionView: View get() = binding.fileAction

        override fun bind(file: FileModel, viewMode: FileModel.ViewMode) {
            bindCommon(this, file, viewMode, onItemClick, onItemLongClick, onItemActionClick)
            // Grid 模式始终不显示 info 行
            binding.fileInfo.visibility = View.GONE
        }
    }

    class FileDiffCallback : DiffUtil.ItemCallback<FileModel>() {
        override fun areItemsTheSame(oldItem: FileModel, newItem: FileModel): Boolean =
            oldItem.path == newItem.path

        override fun areContentsTheSame(oldItem: FileModel, newItem: FileModel): Boolean =
            oldItem == newItem
    }

    companion object {
        private const val VIEW_TYPE_LIST = 0
        private const val VIEW_TYPE_GRID = 1

        private val PAYLOAD_VIEW_MODE = Any()
        private val PAYLOAD_ICON_SIZE = Any()
        private val DATE_FORMATTER = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        }

        private val FileModel.ViewMode.isGrid: Boolean
            get() = this == FileModel.ViewMode.GRID_SMALL ||
                this == FileModel.ViewMode.GRID_MEDIUM ||
                this == FileModel.ViewMode.GRID_LARGE

        private val FileModel.ViewMode.iconSizeDp: Int
            get() = when (this) {
                FileModel.ViewMode.LIST_SMALL, FileModel.ViewMode.GRID_SMALL -> 40
                FileModel.ViewMode.LIST_MEDIUM, FileModel.ViewMode.GRID_MEDIUM -> 56
                FileModel.ViewMode.LIST_LARGE, FileModel.ViewMode.GRID_LARGE -> 76
            }

        /** 公共绑定逻辑：图标、缩略图、点击回调 */
        private fun bindCommon(
            holder: FileViewHolder,
            file: FileModel,
            viewMode: FileModel.ViewMode,
            onItemClick: (FileModel) -> Unit,
            onItemLongClick: ((FileModel) -> Unit)?,
            onItemActionClick: ((FileModel) -> Unit)?
        ) {
            holder.nameView.text = file.name
            val kind = file.kind
            val isMedia = kind == FileKind.IMAGE || kind == FileKind.VIDEO
            holder.updateIconSize(viewMode)

            val iconStyle = resolveIconStyle(file, kind)
            val context = holder.iconView.context
            ViewCompat.setBackgroundTintList(
                holder.iconView,
                ColorStateList.valueOf(ContextCompat.getColor(context, iconStyle.containerColorRes))
            )
            if (isMedia) {
                // 缩略图不要被 image tint 染色，占位图标使用矢量自带的主题色。
                ImageViewCompat.setImageTintList(holder.iconView, null)
            } else {
                ImageViewCompat.setImageTintList(
                    holder.iconView,
                    ColorStateList.valueOf(ContextCompat.getColor(context, iconStyle.contentColorRes))
                )
            }

            // 先取消上一次的 Glide 请求，避免回收的 ImageView 显示旧缩略图
            Glide.with(holder.iconView).clear(holder.iconView)

            if (isMedia) {
                val loadModel: Any = if (file.isSmb || kind == FileKind.VIDEO) file else file.path
                val request = Glide.with(holder.iconView).load(loadModel)
                if (kind == FileKind.VIDEO) {
                    request.diskCacheStrategy(DiskCacheStrategy.ALL)
                }
                request
                    .placeholder(iconStyle.iconRes)
                    .error(iconStyle.iconRes)
                    .centerCrop()
                    .into(holder.iconView)
            } else {
                holder.iconView.setImageResource(iconStyle.iconRes)
            }

            holder.itemView.setOnClickListener { onItemClick(file) }
            val supportsLongClick = file.itemType == FileModel.ItemType.FILE ||
                file.itemType == FileModel.ItemType.SERVER
            if (onItemLongClick != null && supportsLongClick) {
                holder.itemView.isLongClickable = true
                holder.itemView.setOnLongClickListener {
                    onItemLongClick(file)
                    true
                }
            } else {
                holder.itemView.isLongClickable = false
                holder.itemView.setOnLongClickListener(null)
            }
            if (onItemActionClick != null && file.itemType == FileModel.ItemType.SERVER) {
                holder.actionView.visibility = View.VISIBLE
                holder.actionView.setOnClickListener { onItemActionClick(file) }
            } else {
                holder.actionView.visibility = View.GONE
                holder.actionView.setOnClickListener(null)
            }
        }

        private fun bindListInfo(binding: ItemFileListBinding, file: FileModel) {
            when (file.itemType) {
                FileModel.ItemType.FILE -> {
                    val context = binding.root.context
                    val date = DATE_FORMATTER.get()!!.format(Date(file.lastModified))
                    val sizeStr = if (file.isDirectory) "文件夹"
                    else Formatter.formatShortFileSize(context, file.size)
                    val restrictionNote = if (
                        !file.isSmb && file.isDirectory &&
                        StorageAccessPolicy.zoneOf(context, file.path).isRestricted
                    ) {
                        " · ${context.getString(R.string.restricted_entry_note)}"
                    } else {
                        ""
                    }
                    binding.fileInfo.text = "$date · $sizeStr$restrictionNote"
                    binding.fileInfo.visibility = View.VISIBLE
                }
                FileModel.ItemType.SERVER -> {
                    binding.fileInfo.text = "SMB 服务器 · ${file.path}"
                    binding.fileInfo.visibility = View.VISIBLE
                }
                FileModel.ItemType.SHARE -> {
                    binding.fileInfo.text = "共享目录"
                    binding.fileInfo.visibility = View.VISIBLE
                }
                FileModel.ItemType.ADD_BUTTON -> {
                    binding.fileInfo.visibility = View.GONE
                }
            }
        }

        private data class FileIconStyle(
            val iconRes: Int,
            val containerColorRes: Int,
            val contentColorRes: Int
        )

        private fun resolveIconStyle(file: FileModel, kind: FileKind): FileIconStyle = when (file.itemType) {
            FileModel.ItemType.SERVER -> style(
                R.drawable.ic_server,
                R.color.file_icon_server_container,
                R.color.file_icon_server_content
            )
            FileModel.ItemType.SHARE -> folderStyle()
            FileModel.ItemType.ADD_BUTTON -> style(
                R.drawable.ic_add,
                R.color.md_primary,
                R.color.md_on_primary
            )
            FileModel.ItemType.FILE -> when (kind) {
                FileKind.DIRECTORY -> folderStyle()
                FileKind.IMAGE -> style(
                    R.drawable.ic_image,
                    R.color.file_icon_image_container,
                    R.color.file_icon_image_content
                )
                FileKind.VIDEO -> style(
                    R.drawable.ic_video,
                    R.color.file_icon_video_container,
                    R.color.file_icon_video_content
                )
                FileKind.AUDIO -> style(
                    R.drawable.ic_audio,
                    R.color.file_icon_audio_container,
                    R.color.file_icon_audio_content
                )
                FileKind.ARCHIVE -> style(
                    R.drawable.ic_archive,
                    R.color.file_icon_archive_container,
                    R.color.file_icon_archive_content
                )
                FileKind.APK -> style(
                    R.drawable.ic_apk,
                    R.color.file_icon_apk_container,
                    R.color.file_icon_apk_content
                )
                FileKind.TEXT -> style(
                    R.drawable.ic_text,
                    R.color.file_icon_text_container,
                    R.color.file_icon_text_content
                )
                FileKind.OTHER -> style(
                    R.drawable.ic_file,
                    R.color.file_icon_file_container,
                    R.color.file_icon_file_content
                )
            }
        }

        private fun folderStyle() = style(
            R.drawable.ic_folder,
            R.color.file_icon_folder_container,
            R.color.file_icon_folder_content
        )

        private fun style(iconRes: Int, containerColorRes: Int, contentColorRes: Int) =
            FileIconStyle(iconRes, containerColorRes, contentColorRes)
    }
}
