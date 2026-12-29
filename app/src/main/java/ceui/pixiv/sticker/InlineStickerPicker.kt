package ceui.pixiv.sticker

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.pixiv.services.appServices
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Chat's existing panel coordinator owns height, navigation insets and keyboard transitions. */
internal class InlineStickerPicker(
    context: Context,
    container: FrameLayout,
    owner: LifecycleOwner,
    stateFor: (StickerSource) -> StateFlow<StickerState> = { source -> context.appServices().stickerRepository.state(source) },
    prepare: (StickerSource) -> Unit = { source -> context.appServices().stickerRepository.prepare(source, recheck = true) },
    selected: (Sticker) -> Unit,
) {
    private val active = MutableStateFlow(false)

    init {
        owner.lifecycleScope.launch {
            // Lazily build once; retain selected category and per-tab scroll position across keyboard switches.
            var content: StickerPicker.PickerContent? = null
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                active.collectLatest { visible ->
                    if (!visible) return@collectLatest
                    val onSelected: (Sticker) -> Unit = { if (active.value) selected(it) }
                    val picker = content ?: StickerPicker.PickerContent(
                        context = context,
                        prepare = prepare,
                        currentState = { source -> stateFor(source).value },
                        inline = true,
                        selected = onSelected,
                    ).also { content = it }
                    picker.onBecameVisible()
                    container.addView(picker, FrameLayout.LayoutParams(-1, -1))
                    try {
                        coroutineScope {
                            StickerSource.values().forEach { source ->
                                launch {
                                    stateFor(source).collect { state -> picker.render(source, state) }
                                }
                            }
                        }
                    } finally {
                        // GONE alone does not detach children: explicitly release Glide requests.
                        container.removeView(picker)
                        StickerLog.i("panel_hidden inline=true")
                    }
                }
            }
        }
    }

    fun setActive(value: Boolean) {
        active.value = value
    }
}

/** Observes GONE directly; a GONE child is not guaranteed another layout callback. */
class InlineStickerContainer @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    internal var onPanelVisibilityChanged: ((Boolean) -> Unit)? = null

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        onPanelVisibilityChanged?.invoke(isShown)
    }
}
