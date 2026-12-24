package ceui.pixiv.ui.artist

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.InputFilter
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.getSystemService
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.asFlow
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.observeR18FilterChanges
import ceui.pixiv.ui.prime.corpusMaxRestrict
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Full-screen V3 instant artist search overlay backed by `GET /v1/artists/search`.
 * Supports searching by numeric UID, artist nickname, or `@account`, plus quick
 * `仅看可约稿` and `排除 AI` filters without consuming Pixiv borrowed-search quota.
 */
@AndroidEntryPoint
class ArtistHubSearchDialog : DialogFragment(), ArtistHubTagSelectListener {

    private var input: EditText? = null
    private var clearBtn: View? = null
    private var toggleRow: LinearLayout? = null
    private var emptyPrompt: TextView? = null
    private var resultsHost: FrameLayout? = null

    private var currentQuery: String = ""
    private var acceptRequestOnly: Boolean = false
    private var excludeAi: Boolean = false
    private var mountedKey: String? = null
    private var bottomInsetPx: Int = 0
    private var restoringInput: Boolean = false
    private var debounceJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NORMAL, android.R.style.Theme_DeviceDefault_NoActionBar)
        savedInstanceState?.let {
            currentQuery = it.getString(STATE_QUERY).orEmpty()
            acceptRequestOnly = it.getBoolean(STATE_REQUEST_ONLY, false)
            excludeAi = it.getBoolean(STATE_EXCLUDE_AI, false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_QUERY, currentQuery)
        outState.putBoolean(STATE_REQUEST_ONLY, acceptRequestOnly)
        outState.putBoolean(STATE_EXCLUDE_AI, excludeAi)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        super.onCreateDialog(savedInstanceState).apply {
            window?.statusBarColor = Color.TRANSPARENT
            window?.navigationBarColor = Color.TRANSPARENT
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ctx.color(R.color.v3_bg))
        }

        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(14), ctx.dp(8))
        }

        val backBtn = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_toolbar_back_24)
            imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_1))
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
            background = ctx.ripple(null, shape(ctx.dpF(999f), Color.WHITE))
            isClickable = true
            isFocusable = true
            contentDescription = ctx.getString(R.string.artlist_detail_back)
            pressScale(0.92f)
            setOnClickListener {
                WitHaptics.tick(it)
                dismissAllowingStateLoss()
            }
        }
        topBar.addView(backBtn, LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44)))

        val searchBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(42)
            setPadding(ctx.dp(14), ctx.dp(4), ctx.dp(6), ctx.dp(4))
            background = shape(ctx.dpF(999f), palette.cardFill, palette.cardHairline, ctx.hairlinePx())
        }
        val edit = EditText(ctx).apply {
            hint = ctx.getString(R.string.artist_hub_search_hint)
            setTextColor(ctx.color(R.color.v3_text_1))
            setHintTextColor(ctx.color(R.color.v3_text_2))
            textSize = 14f
            typeface = ctx.v3Font(500)
            background = null
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(MAX_QUERY_LEN))
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    debounceJob?.cancel()
                    submitSearch(text?.toString().orEmpty())
                    hideKeyboard()
                    true
                } else {
                    false
                }
            }
            doAfterTextChanged { editable ->
                val raw = editable?.toString().orEmpty()
                clearBtn?.isVisible = raw.isNotEmpty()
                if (restoringInput || view == null) return@doAfterTextChanged
                debounceJob?.cancel()
                debounceJob = viewLifecycleOwner.lifecycleScope.launch {
                    delay(DEBOUNCE_MS)
                    submitSearch(raw)
                }
            }
        }.also { input = it }
        searchBox.addView(edit, LinearLayout.LayoutParams(0, -2, 1f))

        val clear = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_close_black_24dp)
            imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
            setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(8))
            background = ctx.ripple(null, shape(ctx.dpF(999f), Color.WHITE))
            isClickable = true
            isFocusable = true
            isVisible = false
            setOnClickListener {
                debounceJob?.cancel()
                edit.setText("")
                submitSearch("")
            }
        }.also { clearBtn = it }
        searchBox.addView(clear, LinearLayout.LayoutParams(ctx.dp(34), ctx.dp(34)))

        topBar.addView(
            searchBox,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(4) },
        )
        root.addView(topBar, LinearLayout.LayoutParams(-1, -2))

        toggleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(16), ctx.dp(2), ctx.dp(16), ctx.dp(10))
        }
        root.addView(toggleRow, LinearLayout.LayoutParams(-1, -2))
        renderToggles()

        root.addView(
            View(ctx).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, ctx.hairlinePx()),
        )

        val body = FrameLayout(ctx)
        resultsHost = FrameLayout(ctx).apply { id = R.id.artist_hub_search_feed_host }
        emptyPrompt = ctx.label(
            ctx.getString(R.string.artist_hub_search_empty_prompt),
            13.5f,
            500,
            ctx.color(R.color.v3_text_2),
        ).apply {
            gravity = Gravity.CENTER
            setPadding(ctx.dp(32), ctx.dp(48), ctx.dp(32), ctx.dp(32))
        }
        body.addView(resultsHost, FrameLayout.LayoutParams(-1, -1))
        body.addView(emptyPrompt, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            topBar.updatePadding(top = bars.top + ctx.dp(8))
            bottomInsetPx = bars.bottom + ctx.dp(16)
            currentFeed()?.applyBottomPadding(bottomInsetPx)
            insets
        }
        if (currentQuery.isNotEmpty()) {
            restoringInput = true
            edit.setText(currentQuery)
            edit.setSelection(currentQuery.length)
            restoringInput = false
            clear.isVisible = true
            emptyPrompt?.isVisible = false
        }
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val palette = V3Palette.from(requireContext())
        dialog?.window?.let { w ->
            WindowInsetsControllerCompat(w, w.decorView).isAppearanceLightStatusBars = !palette.isDark
            WindowInsetsControllerCompat(w, w.decorView).isAppearanceLightNavigationBars = !palette.isDark
        }
        viewLifecycleOwner.observeR18FilterChanges(requireContext()) {
            val activeQuery = input?.text?.toString().orEmpty().trim()
            if (activeQuery.isNotEmpty()) submitSearch(activeQuery)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                SessionManager.loggedInAccount.asFlow().collect {
                    val activeQuery = input?.text?.toString().orEmpty().trim()
                    if (activeQuery.isNotEmpty()) submitSearch(activeQuery)
                }
            }
        }
        if (currentQuery.isNotEmpty()) {
            submitSearch(currentQuery)
        } else {
            input?.postDelayed({
                if (!isAdded) return@postDelayed
                input?.requestFocus()
                context?.getSystemService<InputMethodManager>()
                    ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }, 120L)
        }
    }

    override fun onDestroyView() {
        debounceJob?.cancel()
        debounceJob = null
        input = null
        clearBtn = null
        toggleRow = null
        emptyPrompt = null
        resultsHost = null
        mountedKey = null
        super.onDestroyView()
    }

    override fun onArtistHubTagSelected(tag: String) {
        (parentFragment as? ArtistHubTagSelectListener)?.onArtistHubTagSelected(tag)
        dismissAllowingStateLoss()
    }

    private fun renderToggles() {
        val ctx = context ?: return
        val row = toggleRow ?: return
        val palette = V3Palette.from(ctx)
        row.removeAllViews()

        row.addView(
            buildArtistFilterPill(
                ctx = ctx,
                palette = palette,
                text = ctx.getString(R.string.artist_hub_filter_request_only),
                selected = acceptRequestOnly,
                accentFill = true,
            ) {
                acceptRequestOnly = !acceptRequestOnly
                renderToggles()
                debounceJob?.cancel()
                submitSearch(input?.text?.toString().orEmpty())
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(8) },
        )

        row.addView(
            buildArtistFilterPill(
                ctx = ctx,
                palette = palette,
                text = ctx.getString(R.string.artist_hub_filter_exclude_ai),
                selected = excludeAi,
            ) {
                excludeAi = !excludeAi
                renderToggles()
                debounceJob?.cancel()
                submitSearch(input?.text?.toString().orEmpty())
            },
        )
    }

    private fun submitSearch(raw: String) {
        val q = raw.trim()
        currentQuery = q
        val host = resultsHost ?: return
        if (q.isEmpty()) {
            emptyPrompt?.isVisible = true
            mountedKey = null
            currentFeed()?.let { existing ->
                if (isAdded && !childFragmentManager.isStateSaved) {
                    childFragmentManager.beginTransaction().remove(existing).commit()
                }
            }
            return
        }
        emptyPrompt?.isVisible = false
        val r18 = corpusMaxRestrict()
        val key = "q:${SessionManager.loggedInUid}:$r18:$q:$acceptRequestOnly:$excludeAi"
        val existing = currentFeed()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            if (bottomInsetPx > 0) existing.applyBottomPadding(bottomInsetPx)
            return
        }
        if (!isAdded || childFragmentManager.isStateSaved) return
        mountedKey = key
        childFragmentManager.beginTransaction()
            .replace(
                host.id,
                ArtistHubFeedFragment.newSearch(
                    query = q,
                    acceptRequest = acceptRequestOnly,
                    excludeAi = excludeAi,
                    r18 = r18,
                ),
                key,
            )
            .commit()
        host.post {
            if (bottomInsetPx > 0) currentFeed()?.applyBottomPadding(bottomInsetPx)
        }
    }

    private fun currentFeed(): ArtistHubFeedFragment? =
        resultsHost?.id?.let { childFragmentManager.findFragmentById(it) as? ArtistHubFeedFragment }

    private fun hideKeyboard() {
        val v = input ?: return
        context?.getSystemService<InputMethodManager>()?.hideSoftInputFromWindow(v.windowToken, 0)
    }

    companion object {
        private const val TAG = "ArtistHubSearchDialog"
        private const val DEBOUNCE_MS = 320L
        private const val MAX_QUERY_LEN = 64
        private const val STATE_QUERY = "ah_search_q"
        private const val STATE_REQUEST_ONLY = "ah_search_req"
        private const val STATE_EXCLUDE_AI = "ah_search_no_ai"

        fun show(fm: FragmentManager) {
            if (fm.isStateSaved) return
            if (fm.findFragmentByTag(TAG) != null) return
            ArtistHubSearchDialog().show(fm, TAG)
        }
    }
}
