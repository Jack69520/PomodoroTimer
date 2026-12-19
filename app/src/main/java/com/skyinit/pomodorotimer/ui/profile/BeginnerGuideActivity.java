package com.skyinit.pomodorotimer.ui.profile;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.skyinit.pomodorotimer.MainActivity;
import com.skyinit.pomodorotimer.R;
import com.skyinit.pomodorotimer.ui.SubpageActivity;
import com.skyinit.pomodorotimer.util.FocusBlockNavigation;

/**
 * 新手指引页：六步分步卡片，从「我的」页随时可看。
 */
public class BeginnerGuideActivity extends SubpageActivity {

    private static final int STEP_CARD_GAP_DP = 10;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentWithSubpageChrome(R.layout.activity_guide, R.string.title_guide);

        LinearLayout container = findViewById(R.id.guide_container);
        if (container == null) {
            return;
        }
        buildGuide(container);
    }

    private void buildGuide(LinearLayout container) {
        LayoutInflater inflater = LayoutInflater.from(this);

        addCoachEntryButton(container);

        TextView intro = new TextView(this);
        intro.setText(R.string.guide_intro);
        intro.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        intro.setTextSize(14f);
        intro.setLineSpacing(dp(4), 1f);
        LinearLayout.LayoutParams introLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        introLp.bottomMargin = dp(14);
        container.addView(intro, introLp);

        int index = 0;
        for (GuideData.GuideStep step : GuideData.getSteps()) {
            View card = inflater.inflate(R.layout.item_guide_step, container, false);
            TextView number = card.findViewById(R.id.guide_step_number);
            TextView title = card.findViewById(R.id.guide_step_title);
            TextView body = card.findViewById(R.id.guide_step_body);

            number.setText(String.valueOf(index + 1));
            title.setText(step.titleRes);
            body.setText(step.bodyRes);

            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            if (index > 0) {
                cardLp.topMargin = dp(STEP_CARD_GAP_DP);
            }
            container.addView(card, cardLp);
            index++;
        }

        TextView footer = new TextView(this);
        footer.setText(R.string.guide_footer);
        footer.setTextColor(ContextCompat.getColor(this, R.color.text_hint));
        footer.setTextSize(13f);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = dp(16);
        container.addView(footer, footerLp);
    }

    /** 跳回主界面首页并启动真实控件高亮引导。 */
    private void addCoachEntryButton(LinearLayout container) {
        MaterialButton entry = new MaterialButton(this);
        entry.setText(R.string.coach_entry_button);
        entry.setStateListAnimator(null);
        entry.setCornerRadius(dp(14));
        entry.setInsetTop(0);
        entry.setInsetBottom(0);
        entry.setMinHeight(dp(48));
        entry.setTextSize(15);
        entry.setAllCaps(false);
        entry.setBackgroundTintList(
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.brand)));
        entry.setTextColor(ContextCompat.getColor(this, R.color.on_brand));
        entry.setOnClickListener(v -> {
            Intent intent = new Intent(this, MainActivity.class);
            intent.putExtra(MainActivity.EXTRA_START_COACH, true);
            intent.putExtra(FocusBlockNavigation.EXTRA_NAV_DESTINATION, R.id.nav_home);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
            finish();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        container.addView(entry, lp);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
