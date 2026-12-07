package ceui.pixiv.ui.detail

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.utils.GlideUrlChild
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.plaza.PlazaTopics
import ceui.pixiv.plaza.ui.PlazaComposeFragment
import ceui.pixiv.plaza.ui.PlazaPostDetailFragment
import ceui.pixiv.ui.artlist.Artlist
import ceui.pixiv.ui.artlist.ArtlistNavigation
import ceui.pixiv.ui.artlist.artlistCoverUrl
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.cardSurface
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide

internal class ArtworkArtlistsSectionBinding(
    private val view: ArtworkArtlistsSectionView,
) : ViewBinding {
    override fun getRoot(): ArtworkArtlistsSectionView = view

    companion object {
        fun inflate(
            @Suppress("UNUSED_PARAMETER") inflater: LayoutInflater,
            parent: ViewGroup,
            @Suppress("UNUSED_PARAMETER") attachToParent: Boolean,
        ): ArtworkArtlistsSectionBinding =
            ArtworkArtlistsSectionBinding(ArtworkArtlistsSectionView(parent.context))
    }
}

internal class ArtworkPlazaSectionBinding(
    private val view: ArtworkPlazaSectionView,
) : ViewBinding {
    override fun getRoot(): ArtworkPlazaSectionView = view

    companion object {
        fun inflate(
            @Suppress("UNUSED_PARAMETER") inflater: LayoutInflater,
            parent: ViewGroup,
            @Suppress("UNUSED_PARAMETER") attachToParent: Boolean,
        ): ArtworkPlazaSectionBinding =
            ArtworkPlazaSectionBinding(ArtworkPlazaSectionView(parent.context))
    }
}

internal class ArtworkArtlistsSectionView(context: Context) : LinearLayout(context) {
    private val palette = V3Palette.from(context)
    private var renderedLists: List<Artlist>? = null

    private val headerLabel = TextView(context).apply {
        text = context.getString(R.string.artwork_community_artlists_title)
        textSize = 12f
        letterSpacing = 0.12f
        isAllCaps = true
        setTextColor(context.color(R.color.v3_text_3))
        typeface = context.v3Font(700)
    }

    private val addAction = TextView(context).apply {
        text = context.getString(R.string.artwork_community_artlists_add)
        textSize = 12f
        setTextColor(palette.textAccent)
        typeface = context.v3Font(600)
        setPadding(context.dp(6), context.dp(4), 0, context.dp(4))
        isClickable = true
        isFocusable = true
    }

    private val loadingStrip = View(context).apply {
        background = shape(context.dpF(18f), context.color(R.color.v3_surface_2))
        isVisible = false
    }

