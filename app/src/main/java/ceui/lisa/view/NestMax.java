package ceui.lisa.view;

import android.content.Context;
import android.util.AttributeSet;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.widget.NestedScrollView;

public class NestMax extends NestedScrollView {

    public NestMax(@NonNull Context context) {
        super(context);
    }

    public NestMax(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
    }

    public NestMax(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        try {
            int maxHeight = getResources().getDisplayMetrics().heightPixels / 2;
            heightMeasureSpec = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST);
        } catch (Exception e) {
            e.printStackTrace();
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }
}
