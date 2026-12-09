package ceui.pixiv.ui.artlist

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import com.bumptech.glide.Glide
import com.hjq.toast.Toaster
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * Full-screen 1:1 square cropper for custom artlist covers.
 * Survives configuration changes via saved normalized crop state and returns the exported
 * square JPEG path via [REQUEST_KEY].
 */
internal class ArtlistCoverCropDialogFragment : DialogFragment() {
    private var cropView: SquareCropImageView? = null
    private var previewBitmap: Bitmap? = null
    private var loadJob: Job? = null
    private var exporting = false
    private var resolvedTempSourcePath: String? = null

    private var savedZoomMultiplier = 1f
    private var savedCenterX = 0.5f
    private var savedCenterY = 0.5f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, android.R.style.Theme_NoTitleBar)
        if (savedInstanceState != null) {
            savedZoomMultiplier = savedInstanceState.getFloat(STATE_ZOOM, 1f)
            savedCenterX = savedInstanceState.getFloat(STATE_CENTER_X, 0.5f)
            savedCenterY = savedInstanceState.getFloat(STATE_CENTER_Y, 0.5f)
            resolvedTempSourcePath = savedInstanceState.getString(STATE_RESOLVED_TEMP_SOURCE)
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        super.onCreateDialog(savedInstanceState).apply {
            window?.apply {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setBackgroundDrawableResource(android.R.color.transparent)
                addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                @Suppress("DEPRECATION")
                statusBarColor = Color.TRANSPARENT
                @Suppress("DEPRECATION")
                navigationBarColor = Color.TRANSPARENT
                WindowCompat.setDecorFitsSystemWindows(this, false)
                WindowCompat.getInsetsController(this, decorView).apply {
                    isAppearanceLightStatusBars = false
                    isAppearanceLightNavigationBars = false
                }
            }
        }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        cropView?.captureNormalizedState()?.let { (zoom, cx, cy) ->
            outState.putFloat(STATE_ZOOM, zoom)
            outState.putFloat(STATE_CENTER_X, cx)
            outState.putFloat(STATE_CENTER_Y, cy)
        }
        resolvedTempSourcePath?.let { outState.putString(STATE_RESOLVED_TEMP_SOURCE, it) }
    }

    override fun onCreateView(
        inflater: android.view.LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val stageBg = Color.parseColor("#0D0D12")

        val root = FrameLayout(ctx).apply {
            setBackgroundColor(stageBg)
            layoutParams = ViewGroup.LayoutParams(-1, -1)
        }

        val stage = SquareCropImageView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        cropView = stage
        root.addView(stage)

        val localSourceUri = arguments?.getString(ARG_SOURCE_URI)?.let(Uri::parse)
        val remotePrimaryUrl = arguments?.getString(ARG_REMOTE_PRIMARY_URL)?.takeIf { it.isNotBlank() }
        val remoteFallbackUrl = arguments?.getString(ARG_REMOTE_FALLBACK_URL)?.takeIf { it.isNotBlank() }
        val isRemoteMode = localSourceUri == null && remotePrimaryUrl != null

        val loadingPanel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ctx.dp(24), ctx.dp(16), ctx.dp(24), ctx.dp(16))
        }
        val loadingSpinner = ProgressBar(ctx).apply {
            indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
        }
        val loadingLabel = ctx.label(
            ctx.getString(R.string.artlist_cover_crop_loading),
            13f,
            500,
            Color.parseColor("#CCFFFFFF"),
        ).apply {
            gravity = Gravity.CENTER
            isVisible = isRemoteMode
        }
        loadingPanel.addView(loadingSpinner, LinearLayout.LayoutParams(-2, -2))
        loadingPanel.addView(
            loadingLabel,
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(12) },
        )
        root.addView(loadingPanel, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        val errorPanel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ctx.dp(32), ctx.dp(24), ctx.dp(32), ctx.dp(24))
            isVisible = false
        }
        val errorText = ctx.label(
            ctx.getString(R.string.artlist_cover_crop_remote_failed),
            14f,
            400,
            Color.parseColor("#E6FFFFFF"),
        ).apply {
            gravity = Gravity.CENTER
            lineHeightRatio(1.5f)
        }
        val retryButton = ctx.label(
            ctx.getString(R.string.retry),
            14f,
            600,
            palette.onPrimary,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(48)
            minWidth = ctx.dp(120)
            setPadding(ctx.dp(24), ctx.dp(10), ctx.dp(24), ctx.dp(10))
            background = palette.pillPrimary()
            isClickable = true
            isFocusable = true
            pressScale()
        }
        errorPanel.addView(errorText, LinearLayout.LayoutParams(-2, -2))
        errorPanel.addView(
            retryButton,
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(16) },
        )
        root.addView(errorPanel, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#660D0D12"))
            setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(12), ctx.dp(8))
        }
        val closeButton = FrameLayout(ctx).apply {
            isClickable = true
            isFocusable = true
            contentDescription = ctx.getString(R.string.cancel)
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_close_black_24dp)
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                },
                FrameLayout.LayoutParams(ctx.dp(24), ctx.dp(24), Gravity.CENTER),
            )
            pressScale()
            setOnClickListener { if (!exporting) dismissAllowingStateLoss() }
        }
        val titleView = ctx.label(ctx.getString(R.string.artlist_cover_crop_title), 17f, 600, Color.WHITE).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(8), 0, ctx.dp(8), 0)
        }
        val resetButton = ctx.label(ctx.getString(R.string.artlist_cover_crop_reset), 14f, 600, Color.WHITE).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(48)
            minWidth = ctx.dp(56)
            setPadding(ctx.dp(12), 0, ctx.dp(12), 0)
            isClickable = true
            isFocusable = true
            alpha = 0.4f
            isEnabled = false
            pressScale()
            setOnClickListener { stage.resetTransform(animate = true) }
        }
        topBar.addView(closeButton, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        topBar.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(resetButton, LinearLayout.LayoutParams(-2, ctx.dp(48)))
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val bottomBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#880D0D12"))
            setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(20), ctx.dp(18))
        }
        val hintView = ctx.label(
            ctx.getString(R.string.artlist_cover_crop_hint),
            13f,
            400,
            Color.parseColor("#CCFFFFFF"),
        ).apply {
            gravity = Gravity.CENTER
            lineHeightRatio(1.4f)
        }
        val confirmButton = ctx.label(
            ctx.getString(R.string.artlist_cover_crop_confirm),
            15f,
            600,
            palette.onPrimary,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(50)
            setPadding(ctx.dp(24), ctx.dp(12), ctx.dp(24), ctx.dp(12))
            background = palette.pillPrimary()
            isClickable = true
            isFocusable = true
            isEnabled = false
            alpha = 0.55f
            pressScale()
        }
        bottomBar.addView(hintView, LinearLayout.LayoutParams(-1, -2))
        bottomBar.addView(
            confirmButton,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) },
        )
        root.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // Cap button width on wide tablets while keeping the scrim edge-to-edge.
        bottomBar.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val target = minOf((right - left - ctx.dp(40)).coerceAtLeast(0), ctx.dp(520))
            if (target > 0 && confirmButton.layoutParams.width != target) {
                confirmButton.layoutParams = (confirmButton.layoutParams as LinearLayout.LayoutParams).apply {
                    width = target
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            topBar.setPadding(ctx.dp(8) + sys.left, ctx.dp(8) + sys.top, ctx.dp(12) + sys.right, ctx.dp(8))
            bottomBar.setPadding(ctx.dp(20) + sys.left, ctx.dp(14), ctx.dp(20) + sys.right, ctx.dp(18) + sys.bottom)
            stage.setSafeInsets(top = sys.top + ctx.dp(72), bottom = sys.bottom + ctx.dp(132))
            insets
        }

        stage.onTransformChanged = { isModified ->
            resetButton.isEnabled = isModified && !exporting
            resetButton.alpha = if (resetButton.isEnabled) 1f else 0.4f
        }

        if (localSourceUri == null && remotePrimaryUrl == null) {
            dismissAllowingStateLoss()
            return root
        }

        fun resolveEffectiveSourceUri(): Uri? =
            localSourceUri ?: resolvedTempSourcePath?.let { path ->
                File(path).takeIf { it.isFile && it.length() > 0L }?.let(Uri::fromFile)
            }

        confirmButton.setOnClickListener {
            if (exporting || previewBitmap == null) return@setOnClickListener
            val effectiveUri = resolveEffectiveSourceUri() ?: return@setOnClickListener
            val rect = stage.currentNormalizedRect() ?: return@setOnClickListener
            exporting = true
            confirmButton.isEnabled = false
            confirmButton.alpha = 0.75f
            confirmButton.setText(R.string.artlist_cover_crop_processing)
            closeButton.isEnabled = false
            resetButton.isEnabled = false
            resetButton.alpha = 0.4f
            isCancelable = false

            val appContext = ctx.applicationContext
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val file = withContext(Dispatchers.IO) {
                        ArtlistCoverCropIO.exportSquareCrop(appContext, effectiveUri, rect)
                    }
                    resolvedTempSourcePath?.let { tempPath ->
                        ArtlistCoverCropIO.deleteTempCover(tempPath)
                        resolvedTempSourcePath = null
                    }
                    parentFragmentManager.setFragmentResult(
                        REQUEST_KEY,
                        bundleOf(RESULT_CROPPED_PATH to file.absolutePath),
                    )
                    dismissAllowingStateLoss()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    exporting = false
                    isCancelable = true
                    closeButton.isEnabled = true
                    confirmButton.isEnabled = true
                    confirmButton.alpha = 1f
                    confirmButton.setText(R.string.artlist_cover_crop_confirm)
                    val modified = stage.isModified()
                    resetButton.isEnabled = modified
                    resetButton.alpha = if (modified) 1f else 0.4f
                    Toaster.showShort(appContext.getString(R.string.artlist_cover_crop_failed))
                }
            }
        }

        fun startLoad() {
            loadJob?.cancel()
            loadingPanel.isVisible = true
            errorPanel.isVisible = false
            confirmButton.isEnabled = false
            confirmButton.alpha = 0.55f

            val appContext = ctx.applicationContext
            val resolver = appContext.contentResolver
            loadJob = viewLifecycleOwner.lifecycleScope.launch {
                var decoded: Bitmap? = null
                var pendingTempFile: File? = null
                try {
                    val readyUri = resolveEffectiveSourceUri() ?: run {
                        val tempFile = withContext(Dispatchers.IO) {
                            val copied = fetchRemoteSourceFile(
                                appContext = appContext,
                                primaryUrl = remotePrimaryUrl!!,
                                fallbackUrl = remoteFallbackUrl,
                            )
                            pendingTempFile = copied
                            if (!isActive) {
                                ArtlistCoverCropIO.deleteTempCover(copied.absolutePath)
                                pendingTempFile = null
                                throw CancellationException("Crop dialog cancelled during fetch")
                            }
                            copied
                        }
                        resolvedTempSourcePath = tempFile.absolutePath
                        pendingTempFile = null
                        Uri.fromFile(tempFile)
                    }
                    decoded = withContext(Dispatchers.IO) {
                        ArtlistCoverCropIO.decodePreview(resolver, readyUri)
                    }
                    if (cropView == null) {
                        decoded.recycle()
                        return@launch
                    }
                    previewBitmap?.let { if (!it.isRecycled) it.recycle() }
                    previewBitmap = decoded
                    loadingPanel.isVisible = false
                    errorPanel.isVisible = false
                    stage.setBitmap(decoded, savedZoomMultiplier, savedCenterX, savedCenterY)
                    confirmButton.isEnabled = true
                    confirmButton.alpha = 1f
                } catch (e: CancellationException) {
                    pendingTempFile?.let { ArtlistCoverCropIO.deleteTempCover(it.absolutePath) }
                    if (decoded != null && decoded !== previewBitmap && !decoded.isRecycled) {
                        decoded.recycle()
                    }
                    throw e
                } catch (_: Exception) {
                    pendingTempFile?.let { ArtlistCoverCropIO.deleteTempCover(it.absolutePath) }
                    if (decoded != null && decoded !== previewBitmap && !decoded.isRecycled) {
                        decoded.recycle()
                    }
                    if (isRemoteMode) {
                        ArtlistCoverCropIO.deleteTempCover(resolvedTempSourcePath)
                        resolvedTempSourcePath = null
                        loadingPanel.isVisible = false
                        errorPanel.isVisible = true
                    } else {
                        Toaster.showShort(ctx.getString(R.string.artlist_cover_crop_failed))
                        dismissAllowingStateLoss()
                    }
                }
            }
        }

        retryButton.setOnClickListener { startLoad() }
        startLoad()

        return root
    }

    private suspend fun fetchRemoteSourceFile(
        appContext: Context,
        primaryUrl: String,
        fallbackUrl: String?,
    ): File {
        val candidates = listOfNotNull(
            primaryUrl.takeIf { it.isNotBlank() },
            fallbackUrl?.takeIf { it.isNotBlank() && it != primaryUrl },
        )
        var lastError: Throwable? = null
        for (url in candidates) {
            val glideUrl = GlideUtil.getUrl(url) ?: continue
            val future = Glide.with(appContext).asFile().load(glideUrl).submit()
            try {
                val cached = runInterruptible { future.get() }
                return ArtlistCoverCropIO.copyToTempSource(appContext, cached)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                lastError = t
            } finally {
                if (!future.isDone) future.cancel(true)
                Glide.with(appContext).clear(future)
            }
        }
        throw IOException("Unable to fetch remote cover source", lastError)
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        loadJob = null
        cropView?.clearBitmap()
        cropView = null
        previewBitmap?.let { if (!it.isRecycled) it.recycle() }
        previewBitmap = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (activity?.isChangingConfigurations != true) {
            ArtlistCoverCropIO.deleteTempCover(resolvedTempSourcePath)
            resolvedTempSourcePath = null
        }
        super.onDestroy()
    }

    companion object {
        const val TAG = "artlist_cover_crop_dialog"
        const val REQUEST_KEY = "artlist_cover_crop_result"
        const val RESULT_CROPPED_PATH = "cropped_path"
        private const val ARG_SOURCE_URI = "source_uri"
        private const val ARG_REMOTE_PRIMARY_URL = "remote_primary_url"
        private const val ARG_REMOTE_FALLBACK_URL = "remote_fallback_url"
        private const val STATE_ZOOM = "crop_zoom"
        private const val STATE_CENTER_X = "crop_center_x"
        private const val STATE_CENTER_Y = "crop_center_y"
        private const val STATE_RESOLVED_TEMP_SOURCE = "crop_resolved_temp_source"

        fun newInstance(sourceUri: Uri): ArtlistCoverCropDialogFragment =
            ArtlistCoverCropDialogFragment().apply {
                arguments = bundleOf(ARG_SOURCE_URI to sourceUri.toString())
            }

        fun newInstanceFromRemote(
            primaryUrl: String,
            fallbackUrl: String? = null,
        ): ArtlistCoverCropDialogFragment =
            ArtlistCoverCropDialogFragment().apply {
                arguments = bundleOf(
                    ARG_REMOTE_PRIMARY_URL to primaryUrl,
                    ARG_REMOTE_FALLBACK_URL to fallbackUrl,
                )
            }
    }
}

