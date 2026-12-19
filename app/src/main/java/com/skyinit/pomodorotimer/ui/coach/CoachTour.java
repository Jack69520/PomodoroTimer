package com.skyinit.pomodorotimer.ui.coach;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.IdRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.core.content.ContextCompat;

import com.skyinit.pomodorotimer.R;

import java.util.List;

/**
 * 真实界面高亮引导：整屏遮罩 + 目标控件挖洞 + 气泡说明，逐步推进。
 * 覆盖层挂在 android.R.id.content 上，因此不受 Fragment 切换影响；
 * 目标控件找不到时有限重试，仍找不到则跳过该步。
 */
public final class CoachTour {

    private static final Object OVERLAY_TAG = "coach_mark_overlay";
    private static final int MAX_FIND_ATTEMPTS = 14;
    private static final long FIND_INTERVAL_MS = 200L;
    private static final int HOLE_PADDING_DP = 6;
    private static final int HOLE_RADIUS_DP = 12;
    private static final int BUBBLE_GAP_DP = 12;
    private static final int EDGE_MARGIN_DP = 16;
    private static final int MIN_HOLE_SIZE_DP = 24;
    private static final int RING_WIDTH_DP = 2;
    private static final int SCRIM_COLOR = 0x99000000;

    private CoachTour() {
    }

    /** 单个引导步骤：锚定当前界面中的真实控件。 */
    public static final class Step {
        @IdRes
        public final int targetId;
        /** 主目标不可见时的备选控件（如空态文案代替空列表），0 表示无备选。 */
        @IdRes
        public final int fallbackTargetId;
        @StringRes
        public final int titleRes;
        @StringRes
        public final int bodyRes;

        public Step(@IdRes int targetId, @StringRes int titleRes, @StringRes int bodyRes) {
            this(targetId, 0, titleRes, bodyRes);
        }

        public Step(@IdRes int targetId,
                    @IdRes int fallbackTargetId,
                    @StringRes int titleRes,
                    @StringRes int bodyRes) {
            this.targetId = targetId;
            this.fallbackTargetId = fallbackTargetId;
            this.titleRes = titleRes;
            this.bodyRes = bodyRes;
        }
    }

    public static void start(@NonNull Activity activity,
                             @NonNull List<Step> steps,
                             @Nullable Runnable onFinished) {
        if (activity.isFinishing() || activity.isDestroyed() || steps.isEmpty()) {
            return;
        }
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content == null) {
            return;
        }
        if (content.findViewWithTag(OVERLAY_TAG) != null) {
            return;
        }
        CoachMarkView overlay = new CoachMarkView(activity, steps, onFinished);
        overlay.setTag(OVERLAY_TAG);
        content.addView(overlay, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overlay.begin();
    }

    private static final class CoachMarkView extends FrameLayout {

        private final Activity activity;
        private final List<Step> steps;
        private final Runnable onFinished;
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final Paint scrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF hole = new RectF();
        private final Path scrimPath = new Path();

        private View bubble;
        private TextView title;
        private TextView body;
        private TextView action;
        private int index = -1;
        private int findAttempts;
        private boolean finished;

        CoachMarkView(@NonNull Activity activity,
                      @NonNull List<Step> steps,
                      @Nullable Runnable onFinished) {
            super(activity);
            this.activity = activity;
            this.steps = steps;
            this.onFinished = onFinished;

            setClickable(true);
            setFocusable(true);

            scrimPaint.setColor(SCRIM_COLOR);
            scrimPaint.setStyle(Paint.Style.FILL);

            int ringWidth = dp(RING_WIDTH_DP);
            ringPaint.setColor(ContextCompat.getColor(activity, R.color.brand));
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(ringWidth);

            inflate(getContext(), R.layout.view_coach_bubble, this);
            bubble = getChildAt(getChildCount() - 1);
            title = bubble.findViewById(R.id.coach_bubble_title);
            body = bubble.findViewById(R.id.coach_bubble_body);
            action = bubble.findViewById(R.id.coach_action);
            TextView skip = bubble.findViewById(R.id.coach_skip);

            action.setOnClickListener(v -> {
                if (finished) {
                    return;
                }
                if (index >= steps.size() - 1) {
                    finish();
                } else {
                    showStep(index + 1);
                }
            });
            skip.setOnClickListener(v -> finish());
        }

        void begin() {
            showStep(0);
        }

        private void showStep(int stepIndex) {
            if (finished) {
                return;
            }
            if (stepIndex >= steps.size()) {
                finish();
                return;
            }
            index = stepIndex;
            Step step = steps.get(stepIndex);
            title.setText(step.titleRes);
            body.setText(step.bodyRes);
            action.setText(stepIndex == steps.size() - 1
                    ? R.string.coach_finish : R.string.coach_next);
            // 定位成功前不展示气泡，避免停在默认位置
            bubble.setVisibility(INVISIBLE);
            findAttempts = 0;
            locate(step);
        }

