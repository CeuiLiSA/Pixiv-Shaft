package ceui.lisa.activities;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;

import androidx.activity.EdgeToEdge;
import androidx.activity.SystemBarStyle;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.viewbinding.ViewBinding;
import androidx.fragment.app.FragmentActivity;
import ceui.lisa.R;
import ceui.lisa.interfaces.FeedBack;
import ceui.lisa.utils.Common;
import ceui.lisa.utils.Local;
import ceui.pixiv.banner.BannerHostOwner;
import ceui.pixiv.download.DownloadsRegistry;

import static android.provider.DocumentsContract.EXTRA_INITIAL_URI;


public abstract class BaseActivity<Layout extends ViewBinding> extends AppCompatActivity implements BannerHostOwner {

    protected Context mContext;
    protected FragmentActivity mActivity;
    protected int mLayoutID;
    protected Layout baseBind;
    protected String className = this.getClass().getSimpleName() + " ";

    public static final int ASK_URI = 42;
    private static final int ASK_PDF_URI = 43;
    private FeedBack mFeedBack;
    @Nullable
    private SafGrantInterceptor mSafGrantInterceptor;

    /**
     * 把 MMKV 里持久化的 locale tag 转成 Configuration 包到 base context 上。
     * 这是「FragmentLogin 选完语言不 recreate、直接 startActivity 进下一页」也能正确显示语言的根。
     * AppCompat 自己的 per-app locale 持久化在 onboarding 那条路径上是空的（我们故意没调
     * setApplicationLocales 以避开 recreate），所以必须由这里兜底。
     */
    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(ceui.pixiv.i18n.AppLocales.INSTANCE.wrapWithSavedLocale(newBase));
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            updateTheme();
            ceui.pixiv.ui.navigation.WitPageTransitions.applyTransitions(this, savedInstanceState);

            mLayoutID = initLayout();

            mContext = this;
            mActivity = this;

            Intent intent = getIntent();
            if (intent != null) {
                Bundle bundle = intent.getExtras();
                if (bundle != null) {
                    initBundle(bundle);
                }
            }