    private val carousel = RecyclerView(context).apply {
        clipToPadding = false
        isNestedScrollingEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        setPadding(context.dp(12), 0, context.dp(12), 0)
        layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
        addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State,
            ) {
                if (parent.getChildAdapterPosition(view) < state.itemCount - 1) {
                    outRect.right = context.dp(10)
                }
            }
        })
    }

    private val emptyCta = context.label(
        context.getString(R.string.artwork_community_artlists_add),
        13f,
        600,
        palette.textAccent,
    ).apply {
        gravity = Gravity.CENTER
        minimumHeight = context.dp(44)
        setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        background = context.ripple(
            shape(context.dpF(16f), palette.alpha08, palette.alpha15, context.hairlinePx()),
            shape(context.dpF(16f), Color.WHITE),
        )
        isClickable = true
        isFocusable = true
        pressScale()
    }

    init {
        orientation = VERTICAL
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        setPadding(0, 0, 0, context.dp(18))

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(12), 0, context.dp(12), context.dp(10))
            addView(headerLabel, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(addAction, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        addView(header)
        addView(
            loadingStrip,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(92)).apply {
                setMargins(context.dp(12), 0, context.dp(12), 0)
            },
        )
        addView(carousel, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(
            emptyCta,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                setMargins(context.dp(12), 0, context.dp(12), 0)
            },
        )
    }

    fun bind(item: ArtworkArtlistsItem) {
        val openAdd = {
            val illust = ObjectPool.current<Illust>(item.illustId) ?: Illust(id = item.illustId)
            ArtlistNavigation.add(context, illust)
        }
        addAction.setOnClickListener { openAdd() }
        emptyCta.setOnClickListener { openAdd() }

        val loading = !item.fetched && item.lists == null
        loadingStrip.isVisible = loading
        if (loading) {
            carousel.isVisible = false
            emptyCta.isVisible = false
            headerLabel.text = context.getString(R.string.artwork_community_artlists_title)
            return
        }

        val lists = item.lists.orEmpty()
        headerLabel.text = if (item.totalCount > 0) {
            context.getString(R.string.artwork_community_artlists_count, item.totalCount)
        } else {
            context.getString(R.string.artwork_community_artlists_title)
        }
        carousel.isVisible = lists.isNotEmpty()
        emptyCta.isVisible = lists.isEmpty()

        if (renderedLists !== lists) {
            renderedLists = lists
            carousel.adapter = MiniArtlistAdapter(lists)
        }
    }

    fun recycle() {
        renderedLists = null
        carousel.adapter = null
    }

    private class MiniArtlistAdapter(
        private val items: List<Artlist>,
    ) : RecyclerView.Adapter<MiniArtlistAdapter.Holder>() {

        class Holder(val card: MiniArtlistCard) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(MiniArtlistCard(parent.context))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.card.bind(items[position])
        }

        override fun onViewRecycled(holder: Holder) {
            holder.card.recycle()
        }
    }

    private class MiniArtlistCard(context: Context) : LinearLayout(context) {
        private val cover = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = shape(context.dpF(12f), context.color(R.color.v3_surface_2))
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val name = context.label("", 14f, 600, context.color(R.color.v3_text_1)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val meta = context.label("", 12f, 500, context.color(R.color.v3_text_3)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        init {
            orientation = VERTICAL
            layoutParams = RecyclerView.LayoutParams(context.dp(196), ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
            background = context.cardSurface()
            isClickable = true
            isFocusable = true
            pressScale()

            addView(cover, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(96)))
            addView(name, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8)
            })
            addView(meta, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(3)
            })
        }

        fun bind(item: Artlist) {
            name.text = item.name
            val author = item.ownerName.ifBlank { context.getString(R.string.artlist_creator_uid, item.uid) }
            meta.text = "$author · ${context.getString(R.string.artlist_counts, item.workCount, item.saveCount)}"
            val url = artlistCoverUrl(item.cover)
            Glide.with(this).load(url?.let(GlideUtil::getUrl)).centerCrop()
                .placeholder(ColorDrawable(context.color(R.color.v3_surface_2)))
                .into(cover)
            setOnClickListener { ArtlistNavigation.open(context, item.id) }
        }

        fun recycle() {
            Glide.with(this).clear(cover)
        }
    }
}

internal class ArtworkPlazaSectionView(context: Context) : LinearLayout(context) {
    private val palette = V3Palette.from(context)
    private var renderedPosts: List<PlazaPost>? = null
    private val avatarViews = mutableListOf<ImageView>()

    private val headerLabel = TextView(context).apply {
        text = context.getString(R.string.artwork_community_plaza_title)
        textSize = 12f
        letterSpacing = 0.12f
        isAllCaps = true
        setTextColor(context.color(R.color.v3_text_3))
        typeface = context.v3Font(700)
    }

    private val composeAction = TextView(context).apply {
        text = context.getString(R.string.artwork_community_plaza_discuss)
        textSize = 12f
        setTextColor(palette.textAccent)
        typeface = context.v3Font(600)
        setPadding(context.dp(6), context.dp(4), 0, context.dp(4))
        isClickable = true
        isFocusable = true
    }

    private val loadingBox = View(context).apply {
        background = shape(context.dpF(18f), context.color(R.color.v3_surface_2))
        isVisible = false
    }

