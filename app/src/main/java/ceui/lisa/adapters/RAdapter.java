package ceui.lisa.adapters;

import android.content.Context;

import android.graphics.drawable.Drawable;
import android.view.View;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;
import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestManager;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.engine.GlideException;
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions;
import com.bumptech.glide.request.RequestListener;
import com.bumptech.glide.request.target.Target;

import java.util.List;

import ceui.lisa.R;
import ceui.lisa.databinding.RecyRankIllustHorizontalBinding;
import ceui.lisa.utils.DensityUtil;
import ceui.pixiv.api.model.Illust;
import ceui.lisa.utils.GlideUtil;
import ceui.pixiv.ui.common.FeedThumbnailFailureNotifier;
import ceui.pixiv.utils.FeedThumbnailGlideKt;

public class RAdapter extends BaseAdapter<Illust, RecyRankIllustHorizontalBinding> {

    private final RequestManager glide;
    private final int cardSizePx;
    private final int avatarSizePx;

    private final RecyclerView.OnScrollListener thumbnailScrollListener = new RecyclerView.OnScrollListener() {
        @Override
        public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                FeedThumbnailFailureNotifier.INSTANCE.checkAndNotify(recyclerView);
            }
        }
    };

    public RAdapter(List<Illust> targetList, Context context) {
        super(targetList, context);
        this.glide = Glide.with(context);
        this.cardSizePx = DensityUtil.dp2px(180f);
        this.avatarSizePx = DensityUtil.dp2px(20f);
    }

    @Override
    public void initLayout() {
        mLayoutID = R.layout.recy_rank_illust_horizontal;
    }

    @NonNull
    @Override
    protected RecyRankIllustHorizontalBinding bindView(@NonNull View root) {
        return RecyRankIllustHorizontalBinding.bind(root);
    }

    @Override
    public void bindData(Illust target, ViewHolder<RecyRankIllustHorizontalBinding> bindView, int position) {
        Illust bean = allItems.get(position);
        bindView.itemView.setTag(R.id.tag_feed_thumbnail_load_failed, false);
        bindView.baseBind.title.setText(bean.getTitle());
        // user / image_urls / profile_image_urls 都可能为 null(精简·网页来源 bean,见 #569;发现页
        // 站长推荐/当前最热的 shaft-api-v2 上报 bean 也可能缺字段)。链式 getter 直接点会 NPE 崩,
        // 改走判空:author 前判 user;图片走 GlideUtil.getLargeImage / getHead —— 内部对 image_urls /
        // profile_image_urls 为 null 时返 null 交 Glide 兜底,不崩。对完整 bean 行为不变。
        bindView.baseBind.author.setText(bean.getUser() != null ? bean.getUser().getName() : "");
        // 排行榜 hero 卡用 large(600x1200_90)比 medium(540_70)在 180dp 卡里更清晰；
        // 按 180dp 显式 override 并启用 API 29+ HARDWARE 位图，省去 CPU CenterCrop 与首帧纹理上传。
        FeedThumbnailGlideKt.applyHardwareCenterCropThumbnail(
                        glide.load(GlideUtil.getLargeImage(bean))
                                .override(cardSizePx, cardSizePx),
                        true)
                .transition(DrawableTransitionOptions.withCrossFade())
                .addListener(new RequestListener<Drawable>() {
                    @Override
                    public boolean onLoadFailed(@Nullable GlideException e, Object model, Target<Drawable> target, boolean isFirstResource) {
                        FeedThumbnailFailureNotifier.INSTANCE.onThumbnailFailed(bindView.itemView);
                        return false;
                    }

                    @Override
                    public boolean onResourceReady(Drawable resource, Object model, Target<Drawable> target, DataSource dataSource, boolean isFirstResource) {
                        bindView.itemView.setTag(R.id.tag_feed_thumbnail_load_failed, false);
                        return false;
                    }
                })
                .into(bindView.baseBind.illustImage);
        FeedThumbnailGlideKt.applyHardwareCenterCropThumbnail(
                        glide.load(GlideUtil.getHead(bean.getUser()))
                                .override(avatarSizePx, avatarSizePx),
                        true)
                .placeholder(R.color.light_bg).error(R.drawable.no_profile).into(bindView.baseBind.userHead);
        if (mOnItemClickListener != null) {
            bindView.itemView.setOnClickListener(v -> mOnItemClickListener.onItemClick(v, position, 0));
        }
        // 长按(对齐 IAdapter):不设监听的调用方(发现页货架)行为不变,itemView 连 longClickable
        // 都不会被打开。返回 true 吃掉这一下,否则横向条会把它当成点击继续往下传。
        if (mOnItemLongClickListener != null) {
            bindView.itemView.setOnLongClickListener(v -> {
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(v);
                mOnItemLongClickListener.onItemLongClick(v, position, 0);
                return true;
            });
        }
    }

    @Override
    public void onViewAttachedToWindow(@NonNull RecyclerView.ViewHolder holder) {
        super.onViewAttachedToWindow(holder);
        if (Boolean.TRUE.equals(holder.itemView.getTag(R.id.tag_feed_thumbnail_load_failed))) {
            FeedThumbnailFailureNotifier.INSTANCE.checkAfterLayout(holder.itemView);
        }
    }

    @Override
    public void onAttachedToRecyclerView(@NonNull RecyclerView recyclerView) {
        super.onAttachedToRecyclerView(recyclerView);
        recyclerView.addOnScrollListener(thumbnailScrollListener);
    }

    @Override
    public void onDetachedFromRecyclerView(@NonNull RecyclerView recyclerView) {
        recyclerView.removeOnScrollListener(thumbnailScrollListener);
        super.onDetachedFromRecyclerView(recyclerView);
    }
}