            // 系统栏统一走 EdgeToEdge：非全屏 Activity 让顶部 AppBar/Toolbar 的
            // fitsSystemWindows + colorPrimary 背景吃掉状态栏区域；
            // 全屏 Activity 走默认透明 scrim，由页面自己用 WindowInsets 处理。
            // 不再调 setDecorFitsSystemWindows(true) —— 它和 EdgeToEdge 互斥，
            // 在部分 OEM (HarmonyOS / EMUI) 上会让状态栏退回主题透明色而下方填 windowBackground (issue #853)。
            //
            // 状态栏图标按顶栏背景亮度自适应：深/彩色头栏走 dark()（白色图标，issue #926），
            // 浅色/白色头栏（如初雪白日间 #FFFFFF、盛夏黄、白色自定义色，issue #1413）走 light()（深色图标）。
            // 导航栏仍走 auto()——它的背景跟随日夜内容色，图标该自适应。
            if (hideStatusBar()) {
                EdgeToEdge.enable(this);
            } else {
                int barColor = ceui.pixiv.ui.common.ToolbarThemeColors.background(mContext);
                SystemBarStyle statusBarStyle =
                        ceui.pixiv.ui.common.ToolbarThemeColors.isLightBackground(barColor)
                                ? SystemBarStyle.light(barColor, barColor)
                                : SystemBarStyle.dark(barColor);
                EdgeToEdge.enable(this,
                        statusBarStyle,
                        SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT));
            }
            try {
                // 仍走 setContentView(int)：按 content 容器 inflate，根布局的 layout_* 属性照常生效
                // （setContentView(View) 会把根的 LayoutParams 换成 MATCH_PARENT）。
                setContentView(mLayoutID);
                ViewGroup content = findViewById(android.R.id.content);
                baseBind = bindView(content.getChildAt(0));
            } catch (Exception ex) {
                ex.printStackTrace();
            }

            applyToolbarInsets();
            initModel();
            initView();
            initData();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public void initModel() {

    }

    protected void initBundle(Bundle bundle) {

    }

    protected abstract int initLayout();

    /** 把 {@link #initLayout()} 对应布局的根 View 绑成 baseBind，子类一行 {@code XxxBinding.bind(root)}。 */
    @NonNull
    protected abstract Layout bindView(@NonNull View root);

    protected abstract void initView();

    protected abstract void initData();

    public boolean hideStatusBar() {
        return false;
    }

    private void applyToolbarInsets() {
        if (baseBind == null) {
            return;
        }
        View toolbar = baseBind.getRoot().findViewById(R.id.toolbar);
        if (toolbar == null || !toolbar.getFitsSystemWindows()) {
            return;
        }
        ViewCompat.setOnApplyWindowInsetsListener(toolbar, (v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(v.getPaddingLeft(), insets.top, v.getPaddingRight(), 0);
            return WindowInsetsCompat.CONSUMED;
        });
    }

    public static void newInstance(Intent intent, Context context) {
        context.startActivity(intent);
    }

    public void gray(boolean gray) {
        if (gray) {
            Paint grayPaint = new Paint();
            ColorMatrix colorMatrix = new ColorMatrix();
            colorMatrix.setSaturation(0.0f);
            grayPaint.setColorFilter(new ColorMatrixColorFilter(colorMatrix));
            getWindow().getDecorView().setLayerType(View.LAYER_TYPE_HARDWARE, grayPaint);
        } else {
            Paint normalPaint = new Paint();
            getWindow().getDecorView().setLayerType(View.LAYER_TYPE_HARDWARE, normalPaint);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == ASK_URI || requestCode == ASK_PDF_URI) {
            if (resultCode != RESULT_OK || data == null) {
                return;
            }
            Uri treeUri = data.getData();
            if (treeUri == null) {
                return;
            }
            Common.showLog(className + "onActivityResult " + treeUri.toString());
            if (requestCode == ASK_PDF_URI) {
                savePdfFolder(treeUri, data.getFlags());
                return;
            }
            Shaft.sSettings.setRootPathUri(treeUri.toString());
            Local.setSettings(Shaft.sSettings);
            try {
                final int takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                mContext.getContentResolver().takePersistableUriPermission(treeUri, takeFlags);
            } catch (SecurityException ignored) {
                // 某些 OEM 给了 tree URI 但拒绝持久化授权，本次会话内仍可用，不卡死流程。
            }
            // 把存储重绑到新授权的 SAF 目录；之前 FragmentSettings 在 setFeedBack 里干这件事，
            // 但 Activity 被回收时回调丢失，落库不完整。抬到 Activity 层后保证一定执行。
            boolean intercepted = false;
            SafGrantInterceptor interceptor = mSafGrantInterceptor;
            if (interceptor != null) {
                try {
                    intercepted = interceptor.onSafGranted(treeUri);
                } catch (Throwable t) {
                    t.printStackTrace();
                }
            }
            if (!intercepted) {
                try {
                    applyDefaultSafGrant(treeUri);
                } catch (Throwable t) {
                    t.printStackTrace();
                }
            }
            Common.showToast(getString(R.string.saf_grant_success));
            doAfterGranted();
        }
    }

    private void savePdfFolder(Uri treeUri, int flags) {
        final int access = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        if ((flags & access) != access) {
            showPdfFolderGrantFailure();
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(treeUri, access);
        } catch (SecurityException e) {
            showPdfFolderGrantFailure();
            return;
        }
        Shaft.sSettings.setPdfExportUri(treeUri.toString());
        Local.setSettings(Shaft.sSettings);
        Common.showToast(getString(R.string.saf_grant_success));
    }

    private void showPdfFolderGrantFailure() {
        Common.showToast(getString(R.string.download_settings_save_failed,
                getString(R.string.setting_pdf_export_folder)));
    }

    /** 未被页面级拦截器接管时的默认 SAF 落库策略；拆成独立方法便于子类/单测观察。 */
    protected void applyDefaultSafGrant(@NonNull Uri treeUri) {
        DownloadsRegistry.rebindSafStorage(treeUri);
    }

    public void doAfterGranted() {
        if (mFeedBack != null) {
            mFeedBack.doSomething();
        }
    }

    public void setFeedBack(FeedBack feedBack) {
        mFeedBack = feedBack;
    }

    public interface SafGrantInterceptor {
        boolean onSafGranted(Uri treeUri);
    }

    public void setSafGrantInterceptor(@Nullable SafGrantInterceptor interceptor) {
        mSafGrantInterceptor = interceptor;
    }

    public void clearSafGrantInterceptor(@NonNull SafGrantInterceptor interceptor) {
        if (mSafGrantInterceptor == interceptor) {
            mSafGrantInterceptor = null;
        }
    }

    @Override
    public void finish() {
        super.finish();
        ceui.pixiv.ui.navigation.WitPageTransitions.applyLegacyCloseTransition(this);
    }

    private void updateTheme() {
        AppThemeStyle.applyTo(this);
    }

    protected long tryParseId(String str) {
        try {
            return Long.parseLong(str);
        } catch (Exception ex) {
            ex.printStackTrace();
        }
        return 0;
    }

    /**
     * 唯一一处启动 SAF 目录选择器的入口。所有「设置 SAF 目录」按钮都汇到这里。
     *
     * vivo OriginOS / Funtouch 在非 debuggable apk 上会拦掉 implicit
     * {@link Intent#ACTION_OPEN_DOCUMENT_TREE},silently 把请求重定向到 app 自己的
     * LAUNCHER —— 用户体感就是点 SAF 后切到 MainActivity 重启,落到首启动语言选择页;
     * debug apk 不走这条管控所以正常。这里先 resolveActivity 找到 DocumentsUI 的
     * ComponentName,再 setComponent 把 intent 改成 explicit,vivo 才不会动它。
     */
    public static void launchSafTreePicker(Activity activity) {
        launchSafTreePicker(activity, ASK_URI,
                Shaft.sSettings != null ? Shaft.sSettings.getRootPathUri() : null);
    }

    /**
     * 「设置 · 下载 → PDF 导出目录」专用：选中的目录写入 PDF 设置，
     * 不碰下载根目录，也不触发下载存储重绑。
     */
    public void launchPdfFolderPicker() {
        launchSafTreePicker(this, ASK_PDF_URI,
                Shaft.sSettings != null ? Shaft.sSettings.getPdfExportUri() : null);
    }

    private static void launchSafTreePicker(Activity activity, int requestCode, String initialUri) {
        if (activity == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            activity.runOnUiThread(() -> launchSafTreePicker(activity, requestCode, initialUri));
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !TextUtils.isEmpty(initialUri)) {
            try {
                intent.putExtra(EXTRA_INITIAL_URI, Uri.parse(initialUri));
            } catch (Exception ignored) {
            }
        }
        ComponentName component = intent.resolveActivity(activity.getPackageManager());
        if (component == null) {
            Common.showToast(activity.getString(R.string.saf_no_file_picker), true);
            return;
        }
        intent.setComponent(component);
        try {
            activity.startActivityForResult(intent, requestCode);
        } catch (Exception e) {
            Common.showToast(activity.getString(R.string.saf_no_file_picker), true);
        }
    }
}
