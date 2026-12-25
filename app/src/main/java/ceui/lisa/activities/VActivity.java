package ceui.lisa.activities;

import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Parcelable;
import android.text.TextUtils;

import android.view.View;
import android.view.ViewGroup;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import android.view.ViewTreeObserver;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.Fragment;
import androidx.viewpager.widget.ViewPager;
import ceui.pixiv.events.AppEventBus;
import ceui.pixiv.witstudio.dialog.WitDialog;
import ceui.pixiv.witstudio.haptic.WitHaptics;
import ceui.pixiv.witstudio.theme.V3ViewsKt;

import ceui.lisa.adapters.LazyFragmentStatePagerAdapter;
import ceui.pixiv.utils.FrameQueue;

import ceui.lisa.R;
import ceui.lisa.core.Container;
import ceui.lisa.core.Mapper;
import ceui.lisa.core.PageData;
import ceui.lisa.databinding.ActivityViewPagerBinding;
import ceui.lisa.fragments.FragmentIllust;
import ceui.lisa.fragments.FragmentImageDetail;
import ceui.lisa.transformer.DetailTransitionPickerDialog;
import ceui.lisa.transformer.IllustDetailPageTransformer;
import ceui.lisa.transformer.IllustDetailTransitionStyle;
import ceui.lisa.utils.Local;
import ceui.pixiv.ui.common.TabletLayout;
import ceui.pixiv.ui.common.IllustDetailFeedPagination;
import ceui.pixiv.ui.detail.ArtworkV3Fragment;
import ceui.lisa.helper.DeduplicateArrayList;
import ceui.lisa.http.LegacyApiCalls;
import ceui.lisa.model.ListIllust;
import ceui.pixiv.api.model.Illust;
import java.util.Collections;
import timber.log.Timber;
import ceui.lisa.utils.Common;
import ceui.lisa.utils.Params;
import ceui.lisa.utils.PixivOperate;
import ceui.pixiv.analytics.Analytics;
import ceui.pixiv.cache.ObjectPool;
import dagger.hilt.android.AndroidEntryPoint;
import javax.inject.Inject;

@AndroidEntryPoint
public class VActivity extends BaseActivity<ActivityViewPagerBinding> {

    @Inject Analytics analytics;

    private String pageUUID = "";
    private String originPageUUID = "";
    private int index = 0;
    private Illust widgetIllust = null;
    private PageData pageData = null;
    /** 分帧队列（见 {@link FrameQueue}）：相邻页的逐帧放行排在这里。 */
    private FrameQueue mFrameQueue;
    private LazyFragmentStatePagerAdapter mLazyAdapter;
    private IllustDetailPageTransformer mDetailPageTransformer;
    private WitDialog mTransitionPickerDialog;
    private ViewTreeObserver.OnPreDrawListener mPreDrawListener;
    /** 本页是否已经展示过一幅作品：GA4 illust_view 据此区分「从列表点进来」和「在详情里滑到」。 */
    private boolean viewedFirstIllust = false;

    @Override
    protected void initBundle(Bundle bundle) {
        // 读不出来时字段保持空值，initView 找不到页数据会直接 finish()；若异常抛给 BaseActivity，
        // 它会跳过 setContentView 留下白屏。会读不出来的两种情况：
        // ① Android 13 以下 Bundle 整包反序列化，升级前的旧 widget 还带着老的 Serializable extra；
        // ② widget 的 Illust JSON 损坏。
        try {
            pageUUID = bundle.getString(Params.PAGE_UUID);
            originPageUUID = bundle.getString(Params.ORIGIN_PAGE_UUID);
            if (TextUtils.isEmpty(originPageUUID)) {
                originPageUUID = pageUUID;
            }
            index = bundle.getInt(Params.POSITION);
            // widget 点击携带的单张作品：进程被杀后 Container 已空时的兜底数据源
            String widgetIllustJson = bundle.getString(Params.WIDGET_ILLUST_JSON);
            if (!TextUtils.isEmpty(widgetIllustJson)) {
                widgetIllust = Shaft.sGson.fromJson(widgetIllustJson, Illust.class);
            }
        } catch (RuntimeException e) {
            Timber.w(e, "VActivity extras unreadable");
        }
    }