        /** 有限重试查找目标（Fragment/Toolbar 菜单可能异步就绪），超限跳过该步。 */
        private void locate(@NonNull Step step) {
            if (finished || steps.get(index) != step) {
                return;
            }
            View target = findReadyTarget(step);
            // 覆盖层尚未完成布局时不能计算挖洞位置，同样走重试
            boolean ready = target != null && getWidth() > 0 && getHeight() > 0;
            if (!ready) {
                if (++findAttempts > MAX_FIND_ATTEMPTS) {
                    showStep(index + 1);
                    return;
                }
                handler.postDelayed(() -> locate(step), FIND_INTERVAL_MS);
                return;
            }

            int[] targetLoc = new int[2];
            int[] selfLoc = new int[2];
            target.getLocationOnScreen(targetLoc);
            getLocationOnScreen(selfLoc);
            float pad = dp(HOLE_PADDING_DP);
            float left = targetLoc[0] - selfLoc[0] - pad;
            float top = targetLoc[1] - selfLoc[1] - pad;
            float right = left + target.getWidth() + pad * 2;
            float bottom = top + target.getHeight() + pad * 2;

            float minSize = dp(MIN_HOLE_SIZE_DP);
            if (right - left < minSize) {
                float grow = (minSize - (right - left)) / 2f;
                left -= grow;
                right += grow;
            }
            if (bottom - top < minSize) {
                float grow = (minSize - (bottom - top)) / 2f;
                top -= grow;
                bottom += grow;
            }
            hole.set(
                    clamp(left, 2f, getWidth() - 2f),
                    clamp(top, 2f, getHeight() - 2f),
                    clamp(right, 2f, getWidth() - 2f),
                    clamp(bottom, 2f, getHeight() - 2f));
            if (hole.width() <= 4f || hole.height() <= 4f) {
                // 目标完全不在可视区域：跳过
                showStep(index + 1);
                return;
            }
            positionBubble();
            bubble.setVisibility(VISIBLE);
            invalidate();
        }

        /** 主目标不可见时尝试备选控件（如空列表的空态文案）。 */
        @Nullable
        private View findReadyTarget(@NonNull Step step) {
            View target = readyView(activity.findViewById(step.targetId));
            if (target != null) {
                return target;
            }
            if (step.fallbackTargetId != 0) {
                return readyView(activity.findViewById(step.fallbackTargetId));
            }
            return null;
        }

        @Nullable
        private static View readyView(@Nullable View view) {
            if (view == null || !view.isShown() || view.getWidth() <= 0 || view.getHeight() <= 0) {
                return null;
            }
            return view;
        }

        private void positionBubble() {
            if (bubble == null || getWidth() == 0) {
                return;
            }
            int edge = dp(EDGE_MARGIN_DP);
            int maxWidth = getWidth() - edge * 2;
            bubble.measure(
                    MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int bw = bubble.getMeasuredWidth();
            int bh = bubble.getMeasuredHeight();

            float x = clamp(hole.centerX() - bw / 2f, edge, getWidth() - edge - bw);
            float y = hole.bottom + dp(BUBBLE_GAP_DP);
            if (y + bh > getHeight() - edge) {
                y = hole.top - dp(BUBBLE_GAP_DP) - bh;
            }
            y = clamp(y, edge, Math.max(edge, getHeight() - edge - bh));

            LayoutParams lp = (LayoutParams) bubble.getLayoutParams();
            lp.width = bw;
            lp.height = LayoutParams.WRAP_CONTENT;
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.leftMargin = Math.round(x);
            lp.topMargin = Math.round(y);
            bubble.setLayoutParams(lp);
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            int radius = dp(HOLE_RADIUS_DP);
            scrimPath.reset();
            scrimPath.setFillType(Path.FillType.EVEN_ODD);
            scrimPath.addRect(0f, 0f, getWidth(), getHeight(), Path.Direction.CW);
            scrimPath.addRoundRect(hole, radius, radius, Path.Direction.CCW);
            canvas.drawPath(scrimPath, scrimPaint);
            if (!hole.isEmpty()) {
                canvas.drawRoundRect(hole, radius, radius, ringPaint);
            }
            super.dispatchDraw(canvas);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            // 遮罩区吞掉所有点击，引导只能通过气泡按钮推进/退出
            return true;
        }

        private void finish() {
            if (finished) {
                return;
            }
            finished = true;
            handler.removeCallbacksAndMessages(null);
            if (getParent() instanceof ViewGroup) {
                ((ViewGroup) getParent()).removeView(this);
            }
            if (onFinished != null) {
                onFinished.run();
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            handler.removeCallbacksAndMessages(null);
            super.onDetachedFromWindow();
        }

        private float clamp(float value, float min, float max) {
            return Math.max(min, Math.min(max, value));
        }

        private int dp(int value) {
            return Math.round(value * getResources().getDisplayMetrics().density);
        }
    }
}
