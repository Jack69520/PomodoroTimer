package com.skyinit.pomodorotimer.ui.profile;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Outline;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.skyinit.pomodorotimer.R;
import com.skyinit.pomodorotimer.ui.SubpageActivity;

public class AboutActivity extends SubpageActivity {
    private static final Uri GITHUB_REPOSITORY = Uri.parse("https://github.com/Jack69520/PomodoroTimer");
    private static final Uri GITHUB_ISSUES = GITHUB_REPOSITORY.buildUpon().appendPath("issues").build();
    private static final Uri GITHUB_RELEASES = GITHUB_REPOSITORY.buildUpon().appendPath("releases").build();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentWithSubpageChrome(R.layout.activity_about, R.string.title_about);

        applyRoundedSquareIconMask(findViewById(R.id.iv_app_icon));
        bindAppVersion();

        findViewById(R.id.row_github).setOnClickListener(
                v -> openInBrowser(GITHUB_REPOSITORY, R.string.about_github));
        findViewById(R.id.row_feedback).setOnClickListener(
                v -> openInBrowser(GITHUB_ISSUES, R.string.about_feedback));
        findViewById(R.id.row_check_updates).setOnClickListener(
                v -> openInBrowser(GITHUB_RELEASES, R.string.about_check_updates));
        findViewById(R.id.row_privacy_policy).setOnClickListener(
                v -> openLegalDocument(LegalDocumentActivity.TYPE_PRIVACY_POLICY));
        findViewById(R.id.row_user_agreement).setOnClickListener(
                v -> openLegalDocument(LegalDocumentActivity.TYPE_USER_AGREEMENT));
        findViewById(R.id.row_open_source_licenses).setOnClickListener(v -> {
            startActivity(new Intent(this, OpenSourceLicensesActivity.class));
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        });
    }

    private void bindAppVersion() {
        TextView appVersion = findViewById(R.id.tv_app_version);
        try {
            String versionName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            if (versionName != null && !versionName.isEmpty()) {
                appVersion.setText(getString(R.string.about_app_version, versionName));
                return;
            }
        } catch (PackageManager.NameNotFoundException ignored) {
            // 缺少版本信息时不影响下方入口。
            // Keep the links available even if version information is missing.
        }
        appVersion.setVisibility(View.GONE);
    }

    private void openInBrowser(Uri destination, @StringRes int labelRes) {
        Intent intent = new Intent(Intent.ACTION_VIEW, destination)
                .addCategory(Intent.CATEGORY_BROWSABLE);
        // 以通用 HTTPS 选择器匹配浏览器，避免 GitHub 应用链接接管。
        // Resolve using a generic HTTPS selector so GitHub App Links don't intercept the URL.
        intent.setSelector(new Intent(Intent.ACTION_VIEW, Uri.parse("https:"))
                .addCategory(Intent.CATEGORY_BROWSABLE));
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException ignored) {
            new MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Pomodoro_MaterialAlertDialog)
                    .setTitle(R.string.about_browser_unavailable)
                    .setMessage(destination.toString())
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.about_copy_link, (dialog, which) -> copyLink(destination, labelRes))
                    .show();
        }
    }

    private void copyLink(Uri destination, @StringRes int labelRes) {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(labelRes), destination.toString()));
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, R.string.about_link_copied, Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 主动对应用图标做圆角方形蒙版裁剪（约等于桌面自适应图标外观）。
     * Clip the app icon to a rounded square to approximate its adaptive launcher shape.
     */
    private void applyRoundedSquareIconMask(@NonNull ImageView icon) {
        icon.setClipToOutline(true);
        icon.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                int size = Math.min(view.getWidth(), view.getHeight());
                // 圆角半径约为边长 22%，贴近系统圆角方形图标蒙版。
                // A radius of roughly 22% of the side approximates the system mask.
                float radius = size * 0.22f;
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
    }

    private void openLegalDocument(String documentType) {
        Intent intent = new Intent(this, LegalDocumentActivity.class);
        intent.putExtra(LegalDocumentActivity.EXTRA_DOCUMENT_TYPE, documentType);
        startActivity(intent);
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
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