    private val postsContainer = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(12), 0, context.dp(12), 0)
    }

    private val seeMore = context.label(
        context.getString(R.string.artwork_community_plaza_more),
        12f,
        600,
        palette.textAccent,
    ).apply {
        gravity = Gravity.CENTER
        minimumHeight = context.dp(40)
        setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
        background = context.ripple(
            shape(context.dpF(14f), palette.alpha08, palette.alpha15, context.hairlinePx()),
            shape(context.dpF(14f), Color.WHITE),
        )
        isClickable = true
        isFocusable = true
        pressScale()
    }

    private val emptyCta = context.label(
        context.getString(R.string.artwork_community_plaza_empty_cta),
        13f,
        600,
        palette.textAccent,
    ).apply {
        gravity = Gravity.CENTER
        minimumHeight = context.dp(44)
        setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        background = context.ripple(
            shape(context.dpF(16f), palette.alpha08, palette.alpha15, context.hairlinePx()),
            shape(context.dpF(16f), Color.WHITE),
        )
        isClickable = true
        isFocusable = true
        pressScale()
    }

    init {
        orientation = VERTICAL
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        setPadding(0, 0, 0, context.dp(18))

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(12), 0, context.dp(12), context.dp(10))
            addView(headerLabel, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(composeAction, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        addView(header)
        addView(
            loadingBox,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(84)).apply {
                setMargins(context.dp(12), 0, context.dp(12), 0)
            },
        )
        addView(postsContainer)
        addView(
            seeMore,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(context.dp(12), context.dp(4), context.dp(12), 0)
            },
        )
        addView(
            emptyCta,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(context.dp(12), 0, context.dp(12), 0)
            },
        )
    }

    fun bind(item: ArtworkPlazaItem) {
        val openCompose = {
            context.startActivity(
                Intent(context, TemplateActivity::class.java).apply {
                    putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PLAZA_COMPOSE.key)
                    putExtra(PlazaComposeFragment.ARG_PREFILL_ILLUST_ID, item.illustId)
                    putExtra(PlazaComposeFragment.ARG_OBJECT_TYPE, item.objectType)
                }
            )
        }
        composeAction.setOnClickListener { openCompose() }
        emptyCta.setOnClickListener { openCompose() }
        seeMore.setOnClickListener {
            context.startActivity(
                Intent(context, TemplateActivity::class.java).apply {
                    putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PLAZA.key)
                    putExtra(ARG_PLAZA_OBJECT_ID, item.illustId)
                    putExtra(ARG_PLAZA_OBJECT_TYPE, item.objectType)
                }
            )
        }

        val loading = !item.fetched && item.posts == null
        loadingBox.isVisible = loading
        if (loading) {
            postsContainer.isVisible = false
            seeMore.isVisible = false
            emptyCta.isVisible = false
            return
        }

        val posts = item.posts.orEmpty()
        postsContainer.isVisible = posts.isNotEmpty()
        seeMore.isVisible = posts.isNotEmpty()
        emptyCta.isVisible = posts.isEmpty()

        if (renderedPosts !== posts) {
            clearRenderedPosts()
            renderedPosts = posts
            posts.forEach { post ->
                postsContainer.addView(
                    buildMiniPostCard(post),
                    LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = context.dp(8)
                    },
                )
            }
        }
    }

    fun recycle() {
        renderedPosts = null
        clearRenderedPosts()
    }

    private fun clearRenderedPosts() {
        avatarViews.forEach { Glide.with(this).clear(it) }
        avatarViews.clear()
        postsContainer.removeAllViews()
    }

    private fun buildMiniPostCard(post: PlazaPost): View {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.cardSurface()
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener {
                context.startActivity(
                    Intent(context, TemplateActivity::class.java).apply {
                        putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PLAZA_POST_DETAIL.key)
                        putExtra(PlazaPostDetailFragment.EXTRA_POST_ID, post.id)
                    }
                )
            }
        }

        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatar = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = shape(context.dpF(14f), context.color(R.color.v3_surface_2))
        }
        Glide.with(this)
            .load(post.avatarUrl?.let(::GlideUrlChild))
            .placeholder(R.drawable.chat_avatar_placeholder)
            .circleCrop()
            .into(avatar)
        avatarViews += avatar
        topRow.addView(
            avatar,
            LayoutParams(context.dp(24), context.dp(24)).apply { marginEnd = context.dp(8) },
        )

        val author = context.label(post.displayName, 13f, 600, context.color(R.color.v3_text_1)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        topRow.addView(author, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        val topicText = PlazaTopics.pillText(context, post.normalizedTopic)
        if (topicText.isNotEmpty()) {
            val pill = context.label(topicText, 11f, 600, palette.textAccent).apply {
                setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(2))
                background = shape(context.dpF(99f), palette.alpha08)
                maxLines = 1
            }
            topRow.addView(
                pill,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = context.dp(6)
                },
            )
        }

        val stats = context.label(
            "♥ ${post.likeCount} · 💬 ${post.replyCount}",
            11f,
            500,
            context.color(R.color.v3_text_3),
        ).apply {
            typeface = context.v3Font(500)
        }
        topRow.addView(
            stats,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(8)
            },
        )
        card.addView(topRow)

        if (post.title.isNotBlank()) {
            val titleView = context.label(post.title, 14f, 600, context.color(R.color.v3_text_1)).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addView(
                titleView,
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(6)
                },
            )
        }

        if (post.text.isNotBlank()) {
            val snippet = context.label(post.text, 13f, 400, context.color(R.color.v3_text_2)).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                lineHeightRatio(1.45f)
            }
            card.addView(
                snippet,
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(if (post.title.isNotBlank()) 3 else 6)
                },
            )
        }

        return card
    }

    internal companion object {
        const val ARG_PLAZA_OBJECT_ID = "plaza_object_id"
        const val ARG_PLAZA_OBJECT_TYPE = "plaza_object_type"
    }
}
