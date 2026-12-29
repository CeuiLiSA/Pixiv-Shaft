package ceui.lisa.adapters;

import android.content.Context;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import java.util.List;
import java.util.Locale;

import ceui.lisa.R;
import ceui.lisa.databinding.RecySearchHintBinding;
import ceui.lisa.model.ListTrendingtag;
import ceui.lisa.utils.Common;
import ceui.pixiv.ui.search.SearchHintViewModel;

public class SearchHintAdapter extends BaseAdapter<ListTrendingtag.TrendTagsBean, RecySearchHintBinding> {

    private String mKeyword;
    private String mKeywordLower;
    private final int mPrimaryColor;
    private final int mSecondaryColor;

    public SearchHintAdapter(List<ListTrendingtag.TrendTagsBean> targetList, Context context, String keyword) {
        super(targetList, context);
        mPrimaryColor = Common.resolveThemeAttribute(context, androidx.appcompat.R.attr.colorPrimary);
        mSecondaryColor = ContextCompat.getColor(context, R.color.v3_text_2);
        setKeyword(keyword);
    }

    @Override
    public void initLayout() {
        mLayoutID = R.layout.recy_search_hint;
    }

    @NonNull
    @Override
    protected RecySearchHintBinding bindView(@NonNull View root) {
        return RecySearchHintBinding.bind(root);
    }

    @Override
    public void bindData(ListTrendingtag.TrendTagsBean target, ViewHolder<RecySearchHintBinding> bindView, int position) {
        String displayName = target.getName() != null ? target.getName() : target.getTag();
        bindView.baseBind.titleText.setTypeface(Typeface.DEFAULT_BOLD);
        bindView.baseBind.titleText.setText(highlightKeyword(mPrimaryColor, displayName));

        String translated = target.getTranslated_name();
        boolean hasTranslation = !TextUtils.isEmpty(translated) && !translated.equals(displayName);
        int workCount = SearchHintViewModel.workCountForTag(displayName);

        if (hasTranslation || workCount > 0) {
            StringBuilder meta = new StringBuilder();
            if (hasTranslation) {
                meta.append(translated);
            }
            if (workCount > 0) {
                if (meta.length() > 0) {
                    meta.append(" · ");
                }
                meta.append(formatCompactCount(workCount));
            }
            bindView.baseBind.translatedText.setVisibility(View.VISIBLE);
            bindView.baseBind.translatedText.setTextColor(mSecondaryColor);
            bindView.baseBind.translatedText.setText(highlightKeyword(mPrimaryColor, meta.toString()));
        } else {
            bindView.baseBind.translatedText.setText("");
            bindView.baseBind.translatedText.setVisibility(View.GONE);
        }

        if (mOnItemClickListener != null) {
            bindView.itemView.setOnClickListener(view -> mOnItemClickListener.onItemClick(view, position, 0));
        }
        if (mOnItemLongClickListener != null) {
            bindView.itemView.setOnLongClickListener(view -> {
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(view);
                mOnItemLongClickListener.onItemLongClick(view, position, 0);
                return true;
            });
        }
    }

    private SpannableString highlightKeyword(int color, String text) {
        String safeText = text != null ? text : "";
        SpannableString spannableString = new SpannableString(safeText);
        if (TextUtils.isEmpty(mKeywordLower) || safeText.isEmpty()) {
            return spannableString;
        }
        String lowerText = safeText.toLowerCase(Locale.getDefault());
        int kwLen = mKeywordLower.length();
        int idx = 0;
        while ((idx = lowerText.indexOf(mKeywordLower, idx)) >= 0) {
            int end = Math.min(idx + kwLen, safeText.length());
            spannableString.setSpan(new ForegroundColorSpan(color), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            idx = end;
        }
        return spannableString;
    }

    private static String formatCompactCount(int count) {
        if (count >= 10_000_000) {
            return String.format(Locale.US, "%.1fM", count / 1_000_000.0);
        }
        if (count >= 1_000_000) {
            return String.format(Locale.US, "%.2fM", count / 1_000_000.0);
        }
        if (count >= 1_000) {
            return String.format(Locale.US, "%.1fk", count / 1_000.0);
        }
        return String.valueOf(count);
    }

    public String getKeyword() {
        return mKeyword;
    }

    public void setKeyword(String keyword) {
        this.mKeyword = keyword != null ? keyword : "";
        this.mKeywordLower = this.mKeyword.toLowerCase(Locale.getDefault());
    }
}
