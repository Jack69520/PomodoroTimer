package com.skyinit.pomodorotimer.ui.home.recovery;

import android.content.Intent;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.fragment.app.FragmentActivity;
import androidx.lifecycle.ViewModelProvider;

import com.skyinit.pomodorotimer.App;
import com.skyinit.pomodorotimer.MainActivity;
import com.skyinit.pomodorotimer.R;
import com.skyinit.pomodorotimer.domain.timer.RecoveryDecision;
import com.skyinit.pomodorotimer.ui.common.ModernPromptDialog;
import com.skyinit.pomodorotimer.ui.home.TimerActivity;
import com.skyinit.pomodorotimer.service.TimerService;
import com.skyinit.pomodorotimer.service.TimerServiceLauncher;
import com.skyinit.pomodorotimer.util.ExactAlarmPermissionHelper;

/**
 * 将 {@link SessionRecoveryViewModel} 绑定到 Activity：强制进计时页 + 现代化结果弹窗。
 */
public final class SessionRecoveryController {

    private SessionRecoveryController() {
    }

    /**
     * 主界面绑定：每个 Activity 实例都订阅副作用并挂载未读结果监听；启动评估在 ViewModel 生命周期内只做一次。
     * Main screen: every Activity instance observes effects and watches unread results; startup
     * evaluation runs once per ViewModel.
     */
    public static void bind(@NonNull FragmentActivity activity) {
        SessionRecoveryViewModel vm = new ViewModelProvider(activity).get(SessionRecoveryViewModel.class);
        attach(activity, vm);
        if (vm.markControllerBound()) {
            vm.dispatch(SessionRecoveryIntent.EVALUATE_STARTUP);
        }
    }

    /**
     * 计时页绑定：不做启动评估（由主界面负责），只在本页可见时展示未读结果。
     * 例如用户正看着计时页时暂停超时，结果在本页立即展示并消费，之后不会在主界面再弹一次。
     * <p>
     * Timer page: no startup evaluation; only presents unread results while visible, e.g. a pause
     * timeout that happens while the user is watching is shown here once and never again.
     */
    public static void bindUnreadOnly(@NonNull FragmentActivity activity) {
        SessionRecoveryViewModel vm = new ViewModelProvider(activity).get(SessionRecoveryViewModel.class);
        vm.markStartupHandledElsewhere();
        attach(activity, vm);
    }

    private static void attach(@NonNull FragmentActivity activity, @NonNull SessionRecoveryViewModel vm) {
        vm.getEffect().observe(activity, effect -> {
            if (effect == null) {
                return;
            }
            switch (effect) {
                case FORCE_OPEN_TIMER:
                    openTimer(activity, false);
                    break;
                case START_NEW_ROUND_TIMER:
                    openTimer(activity, true);
                    break;
                case OPEN_HOME_FOR_DURATION_EDIT:
                    openHome(activity);
                    break;
                case SHOW_RESULT_DIALOG:
                    showResultDialog(activity, vm);
                    break;
                case SHOW_DISCARD_TOAST:
                    Toast.makeText(activity, R.string.recovery_toast_session_invalid, Toast.LENGTH_SHORT).show();
                    break;
                case SHOW_RESTORE_FAILED_TOAST:
                    Toast.makeText(activity, R.string.recovery_toast_restore_failed, Toast.LENGTH_SHORT).show();
                    break;
                case SHOW_BREAK_ENDED_TOAST:
                    Toast.makeText(activity, R.string.recovery_toast_break_ended, Toast.LENGTH_SHORT).show();
                    break;
                case SHOW_EXACT_ALARM_HINT:
                    ExactAlarmPermissionHelper.maybeShowInAppDialog(activity);
                    break;
                default:
                    break;
            }
            vm.consumeEffect();
        });

        activity.getLifecycle().addObserver(new UnreadResultWatcher(activity,
                () -> vm.dispatch(SessionRecoveryIntent.RECHECK_UNREAD)));

        // 宿主重建时旧弹窗随旧窗口消失，而结果已被消费：补显一次，避免结果丢失且界面卡在 blocking。
        // On host re-creation the old dialog died with its window while the result was already
        // consumed: show it again so it is neither lost nor left blocking.
        SessionRecoveryUiState state = vm.getUiState().getValue();
        if (state != null && state.phase == SessionRecoveryUiState.Phase.RESULT
                && vm.getEffect().getValue() == null) {
            showResultDialog(activity, vm);
        }
    }

    /** Service 已连接时，若仍在等待则重试评估。 */
    public static void onServiceReady(@NonNull FragmentActivity activity) {
        SessionRecoveryViewModel vm = new ViewModelProvider(activity).get(SessionRecoveryViewModel.class);
        vm.dispatch(SessionRecoveryIntent.SERVICE_READY);
    }

