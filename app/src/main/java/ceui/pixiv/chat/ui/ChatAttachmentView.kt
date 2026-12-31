package ceui.pixiv.chat.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.content.ContextCompat
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.pixiv.chat.data.ChatMessageEntity
import ceui.pixiv.chat.data.SendState
import ceui.pixiv.plaza.PlazaImage
import ceui.pixiv.plaza.ui.PlazaMediaUrl
import ceui.pixiv.session.SessionManager
import ceui.pixiv.witstudio.haptic.WitHaptics
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Image tile inside chat photo bubbles: supports full-bleed [ScaleType.CENTER_CROP] and
 * top-aligned [topCrop] (for ultra-tall scrolling screenshots), plus an opaque V3 shimmer placeholder.
 */
internal class ChatPhotoTileView(
    context: Context,
    val placeholder: ChatPhotoShimmerDrawable,
    private val onDrawableChanged: () -> Unit,
) : AppCompatImageView(context) {

    private val topCropMatrix = Matrix()

    var topCrop: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            scaleType = if (value) ScaleType.MATRIX else ScaleType.CENTER_CROP
            if (value) updateTopCropMatrix()
        }

    init {
        background = placeholder
        scaleType = ScaleType.CENTER_CROP
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        background = if (drawable == null) placeholder else null
        if (drawable != null) {
            placeholder.failed = false
            if (topCrop) updateTopCropMatrix()
        }
        onDrawableChanged()
    }

    override fun setFrame(l: Int, t: Int, r: Int, b: Int): Boolean {
        val changed = super.setFrame(l, t, r, b)
        if (topCrop) updateTopCropMatrix()
        return changed
    }

    private fun updateTopCropMatrix() {
        val d = drawable ?: return
        val dw = d.intrinsicWidth
        val dh = d.intrinsicHeight
        val vw = width - paddingLeft - paddingRight
        val vh = height - paddingTop - paddingBottom
        if (dw <= 0 || dh <= 0 || vw <= 0 || vh <= 0) return
        val scale = maxOf(vw.toFloat() / dw.toFloat(), vh.toFloat() / dh.toFloat())
        val dx = (vw - dw * scale) * 0.5f
        topCropMatrix.setScale(scale, scale)
        topCropMatrix.postTranslate(dx, 0f)
        imageMatrix = topCropMatrix
    }
}

