package ceui.pixiv.sticker

import android.content.Context
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView
import ceui.lisa.R
import ceui.pixiv.services.appServices
import ceui.pixiv.utils.clearGlideOnRecycle
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Used by panel cells, chat bubbles and plaza reactions. Never load resourceList.url. */
class StickerImageView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : AppCompatImageView(context, attrs) {
    private var id: Long? = null
    private var source: StickerSource? = null
    private var resourceSize = 128
    private var scope: CoroutineScope? = null
    private var collectJob: Job? = null
    private val repository by lazy { context.appServices().stickerRepository }

    init {
        scaleType = ScaleType.FIT_CENTER
    }

    fun bind(stickerId: Long?, name: String? = null, resourceSize: Int = 128) {
        require(resourceSize in ALLOWED_SIZES) { "Unsupported sticker resource size: $resourceSize" }
        val nextSource = stickerId?.let(StickerCatalog::sourceFor)
        val sourceChanged = nextSource != source
        id = stickerId
        source = nextSource
        this.resourceSize = resourceSize
        contentDescription = name?.takeIf { it.isNotBlank() } ?: context.getString(R.string.sticker_title)
        // RecyclerView may bind cached/off-screen holders. Start decoding only when visible.
        if (isAttachedToWindow) {
            if (sourceChanged) {
                restartObserver()
            } else {
                render(nextSource?.let { repository.state(it).value } ?: StickerState.Idle)
            }
            if (stickerId != null && nextSource != null && repository.state(nextSource).value is StickerState.Idle) {
                repository.prepare(nextSource)
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        restartObserver()
        val currentSource = source
        if (id != null && currentSource != null && repository.state(currentSource).value is StickerState.Idle) {
            repository.prepare(currentSource)
        }
    }

    private fun restartObserver() {
        collectJob?.cancel()
        val currentSource = source ?: run {
            render(StickerState.Idle)
            return
        }
        val currentScope = scope ?: return
        collectJob = currentScope.launch {
            repository.state(currentSource).map { it as? StickerState.Ready }.distinctUntilChanged()
                .collect { render(it ?: StickerState.Idle) }
        }
    }

    private fun render(state: StickerState) {
        val stickerId = id
        if (state is StickerState.Ready && stickerId != null && state.data.images.containsKey(stickerId)) {
            Glide.with(this).load(LocalSticker(stickerId, state.data.generation, resourceSize))
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .placeholder(R.drawable.chat_ic_emoji).error(R.drawable.chat_ic_emoji).into(this)
        } else {
            clearGlideOnRecycle()
            setImageResource(if (stickerId != null) R.drawable.chat_ic_emoji else 0)
        }
    }

    override fun onDetachedFromWindow() {
        collectJob?.cancel()
        collectJob = null
        scope?.cancel()
        scope = null
        clearGlideOnRecycle()
        super.onDetachedFromWindow()
    }

    companion object {
        private val ALLOWED_SIZES = setOf(64, 128, 256, 512)
    }
}
