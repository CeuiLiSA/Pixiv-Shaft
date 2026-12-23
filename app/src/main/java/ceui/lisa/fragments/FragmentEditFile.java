package ceui.lisa.fragments;

import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import ceui.pixiv.utils.AppFileUtils;
import com.bumptech.glide.Glide;
import ceui.pixiv.utils.ShaftDatePicker;

import java.io.File;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

import ceui.lisa.R;
import ceui.lisa.databinding.FragmentEditFileBinding;
import ceui.lisa.download.FileSizeUtil;
import ceui.lisa.http.ErrorCtrl;
import ceui.lisa.http.LegacyApiCalls;
import ceui.lisa.interfaces.Display;
import ceui.lisa.models.Preset;
import ceui.lisa.models.UserDetailResponse;
import ceui.pixiv.api.model.AccountResponse;
import ceui.lisa.utils.Common;
import ceui.lisa.utils.GlideUtil;
import ceui.lisa.utils.Local;
import ceui.lisa.utils.Params;
import ceui.lisa.utils.PixivOperate;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

import static android.app.Activity.RESULT_OK;
import ceui.pixiv.session.SessionManager;

public class FragmentEditFile extends BaseLazyFragment<FragmentEditFileBinding> implements Display<Preset> {

    private File imageFile = null;

    private final ActivityResultLauncher<PickVisualMediaRequest> pickMedia =
            registerForActivityResult(new ActivityResultContracts.PickVisualMedia(), uri -> {
                if (uri != null) {
                    imageFile = AppFileUtils.uriToCacheFile(mContext, uri);
                    Glide.with(mContext)
                            .load(imageFile)
                            .into(baseBind.userHead);
                }
            });

    @Override
    public void initLayout() {
        mLayoutID = R.layout.fragment_edit_file;
    }

    @NonNull
    @Override
    protected FragmentEditFileBinding bindView(@NonNull View root) {
        return FragmentEditFileBinding.bind(root);
    }

    @Override
    protected void initData() {
        if (!SessionManager.INSTANCE.isLoggedIn()) {
            Common.showToast(getString(R.string.string_260));
            mActivity.finish();
            return;
        }
        Glide.with(mContext)
                .load(GlideUtil.getHead(SessionManager.INSTANCE.getLoggedInUser()))
                .error(R.drawable.no_profile)
                .into(baseBind.userHead);
        baseBind.submit.setOnClickListener(v -> submit());
        baseBind.changeHead.setOnClickListener(v ->
                pickMedia.launch(new PickVisualMediaRequest.Builder()
                        .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly.INSTANCE)
                        .build())
        );
        baseBind.toolbar.toolbarTitle.setText(R.string.string_92);
        baseBind.toolbar.toolbar.setNavigationOnClickListener(v -> finish());

