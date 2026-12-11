package ceui.lisa.fragments;

import android.content.Intent;
import android.view.View;

import androidx.annotation.NonNull;

import ceui.pixiv.applock.AppLock;
import ceui.pixiv.applock.AppLockEnabler;
import ceui.pixiv.applock.RelockTimeout;
import ceui.pixiv.witstudio.dialog.WitDialog;
import ceui.pixiv.witstudio.dialog.WitDialogAction;
import ceui.pixiv.witstudio.dialog.WitTipDialog;
import ceui.pixiv.witstudio.theme.WitRowStyle;

import ceui.lisa.R;
import ceui.lisa.activities.TemplateActivity;
import ceui.lisa.databinding.FragmentSettingsAccountBinding;
import ceui.lisa.utils.Common;
import ceui.lisa.utils.Params;
import ceui.pixiv.ui.navigation.TemplateRoute;

/** 设置 · 账号 */
public class FragmentSettingsAccount extends SettingsPageFragment<FragmentSettingsAccountBinding> {

    private AppLockEnabler appLockEnabler;

    @Override
    public void initLayout() {
        mLayoutID = R.layout.fragment_settings_account;
    }

    @NonNull
    @Override
    protected FragmentSettingsAccountBinding bindView(@NonNull View root) {
        return FragmentSettingsAccountBinding.bind(root);
    }