    @Override
    protected int initLayout() {
        return R.layout.activity_view_pager;
    }

    @NonNull
    @Override
    protected ActivityViewPagerBinding bindView(@NonNull View root) {
        return ActivityViewPagerBinding.bind(root);
    }

    @Override
    protected void initView() {
        PageData found = Container.get().getPage(pageUUID);
        // 进程被杀后 Container（内存级 HashMap）已空 → widget 点击会丢数据，之前直接 finish() 闪退回桌面
        //（视频复现：杀掉 app 后点 widget 没反应，刷新一次重新拉活进程才能点开）。
        // widget 的 intent 自带 Illust（Serializable），用它重建单图 PageData，
        // 这样 app 未运行时点击 widget 也能正常打开详情。
        if (found == null && widgetIllust != null) {
            found = new PageData(pageUUID, null, Collections.singletonList(widgetIllust));
            Container.get().addPageToMap(found);
        }
        pageData = found;
        if (pageData != null) {
            // ArtworkV3 的 feed 有意自动准备前后缓存页（池中已有完整详情时是纯内存组装）；
            // 但只有当前页需要进入 RESUMED。这样相邻页可秒滑，同时下载状态 DB 探测、300ms
            // 进度轮询和 ugoira 播放仍只在当前页运行。
            mFrameQueue = FrameQueue.of(getSupportFragmentManager());
            mLazyAdapter = new LazyFragmentStatePagerAdapter(getSupportFragmentManager()) {
                @NonNull
                @Override
                public Fragment getItem(int position) {
                    Illust illustsBean = pageData.getList().get(position);
                    if (illustsBean.getId() == 0 || !Boolean.TRUE.equals(illustsBean.getVisible())) {
                        return FragmentImageDetail.newInstance(illustsBean.getImage_urls() != null
                                ? illustsBean.getImage_urls().findMaxSizeUrl() : null);
                    } else {
                        // ugoira(动图)不再甩去独立老页 FragmentSingleUgora,和普通插画一样走
                        // V3 / FragmentIllust,由页面内联的 UgoiraPlayerAdapter 自动播放。
                        // 旧的 FragmentSingleIllust 兜底页已删,非 V3 一律走 FragmentIllust。
                        Illust exist = ObjectPool.INSTANCE.getIllust(illustsBean.getId()).getValue();
                        if (exist == null) {
                            // 这条 bean 来自列表：收藏 / 关注态不一定是当前用户的（自建源上报快照、
                            // 借号搜索、浏览历史快照都是别人的视角）。清成「未知」并标记不可信，
                            // 详情页再按本地收藏 / 关注镜像「只升不降」地补。
                            // 直接 updateIllust 会把脏值钉进池，而详情页 isFullDetail() 短路回源，
                            // 进程内没有任何机会改回来。
                            ObjectPool.INSTANCE.seedUntrusted(illustsBean);
                        }
                        // 平板排版下一律用新的平板详情排版，不再出现旧详情页（#1087）；
                        // 手机与关掉「平板适配排版」的平板仍按「使用新版详情页」设置选择
                        if (Shaft.sSettings.isUseArtworkV3()
                                || TabletLayout.isEnabled(getResources().getConfiguration())) {
                            return ArtworkV3Fragment.newInstance(illustsBean.getId());
                        } else {
                            return FragmentIllust.newInstance(illustsBean.getId());
                        }
                    }
                }

                @Override
                public int getCount() {
                    return pageData.getList().size();
                }

                @Nullable
                @org.jetbrains.annotations.Nullable
                @Override
                public Parcelable saveState() {
                    Bundle bundle = (Bundle) super.saveState();
                    if (bundle != null) {
                        bundle.putParcelableArray("states", null);
                    }
                    return bundle;
                }
            };
            baseBind.viewPager.setAdapter(mLazyAdapter);
            // 前后页保留 View 和 feed 数据以保证横滑手感，但 lifecycle 限制在 STARTED。
            baseBind.viewPager.setOffscreenPageLimit(1);
            mDetailPageTransformer = IllustDetailPageTransformer.attachTo(baseBind.viewPager);
            setupTransitionSwitchButton();

            IllustDetailFeedPagination feedPagination = pageData.getFeedPagination();
            if (feedPagination != null) {
                feedPagination.bind(this, pageData.getList(), () -> {
                    mLazyAdapter.notifyDataSetChanged();
                    updateTransitionSwitchUi();
                });
            }

            ViewPager.OnPageChangeListener listener = new ViewPager.OnPageChangeListener() {
                @Override
                public void onPageScrolled(int position, float positionOffset, int positionOffsetPixels) {

                }

                @Override
                public void onPageSelected(int position) {
                    Common.showLog("Container onPageSelected " + position);
                    if (Common.isEmpty(pageData.getList())) {
                        return;
                    }

                    if (position >= pageData.getList().size()) {
                        return;
                    }

                    Illust viewed = pageData.getList().get(position);
                    if (Shaft.sSettings.isSaveViewHistory()) {
                        PixivOperate.insertIllustViewHistory(viewed);
                    }
                    if (viewed.getId() > 0) {
                        if (analytics != null) {
                            analytics.illustView(viewed.getType(), viewedFirstIllust);
                        }
                        viewedFirstIllust = true;
                    }

                    if (position == (pageData.getList().size() - 1) || position == (pageData.getList().size() - 2)) {
                        if (feedPagination != null) {
                            feedPagination.loadMore(false);
                            return;
                        }
                        String nextUrl = pageData.getNextUrl();
                        if (!TextUtils.isEmpty(nextUrl)) {
                            if (pageData.tryStartNextPageLoad()) {
                                Common.showLog("Container 去请求下一页 " + nextUrl);
                                // onFinally 对应旧 doFinally：成功/失败都把 in-flight 标记放掉；
                                // 页面销毁取消时不回调，此时 pageData 也随 Activity 一起走了。
                                LegacyApiCalls.getNextIllust(VActivity.this, nextUrl, raw -> {
                                    Mapper<ListIllust> mapper = new Mapper<>();
                                    if (ceui.pixiv.ui.artlist.ArtlistRepository.INSTANCE.pageListId(nextUrl) != null) {
                                        mapper.setSearchExcludeAi(false);
                                    }
                                    ListIllust listIllust = mapper.apply(raw);
                                    Common.showLog("Container 下一页请求成功 ");
                                    AppEventBus bus = AppEventBus.fromOrNull(Shaft.getContext());
                                    if (bus != null) {
                                        bus.publishFeedAppendPage(originPageUUID, listIllust);
                                    }

                                    // pageData.getList().addAll(listIllust.getList());
                                    DeduplicateArrayList.addAllWithNoRepeat(pageData.getList(), listIllust.getList());
                                    pageData.setNextUrl(listIllust.getNextUrl());
                                    if (baseBind.viewPager.getAdapter() != null) {
                                        baseBind.viewPager.getAdapter().notifyDataSetChanged();
                                    }
                                    updateTransitionSwitchUi();
                                }, pageData::finishNextPageLoad);
                            } else {
                                Common.showLog("Container 不去请求下一页 00");
                            }
                        } else {
                            Common.showLog("Container 不去请求下一页 11");
                        }
                    }
                }

                @Override
                public void onPageScrollStateChanged(int state) {
                    if (feedPagination != null && state == ViewPager.SCROLL_STATE_DRAGGING
                            && baseBind.viewPager.getCurrentItem() == pageData.getList().size() - 1) {
                        feedPagination.loadMore(true);
                    }
                }
            };
            baseBind.viewPager.addOnPageChangeListener(listener);

            if (index < pageData.getList().size()) {
                baseBind.viewPager.setCurrentItem(index);
            }

            if (index == 0) {
                baseBind.viewPager.post(() -> listener.onPageSelected(baseBind.viewPager.getCurrentItem()));
            }

            // 首帧绘制完成后，逐帧把相邻页放行（触发它们的 onCreateView）。
            // 首帧只建当前页 —— 否则 offscreenPageLimit=1 会让 cur-1/cur/cur+1 三页全压在首帧上
            // （实测那一条 doFrame 435ms / 54 帧）。每帧只放行一页，免得两页挤进同一帧。
            mPreDrawListener = new ViewTreeObserver.OnPreDrawListener() {
                @Override
                public boolean onPreDraw() {
                    ViewTreeObserver observer = baseBind.viewPager.getViewTreeObserver();
                    if (observer.isAlive()) {
                        observer.removeOnPreDrawListener(this);
                    }
                    mPreDrawListener = null;
                    if (isFinishing() || isDestroyed() || getSupportFragmentManager().isDestroyed()) {
                        return true;
                    }
                    // ⚠️ 这里必须只「入队」，不能直接放行：releaseOneDeferredPage() 是同步的
                    // （commitNowAllowingStateLoss），而 onPreDraw 跑在 performDraw 之前 ——
                    // 直接调会把第一页的 inflate 塞回首帧（实测页B 就是这么漏进去的）。
                    enqueueNextDeferredRelease();
                    return true;
                }
            };
            baseBind.viewPager.getViewTreeObserver().addOnPreDrawListener(mPreDrawListener);
        } else {
            finish();
        }
    }

