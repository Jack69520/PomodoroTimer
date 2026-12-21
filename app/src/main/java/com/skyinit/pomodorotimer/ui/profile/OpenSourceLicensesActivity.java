package com.skyinit.pomodorotimer.ui.profile;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.MenuItem;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.skyinit.pomodorotimer.R;
import com.skyinit.pomodorotimer.ui.SubpageActivity;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class OpenSourceLicensesActivity extends SubpageActivity {
    private static final String TAG = "OpenSourceLicenses";
    private static final String APP_LICENSE_ASSET = "apache_license_2.0.txt";
    private static final String APACHE_LICENSE_URL = "https://www.apache.org/licenses/LICENSE-2.0";

    private enum ComponentLicense {
        APACHE_2_0("Apache-2.0");

        final String spdxId;

        ComponentLicense(String spdxId) {
            this.spdxId = spdxId;
        }
    }

    private static final class OpenSourceLibrary {
        final String name;
        final String projectUrl;
        final ComponentLicense license;

        OpenSourceLibrary(String name, String projectUrl, ComponentLicense license) {
            this.name = name;
            this.projectUrl = projectUrl;
            this.license = license;
        }
    }

    /**
     * 与 app/build.gradle.kts 中的直接运行时依赖保持同步，按实际版本核对许可证。
     * Keep this in sync with the direct runtime dependencies in app/build.gradle.kts and
     * verify each license against the version in use.
     */
    private static final OpenSourceLibrary[] DIRECT_DEPENDENCIES = {
            new OpenSourceLibrary(
                    "AndroidX AppCompat",
                    "https://github.com/androidx/androidx/tree/androidx-main/appcompat",
                    ComponentLicense.APACHE_2_0),
            new OpenSourceLibrary(
                    "Material Components",
                    "https://github.com/material-components/material-components-android",
                    ComponentLicense.APACHE_2_0),
            new OpenSourceLibrary(
                    "AndroidX ConstraintLayout",
                    "https://github.com/androidx/constraintlayout",
                    ComponentLicense.APACHE_2_0),
            new OpenSourceLibrary(
                    "AndroidX Navigation (Fragment)",
                    "https://github.com/androidx/androidx/tree/androidx-main/navigation",
                    ComponentLicense.APACHE_2_0),
            new OpenSourceLibrary(
                    "AndroidX Navigation (UI)",
                    "https://github.com/androidx/androidx/tree/androidx-main/navigation",
                    ComponentLicense.APACHE_2_0),
            new OpenSourceLibrary(
                    "AndroidX Lifecycle (LiveData)",
                    "https://github.com/androidx/androidx/tree/androidx-main/lifecycle",
                    ComponentLicense.APACHE_2_0),
            new OpenSourceLibrary(
                    "AndroidX Lifecycle (ViewModel)",
                    "https://github.com/androidx/androidx/tree/androidx-main/lifecycle",
                    ComponentLicense.APACHE_2_0),
            new OpenSourceLibrary(
                    "AndroidX Room",
                    "https://github.com/androidx/androidx/tree/androidx-main/room",
                    ComponentLicense.APACHE_2_0),
            new OpenSourceLibrary(
                    "AndroidX Core",
                    "https://github.com/androidx/androidx/tree/androidx-main/core",
                    ComponentLicense.APACHE_2_0),
            new OpenSourceLibrary(
                    "AndroidX Activity",
                    "https://github.com/androidx/androidx/tree/androidx-main/activity",
                    ComponentLicense.APACHE_2_0),
            new OpenSourceLibrary(
                    "MPAndroidChart",
                    "https://github.com/PhilJay/MPAndroidChart",
                    ComponentLicense.APACHE_2_0),
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentWithSubpageChrome(R.layout.activity_open_source_licenses, R.string.title_open_source_licenses);

        bindComponentList(findViewById(R.id.open_source_components));
        LinearLayout documents = findViewById(R.id.open_source_documents);
        documents.addView(createBrowserRow(documents, getString(R.string.open_source_apache_official),
                APACHE_LICENSE_URL));
        bindAppLicense();
    }

    private void bindComponentList(LinearLayout container) {
        Map<ComponentLicense, List<OpenSourceLibrary>> groups = new LinkedHashMap<>();
        for (OpenSourceLibrary library : DIRECT_DEPENDENCIES) {
            groups.computeIfAbsent(library.license, key -> new ArrayList<>()).add(library);
        }

        // 混用许可证时才显示分组标题；新增许可证时仍需随包保留其正文及适用的 NOTICE。
        // Show headings only for mixed licenses. Bundle new license texts and applicable notices separately.
        boolean showHeadings = groups.size() > 1;
        boolean firstGroup = true;
        for (Map.Entry<ComponentLicense, List<OpenSourceLibrary>> entry : groups.entrySet()) {
            if (showHeadings) {
                TextView heading = new TextView(this, null, 0, R.style.SettingsSectionLabel);
                heading.setText(entry.getKey().spdxId);
                heading.setAccessibilityHeading(true);
                LinearLayout.LayoutParams params = newColumnItemParams();
                if (!firstGroup) {
                    params.topMargin = dpToPx(12);
                }
                container.addView(heading, params);
            }

            LinearLayout group = new LinearLayout(this, null, 0, R.style.OpenSourceComponentGroup);
            container.addView(group, newColumnItemParams());
            int verticalPadding = dpToPx(10);
            int minRowHeight = dpToPx(45);
            for (OpenSourceLibrary library : entry.getValue()) {
                View row = createBrowserRow(group, library.name, library.projectUrl);
                // 使用最小高度而非固定高度，让长名称在大字号下也能换行。
                // Use a minimum height so long names can still wrap at larger font sizes.
                row.setMinimumHeight(minRowHeight);
                row.setPaddingRelative(row.getPaddingStart(), verticalPadding,
                        row.getPaddingEnd(), verticalPadding);
                group.addView(row);
            }
            firstGroup = false;
        }
    }

    private int dpToPx(int dp) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                dp, getResources().getDisplayMetrics()));
    }

    private LinearLayout.LayoutParams newColumnItemParams() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private View createBrowserRow(LinearLayout parent, String label, String url) {
        View row = getLayoutInflater().inflate(R.layout.item_open_source_link, parent, false);
        TextView title = row.findViewById(R.id.open_source_link_title);
        title.setText(label);
        row.setContentDescription(getString(R.string.open_source_open_in_browser, label));
        row.setOnClickListener(v -> openInBrowser(label, url));
        return row;
    }

    private void openInBrowser(String label, String url) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE);
        // 用不含域名的 HTTPS 选择器匹配浏览器，避免被应用链接接管。
        // Match browsers with a hostless HTTPS selector so app links do not intercept the URL.
        intent.setSelector(new Intent(Intent.ACTION_VIEW, Uri.parse("https:"))
                .addCategory(Intent.CATEGORY_BROWSABLE));
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException ignored) {
            new MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Pomodoro_MaterialAlertDialog)
                    .setTitle(R.string.about_browser_unavailable)
                    .setMessage(url)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.about_copy_link, (dialog, which) -> copyLink(label, url))
                    .show();
        }
    }

    private void copyLink(String label, String url) {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText(label, url));
        // Android 13 起由系统提示复制结果，避免重复通知。
        // Android 13 and later show system clipboard feedback; avoid a duplicate toast.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, R.string.about_link_copied, Toast.LENGTH_SHORT).show();
        }
    }

    private void bindAppLicense() {
        TextView content = findViewById(R.id.tv_apache_license_content);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getAssets().open(APP_LICENSE_ASSET), StandardCharsets.UTF_8))) {
            StringBuilder text = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                // 去掉纯文本缩进，让窄屏自然换行；保留原文和段落，不修改许可证文件。
                // Strip plain-text indentation for narrow screens without changing the wording, paragraphs, or asset.
                text.append(line.trim()).append('\n');
            }
            content.setText(text.toString().trim());
        } catch (IOException e) {
            Log.w(TAG, "Unable to read the bundled app license", e);
            content.setText(R.string.open_source_license_load_failed);
        }
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
    }
}