    public static boolean isBlockingShortcuts(@NonNull FragmentActivity activity) {
        SessionRecoveryViewModel vm = new ViewModelProvider(activity).get(SessionRecoveryViewModel.class);
        return vm.isBlockingShortcuts();
    }

    private static void openTimer(FragmentActivity activity, boolean autoStart) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (activity instanceof TimerActivity) {
            // 已在计时页：无需再打开；"开始新一轮"直接投递开始指令（Service 自身会忽略重复开始）。
            // Already on the timer page: just deliver START for "start new round".
            if (autoStart) {
                TimerServiceLauncher.deliverAction(activity, TimerService.ACTION_START);
            }
            return;
        }
        Intent intent = new Intent(activity, TimerActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (autoStart) {
            intent.putExtra("start", true);
        }
        activity.startActivity(intent);
    }

    private static void openHome(FragmentActivity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (activity instanceof MainActivity) {
            return;
        }
        Intent home = new Intent(activity, MainActivity.class);
        home.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        activity.startActivity(home);
    }

    private static void showResultDialog(FragmentActivity activity, SessionRecoveryViewModel vm) {
        SessionRecoveryUiState state = vm.getUiState().getValue();
        if (state == null || state.phase != SessionRecoveryUiState.Phase.RESULT) {
            return;
        }
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }

        RecoveryDecision.ResultKind kind = state.resultKind;
        ModernPromptDialog.Builder builder = ModernPromptDialog.builder(activity)
                .cancelable(false);

        switch (kind) {
            case BREAK_STARTED:
                builder.icon(R.drawable.ic_timer)
                        .accent(ModernPromptDialog.Accent.SUCCESS)
                        .title(R.string.recovery_result_title_break)
                        .message(R.string.recovery_result_message_break)
                        .primary(R.string.recovery_result_view_break, () ->
                                vm.dispatch(SessionRecoveryIntent.OPEN_TIMER))
                        .secondary(R.string.recovery_result_later, () ->
                                vm.dispatch(SessionRecoveryIntent.DISMISS));
                break;
            case FAILED_TIMEOUT:
                builder.icon(R.drawable.ic_timer)
                        .accent(ModernPromptDialog.Accent.DANGER)
                        .title(R.string.recovery_result_title_failed)
                        .message(R.string.recovery_result_message_failed)
                        .primaryDanger(R.string.recovery_result_dismiss, () ->
                                vm.dispatch(SessionRecoveryIntent.DISMISS));
                break;
            case EARLY_ENDED:
                builder.icon(R.drawable.ic_timer)
                        .accent(ModernPromptDialog.Accent.SUCCESS)
                        .title(R.string.recovery_result_title_early_ended)
                        .message(R.string.recovery_result_message_early_ended)
                        .primary(R.string.recovery_result_dismiss, () ->
                                vm.dispatch(SessionRecoveryIntent.DISMISS));
                break;
            case DISCARDED_SHORT:
                builder.icon(R.drawable.ic_timer)
                        .accent(ModernPromptDialog.Accent.BRAND)
                        .title(R.string.recovery_result_title_discarded_short)
                        .message(R.string.recovery_result_message_discarded_short)
                        .primary(R.string.recovery_result_dismiss, () ->
                                vm.dispatch(SessionRecoveryIntent.DISMISS));
                break;
            case COMPLETED:
            default:
                int defaultMinutes = resolveDefaultStudyMinutes(activity);
                builder.icon(R.drawable.ic_timer)
                        .accent(ModernPromptDialog.Accent.SUCCESS)
                        .title(R.string.recovery_result_title_completed)
                        .message(activity.getString(
                                R.string.recovery_result_message_completed, defaultMinutes))
                        .primary(R.string.recovery_result_start_new, () ->
                                vm.dispatch(SessionRecoveryIntent.START_NEW_ROUND))
                        .secondary(R.string.recovery_result_edit_next_duration, () ->
                                vm.dispatch(SessionRecoveryIntent.EDIT_NEXT_DURATION))
                        .tertiary(R.string.recovery_result_dismiss, () ->
                                vm.dispatch(SessionRecoveryIntent.DISMISS));
                break;
        }
        builder.show();
    }

    private static int resolveDefaultStudyMinutes(FragmentActivity activity) {
        long ms = ((App) activity.getApplication()).getContainer()
                .getTimerSettingsRepository()
                .getDefaultStudyTimeMs();
        long minutes = Math.max(1L, Math.round(ms / 60_000.0));
        return (int) minutes;
    }
}