        LegacyApiCalls.getPresets(this, this::invoke);
    }

    private void submit() {
        baseBind.progress.setVisibility(View.VISIBLE);
        List<MultipartBody.Part> parts = new ArrayList<>();
        if (imageFile != null) {
            if (imageFile.length() >= 5 * 1024 * 1024) {
                baseBind.progress.setVisibility(View.INVISIBLE);
                Common.showToast(getString(R.string.string_259) +
                        FileSizeUtil.getFileOrFilesSize(imageFile, FileSizeUtil.SIZETYPE_MB) + "M");
                return;
            } else {
                RequestBody imageBody = RequestBody.create(MediaType.parse("image/jpeg"), imageFile);
                MultipartBody.Part imagePart = MultipartBody.Part.createFormData("profile_image", imageFile.getName(), imageBody);
                parts.add(imagePart);
            }
        }

        parts.addAll(buildProfileFormParts(
                sex,
                address,
                country,
                isGlobal,
                job,
                Common.checkEmpty(baseBind.userName),
                Common.checkEmpty(baseBind.webpage),
                Common.checkEmpty(baseBind.twitter),
                Common.checkEmpty(baseBind.comment),
                birthday
        ));

        LegacyApiCalls.updateUserProfile(this, parts, nullResponse -> {
            Common.showToast(getString(R.string.string_261));
            //修改好了之后刷新用户信息
            PixivOperate.refreshUserData(new Callback<AccountResponse>() {
                @Override
                public void onResponse(Call<AccountResponse> call, Response<AccountResponse> response) {
                    if (response != null) {
                        AccountResponse newUser = response.body();
                        if (newUser != null) {
                            newUser.getUser().set_login(true);
                            Local.saveUser(newUser);
                            mActivity.finish();
                        }
                    }
                    baseBind.progress.setVisibility(View.INVISIBLE);
                }


                @Override
                public void onFailure(Call<AccountResponse> call, Throwable t) {
                    Common.showToast(t.toString());
                    baseBind.progress.setVisibility(View.INVISIBLE);
                }
            });
        }, e -> {
            // 旧 Rx 链路失败只弹 toast、进度条会一直转；现在顺手收掉
            ErrorCtrl.handleError(e);
            baseBind.progress.setVisibility(View.INVISIBLE);
        });
    }


    @Override
    public void invoke(Preset preset) {
        baseBind.address.setAdapter(new ArrayAdapter<>(mContext, R.layout.spinner_item, preset.getProfile_presets().getAddresses()));
        baseBind.address.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (preset.getProfile_presets().getAddresses().get(position).getIs_global()) {
                    baseBind.countryLl.setVisibility(View.VISIBLE);
                    isGlobal = true;
                } else {
                    baseBind.countryLl.setVisibility(View.GONE);
                    isGlobal = false;
                }
                address = String.valueOf(preset.getProfile_presets().getAddresses().get(position).getId());
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {

            }
        });

        baseBind.country.setAdapter(new ArrayAdapter<>(mContext, R.layout.spinner_item, preset.getProfile_presets().getCountries()));
        baseBind.country.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                country = nonNull(preset.getProfile_presets().getCountries().get(position).getCode());
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {

            }
        });

        baseBind.job.setAdapter(new ArrayAdapter<>(mContext, R.layout.spinner_item, preset.getProfile_presets().getJobs()));
        baseBind.job.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                job = String.valueOf(preset.getProfile_presets().getJobs().get(position).getId());
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {

            }
        });
        List<String> sexList = new ArrayList<>();
        sexList.add("未选择");
        sexList.add("男性");
        sexList.add("女性");
        baseBind.sex.setAdapter(new ArrayAdapter<>(mContext, R.layout.spinner_item, sexList));
        baseBind.sex.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position == 0) {
                    sex = "unknown";
                } else if (position == 1) {
                    sex = "male";
                } else if (position == 2) {
                    sex = "female";
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {

            }
        });


        //加载预设信息
        LegacyApiCalls.getUserDetailV2(this, SessionManager.INSTANCE.getLoggedInUid(), user -> {
            for (int i = 0; i < preset.getProfile_presets().getAddresses().size(); i++) {
                if (user.getProfile().getAddress_id() == preset.getProfile_presets().getAddresses().get(i).getId()) {
                    baseBind.address.setSelection(i);
                    if (preset.getProfile_presets().getAddresses().get(i).getIs_global()) {
                        for (int j = 0; j < preset.getProfile_presets().getCountries().size(); j++) {
                            if (!TextUtils.isEmpty(user.getProfile().getCountry_code())) {
                                if (user.getProfile().getCountry_code().equals(preset.getProfile_presets().getCountries().get(j).getCode())) {
                                    baseBind.country.setSelection(j);
                                }
                            }
                        }
                    }
                }
            }

            for (int i = 0; i < preset.getProfile_presets().getJobs().size(); i++) {
                if (user.getProfile().getJob_id() == preset.getProfile_presets().getJobs().get(i).getId()) {
                    baseBind.job.setSelection(i);
                }
            }

            if ("male".equals(user.getProfile().getGender())) {
                baseBind.sex.setSelection(1);
            } else if ("female".equals(user.getProfile().getGender())) {
                baseBind.sex.setSelection(2);
            } else {
                baseBind.sex.setSelection(0);
            }

            baseBind.userName.setText(user.getUser().getName());
            baseBind.webpage.setText(user.getProfile().getWebpage());
            baseBind.twitter.setText(user.getProfile().getTwitter_account());
            baseBind.comment.setText(user.getUser().getComment());
            birthday = nonNull(user.getProfile().getBirth());
            baseBind.birthday.setText(birthday);

            // 生日设置
            baseBind.birthdayArea.setOnClickListener(v -> {
                LocalDate initialDate = null;
                if (!TextUtils.isEmpty(birthday)) {
                    try {
                        initialDate = LocalDate.parse(birthday);
                    } catch (Exception ignored) {
                    }
                }
                LocalDate now = LocalDate.now();
                if (initialDate == null) {
                    initialDate = now.minusYears(18).withMonth(1).withDayOfMonth(1);
                }
                LocalDate minDate = now.minusYears(100).withMonth(1).withDayOfMonth(1);

                ShaftDatePicker.show(
                        getParentFragmentManager(),
                        "DatePickerDialog",
                        getString(R.string.string_412),
                        0,
                        initialDate,
                        minDate,
                        now,
                        pickedDate -> {
                            birthday = pickedDate.toString();
                            baseBind.birthday.setText(birthday);
                        }
                );
            });
        });
    }

    @NonNull
    static List<MultipartBody.Part> buildProfileFormParts(
            @Nullable String sex,
            @Nullable String address,
            @Nullable String country,
            boolean isGlobal,
            @Nullable String job,
            @Nullable String userName,
            @Nullable String webpage,
            @Nullable String twitter,
            @Nullable String comment,
            @Nullable String birthday
    ) {
        List<MultipartBody.Part> parts = new ArrayList<>(9);
        parts.add(MultipartBody.Part.createFormData("gender", nonNull(sex)));
        parts.add(MultipartBody.Part.createFormData("address", nonNull(address)));
        if (isGlobal) {
            parts.add(MultipartBody.Part.createFormData("country", nonNull(country)));
        }
        parts.add(MultipartBody.Part.createFormData("job", nonNull(job)));
        parts.add(MultipartBody.Part.createFormData("user_name", nonNull(userName)));
        parts.add(MultipartBody.Part.createFormData("webpage", nonNull(webpage)));
        parts.add(MultipartBody.Part.createFormData("twitter", nonNull(twitter)));
        parts.add(MultipartBody.Part.createFormData("comment", nonNull(comment)));
        parts.add(MultipartBody.Part.createFormData("birthday", nonNull(birthday)));
        return parts;
    }

    @NonNull
    private static String nonNull(@Nullable String value) {
        return value != null ? value : "";
    }

    private String sex = "", address = "", job = "", country = "", birthday = "";
    private boolean isGlobal = false;
    private final boolean isDeleteProfileImage = false;
}
