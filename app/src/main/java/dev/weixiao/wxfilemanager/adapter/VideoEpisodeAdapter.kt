package dev.weixiao.wxfilemanager.adapter

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.LruCache
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.model.FileModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class VideoEpisodeAdapter(
    private val onItemClick: (FileModel, Int) -> Unit
) : ListAdapter<FileModel, VideoEpisodeAdapter.ViewHolder>(DiffCallback()) {

    private var currentPlayingPosition: Int = -1
    private val dateFormat = SimpleDateFormat("mm:ss", Locale.getDefault())
    private val adapterScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val ivThumbnail: ImageView = view.findViewById(R.id.iv_thumbnail)
        val tvDuration: TextView = view.findViewById(R.id.tv_duration)
        val tvName: TextView = view.findViewById(R.id.tv_name)
        val tvSize: TextView = view.findViewById(R.id.tv_size)
        val ivPlaying: ImageView = view.findViewById(R.id.iv_playing)
        var durationLoadJob: Job? = null

        fun cancelDurationLoad() {
            durationLoadJob?.cancel()
            durationLoadJob = null
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_video_episode, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = getItem(position)

        // Cancel any pending Glide request to prevent stale thumbnails on recycled views
        Glide.with(holder.ivThumbnail).clear(holder.ivThumbnail)

        holder.tvName.text = item.name
        holder.tvSize.text = formatFileSize(item.size)

        val isPlaying = position == currentPlayingPosition
        holder.ivPlaying.visibility = if (isPlaying) View.VISIBLE else View.GONE

        if (isPlaying) {
            holder.itemView.setBackgroundColor(0x33FFFFFF)
        } else {
            holder.itemView.setBackgroundColor(0x00000000)
        }

        holder.itemView.setOnClickListener {
            onItemClick(item, position)
        }

        loadThumbnailWithGlide(holder, item)
        loadDuration(holder, item)
    }
    
    private fun loadThumbnailWithGlide(holder: ViewHolder, item: FileModel) {
        // SmbModelLoader 只处理 isSmb 的 FileModel；本地文件必须改用路径，才能命中 Glide 的内置加载器。
        val loadModel: Any = if (item.isSmb) item else item.path
        Glide.with(holder.ivThumbnail)
            .`as`(Bitmap::class.java)
            .load(loadModel)
            .diskCacheStrategy(DiskCacheStrategy.ALL)
            .placeholder(R.drawable.ic_video)
            .error(R.drawable.ic_video)
            .into(holder.ivThumbnail)
    }
    
    private fun loadDuration(holder: ViewHolder, item: FileModel) {
        holder.tvDuration.visibility = View.GONE
        holder.cancelDurationLoad()

        if (item.isSmb) {
            return
        }

        // Cache hit: render synchronously, no coroutine needed
        val cacheKey = cacheKeyOf(item)
        durationCache.get(cacheKey)?.let { cached ->
            applyDuration(holder, cached)
            return
        }

        holder.durationLoadJob = adapterScope.launch {
            try {
                val duration = withContext(Dispatchers.IO) {
                    extractionSemaphore.withPermit {
                        // Re-check the cache after acquiring permit, in case another
                        // ViewHolder for the same item finished while we were queued.
                        durationCache.get(cacheKey) ?: getVideoDuration(item)?.also {
                            durationCache.put(cacheKey, it)
                        }
                    }
                }

                if (duration != null && holder.bindingAdapterPosition != RecyclerView.NO_POSITION) {
                    applyDuration(holder, duration)
                }
            } catch (e: Exception) {
                Log.w(TAG, "bind duration failed for ${item.path}", e)
            }
        }
    }

    private fun applyDuration(holder: ViewHolder, duration: Long) {
        holder.tvDuration.text = dateFormat.format(Date(duration))
        holder.tvDuration.visibility = View.VISIBLE
    }

    private fun cacheKeyOf(item: FileModel): String =
        "${item.path}|${item.lastModified}|${item.size}"

    private fun getVideoDuration(item: FileModel): Long? {
        val retriever = MediaMetadataRetriever()
        
        try {
            retriever.setDataSource(item.path)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            return duration?.toLongOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "extract duration failed for ${item.path}", e)
            return null
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                Log.w(TAG, "release retriever failed", e)
            }
        }
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.getDefault(), "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.getDefault(), "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.getDefault(), "%.1f GB", gb)
    }

    fun setCurrentPlaying(position: Int) {
        val oldPosition = currentPlayingPosition
        currentPlayingPosition = position
        if (oldPosition >= 0) {
            notifyItemChanged(oldPosition)
        }
        if (position >= 0) {
            notifyItemChanged(position)
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        holder.cancelDurationLoad()
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        adapterScope.cancel()
    }

    class DiffCallback : DiffUtil.ItemCallback<FileModel>() {
        override fun areItemsTheSame(oldItem: FileModel, newItem: FileModel): Boolean {
            return oldItem.path == newItem.path
        }

        override fun areContentsTheSame(oldItem: FileModel, newItem: FileModel): Boolean {
            return oldItem == newItem
        }
    }

    companion object {
        private const val TAG = "VideoEpisodeAdapter"
        private const val MAX_CONCURRENT_EXTRACTIONS = 3
        private const val MAX_DURATION_CACHE_ENTRIES = 256

        // Shared across all adapter instances so the cache survives navigation.
        // Both the cache and concurrent extractions are bounded process-wide.
        private val extractionSemaphore = Semaphore(MAX_CONCURRENT_EXTRACTIONS)
        private val durationCache = LruCache<String, Long>(MAX_DURATION_CACHE_ENTRIES)
    }
}
