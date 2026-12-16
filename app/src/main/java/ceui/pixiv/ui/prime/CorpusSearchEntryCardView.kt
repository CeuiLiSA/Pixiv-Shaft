package ceui.pixiv.ui.prime

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape

/**
 * Calm, single-surface 22dp V3 entry card placed on Search Home (`FragmentSearch`, non-Lite only).
 *
 * Consolidates first-party server search & Archive Hub into ONE cohesive card with clear hierarchy:
 * asymmetric 17/17/17/7 theme icon tile + title + 1-line subtitle + two capsules (primary Instant Search,
 * secondary Archive Hub), avoiding scattered buttons across the screen.
 */
class CorpusSearchEntryCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    init {
        orientation = VERTICAL
        val palette = V3Palette.from(context)
        val fill = ColorUtils.compositeColors(palette.alpha08, palette.cardFill)
        val cardRadius = context.dpF(22f)
        background = context.ripple(
            shape(cardRadius, fill, palette.cardHairline, context.hairlinePx()),
            shape(cardRadius, Color.WHITE),
        )
        setPadding(context.dp(16), context.dp(15), context.dp(16), context.dp(15))
        isClickable = true
        isFocusable = true
        pressScale(0.985f)
        setOnClickListener { v ->
            WitHaptics.tick(v)
            trackCorpusEntryFromContext(
                context,
                Analytics.CorpusEntry.SEARCH_HOME_CARD,
                Analytics.CorpusScope.WORKS,
            )
            CorpusNavigation.openSearch(context)
        }

        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val r = context.dpF(17f)
        val cut = context.dpF(7f)
        val iconTile = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(r, r, r, r, r, r, cut, cut)
                setColor(palette.alpha20)
            }
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_setcat_sparkle)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(context.dp(22), context.dp(22), Gravity.CENTER),
            )
        }
        topRow.addView(iconTile, LayoutParams(context.dp(44), context.dp(44)))

        val textCol = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(
                context.label(
                    context.getString(R.string.corpus_search_entry_title),
                    15.5f,
                    700,
                    context.color(R.color.v3_text_1),
                ),
                LayoutParams(-1, -2),
            )
            addView(
                context.label(
                    context.getString(R.string.corpus_search_entry_subtitle),
                    12.5f,
                    400,
                    context.color(R.color.v3_text_2),
                ).apply { lineHeightRatio(1.38f) },
                LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
            )
        }
        topRow.addView(textCol, LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12) })
        addView(topRow, LayoutParams(-1, -2))

        val actionsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val searchPill = context.label(
            context.getString(R.string.corpus_search_entry_action_search),
            13f,
            700,
            palette.onPrimary,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(40)
            setPadding(context.dp(16), context.dp(8), context.dp(16), context.dp(8))
            background = context.ripple(
                palette.pillPrimary(context.dpF(999f)),
                shape(context.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                trackCorpusEntryFromContext(
                    context,
                    Analytics.CorpusEntry.SEARCH_HOME_SEARCH_CTA,
                    Analytics.CorpusScope.WORKS,
                )
                CorpusNavigation.openSearch(context)
            }
        }
        val hubPill = context.label(
            context.getString(R.string.corpus_search_entry_action_hub),
            13f,
            600,
            palette.textAccent,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(40)
            setPadding(context.dp(16), context.dp(8), context.dp(16), context.dp(8))
            background = context.ripple(
                palette.pillSecondary(context.dpF(999f), context.hairlinePx()),
                shape(context.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                trackCorpusEntryFromContext(
                    context,
                    Analytics.CorpusEntry.SEARCH_HOME_HUB_CTA,
                    Analytics.CorpusScope.EXPLORE,
                )
                CorpusNavigation.openHub(context)
            }
        }
        actionsRow.addView(searchPill, LayoutParams(-2, -2))
        actionsRow.addView(hubPill, LayoutParams(-2, -2).apply { marginStart = context.dp(10) })
        addView(actionsRow, LayoutParams(-1, -2).apply { topMargin = context.dp(12) })
    }
}