internal class ChatAttachmentView @JvmOverloads constructor(
    context: Context,
    private val repository: ChatAttachmentRepository? = null,
    private val viewerUidProvider: () -> Long = { SessionManager.loggedInUid },
) : ViewGroup(context) {

    private var message: ChatMessageEntity? = null
    private var aspects = emptyList<Float>()
    private var cells = emptyList<ChatPhotoCell>()
    private var loadJob: Job? = null
    private var viewerUid = 0L
    private var previewExpiry: Long? = null
    private var retriedExpiry: Long? = null
    private var showLongImageBadge = false
    private var photosRendered = false

    private val palette = chatPalette(context)
    private val seamColor = ContextCompat.getColor(context, R.color.v3_bg)
    private val cornerRadiusPx = dpF(16f)
    private val containerBg = GradientDrawable().apply {
        cornerRadius = cornerRadiusPx
        setColor(Color.TRANSPARENT)
    }

    private val overlayPainter = ChatPhotoOverlayPainter(context, palette, cornerRadiusPx)

    private val shimmerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = SHIMMER_DURATION_MS
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { anim ->
            val fraction = anim.animatedFraction
            var anyLoading = false
            for (i in 0 until childCount) {
                val tile = getChildAt(i) as? ChatPhotoTileView ?: continue
                if (tile.drawable == null && !tile.placeholder.failed) {
                    tile.placeholder.shimmerFraction = fraction
                    anyLoading = true
                }
            }
            if (!anyLoading) {
                anim.cancel()
            }
        }
    }

    init {
        background = containerBg
        clipToOutline = true
        visibility = GONE
    }

    fun bind(row: ChatMessageEntity?) {
        val viewer = viewerUidProvider()
        if (message?.uid == row?.uid && message?.clientMsgId == row?.clientMsgId &&
            message?.localKey == row?.localKey && message?.state == row?.state && viewerUid == viewer
        ) {
            return
        }
        loadJob?.cancel()
        clearImages()
        message = row
        viewerUid = viewer
        previewExpiry = null
        retriedExpiry = null
        aspects = emptyList()
        showLongImageBadge = false
        photosRendered = false
        visibility = if (row == null) GONE else VISIBLE
        if (row == null) {
            syncShimmerAnimator()
            return
        }

        val ref = row.clientMsgId
        if (viewer > 0L && !ref.isNullOrBlank() && row.state == SendState.Delivered) {
            val cachedPhotos = repository?.peekPhotos(viewer, row.uid, ref)
            if (!cachedPhotos.isNullOrEmpty()) {
                render(row, cachedPhotos, viewer)
                return
            }
            val cachedAspects = repository?.peekAspects(viewer, row.uid, ref)
            if (!cachedAspects.isNullOrEmpty()) {
                aspects = cachedAspects
                updateContainerSeam(cachedAspects.size)
                repeat(cachedAspects.size) { addView(createTile()) }
                syncShimmerAnimator()
                load()
                return
            }
        }

        updateContainerSeam(1)
        addView(createTile())
        syncShimmerAnimator()
        load()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (message != null && viewerUid != viewerUidProvider()) {
            bind(message)
        } else if (!photosRendered) {
            load()
        } else if ((0 until childCount).any { (getChildAt(it) as? ImageView)?.drawable == null }) {
            refreshExpiredPreviews()
        }
        syncShimmerAnimator()
    }

    override fun onDetachedFromWindow() {
        loadJob?.cancel()
        stopShimmerAnimator()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncShimmerAnimator()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncShimmerAnimator()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availableWidth = MeasureSpec.getSize(widthMeasureSpec)
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        if (childCount == 0 || availableWidth <= 0) {
            cells = emptyList()
            showLongImageBadge = false
            setMeasuredDimension(0, 0)
            return
        }

        if (childCount == 1) {
            val singleMaxW = minOf(availableWidth, dp(SINGLE_MAX_WIDTH_DP))
            val singleMaxH = dp(SINGLE_MAX_HEIGHT_DP)
            val singleMinW = minOf(dp(SINGLE_MIN_WIDTH_DP), singleMaxW)
            val singleMinH = dp(SINGLE_MIN_HEIGHT_DP)

            val desiredW: Int
            val desiredH: Int
            val cropMode: ChatPhotoCropMode
            val isLong: Boolean

            if (aspects.isEmpty()) {
                // Balanced neutral placeholder only on first-ever cold unseen photo
                val baseW = minOf(availableWidth, dp(COLD_PLACEHOLDER_WIDTH_DP))
                desiredW = if (widthMode == MeasureSpec.EXACTLY) availableWidth else baseW
                desiredH = if (widthMode == MeasureSpec.EXACTLY) {
                    (availableWidth / COLD_PLACEHOLDER_ASPECT).roundToInt().coerceIn(singleMinH, singleMaxH)
                } else {
                    dp(COLD_PLACEHOLDER_HEIGHT_DP)
                }
                cropMode = ChatPhotoCropMode.CENTER_CROP
                isLong = false
            } else {
                val spec = layoutSingleChatPhoto(
                    maxWidth = if (widthMode == MeasureSpec.EXACTLY) availableWidth else singleMaxW,
                    maxHeight = singleMaxH,
                    minWidth = singleMinW,
                    minHeight = singleMinH,
                    aspect = aspects[0],
                )
                desiredW = spec.width
                desiredH = spec.height
                cropMode = spec.cropMode
                isLong = spec.isLongImage
            }

            val measuredW = resolveSize(desiredW, widthMeasureSpec)
            val measuredH = resolveSize(desiredH, heightMeasureSpec)
            showLongImageBadge = isLong
            cells = listOf(ChatPhotoCell(0, 0, measuredW, measuredH))
            val tile = getChildAt(0)
            if (tile is ChatPhotoTileView) {
                tile.topCrop = cropMode == ChatPhotoCropMode.TOP_CROP
            }
            tile.measure(
                MeasureSpec.makeMeasureSpec(measuredW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(measuredH, MeasureSpec.EXACTLY),
            )
            setMeasuredDimension(measuredW, measuredH)
            return
        }

        showLongImageBadge = false
        val effectiveAspects = if (aspects.size == childCount) aspects else List(childCount) { 1f }
        cells = layoutChatPhotoAlbum(availableWidth, dp(2), dp(48), effectiveAspects)
        cells.forEachIndexed { index, cell ->
            val tile = getChildAt(index)
            if (tile is ChatPhotoTileView) {
                tile.topCrop = false
            }
            tile.measure(
                MeasureSpec.makeMeasureSpec(cell.width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(cell.height, MeasureSpec.EXACTLY),
            )
        }
        val contentWidth = cells.maxOfOrNull { it.x + it.width } ?: availableWidth
        val height = cells.maxOfOrNull { it.y + it.height } ?: 0
        setMeasuredDimension(
            resolveSize(contentWidth, widthMeasureSpec),
            resolveSize(height, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        cells.forEachIndexed { index, cell ->
            val x = if (rtl) width - cell.x - cell.width else cell.x
            getChildAt(index).layout(x, cell.y, x + cell.width, cell.y + cell.height)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        overlayPainter.draw(
            canvas = canvas,
            width = width,
            height = height,
            isRtl = layoutDirection == LAYOUT_DIRECTION_RTL,
            showLongBadge = showLongImageBadge && childCount == 1 && !hasFailedTile(),
        )
    }

    override fun generateDefaultLayoutParams() = LayoutParams(WRAP_CONTENT, WRAP_CONTENT)

    private fun load(forceRefresh: Boolean = false) {
        val row = message ?: return
        val ref = row.clientMsgId ?: return
        val viewer = viewerUid
        val scope = findViewTreeLifecycleOwner()?.lifecycleScope ?: return
        if (viewer <= 0 || viewer != viewerUidProvider() || !isAttachedToWindow ||
            row.state != SendState.Delivered || loadJob?.isActive == true
        ) {
            return
        }
        clearFailedTiles()
        syncShimmerAnimator()
        loadJob = scope.launch {
            try {
                val attachments = if (repository != null) {
                    repository.loadPhotos(viewer, row.uid, ref, forceRefresh = forceRefresh)
                } else {
                    ChatImageViewer.images(row.uid, ref).take(9)
                }
                if (message === row && isAttachedToWindow && viewer == viewerUidProvider() &&
                    attachments.isNotEmpty()
                ) {
                    render(row, attachments, viewer)
                } else if (message === row && isAttachedToWindow) {
                    markLoadFailed()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (message === row && isAttachedToWindow) {
                    markLoadFailed()
                }
            }
        }
    }

    private fun refreshExpiredPreviews() {
        val expiry = previewExpiry ?: return
        if (!isAttachedToWindow || loadJob?.isActive == true || expiry == retriedExpiry ||
            expiry > System.currentTimeMillis()
        ) {
            return
        }
        retriedExpiry = expiry
        load(forceRefresh = true)
    }

    private fun render(row: ChatMessageEntity, photos: List<PlazaImage>, viewer: Long) {
        photosRendered = true
        previewExpiry = photos.minOf { it.previewResource?.expiresAt ?: it.expiresAt }
        val ref = row.clientMsgId.orEmpty()
        val persistedAspects = if (ref.isNotEmpty()) {
            repository?.peekAspects(viewer, row.uid, ref)?.takeIf { it.size == photos.size }
        } else {
            null
        }
        val ratios = photos.mapIndexed { idx, photo ->
            persistedAspects?.getOrNull(idx)
                ?: if (photo.width > 0 && photo.height > 0) photo.width.toFloat() / photo.height else 1f
        }.toMutableList()
        aspects = ratios
        updateContainerSeam(photos.size)

        // Reuse existing pre-sized shimmer tiles when count already matches to avoid shimmer phase reset
        val reuseTiles = childCount == photos.size &&
            (0 until childCount).all { getChildAt(it) is ChatPhotoTileView }
        if (!reuseTiles) {
            clearImages()
        }

        photos.forEachIndexed { index, photo ->
            val alreadyLoaded = reuseTiles && (getChildAt(index) as? ChatPhotoTileView)?.drawable != null
            val image = if (reuseTiles) {
                (getChildAt(index) as ChatPhotoTileView).also {
                    if (!alreadyLoaded) {
                        Glide.with(this).clear(it)
                        it.placeholder.failed = false
                    }
                }
            } else {
                createTile().also(::addView)
            }
            image.contentDescription = context.getString(R.string.plaza_image_accessibility, index + 1, photos.size)
            image.setOnClickListener {
                if (viewer == viewerUidProvider()) ChatImageViewer.open(row, photos, index, image)
            }
            image.setOnLongClickListener { v ->
                WitHaptics.prepareLongClick(v)
                performLongClick()
            }
            if (alreadyLoaded) return@forEachIndexed
            Glide.with(image)
                .load(PlazaMediaUrl(photo, viewer, preview = true))
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .dontTransform()
                .dontAnimate()
                .listener(
                    object : RequestListener<Drawable> {
                        override fun onResourceReady(
                            resource: Drawable,
                            model: Any,
                            target: Target<Drawable>?,
                            dataSource: DataSource,
                            isFirstResource: Boolean,
                        ): Boolean {
                            if (aspects !== ratios || viewer != viewerUidProvider()) return true
                            // Decoded thumbnails account for EXIF rotation; encoded bounds do not.
                            if (resource.intrinsicWidth > 0 && resource.intrinsicHeight > 0) {
                                val ratio = resource.intrinsicWidth.toFloat() / resource.intrinsicHeight
                                if (abs(ratio / ratios[index] - 1f) > 0.02f) {
                                    ratios[index] = ratio
                                    if (ref.isNotEmpty()) {
                                        repository?.recordDecodedAspect(
                                            viewerUid = viewer,
                                            authorUid = row.uid,
                                            messageRef = ref,
                                            index = index,
                                            totalCount = photos.size,
                                            decodedAspect = ratio,
                                        )
                                    }
                                    requestLayout()
                                }
                            }
                            return false
                        }

                        override fun onLoadFailed(
                            e: GlideException?,
                            model: Any?,
                            target: Target<Drawable>,
                            isFirstResource: Boolean,
                        ): Boolean {
                            image.post {
                                if (aspects === ratios) {
                                    val beforeRetry = retriedExpiry
                                    refreshExpiredPreviews()
                                    if (retriedExpiry == beforeRetry && loadJob?.isActive != true) {
                                        image.placeholder.failed = true
                                        image.setOnClickListener { load(forceRefresh = true) }
                                        syncShimmerAnimator()
                                    }
                                }
                            }
                            return false
                        }
                    },
                )
                .into(image)
        }
        requestLayout()
        syncShimmerAnimator()
    }

    private fun markLoadFailed() {
        for (i in 0 until childCount) {
            val tile = getChildAt(i) as? ChatPhotoTileView ?: continue
            if (tile.drawable == null) {
                tile.placeholder.failed = true
                tile.setOnClickListener { load(forceRefresh = true) }
            }
        }
        syncShimmerAnimator()
        invalidate()
    }

    private fun clearFailedTiles() {
        for (i in 0 until childCount) {
            val tile = getChildAt(i) as? ChatPhotoTileView ?: continue
            tile.placeholder.failed = false
        }
    }

    private fun hasFailedTile(): Boolean {
        for (i in 0 until childCount) {
            val tile = getChildAt(i) as? ChatPhotoTileView ?: continue
            if (tile.drawable == null && tile.placeholder.failed) return true
        }
        return false
    }

    private fun hasLoadingTile(): Boolean {
        for (i in 0 until childCount) {
            val tile = getChildAt(i) as? ChatPhotoTileView ?: continue
            if (tile.drawable == null && !tile.placeholder.failed) return true
        }
        return false
    }

    private fun createTile(): ChatPhotoTileView {
        val placeholder = ChatPhotoShimmerDrawable(context, palette)
        return ChatPhotoTileView(context, placeholder, ::syncShimmerAnimator).apply {
            foreground = RippleDrawable(
                ColorStateList.valueOf(palette.alpha20),
                null,
                GradientDrawable().apply { setColor(palette.cardFill) },
            )
        }
    }

    private fun updateContainerSeam(photoCount: Int) {
        containerBg.setColor(if (photoCount > 1) seamColor else Color.TRANSPARENT)
    }

    private fun motionEnabled(): Boolean =
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) != 0f

    private fun syncShimmerAnimator() {
        val shouldRun = isAttachedToWindow && isShown && hasLoadingTile() && motionEnabled()
        if (shouldRun) {
            if (!shimmerAnimator.isStarted) shimmerAnimator.start()
        } else {
            stopShimmerAnimator()
        }
    }

    private fun stopShimmerAnimator() {
        if (shimmerAnimator.isStarted) {
            shimmerAnimator.cancel()
        }
        for (i in 0 until childCount) {
            val tile = getChildAt(i) as? ChatPhotoTileView ?: continue
            if (tile.placeholder.shimmerFraction >= 0f) {
                tile.placeholder.shimmerFraction = -1f
            }
        }
    }

    private fun clearImages() {
        for (index in 0 until childCount) Glide.with(this).clear(getChildAt(index))
        removeAllViews()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun dpF(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        const val SHIMMER_DURATION_MS = 1300L
        const val SINGLE_MAX_WIDTH_DP = 212
        const val SINGLE_MAX_HEIGHT_DP = 264
        const val SINGLE_MIN_WIDTH_DP = 108
        const val SINGLE_MIN_HEIGHT_DP = 88
        const val COLD_PLACEHOLDER_WIDTH_DP = 156
        const val COLD_PLACEHOLDER_HEIGHT_DP = 184
        const val COLD_PLACEHOLDER_ASPECT = COLD_PLACEHOLDER_WIDTH_DP.toFloat() / COLD_PLACEHOLDER_HEIGHT_DP.toFloat()
    }
}
