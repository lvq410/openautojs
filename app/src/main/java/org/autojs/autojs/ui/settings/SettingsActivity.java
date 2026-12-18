package org.autojs.autojs.ui.settings;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.widget.EditText;
import android.widget.Toast;

import androidx.appcompat.widget.Toolbar;
import androidx.core.util.Pair;
import androidx.fragment.app.DialogFragment;
import androidx.preference.EditTextPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import com.stardust.pio.PFiles;
import com.stardust.theme.app.ColorSelectActivity;
import com.stardust.theme.util.ListBuilder;
import com.stardust.util.MapBuilder;

import org.androidannotations.annotations.AfterViews;
import org.androidannotations.annotations.EActivity;
import org.openautojs.autojs.R;
import org.autojs.autojs.Pref;
import org.autojs.autojs.sync.HttpSyncService;
import org.autojs.autojs.ui.BaseActivity;
import org.autojs.autojs.ui.widget.CommonMarkdownView;
import org.autojs.autojs.vnc.VncService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import de.psdev.licensesdialog.LicenseResolver;
import de.psdev.licensesdialog.LicensesDialog;
import de.psdev.licensesdialog.licenses.License;

/**
 * Created by Stardust on 2017/2/2.
 * update by aaron 2022年1月16日
 */
@EActivity(R.layout.activity_settings)
public class SettingsActivity extends BaseActivity {

    private static final List<Pair<Integer, Integer>> COLOR_ITEMS = new ListBuilder<Pair<Integer, Integer>>()
            .add(new Pair<>(R.color.theme_color_red, R.string.theme_color_red))
            .add(new Pair<>(R.color.theme_color_pink, R.string.theme_color_pink))
            .add(new Pair<>(R.color.theme_color_purple, R.string.theme_color_purple))
            .add(new Pair<>(R.color.theme_color_dark_purple, R.string.theme_color_dark_purple))
            .add(new Pair<>(R.color.theme_color_indigo, R.string.theme_color_indigo))
            .add(new Pair<>(R.color.theme_color_blue, R.string.theme_color_blue))
            .add(new Pair<>(R.color.theme_color_light_blue, R.string.theme_color_light_blue))
            .add(new Pair<>(R.color.theme_color_blue_green, R.string.theme_color_blue_green))
            .add(new Pair<>(R.color.theme_color_cyan, R.string.theme_color_cyan))
            .add(new Pair<>(R.color.theme_color_green, R.string.theme_color_green))
            .add(new Pair<>(R.color.theme_color_light_green, R.string.theme_color_light_green))
            .add(new Pair<>(R.color.theme_color_yellow_green, R.string.theme_color_yellow_green))
            .add(new Pair<>(R.color.theme_color_yellow, R.string.theme_color_yellow))
            .add(new Pair<>(R.color.theme_color_amber, R.string.theme_color_amber))
            .add(new Pair<>(R.color.theme_color_orange, R.string.theme_color_orange))
            .add(new Pair<>(R.color.theme_color_dark_orange, R.string.theme_color_dark_orange))
            .add(new Pair<>(R.color.theme_color_brown, R.string.theme_color_brown))
            .add(new Pair<>(R.color.theme_color_gray, R.string.theme_color_gray))
            .add(new Pair<>(R.color.theme_color_blue_gray, R.string.theme_color_blue_gray))
            .list();

    public static void selectThemeColor(Context context) {
        List<ColorSelectActivity.ColorItem> colorItems = new ArrayList<>(COLOR_ITEMS.size());
        for (Pair<Integer, Integer> item : COLOR_ITEMS) {
            colorItems.add(new ColorSelectActivity.ColorItem(context.getString(item.second),
                    context.getResources().getColor(item.first)));
        }
        ColorSelectActivity.startColorSelect(context, context.getString(R.string.mt_color_picker_title), colorItems);
    }

    @AfterViews
    void setUpUI() {
        setUpToolbar();
        getSupportFragmentManager().beginTransaction().replace(R.id.fragment_setting, new PreferenceFragment()).commit();
    }

    private void setUpToolbar() {
        Toolbar toolbar = $(R.id.toolbar);
        toolbar.setTitle(R.string.text_setting);
        setSupportActionBar(toolbar);
        getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        toolbar.setNavigationOnClickListener(v -> finish());
    }


