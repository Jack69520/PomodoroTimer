package com.skyinit.pomodorotimer.ui.profile;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.ViewModelProvider;

import com.skyinit.pomodorotimer.App;
import com.skyinit.pomodorotimer.R;
import com.skyinit.pomodorotimer.domain.medal.Medal;
import com.skyinit.pomodorotimer.domain.medal.MedalProgress;
import com.skyinit.pomodorotimer.domain.medal.MedalReport;
import com.skyinit.pomodorotimer.ui.SubpageActivity;

/**
 * 「我的勋章」页：展示已解锁 / 未解锁勋章及进度。
 */
public class MedalActivity extends SubpageActivity {

    private static final int GRID_COLUMNS = 2;

    private MedalViewModel viewModel;
    private TextView summaryTitle;
    private LinearLayout grid;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentWithSubpageChrome(R.layout.activity_medals, R.string.title_medals);

        summaryTitle = findViewById(R.id.medal_summary_title);
        grid = findViewById(R.id.medal_grid);

        App app = (App) getApplication();
        viewModel = new ViewModelProvider(this, app.getContainer().getViewModelFactory())
                .get(MedalViewModel.class);
        viewModel.getReport().observe(this, this::render);
    }

    @Override
    protected void onResume() {
        super.onResume();
        viewModel.refresh();
    }

    private void render(@Nullable MedalReport report) {
        if (report == null) {
            return;
        }
        summaryTitle.setText(getString(R.string.medals_summary_format,
                report.unlockedCount(), report.totalCount()));

        grid.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(this);
        LinearLayout row = null;
        int index = 0;
        for (MedalProgress progress : report.medals) {
            if (index % GRID_COLUMNS == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setBaselineAligned(false);
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rowLp.topMargin = dp(12);
                grid.addView(row, rowLp);
            }
            View item = inflater.inflate(R.layout.item_medal, row, false);
            bindItem(item, progress);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (index % GRID_COLUMNS != 0) {
                lp.setMarginStart(dp(12));
            }
            row.addView(item, lp);
            index++;
        }
        if (row != null && index % GRID_COLUMNS != 0) {
            View spacer = new View(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, 1, 1f);
            lp.setMarginStart(dp(12));
            row.addView(spacer, lp);
        }
    }

    private void bindItem(View item, MedalProgress progress) {
        FrameLayout badge = item.findViewById(R.id.medal_badge_container);
        TextView icon = item.findViewById(R.id.medal_icon);
        TextView name = item.findViewById(R.id.medal_name);
        TextView desc = item.findViewById(R.id.medal_desc);
        ProgressBar bar = item.findViewById(R.id.medal_progress);
        TextView status = item.findViewById(R.id.medal_status);

        Medal medal = progress.medal;
        badge.setBackgroundResource(progress.unlocked
                ? R.drawable.bg_medal_badge : R.drawable.bg_medal_badge_locked);
        icon.setText(iconFor(medal));
        icon.setAlpha(progress.unlocked ? 1f : 0.35f);
        name.setText(nameRes(medal));
        desc.setText(descRes(medal));

        if (progress.unlocked) {
            bar.setProgress(100);
            status.setText(R.string.medals_unlocked);
            status.setTextColor(ContextCompat.getColor(this, R.color.brand));
        } else {
            int percent = progress.target > 0
                    ? (int) (progress.current * 100L / progress.target) : 0;
            bar.setProgress(Math.max(0, Math.min(100, percent)));
            status.setText(statusText(medal, progress));
            status.setTextColor(ContextCompat.getColor(this, R.color.text_hint));
        }
    }

    private CharSequence statusText(Medal medal, MedalProgress progress) {
        switch (medal) {
            case EARLY_BIRD:
            case NIGHT_OWL:
                return getString(R.string.medals_locked);
            case FOCUS_1_HOUR:
            case FOCUS_10_HOURS:
            case FOCUS_100_HOURS:
                return getString(R.string.medals_progress_minutes_format,
                        progress.current, progress.target);
            case STREAK_3:
            case STREAK_7:
            case STREAK_30:
                return getString(R.string.medals_progress_days_format,
                        progress.current, progress.target);
            default:
                return getString(R.string.medals_progress_format,
                        progress.current, progress.target);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static String iconFor(Medal medal) {
        switch (medal) {
            case FIRST_POMODORO:
            case POMODORO_10:
            case POMODORO_50:
            case POMODORO_100:
            case POMODORO_500:
                return "🍅";
            case FOCUS_1_HOUR:
            case FOCUS_10_HOURS:
            case FOCUS_100_HOURS:
                return "⏱️";
            case STREAK_3:
            case STREAK_7:
            case STREAK_30:
                return "🔥";
            case DAILY_8:
                return "⚡";
            case EARLY_BIRD:
                return "🌅";
            case NIGHT_OWL:
                return "🌙";
            default:
                return "🏅";
        }
    }

    @StringRes
    private static int nameRes(Medal medal) {
        switch (medal) {
            case FIRST_POMODORO:
                return R.string.medal_first_pomodoro_name;
            case POMODORO_10:
                return R.string.medal_pomodoro_10_name;
            case POMODORO_50:
                return R.string.medal_pomodoro_50_name;
            case POMODORO_100:
                return R.string.medal_pomodoro_100_name;
            case POMODORO_500:
                return R.string.medal_pomodoro_500_name;
            case FOCUS_1_HOUR:
                return R.string.medal_focus_1_hour_name;
            case FOCUS_10_HOURS:
                return R.string.medal_focus_10_hours_name;
            case FOCUS_100_HOURS:
                return R.string.medal_focus_100_hours_name;
            case STREAK_3:
                return R.string.medal_streak_3_name;
            case STREAK_7:
                return R.string.medal_streak_7_name;
            case STREAK_30:
                return R.string.medal_streak_30_name;
            case DAILY_8:
                return R.string.medal_daily_8_name;
            case EARLY_BIRD:
                return R.string.medal_early_bird_name;
            case NIGHT_OWL:
                return R.string.medal_night_owl_name;
            default:
                return R.string.title_medals;
        }
    }

    @StringRes
    private static int descRes(Medal medal) {
        switch (medal) {
            case FIRST_POMODORO:
                return R.string.medal_first_pomodoro_desc;
            case POMODORO_10:
                return R.string.medal_pomodoro_10_desc;
            case POMODORO_50:
                return R.string.medal_pomodoro_50_desc;
            case POMODORO_100:
                return R.string.medal_pomodoro_100_desc;
            case POMODORO_500:
                return R.string.medal_pomodoro_500_desc;
            case FOCUS_1_HOUR:
                return R.string.medal_focus_1_hour_desc;
            case FOCUS_10_HOURS:
                return R.string.medal_focus_10_hours_desc;
            case FOCUS_100_HOURS:
                return R.string.medal_focus_100_hours_desc;
            case STREAK_3:
                return R.string.medal_streak_3_desc;
            case STREAK_7:
                return R.string.medal_streak_7_desc;
            case STREAK_30:
                return R.string.medal_streak_30_desc;
            case DAILY_8:
                return R.string.medal_daily_8_desc;
            case EARLY_BIRD:
                return R.string.medal_early_bird_desc;
            case NIGHT_OWL:
                return R.string.medal_night_owl_desc;
            default:
                return R.string.title_medals;
        }
    }
}