/**
 * Interactive 1:1 square image cropper supporting single-finger pan, focal-point pinch zoom,
 * double-tap zoom toggle, and strict bounds clamping so the square always stays filled.
 */
internal class SquareCropImageView(context: Context) : View(context) {
    private var bitmap: Bitmap? = null
    private var transform = SquareCropTransform(1f, 0f, 0f)
    private var pendingRestore: Triple<Float, Float, Float>? = null
    private var safeTop = context.dp(72)
    private var safeBottom = context.dp(132)
    private val cropRect = RectF()
    private val drawMatrix = Matrix()
    private val scrimPath = Path()
    private var interacting = false
    private var activeAnimator: ValueAnimator? = null

    var onTransformChanged: ((Boolean) -> Unit)? = null

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val scrimPaint = Paint().apply {
        color = Color.parseColor("#B3000000")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(1.5f)
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(3f)
        strokeCap = Paint.Cap.SQUARE
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(1f)
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val bmp = bitmap ?: return false
                if (cropRect.width() <= 0f) return false
                cancelAnimation()
                transform = SquareCropMath.zoomAround(
                    imageWidth = bmp.width.toFloat(),
                    imageHeight = bmp.height.toFloat(),
                    cropSide = cropRect.width(),
                    current = transform,
                    targetScale = transform.scale * detector.scaleFactor,
                    focusXFromCenter = detector.focusX - cropRect.centerX(),
                    focusYFromCenter = detector.focusY - cropRect.centerY(),
                )
                notifyAndInvalidate()
                return true
            }
        },
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float,
            ): Boolean {
                val bmp = bitmap ?: return false
                if (cropRect.width() <= 0f || scaleDetector.isInProgress) return false
                cancelAnimation()
                transform = SquareCropMath.clamp(
                    imageWidth = bmp.width.toFloat(),
                    imageHeight = bmp.height.toFloat(),
                    cropSide = cropRect.width(),
                    scale = transform.scale,
                    offsetX = transform.offsetX - distanceX,
                    offsetY = transform.offsetY - distanceY,
                )
                notifyAndInvalidate()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val bmp = bitmap ?: return false
                if (cropRect.width() <= 0f) return false
                val minS = SquareCropMath.minScale(bmp.width.toFloat(), bmp.height.toFloat(), cropRect.width())
                val target = if (transform.scale > minS * 1.15f) {
                    SquareCropMath.clamp(bmp.width.toFloat(), bmp.height.toFloat(), cropRect.width(), minS, 0f, 0f)
                } else {
                    SquareCropMath.zoomAround(
                        imageWidth = bmp.width.toFloat(),
                        imageHeight = bmp.height.toFloat(),
                        cropSide = cropRect.width(),
                        current = transform,
                        targetScale = minS * 2.2f,
                        focusXFromCenter = e.x - cropRect.centerX(),
                        focusYFromCenter = e.y - cropRect.centerY(),
                    )
                }
                animateTransformTo(target)
                return true
            }
        },
    )

    fun setSafeInsets(top: Int, bottom: Int) {
        if (safeTop == top && safeBottom == bottom) return
        safeTop = top
        safeBottom = bottom
        recomputeCropRectAndClamp()
    }

    fun setBitmap(bmp: Bitmap, zoomMultiplier: Float = 1f, centerX: Float = 0.5f, centerY: Float = 0.5f) {
        bitmap = bmp
        pendingRestore = Triple(zoomMultiplier, centerX, centerY)
        recomputeCropRectAndClamp()
    }

    fun clearBitmap() {
        cancelAnimation()
        bitmap = null
        invalidate()
    }

    fun resetTransform(animate: Boolean) {
        val bmp = bitmap ?: return
        if (cropRect.width() <= 0f) return
        val minS = SquareCropMath.minScale(bmp.width.toFloat(), bmp.height.toFloat(), cropRect.width())
        val target = SquareCropTransform(minS, 0f, 0f)
        if (animate) {
            animateTransformTo(target)
        } else {
            cancelAnimation()
            transform = target
            notifyAndInvalidate()
        }
    }

    fun isModified(): Boolean {
        val bmp = bitmap ?: return false
        if (cropRect.width() <= 0f) return false
        val minS = SquareCropMath.minScale(bmp.width.toFloat(), bmp.height.toFloat(), cropRect.width())
        return abs(transform.scale - minS) > minS * 0.01f ||
            abs(transform.offsetX) > 1.5f ||
            abs(transform.offsetY) > 1.5f
    }

    fun currentNormalizedRect(): NormalizedCropRect? {
        val bmp = bitmap ?: return null
        if (cropRect.width() <= 0f) return null
        return SquareCropMath.toNormalizedRect(
            imageWidth = bmp.width.toFloat(),
            imageHeight = bmp.height.toFloat(),
            cropSide = cropRect.width(),
            transform = transform,
        )
    }

    fun captureNormalizedState(): Triple<Float, Float, Float>? {
        val bmp = bitmap ?: return null
        if (cropRect.width() <= 0f) return null
        val minS = SquareCropMath.minScale(bmp.width.toFloat(), bmp.height.toFloat(), cropRect.width())
        val norm = currentNormalizedRect() ?: return null
        val zoom = if (minS > 0f) transform.scale / minS else 1f
        return Triple(zoom, norm.centerX, norm.centerY)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeCropRectAndClamp()
    }

    private fun recomputeCropRectAndClamp() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val previousState = if (pendingRestore == null && cropRect.width() > 0f && bitmap != null) {
            captureNormalizedState()
        } else {
            null
        }
        val horizontalMargin = context.dpF(24f)
        val availW = (w - horizontalMargin * 2f).coerceAtLeast(context.dpF(120f))
        val availH = (h - safeTop - safeBottom - context.dpF(24f)).coerceAtLeast(context.dpF(120f))
        val side = min(min(availW, availH), context.dpF(480f))
        val centerX = w * 0.5f
        val centerY = safeTop + ((h - safeTop - safeBottom) * 0.5f)
        cropRect.set(centerX - side * 0.5f, centerY - side * 0.5f, centerX + side * 0.5f, centerY + side * 0.5f)

        val bmp = bitmap
        if (bmp != null) {
            val state = pendingRestore ?: previousState
            pendingRestore = null
            transform = if (state != null) {
                SquareCropMath.fromNormalizedCenter(
                    imageWidth = bmp.width.toFloat(),
                    imageHeight = bmp.height.toFloat(),
                    cropSide = side,
                    zoomMultiplier = state.first,
                    centerXFrac = state.second,
                    centerYFrac = state.third,
                )
            } else {
                val minS = SquareCropMath.minScale(bmp.width.toFloat(), bmp.height.toFloat(), side)
                SquareCropTransform(minS, 0f, 0f)
            }
            notifyAndInvalidate()
        } else {
            invalidate()
        }
    }

    private fun animateTransformTo(target: SquareCropTransform) {
        cancelAnimation()
        val animScale = runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        if (animScale == 0f) {
            transform = target
            notifyAndInvalidate()
            return
        }
        val start = transform
        activeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                transform = SquareCropTransform(
                    scale = start.scale + (target.scale - start.scale) * t,
                    offsetX = start.offsetX + (target.offsetX - start.offsetX) * t,
                    offsetY = start.offsetY + (target.offsetY - start.offsetY) * t,
                )
                notifyAndInvalidate()
            }
            start()
        }
    }

    private fun cancelAnimation() {
        activeAnimator?.cancel()
        activeAnimator = null
    }

    private fun notifyAndInvalidate() {
        onTransformChanged?.invoke(isModified())
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                interacting = true
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                interacting = false
                invalidate()
            }
        }
        val scaled = scaleDetector.onTouchEvent(event)
        val gestured = gestureDetector.onTouchEvent(event)
        return scaled || gestured || super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled && cropRect.width() > 0f) {
            drawMatrix.reset()
            drawMatrix.postTranslate(-bmp.width * 0.5f, -bmp.height * 0.5f)
            drawMatrix.postScale(transform.scale, transform.scale)
            drawMatrix.postTranslate(cropRect.centerX() + transform.offsetX, cropRect.centerY() + transform.offsetY)
            canvas.drawBitmap(bmp, drawMatrix, bitmapPaint)
        }

        if (cropRect.width() <= 0f) return

        // Dark scrim around the 1:1 square
        scrimPath.reset()
        scrimPath.fillType = Path.FillType.EVEN_ODD
        scrimPath.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
        scrimPath.addRect(cropRect, Path.Direction.CW)
        canvas.drawPath(scrimPath, scrimPaint)

        // Rule-of-thirds grid (crisper during interaction, subtle at rest)
        gridPaint.alpha = if (interacting) 135 else 60
        val third = cropRect.width() / 3f
        for (i in 1..2) {
            val x = cropRect.left + third * i
            val y = cropRect.top + third * i
            canvas.drawLine(x, cropRect.top, x, cropRect.bottom, gridPaint)
            canvas.drawLine(cropRect.left, y, cropRect.right, y, gridPaint)
        }

        // Square frame border + corner brackets
        canvas.drawRect(cropRect, borderPaint)
        val cornerLen = context.dpF(18f)
        val l = cropRect.left
        val t = cropRect.top
        val r = cropRect.right
        val b = cropRect.bottom
        canvas.drawLine(l, t, l + cornerLen, t, cornerPaint)
        canvas.drawLine(l, t, l, t + cornerLen, cornerPaint)
        canvas.drawLine(r - cornerLen, t, r, t, cornerPaint)
        canvas.drawLine(r, t, r, t + cornerLen, cornerPaint)
        canvas.drawLine(l, b, l + cornerLen, b, cornerPaint)
        canvas.drawLine(l, b - cornerLen, l, b, cornerPaint)
        canvas.drawLine(r - cornerLen, b, r, b, cornerPaint)
        canvas.drawLine(r, b - cornerLen, r, b, cornerPaint)
    }

    override fun onDetachedFromWindow() {
        cancelAnimation()
        super.onDetachedFromWindow()
    }
}