    public static class PreferenceFragment extends PreferenceFragmentCompat {

        private Map<String, Runnable> ACTION_MAP;


        @Override
        public void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);

        }

        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            addPreferencesFromResource(R.xml.preferences);
            setUpVncPreferences();
            setUpHttpSyncPreferences();
        }

        private void setUpHttpSyncPreferences() {
            Preference portPref = findPreference(getString(R.string.key_http_sync_port));
            if (portPref instanceof EditTextPreference) {
                EditTextPreference port = (EditTextPreference) portPref;
                port.setText(String.valueOf(Pref.getHttpSyncPort()));
                port.setSummary(getString(R.string.summary_http_sync_port));
                port.setOnPreferenceChangeListener((preference, newValue) -> {
                    int value;
                    try {
                        value = Integer.parseInt(newValue.toString().trim());
                    } catch (Exception e) {
                        Toast.makeText(getActivity(), R.string.http_sync_port_invalid, Toast.LENGTH_SHORT).show();
                        return false;
                    }
                    if (value < 1024 || value > 65535) {
                        Toast.makeText(getActivity(), R.string.http_sync_port_invalid, Toast.LENGTH_SHORT).show();
                        return false;
                    }
                    Pref.setHttpSyncPort(value);
                    if (HttpSyncService.isRunning()) {
                        Toast.makeText(getActivity(),
                                R.string.http_sync_config_takes_effect_after_restart, Toast.LENGTH_LONG).show();
                    }
                    return true;
                });
            }
        }

        /**
         * 配置 VNC 相关偏好的取值映射与校验。
         *
         * EditTextPreference 内部按 String 存取，而 {@link Pref#getVncPort()} 用的是 int，
         * 两者需要在这里手工对齐：显示时把 int 转成 String，保存时校验并写回 int。
         *
         * 校验规则（与侧边栏原有的对话框保持一致）：
         *   - 密码不能为空。VNC 的 DES 认证对空密码会生成全 0 密钥，属 DES 弱密钥，
         *     部分 JCE 实现直接抛异常，会导致认证永远失败。
         *   - 端口 1024~65535。低于 1024 是系统保留端口，普通应用无法绑定。
         */
        private void setUpVncPreferences() {
            //密码：直接映射到 Pref 的读写方法
            Preference pwdPref = findPreference(getString(R.string.key_vnc_password));
            if (pwdPref instanceof EditTextPreference) {
                EditTextPreference pwd = (EditTextPreference) pwdPref;
                pwd.setText(Pref.getVncPassword());
                pwd.setSummary(getString(R.string.summary_vnc_password));
                pwd.setOnPreferenceChangeListener((preference, newValue) -> {
                    String value = newValue == null ? "" : newValue.toString().trim();
                    if (value.isEmpty()) {
                        Toast.makeText(getActivity(), R.string.vnc_password_required, Toast.LENGTH_SHORT).show();
                        return false;
                    }
                    Pref.setVncPassword(value);
                    return true;   //返回 true 让 Preference 自己更新界面上的值
                });
            }

            //端口：int <-> String
            Preference portPref = findPreference(getString(R.string.key_vnc_port));
            if (portPref instanceof EditTextPreference) {
                EditTextPreference port = (EditTextPreference) portPref;
                port.setText(String.valueOf(Pref.getVncPort()));
                port.setSummary(getString(R.string.summary_vnc_port));
                port.setOnPreferenceChangeListener((preference, newValue) -> {
                    int value;
                    try {
                        value = Integer.parseInt(newValue.toString().trim());
                    } catch (Exception e) {
                        Toast.makeText(getActivity(), R.string.vnc_port_invalid, Toast.LENGTH_SHORT).show();
                        return false;
                    }
                    if (value < 1024 || value > 65535) {
                        Toast.makeText(getActivity(), R.string.vnc_port_invalid, Toast.LENGTH_SHORT).show();
                        return false;
                    }
                    Pref.setVncPort(value);
                    //端口变更需要重启 VNC 服务才生效（ServerSocket 已按旧端口绑定）
                    if (VncService.isRunning()) {
                        Toast.makeText(getActivity(),
                                R.string.vnc_config_takes_effect_after_restart, Toast.LENGTH_LONG).show();
                    }
                    return true;
                });
            }

            //画质：点开弹一个输入框填 10~95
            Preference qualityPref = findPreference("vnc_jpeg_quality");
            if (qualityPref != null) {
                qualityPref.setSummary(getString(R.string.summary_vnc_jpeg_quality, Pref.getVncJpegQuality()));
                qualityPref.setOnPreferenceClickListener(preference -> {
                    showJpegQualityDialog();
                    return true;
                });
            }
        }

        /** 画质设置对话框：直接填数值，范围 10~95 */
        private void showJpegQualityDialog() {
            EditText input = new EditText(getActivity());
            input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            input.setText(String.valueOf(Pref.getVncJpegQuality()));
            new android.app.AlertDialog.Builder(getActivity())
                    .setTitle(R.string.text_vnc_jpeg_quality)
                    .setView(input)
                    .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                        try {
                            int value = Integer.parseInt(input.getText().toString().trim());
                            //JPEG 质量低于 10 画面糊到不可用，高于 95 带宽暴涨但画质提升有限
                            value = Math.max(10, Math.min(95, value));
                            Pref.setVncJpegQuality(value);
                            Preference p = findPreference("vnc_jpeg_quality");
                            if (p != null) {
                                p.setSummary(getString(R.string.summary_vnc_jpeg_quality, value));
                            }
                        } catch (Exception e) {
                            Toast.makeText(getActivity(), R.string.vnc_port_invalid, Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        }

        @Override
        public void onDisplayPreferenceDialog(Preference preference) {

            DialogFragment dialogFragment = null;
            if (preference instanceof ScriptDirPathPreference) {
                dialogFragment = ScriptDirPathPreferenceFragmentCompat.newInstance(preference.getKey());
            }
            if (dialogFragment != null) {
                dialogFragment.setTargetFragment(this, 1234);
                dialogFragment.show(this.getParentFragmentManager(), "androidx.preference.PreferenceFragment.DIALOG1");
            } else {
                super.onDisplayPreferenceDialog(preference);
            }

        }

        @Override
        public void onStart() {
            super.onStart();
            ACTION_MAP = new MapBuilder<String, Runnable>()
//                    .put(getString(R.string.text_theme_color), () -> selectThemeColor(getActivity()))
//                    .put(getString(R.string.text_check_for_updates), () -> new UpdateCheckDialog(getActivity()).show())
//                    .put(getString(R.string.text_issue_report), () -> startActivity(new Intent(getActivity(), IssueReporterActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
                    .put(getString(R.string.text_about_me_and_repo), () -> startActivity(new Intent(getActivity(), AboutActivity_.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
                    .put(getString(R.string.text_licenses), () -> showLicenseDialog())
                    .put(getString(R.string.text_licenses_other), () -> showLicenseDialog2())
                    .build();
        }


        @Override
        public boolean onPreferenceTreeClick(Preference preference) {
            Runnable action = ACTION_MAP.get(preference.getTitle().toString());
            if (action != null) {
                action.run();
                return true;
            } else {
                return super.onPreferenceTreeClick(preference);
            }
        }

        private void showLicenseDialog() {
            LicenseResolver.registerLicense(MozillaPublicLicense20.instance);
            new LicensesDialog.Builder(getActivity())
                    .setNotices(R.raw.licenses)
                    .setIncludeOwnLicense(true)
                    .build()
                    .show();
        }

        private void showLicenseDialog2() {
            new CommonMarkdownView.DialogBuilder(getActivity())
                    .padding(36, 0, 36, 0)
                    .markdown(PFiles.read(getResources().openRawResource(R.raw.licenses_other)))
                    .title(R.string.text_licenses_other)
                    .positiveText(R.string.ok)
                    .canceledOnTouchOutside(false)
                    .show();
        }

        public static class MozillaPublicLicense20 extends License {

            public static MozillaPublicLicense20 instance = new MozillaPublicLicense20();

            @Override
            public String getName() {
                return "Mozilla Public License 2.0";
            }

            @Override
            public String readSummaryTextFromResources(Context context) {
                return getContent(context, R.raw.mpl_20_summary);
            }

            @Override
            public String readFullTextFromResources(Context context) {
                return getContent(context, R.raw.mpl_20_full);
            }

            @Override
            public String getVersion() {
                return "2.0";
            }

            @Override
            public String getUrl() {
                return "https://www.mozilla.org/en-US/MPL/2.0/";
            }
        }

    }
}
