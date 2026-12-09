package ceui.lisa.view;

import android.graphics.Rect;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.StaggeredGridLayoutManager;

/**
 * 瀑布流 / 方格列表的可选整行页头间距装饰器：
 * - 当 position 0 是 fullSpan 页头（如「题材作者」横条 / 「精选更新」标签条）时，页头贴边铺满、
 *   与下方首行卡片之间保留均匀缝隙，且首行所有列对齐拿到相同的顶部与左右边距；
 * - 当没有页头（position 0 是普通作品卡）时，行为与 [SpacesItemDecoration] 完全等价。
 */
public class SpacesItemWithOptionalHeadDecoration extends RecyclerView.ItemDecoration {

    private final int space;

    public SpacesItemWithOptionalHeadDecoration(int space) {
        this.space = space;
    }

    @Override
    public void getItemOffsets(
            @NonNull Rect outRect,
            @NonNull View view,
            @NonNull RecyclerView parent,
            @NonNull RecyclerView.State state) {
        int position = parent.getChildAdapterPosition(view);
        if (position == RecyclerView.NO_POSITION) {
            return;
        }
        boolean isFullSpan = isFullSpanView(view);
        if (isFullSpan) {
            outRect.left = 0;
            outRect.right = 0;
            outRect.top = 0;
            outRect.bottom = position == 0 ? 0 : space;
            return;
        }
        outRect.bottom = space;
        int adjustedPosition = hasFullSpanHeaderAtZero(parent) ? Math.max(0, position - 1) : position;
        SpacesItemDecoration.applyColumnOffsets(outRect, view, adjustedPosition, parent, space);
    }

    private static boolean isFullSpanView(@NonNull View view) {
        return view.getLayoutParams() instanceof StaggeredGridLayoutManager.LayoutParams
                && ((StaggeredGridLayoutManager.LayoutParams) view.getLayoutParams()).isFullSpan();
    }

    private static boolean hasFullSpanHeaderAtZero(@NonNull RecyclerView parent) {
        RecyclerView.LayoutManager lm = parent.getLayoutManager();
        if (!(lm instanceof StaggeredGridLayoutManager)) {
            return false;
        }
        // 优先直接问 FeedAdapter：传 spanCount=2 可无歧义区分 fullSpan=true(返回 2) 与普通条目(返回 1)，
        // 避免单列模式(spanCount==1)下误判普通条目为页头导致首二卡间出现双倍缝隙，且不依赖 position 0 的排版时序。
        RecyclerView.Adapter<?> adapter = parent.getAdapter();
        if (adapter instanceof ceui.pixiv.feeds.FeedAdapter && adapter.getItemCount() > 0) {
            return ((ceui.pixiv.feeds.FeedAdapter) adapter).spanSizeAt(0, 2) > 1;
        }
        View first = lm.findViewByPosition(0);
        return first != null && isFullSpanView(first);
    }
}