    /**
     * 逐帧放行相邻页：每帧放行一页，放完即停。见 {@link LazyFragmentStatePagerAdapter}。
     *
     * 走 {@link FrameQueue} 而不是自己 postOnAnimation —— 详情页里还有「信息区 inflate」
     * 这块同样要分帧的活（在 FragmentIllust 里），两个调度器各排各的会撞进同一帧的
     * ANIMATION 阶段。队列保证每帧只跑一个任务。
     */
    private void enqueueNextDeferredRelease() {
        if (mFrameQueue == null || mLazyAdapter == null
                || isFinishing() || isDestroyed() || getSupportFragmentManager().isDestroyed()) {
            return;
        }
        mFrameQueue.post(() -> {
            if (isFinishing() || isDestroyed() || getSupportFragmentManager().isDestroyed()) {
                return;
            }
            if (mLazyAdapter.releaseOneDeferredPage()) {
                enqueueNextDeferredRelease();
            }
        });
    }

    @Override
    protected void initData() {

    }

    private void setupTransitionSwitchButton() {
        View container = baseBind.transitionSwitchContainer;
        Configuration config = getResources().getConfiguration();
        float density = getResources().getDisplayMetrics().density;
        boolean tabletEnabled = TabletLayout.isEnabled(config);
        boolean tabletSideBySide = tabletEnabled && config.screenWidthDp > config.screenHeightDp;
        // 手机对齐 56dp Toolbar 中线（4 + 24 = 28dp）；平板对齐 ArtworkTabletStage 的 top + 16dp 44dp 圆形按钮中线（14 + 24 = 38dp）。
        int extraTopPx = Math.round((tabletEnabled ? 14f : 4f) * density);
        if (tabletSideBySide) {
            // 与 ArtworkTabletStage.arrange 保持一致，将胶囊居中落在「作品舞台」顶栏，避免在折叠屏/平板并排模式下盖住舞台边角按钮与信息栏标题。
            int widthDp = config.screenWidthDp;
            int infoDp = Math.min(Math.max((int) (widthDp * 0.36f), 400), 520);
            infoDp = Math.min(infoDp, widthDp / 2);
            boolean swapped = Shaft.sSettings != null && Shaft.sSettings.isTabletDetailSwapSides();
            boolean isRtl = config.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            boolean stageOnPhysicalRight = swapped != isRtl;
            float shiftPx = infoDp * density * 0.5f;
            container.setTranslationX(stageOnPhysicalRight ? shiftPx : -shiftPx);
        } else {
            container.setTranslationX(0f);
        }
        ViewCompat.setOnApplyWindowInsetsListener(container, (v, windowInsets) -> {
            Insets topInsets = windowInsets.getInsets(
                    WindowInsetsCompat.Type.statusBars() | WindowInsetsCompat.Type.displayCutout());
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
            int targetTop = topInsets.top + extraTopPx;
            if (lp.topMargin != targetTop) {
                lp.topMargin = targetTop;
                v.setLayoutParams(lp);
            }
            return windowInsets;
        });
        ViewCompat.requestApplyInsets(container);

        container.setOnClickListener(v -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (mTransitionPickerDialog != null && mTransitionPickerDialog.isShowing()) {
                mTransitionPickerDialog.dismiss();
            }
            IllustDetailTransitionStyle current = IllustDetailPageTransformer.currentConfiguredStyle();
            mTransitionPickerDialog = DetailTransitionPickerDialog.show(
                    this, current, selected -> applyTransitionStyle(selected, true));
        });
        container.setOnLongClickListener(v -> {
            WitHaptics.prepareLongClick(v);
            IllustDetailTransitionStyle next =
                    IllustDetailPageTransformer.currentConfiguredStyle().next();
            applyTransitionStyle(next, true);
            return true;
        });
        updateTransitionSwitchUi();
    }

    private void applyTransitionStyle(
            @NonNull IllustDetailTransitionStyle selected,
            boolean animatePill
    ) {
        if (Shaft.sSettings != null) {
            Shaft.sSettings.setDetailPageTransformerType(selected.getId());
            Local.setSettings(Shaft.sSettings);
        }
        if (mDetailPageTransformer != null) {
            mDetailPageTransformer.setStyle(selected);
        }
        updateTransitionSwitchUi();
        if (animatePill && baseBind != null && V3ViewsKt.motionEnabled()) {
            View pill = baseBind.transitionSwitchPill;
            pill.animate().cancel();
            pill.setScaleX(0.92f);
            pill.setScaleY(0.92f);
            pill.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180L)
                    .start();
        }
    }

    private void updateTransitionSwitchUi() {
        if (baseBind == null) {
            return;
        }
        boolean canSwipePages = pageData != null && pageData.getList().size() > 1;
        baseBind.transitionSwitchContainer.setVisibility(canSwipePages ? View.VISIBLE : View.GONE);
        if (!canSwipePages) {
            return;
        }
        IllustDetailTransitionStyle style = IllustDetailPageTransformer.currentConfiguredStyle();
        String styleTitle = getString(style.getTitleRes());
        baseBind.transitionSwitchLabel.setText(styleTitle);
        baseBind.transitionSwitchContainer.setContentDescription(
                getString(R.string.detail_page_transform_title) + " " + styleTitle);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mDetailPageTransformer != null) {
            mDetailPageTransformer.setStyle(IllustDetailPageTransformer.currentConfiguredStyle());
        }
        updateTransitionSwitchUi();
    }

    @Override
    protected void onDestroy() {
        if (mTransitionPickerDialog != null) {
            if (mTransitionPickerDialog.isShowing()) {
                mTransitionPickerDialog.dismiss();
            }
            mTransitionPickerDialog = null;
        }
        if (baseBind != null) {
            baseBind.transitionSwitchPill.animate().cancel();
        }
        if (mPreDrawListener != null && baseBind != null) {
            ViewTreeObserver observer = baseBind.viewPager.getViewTreeObserver();
            if (observer.isAlive()) {
                observer.removeOnPreDrawListener(mPreDrawListener);
            }
            mPreDrawListener = null;
        }
        if (mDetailPageTransformer != null) {
            mDetailPageTransformer.detach();
            mDetailPageTransformer = null;
        }
        if (mFrameQueue != null) {
            mFrameQueue.clear();
        }
        if (isFinishing()) {
            Container.get().removePage(pageUUID);
        }
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        // 通知外界列表，滚动到正确的位置
        int current = baseBind.viewPager.getCurrentItem();
        long currentIllustId = 0L;
        PageData currentPage = pageData != null ? pageData : Container.get().getPage(pageUUID);
        if (currentPage != null && current >= 0 && current < currentPage.getList().size()) {
            currentIllustId = currentPage.getList().get(current).getId();
        }
        AppEventBus bus = AppEventBus.fromOrNull(Shaft.getContext());
        if (bus != null) {
            bus.publishFeedScrollToPosition(originPageUUID, current, currentIllustId);
        }
        super.onPause();
    }

    @Override
    public boolean hideStatusBar() {
        return true;
    }
}
