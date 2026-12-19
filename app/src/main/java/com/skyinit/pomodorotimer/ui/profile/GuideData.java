package com.skyinit.pomodorotimer.ui.profile;

import androidx.annotation.StringRes;

import com.skyinit.pomodorotimer.R;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 新手指引分步内容定义，供 {@link BeginnerGuideActivity} 动态构建界面。
 */
public final class GuideData {

    public static final class GuideStep {
        @StringRes
        public final int titleRes;
        @StringRes
        public final int bodyRes;

        public GuideStep(@StringRes int titleRes, @StringRes int bodyRes) {
            this.titleRes = titleRes;
            this.bodyRes = bodyRes;
        }
    }

    private GuideData() {
    }

    public static List<GuideStep> getSteps() {
        return Collections.unmodifiableList(Arrays.asList(
                new GuideStep(R.string.guide_step1_title, R.string.guide_step1_body),
                new GuideStep(R.string.guide_step2_title, R.string.guide_step2_body),
                new GuideStep(R.string.guide_step3_title, R.string.guide_step3_body),
                new GuideStep(R.string.guide_step4_title, R.string.guide_step4_body),
                new GuideStep(R.string.guide_step5_title, R.string.guide_step5_body),
                new GuideStep(R.string.guide_step6_title, R.string.guide_step6_body)
        ));
    }
}