    @Override
    protected void initData() {
        baseBind.userManage.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, TemplateActivity.class);
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.ACCOUNT_SWITCH.key);
            startActivity(intent);
        });

        baseBind.qrLoginOtherDevice.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, TemplateActivity.class);
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.QR_LOGIN.key);
            startActivity(intent);
        });

        // Google Play 渠道合规：编辑账号页预填当前邮箱、保存时经 app 提交给 pixiv，同样算
        // 「电子邮件地址」外传（43400 被 Play 政策标记）。lite 渠道隐藏该入口。
        if (ceui.lisa.BuildConfig.IS_LITE) {
            baseBind.editAccount.setVisibility(View.GONE);
        } else {
            baseBind.editAccount.setOnClickListener(v -> {
                Intent intent = new Intent(mContext, TemplateActivity.class);
                intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.EDIT_ACCOUNT.key);
                startActivity(intent);
            });
        }

        // Google Play 渠道合规：邮箱备份会把用户邮箱传到 pixshaft-api，而数据安全表单
        // 未声明「电子邮件地址」收集（40760 被 Play 政策标记）。lite 渠道隐藏该入口。
        if (ceui.lisa.BuildConfig.IS_LITE) {
            baseBind.accountBackupDivider.setVisibility(View.GONE);
            baseBind.accountBackup.setVisibility(View.GONE);
        } else {
            baseBind.accountBackup.setOnClickListener(v -> {
                Intent intent = new Intent(mContext, TemplateActivity.class);
                intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.EMAIL_BACKUP.key);
                intent.putExtra("mode", "backup");
                startActivity(intent);
            });
        }

        baseBind.editFile.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, TemplateActivity.class);
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.EDIT_PROFILE.key);
            startActivity(intent);
        });

        baseBind.workSpace.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, TemplateActivity.class);
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.WORKSPACE.key);
            startActivity(intent);
        });

        baseBind.r18Space.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, TemplateActivity.class);
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.WEB_LINK.key);
            intent.putExtra(Params.URL, Params.URL_R18_SETTING);
            startActivity(intent);
        });

        baseBind.premiumSpace.setOnClickListener(v -> {
            Intent intent = new Intent(mContext, TemplateActivity.class);
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.WEB_LINK.key);
            intent.putExtra(Params.URL, Params.URL_PREMIUM_SETTING);
            startActivity(intent);
        });

        initAppLock();

        baseBind.loginOut.setOnClickListener(v -> {
            WitDialog.CheckBoxMessageDialogBuilder builder = new WitDialog.CheckBoxMessageDialogBuilder(getActivity());
            builder
                    .setTitle(getString(R.string.string_185))
                    // 主项：要不要删掉本机这一份账号数据。
                    .setMessage(getString(R.string.string_186))
                    .setChecked(true)
                    // 从属项：勾了主项才出现，默认勾。不勾就只清账号机密（user_table 那一行凭证），
                    // 收藏镜像 / 首屏快照 / 私有配置原样留着 —— 同一账号再登录回来镜像不用重建。
                    .setSubCheck(R.string.account_delete_purge_local)
                    .addAction(getString(R.string.string_187), new WitDialogAction.ActionListener() {
                        @Override
                        public void onClick(WitDialog dialog, int index) {
                            dialog.dismiss();
                        }
                    })
                    // NEGATIVE → wit_danger:退出登录是破坏性操作,按钮同样标红(日夜各一版,不跟主题色)。
                    .addAction(0, R.string.login_out, WitDialogAction.ACTION_PROP_NEGATIVE, new WitDialogAction.ActionListener() {
                        @Override
                        public void onClick(WitDialog dialog, int index) {
                            // 不在这里 finish：要删数据时清理在后台跑，提前关页会先退回仍是登录态的
                            // 上一页、停一下再被踢到登录页。收尾的 CLEAR_TASK 会把本页一并清掉。
                            dialog.dismiss();
                            // 清理期间挂一个不可取消的转圈，否则弹窗关掉后页面像是没响应。
                            // 只有勾了「删除账号信息」才有后台清理；不勾是同步退出，不需要。
                            final WitTipDialog progress = builder.isChecked()
                                    ? new WitTipDialog.Builder(mActivity)
                                            .setTipWord(getString(R.string.account_logout_purging))
                                            .create(false)
                                    : null;
                            if (progress != null) progress.show();
                            Common.logOut(mContext, builder.isChecked(), builder.isSubChecked(),
                                    progress == null ? null : () -> {
                                        // 旋屏等情况下宿主可能已换过一个，dismiss 会抛，吞掉即可。
                                        try { progress.dismiss(); } catch (Throwable ignored) {}
                                    });
                        }
                    })
                    .create()
                    .show();
        });
    }

    /**
     * 应用锁（issue #1197），默认关闭。开启前先过一次系统验证（AppLockEnabler），
     * 所以开关不直接跟手：拨上去先弹回关，验证通过后由 renderAppLock 拨到开。
     */
    private void initAppLock() {
        appLockEnabler = new AppLockEnabler(this, new AppLockEnabler.Listener() {
            @Override
            public void onEnabled() {
                renderAppLock();
                Common.showToast(getString(R.string.app_lock_enabled));
            }

            @Override
            public void onError(@NonNull CharSequence message) {
                Common.showToast(message.toString());
            }
        });
        baseBind.appLock.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked == AppLock.isEnabled()) {
                return;
            }
            if (isChecked) {
                buttonView.setChecked(false);
                appLockEnabler.start();
            } else {
                AppLock.disable();
                renderAppLock();
                Common.showToast(getString(R.string.app_lock_disabled));
            }
        });
        baseBind.appLockRela.setOnClickListener(v -> baseBind.appLock.performClick());

        baseBind.appLockTimeoutRela.setOnClickListener(v -> {
            RelockTimeout[] options = RelockTimeout.values();
            String[] labels = new String[options.length];
            for (int i = 0; i < options.length; i++) {
                labels[i] = getString(options[i].getLabelRes());
            }
            new WitDialog.CheckableDialogBuilder(mContext)
                    .setCheckedIndex(AppLock.getRelockTimeout().ordinal())
                    .addItems(labels, (dialog, which) -> {
                        AppLock.setRelockTimeout(options[which]);
                        renderAppLock();
                        Common.showToast(getString(R.string.string_428), 2);
                        dialog.dismiss();
                    })
                    .create()
                    .show();
        });
        renderAppLock();
    }

    private void renderAppLock() {
        boolean enabled = AppLock.isEnabled();
        baseBind.appLock.setChecked(enabled);
        baseBind.appLockTimeoutRela.setVisibility(enabled ? View.VISIBLE : View.GONE);
        baseBind.appLockRela.setBackgroundResource(WitRowStyle.rowBackground(0, enabled ? 2 : 1));
        WitRowStyle.applyThemedRowBg(baseBind.appLockRela);
        baseBind.appLockTimeout.setText(AppLock.getRelockTimeout().getLabelRes());
    }
}
