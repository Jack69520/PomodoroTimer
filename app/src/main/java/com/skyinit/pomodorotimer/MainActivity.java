package com.skyinit.pomodorotimer;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import com.skyinit.pomodorotimer.util.AppLog;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.PopupMenu;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import android.view.View;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import androidx.navigation.NavController;
import androidx.navigation.NavGraph;
import androidx.navigation.NavOptions;
import androidx.navigation.fragment.NavHostFragment;
import androidx.navigation.ui.NavigationUI;

import android.view.MenuItem;

import com.skyinit.pomodorotimer.data.repository.AppInitializationRepository;
import com.skyinit.pomodorotimer.data.repository.FirstRunRepository;
import com.skyinit.pomodorotimer.data.repository.PrivacyConsentRepository;
import com.skyinit.pomodorotimer.data.repository.SettingsManager;
import com.skyinit.pomodorotimer.ui.bootstrap.AppBootstrapViewModel;
import com.skyinit.pomodorotimer.ui.coach.CoachTour;
import com.skyinit.pomodorotimer.ui.consent.PrivacyConsentActivity;
import com.skyinit.pomodorotimer.ui.onboarding.FirstRunNavigator;
import com.skyinit.pomodorotimer.ui.account.ForcePasswordResetNavigator;
import com.skyinit.pomodorotimer.service.TimerService;
import com.skyinit.pomodorotimer.service.TimerServiceLauncher;
import com.skyinit.pomodorotimer.ui.auth.AuthGate;
import com.skyinit.pomodorotimer.ui.home.CollectionTodoEditActivity;
import com.skyinit.pomodorotimer.ui.home.HomeFragment;
import com.skyinit.pomodorotimer.ui.home.recovery.SessionRecoveryController;
import com.skyinit.pomodorotimer.ui.home.SimpleTodoEditActivity;
import com.skyinit.pomodorotimer.ui.profile.ProfileFragment;
import com.skyinit.pomodorotimer.ui.ringtone.CustomRingtoneAccessController;
import com.skyinit.pomodorotimer.ui.home.TimerActivity;
import com.skyinit.pomodorotimer.util.ColorContrastUtils;
import com.skyinit.pomodorotimer.util.AppBlockingEnabler;
import com.skyinit.pomodorotimer.util.ExactAlarmPermissionHelper;
import com.skyinit.pomodorotimer.util.StandaloneBlockingReconciler;
import com.skyinit.pomodorotimer.util.FocusBlockNavigation;
import com.skyinit.pomodorotimer.util.ShortcutActions;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomnavigation.BottomNavigationView;

/**
 * 主界面壳 Activity：底部四 Tab 导航（首页 / 统计 / 日历 / 我的），
 * 统一管理 Toolbar 样式、权限申请、桌面快捷方式入口，并绑定 {@link TimerService}。
 * <p>
 * 生命周期内始终维持与计时服务的连接，将服务实例分发给 {@link HomeFragment}；
 * 前台 resume 时协调独立屏蔽 orphan（B2 询问），不静默拉起屏蔽服务。
 */
public class MainActivity extends BaseActivity {
    TimerService timerService;
    boolean isBound = false;

    private NavController navController;
    private int selectedNavId = R.id.nav_home;
    private int currentDestinationId = R.id.nav_home;
    private int topLevelBarColor;
    private MaterialToolbar mainToolbar;
    private View mainToolbarContainer;
    private BottomNavigationView bottomNavigationView;
    private ActivityResultLauncher<Intent> taskEditLauncher;
    private ActivityResultLauncher<String> customRingtoneAudioLauncher;
    private boolean mainContentInitialized;

    /** 从「新手指引」页触发真实界面高亮引导。 */
    public static final String EXTRA_START_COACH = "extra_start_coach";
    private static final long COACH_START_DELAY_MS = 400L;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName className, IBinder service) {
            TimerService.LocalBinder binder = (TimerService.LocalBinder) service;
            timerService = binder.getService();
            isBound = true;
            pushServiceToCurrentFragment();
            SessionRecoveryController.onServiceReady(MainActivity.this);
        }

        @Override
        public void onServiceDisconnected(ComponentName arg0) {
            isBound = false;
            timerService = null;
        }
    };

    private static final int PERMISSION_REQUEST_CODE = 100;

    @Override
    protected void applyThemeStyle() {
        setTheme(R.style.Theme_PomodoroTimer_NoActionBar);
    }

    @Override
    public void applyTheme() {
        super.applyTheme();
        // WallpaperApplier 会在 listener 之后再次写入系统栏颜色，主壳必须事后恢复透明延伸。
        applyMainShellSystemBars(resolveToolbarBarColor());
    }

    @Override
    protected void onBarColorApplied(int barColor) {
        topLevelBarColor = barColor;
        if (isTopLevelDestination(currentDestinationId)) {
            applyTopLevelToolbarStyle(barColor);
        }
    }

    /**
     * 主壳系统栏：透明底色由 Toolbar / BottomNav 延伸；图标明暗跟顶栏背景对比度。
     * NoActionBar 主题被多 Activity 共用，故不在 themes 里全局改透明。
     */
    private void applyMainShellSystemBars(int toolbarBarColor) {
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getWindow().setNavigationBarContrastEnforced(false);
        }

        int statusIconBg = toolbarBarColor != 0
                ? toolbarBarColor
                : ContextCompat.getColor(this, R.color.surface_card);
        int navIconBg = ContextCompat.getColor(this, R.color.surface_card);
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setAppearanceLightStatusBars(isLightBackground(statusIconBg));
        controller.setAppearanceLightNavigationBars(isLightBackground(navIconBg));
    }

    private static boolean isLightBackground(int color) {
        double darkness = 1 - (0.299 * Color.red(color)
                + 0.587 * Color.green(color)
                + 0.114 * Color.blue(color)) / 255;
        return darkness < 0.5;
    }

    private void setupRootWindowInsets() {
        if (mainToolbarContainer != null) {
            ViewCompat.setOnApplyWindowInsetsListener(mainToolbarContainer, (view, windowInsets) -> {
                Insets statusBars = windowInsets.getInsets(WindowInsetsCompat.Type.statusBars());
                Insets cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout());
                int top = Math.max(statusBars.top, cutout.top);
                view.setPadding(view.getPaddingLeft(), top, view.getPaddingRight(), view.getPaddingBottom());
                return windowInsets;
            });
            ViewCompat.requestApplyInsets(mainToolbarContainer);
        }

        BottomNavigationView bottomNav = findViewById(R.id.bottom_navigation);
        if (bottomNav != null) {
            final int baseBottomPadding =
                    getResources().getDimensionPixelSize(R.dimen.bottom_nav_padding_bottom);
            final int initialLeft = bottomNav.getPaddingLeft();
            final int initialTop = bottomNav.getPaddingTop();
            final int initialRight = bottomNav.getPaddingRight();
            ViewCompat.setOnApplyWindowInsetsListener(bottomNav, (view, windowInsets) -> {
                Insets navigationBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars());
                Insets cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout());
                view.setPadding(
                        initialLeft + Math.max(navigationBars.left, cutout.left),
                        initialTop,
                        initialRight + Math.max(navigationBars.right, cutout.right),
                        baseBottomPadding + navigationBars.bottom
                );
                return windowInsets;
            });
            ViewCompat.requestApplyInsets(bottomNav);
        }
    }

    private void clearMainToolbarDecoration() {
        if (mainToolbarContainer != null) {
            mainToolbarContainer.setElevation(0f);
            mainToolbarContainer.setTranslationZ(0f);
            mainToolbarContainer.setStateListAnimator(null);
            mainToolbarContainer.setOutlineProvider(null);
        }
        if (mainToolbar != null) {
            mainToolbar.setElevation(0f);
            mainToolbar.setTranslationZ(0f);
            mainToolbar.setStateListAnimator(null);
            mainToolbar.setOutlineProvider(null);
            mainToolbar.setBackground(null);
        }
    }

    private int resolveToolbarBarColor() {
        if (topLevelBarColor != 0) {
            return topLevelBarColor;
        }
        return ContextCompat.getColor(this, R.color.surface_page);
    }

    private void applyTopLevelToolbarStyle(int barColor) {
        clearMainToolbarDecoration();
        if (mainToolbarContainer != null) {
            mainToolbarContainer.setBackgroundColor(barColor);
        }
        if (mainToolbar != null) {
            int titleColor = ColorContrastUtils.getContrastingTextColor(this, barColor);
            mainToolbar.setTitleTextColor(titleColor);
            mainToolbar.setNavigationIconTint(titleColor);
            tintToolbarMenuIcons(titleColor);
        }
    }

    private void tintToolbarMenuIcons(int color) {
        if (mainToolbar == null) {
            return;
        }
        if (mainToolbar.getOverflowIcon() != null) {
            mainToolbar.getOverflowIcon().setTint(color);
        }
        android.graphics.drawable.Drawable addIcon = mainToolbar.getMenu().findItem(R.id.action_add_todo) != null
                ? mainToolbar.getMenu().findItem(R.id.action_add_todo).getIcon()
                : null;
        if (addIcon != null) {
            addIcon.setTint(color);
        }
    }

    private void updateHomeToolbarMenu(int destinationId) {
        if (mainToolbar == null) {
            return;
        }
        mainToolbar.getMenu().clear();
        if (destinationId == R.id.nav_home) {
            mainToolbar.inflateMenu(R.menu.main_home_toolbar_menu);
            int titleColor = ColorContrastUtils.getContrastingTextColor(this, resolveToolbarBarColor());
            tintToolbarMenuIcons(titleColor);
            mainToolbar.setOnMenuItemClickListener(item -> {
                if (item.getItemId() == R.id.action_add_todo) {
                    showAddTodoMenu();
                    return true;
                }
                return false;
            });
        } else {
            mainToolbar.setOnMenuItemClickListener(null);
        }
    }

    private void showAddTodoMenu() {
        if (!AppContainer.getInstance(this).getUserSessionRepository().isLoggedIn()) {
            com.skyinit.pomodorotimer.ui.auth.AuthGate.show(this);
            return;
        }
        PopupMenu popup = new PopupMenu(this, mainToolbar, Gravity.END);
        popup.getMenu().add(0, 1, 0, R.string.add_todo_simple);
        popup.getMenu().add(0, 2, 1, R.string.add_todo_collection);
        popup.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                taskEditLauncher.launch(SimpleTodoEditActivity.createIntent(this, -1));
                return true;
            }
            if (item.getItemId() == 2) {
                taskEditLauncher.launch(CollectionTodoEditActivity.createIntent(this, -1));
                return true;
            }
            return false;
        });
        popup.show();
    }

    private void applySubPageToolbarStyle(int barColor) {
        if (mainToolbarContainer != null) {
            mainToolbarContainer.setBackgroundColor(barColor);
            mainToolbarContainer.setElevation(4f);
        }
        if (mainToolbar != null) {
            mainToolbar.setBackground(null);
            int titleColor = ColorContrastUtils.getContrastingTextColor(this, barColor);
            mainToolbar.setTitleTextColor(titleColor);
            mainToolbar.setNavigationIconTint(titleColor);
        }
    }

    private int getToolbarTitleRes(int destinationId) {
        if (destinationId == R.id.nav_home) {
            return R.string.nav_title_home;
        }
        if (destinationId == R.id.nav_statistics) {
            return R.string.nav_title_statistics;
        }
        if (destinationId == R.id.nav_calendar) {
            return R.string.nav_title_calendar;
        }
        if (destinationId == R.id.nav_profile) {
            return R.string.nav_title_profile;
        }
        if (destinationId == R.id.nav_session_detail) {
            return R.string.title_session_detail;
        }
        return 0;
    }

    private boolean isTopLevelDestination(int destinationId) {
        return destinationId == R.id.nav_home
                || destinationId == R.id.nav_statistics
                || destinationId == R.id.nav_calendar
                || destinationId == R.id.nav_profile;
    }

    private void updateMainToolbarForDestination(int destinationId) {
        if (mainToolbar == null) {
            return;
        }
        currentDestinationId = destinationId;
        int titleRes = getToolbarTitleRes(destinationId);
        if (titleRes != 0) {
            mainToolbar.setTitle(titleRes);
        }
        if (isTopLevelDestination(destinationId)) {
            mainToolbar.setNavigationIcon(null);
            mainToolbar.setNavigationOnClickListener(null);
            applyTopLevelToolbarStyle(resolveToolbarBarColor());
        } else {
            mainToolbar.setNavigationIcon(R.drawable.ic_back);
            mainToolbar.setNavigationOnClickListener(v -> {
                if (navController != null) {
                    navController.navigateUp();
                }
            });
            applySubPageToolbarStyle(resolveToolbarBarColor());
        }
        if (mainToolbarContainer != null) {
            mainToolbarContainer.setVisibility(View.VISIBLE);
        }
        if (bottomNavigationView != null) {
            bottomNavigationView.setVisibility(isTopLevelDestination(destinationId) ? View.VISIBLE : View.GONE);
        }
        updateHomeToolbarMenu(destinationId);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (!PrivacyConsentRepository.getInstance(this).hasAccepted()) {
            Intent consentIntent = new Intent(this, PrivacyConsentActivity.class);
            ShortcutActions.copyShortcutAction(getIntent(), consentIntent);
            startActivity(consentIntent);
            finish();
            return;
        }

        if (FirstRunNavigator.redirectIfIncomplete(this, getIntent())) {
            return;
        }

        taskEditLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> { /* 列表由 Room LiveData 自动刷新 */ });
        // 须在 STARTED 前注册；冷启动自定义铃声降级授权用
        customRingtoneAudioLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> CustomRingtoneAccessController.onRuntimePermissionResult(
                        MainActivity.this, granted));

        App app = (App) getApplication();
        AppBootstrapViewModel bootstrapViewModel = new ViewModelProvider(
                this,
                AppBootstrapViewModel.factory(app)
        ).get(AppBootstrapViewModel.class);

        if (!bootstrapViewModel.isUserDataInitialized()) {
            setContentView(R.layout.activity_app_loading);
            final Bundle pendingSavedState = savedInstanceState;
            bootstrapViewModel.getInitializationState().observe(this, state -> {
                if (state == AppInitializationRepository.State.READY) {
                    setupMainContent(pendingSavedState);
                } else if (state == AppInitializationRepository.State.FAILED) {
                    Toast.makeText(this, R.string.app_loading_failed, Toast.LENGTH_LONG).show();
                    finish();
                }
            });
            bootstrapViewModel.ensureInitialized();
            return;
        }

        setupMainContent(savedInstanceState);
    }

    private void setupMainContent(@Nullable Bundle savedInstanceState) {
        if (mainContentInitialized) {
            return;
        }
        if (ForcePasswordResetNavigator.redirectIfRequired(this)) {
            return;
        }
        mainContentInitialized = true;

        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_main);

        mainToolbarContainer = findViewById(R.id.main_toolbar_container);
        mainToolbar = findViewById(R.id.main_toolbar);
        clearMainToolbarDecoration();
        setupRootWindowInsets();
        applyMainShellSystemBars(resolveToolbarBarColor());

        if (savedInstanceState != null) {
            selectedNavId = savedInstanceState.getInt("SELECTED_NAV", R.id.nav_home);
        }

        NavHostFragment navHostFragment = getNavHostFragment();
        if (navHostFragment != null) {
            navController = navHostFragment.getNavController();
        }

        BottomNavigationView bottomNav = findViewById(R.id.bottom_navigation);
        bottomNavigationView = bottomNav;
        if (navController != null) {
            NavigationUI.setupWithNavController(bottomNav, navController);
            navController.addOnDestinationChangedListener((controller, destination, arguments) -> {
                selectedNavId = destination.getId();
                if (isTopLevelDestination(destination.getId())) {
                    selectedNavId = destination.getId();
                }
                updateMainToolbarForDestination(destination.getId());
                pushServiceToCurrentFragment();
            });
        }
        bottomNav.setSelectedItemId(selectedNavId);
        if (navController != null && navController.getCurrentDestination() != null) {
            updateMainToolbarForDestination(navController.getCurrentDestination().getId());
        } else {
            updateMainToolbarForDestination(selectedNavId);
        }
        applyBottomNavRipple(bottomNav);
        applyTheme();
        handleNavigationIntent(getIntent());

        checkAndRequestPermissions();

        TimerServiceLauncher.ensureRunning(this);
        bindService(new Intent(this, TimerService.class), connection, Context.BIND_AUTO_CREATE);
        // 先评估恢复，再处理快捷方式，避免与未完成会话竞态
        SessionRecoveryController.bind(this);
        if (customRingtoneAudioLauncher != null) {
            CustomRingtoneAccessController.bind(this, customRingtoneAudioLauncher);
        }
        handleShortcutIntent(getIntent());
        handleCoachIntent(getIntent(), savedInstanceState == null);
    }

    private NavHostFragment getNavHostFragment() {
        Fragment fragment = getSupportFragmentManager().findFragmentById(R.id.fragment_container);
        return fragment instanceof NavHostFragment ? (NavHostFragment) fragment : null;
    }

    /** 将已绑定的 TimerService 实例传递给当前可见 Fragment（目前仅 HomeFragment 需要）。 */
    private void pushServiceToCurrentFragment() {
        if (!isBound || timerService == null) return;
        NavHostFragment navHostFragment = getNavHostFragment();
        if (navHostFragment == null) return;
        Fragment current = navHostFragment.getChildFragmentManager().getPrimaryNavigationFragment();
        if (current == null && !navHostFragment.getChildFragmentManager().getFragments().isEmpty()) {
            current = navHostFragment.getChildFragmentManager().getFragments().get(0);
        }
        if (current instanceof HomeFragment) {
            ((HomeFragment) current).setTimerService(timerService);
        }
    }

    /** 仅申请通知权限；音乐音频权限改为按需（自定义铃声 / 冷启动降级提示）。 */
    private void checkAndRequestPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return;
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                    this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    PERMISSION_REQUEST_CODE);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQUEST_CODE) {
            for (int i = 0; i < permissions.length; i++) {
                if (grantResults[i] != PackageManager.PERMISSION_GRANTED
                        && Manifest.permission.POST_NOTIFICATIONS.equals(permissions[i])) {
                    Toast.makeText(this, R.string.common_toast_notification_permission_denied, Toast.LENGTH_LONG).show();
                }
            }
            return;
        }
        if (requestCode == AppBlockingEnabler.REQUEST_QUERY_ALL_PACKAGES) {
            AppBlockingEnabler.onRequestPermissionsResult(
                    this, blockingEnablerHost, requestCode);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!isBound) {
            TimerServiceLauncher.ensureRunning(this);
            bindService(new Intent(this, TimerService.class), connection, Context.BIND_AUTO_CREATE);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (ForcePasswordResetNavigator.redirectIfRequired(this)) {
            return;
        }
        pushServiceToCurrentFragment();
        StandaloneBlockingReconciler.getInstance().maybeReconcile(this);
        CustomRingtoneAccessController.onHostResumed(this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleNavigationIntent(intent);
        handleShortcutIntent(intent);
        handleCoachIntent(intent, false);
    }

    /** 处理桌面快捷方式入口：快速开始 25 分钟专注、跳转统计页或启用应用屏蔽。 */
    private void handleShortcutIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String shortcutAction = intent.getStringExtra(ShortcutActions.EXTRA_SHORTCUT_ACTION);
        if (shortcutAction == null) {
            return;
        }
        // 立即消费 extra，并通过 setIntent 固化，避免进程恢复 / onNewIntent 重复触发。
        intent.removeExtra(ShortcutActions.EXTRA_SHORTCUT_ACTION);
        setIntent(intent);

        switch (shortcutAction) {
            case ShortcutActions.ACTION_START_FOCUS_25:
                if (SessionRecoveryController.isBlockingShortcuts(this)) {
                    return;
                }
                if (!ensureLoggedInForShortcut()) {
                    return;
                }
                startFocus25FromShortcut();
                break;
            case ShortcutActions.ACTION_VIEW_STATISTICS:
                navigateToTopLevelDestination(R.id.nav_statistics);
                break;
            case ShortcutActions.ACTION_ENABLE_BLOCKING:
                navigateToTopLevelDestination(R.id.nav_profile);
                if (!ensureLoggedInForShortcut()) {
                    return;
                }
                // 等底部导航 / Fragment 事务落稳后再弹权限框，避免与导航竞态。
                runOnUiThreadAfterNavSettled(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    if (!AppContainer.getInstance(this).getUserSessionRepository().isLoggedIn()) {
                        return;
                    }
                    AppBlockingEnabler.tryEnable(MainActivity.this, blockingEnablerHost);
                });
                break;
            default:
                break;
        }
    }

    /** 快捷方式中的计时/屏蔽需注册账户；访客仅引导登录，不启动服务。 */
    private boolean ensureLoggedInForShortcut() {
        if (AppContainer.getInstance(this).getUserSessionRepository().isLoggedIn()) {
            return true;
        }
        AuthGate.show(this);
        return false;
    }

    private void startFocus25FromShortcut() {
        Intent serviceIntent = new Intent(this, TimerService.class);
        serviceIntent.setAction(TimerService.ACTION_START);
        serviceIntent.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 25L * 60L * 1000L);
        TimerServiceLauncher.deliverAction(this, serviceIntent);
        startActivity(new Intent(this, TimerActivity.class));
    }

    /**
     * 程序化切换底部顶层 Tab，NavOptions 与 {@link NavigationUI} 保持一致
     *（launchSingleTop + popUpTo(start) saveState + restoreState），
     * 避免裸 {@code navigate(id)} 破坏多返回栈后无法回到主页。
     * <p>
     * 不额外调用 {@code setSelectedItemId}，防止与 NavigationUI 二次导航。
     * 选中态由 {@code setupWithNavController} 的 destination 监听同步。
     */
    private void navigateToTopLevelDestination(int destinationId) {
        if (!isTopLevelDestination(destinationId)) {
            AppLog.w("MainActivity", "navigateToTopLevelDestination ignored non-top-level id=" + destinationId);
            return;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            new Handler(Looper.getMainLooper()).post(() -> navigateToTopLevelDestination(destinationId));
            return;
        }
        if (isFinishing() || isDestroyed() || navController == null) {
            return;
        }

        if (navController.getCurrentDestination() != null
                && navController.getCurrentDestination().getId() == destinationId) {
            selectedNavId = destinationId;
            return;
        }

        BottomNavigationView bottomNav = bottomNavigationView != null
                ? bottomNavigationView
                : findViewById(R.id.bottom_navigation);
        if (bottomNav != null) {
            MenuItem item = bottomNav.getMenu().findItem(destinationId);
            if (item != null) {
                // 与用户点击底部栏同一路径，保证多返回栈语义一致。
                if (NavigationUI.onNavDestinationSelected(item, navController)) {
                    selectedNavId = destinationId;
                    return;
                }
            }
        }

        NavGraph graph = navController.getGraph();
        int startDestinationId = graph.getStartDestinationId();
        NavOptions options = new NavOptions.Builder()
                .setLaunchSingleTop(true)
                .setRestoreState(true)
                .setPopUpTo(startDestinationId, /* inclusive= */ false, /* saveState= */ true)
                .build();
        try {
            navController.navigate(destinationId, null, options);
            selectedNavId = destinationId;
        } catch (IllegalArgumentException e) {
            AppLog.e("MainActivity", "Failed to navigate to top-level destination: " + destinationId, e);
        }
    }

    /** 在下一帧 UI 空闲时执行，降低与导航 Fragment 事务的竞态。 */
    private void runOnUiThreadAfterNavSettled(@NonNull Runnable action) {
        View anchor = bottomNavigationView != null
                ? bottomNavigationView
                : findViewById(R.id.bottom_navigation);
        if (anchor != null) {
            anchor.post(action);
        } else {
            new Handler(Looper.getMainLooper()).post(action);
        }
    }

    private void handleNavigationIntent(Intent intent) {
        if (intent == null || navController == null) {
            return;
        }
        int destinationId = intent.getIntExtra(FocusBlockNavigation.EXTRA_NAV_DESTINATION, 0);
        if (destinationId == 0) {
            return;
        }
        intent.removeExtra(FocusBlockNavigation.EXTRA_NAV_DESTINATION);
        setIntent(intent);

        if (isTopLevelDestination(destinationId)) {
            navigateToTopLevelDestination(destinationId);
        } else {
            try {
                navController.navigate(destinationId);
            } catch (IllegalArgumentException e) {
                AppLog.e("MainActivity", "Failed to navigate from intent: " + destinationId, e);
            }
        }
    }

    /**
     * 真实界面高亮引导：显式 extra（新手指引页按钮）或首次进入主界面自动触发一次。
     * 开始即标记完成，避免中途退出后反复弹出。
     */
    private void handleCoachIntent(@Nullable Intent intent, boolean allowAuto) {
        if (intent == null || !mainContentInitialized) {
            return;
        }
        boolean explicit = intent.getBooleanExtra(EXTRA_START_COACH, false);
        if (explicit) {
            intent.removeExtra(EXTRA_START_COACH);
            setIntent(intent);
        }
        FirstRunRepository firstRun = FirstRunRepository.getInstance(this);
        boolean auto = allowAuto
                && !explicit
                && firstRun.isOnboardingCompleted()
                && !firstRun.isCoachTourCompleted();
        if (!explicit && !auto) {
            return;
        }

        runOnUiThreadAfterNavSettled(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (explicit) {
                navigateToTopLevelDestination(R.id.nav_home);
            }
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                FirstRunRepository.getInstance(MainActivity.this).markCoachTourCompleted();
                CoachTour.start(MainActivity.this, buildHomeCoachSteps(), null);
            }, COACH_START_DELAY_MS);
        });
    }

    private static java.util.List<CoachTour.Step> buildHomeCoachSteps() {
        return java.util.Arrays.asList(
                new CoachTour.Step(R.id.control_button,
                        R.string.coach_step1_title, R.string.coach_step1_body),
                new CoachTour.Step(R.id.timer_text,
                        R.string.coach_step2_title, R.string.coach_step2_body),
                new CoachTour.Step(R.id.action_add_todo,
                        R.string.coach_step3_title, R.string.coach_step3_body),
                new CoachTour.Step(R.id.todo_list, R.id.todo_empty_view,
                        R.string.coach_step4_title, R.string.coach_step4_body),
                new CoachTour.Step(R.id.bottom_navigation,
                        R.string.coach_step5_title, R.string.coach_step5_body)
        );
    }

    private final AppBlockingEnabler.Host blockingEnablerHost = new AppBlockingEnabler.Host() {
        @Override
        public Activity getActivity() {
            return MainActivity.this;
        }

        @Override
        public void onBlockingEnabled() {
            if (!notifyProfileBlockingChanged(true)) {
                Toast.makeText(MainActivity.this, R.string.blocking_toast_enabled, Toast.LENGTH_SHORT).show();
            }
        }

        @Override
        public void onBlockingEnableFailed() {
            if (!notifyProfileBlockingChanged(false)) {
                Toast.makeText(MainActivity.this, R.string.blocking_toast_permission_failed, Toast.LENGTH_LONG).show();
            }
        }
    };

    /**
     * 权限页返回或快捷方式启用后，同步「我的」页屏蔽开关。
     *
     * @return true 若已通知到 ProfileFragment（Toast 由 Fragment Effect 发出）
     */
    private boolean notifyProfileBlockingChanged(boolean success) {
        NavHostFragment navHostFragment = getNavHostFragment();
        if (navHostFragment == null) {
            return false;
        }
        for (Fragment fragment : navHostFragment.getChildFragmentManager().getFragments()) {
            if (fragment instanceof ProfileFragment && fragment.isAdded()) {
                ((ProfileFragment) fragment).onExternalBlockingChanged(success);
                return true;
            }
        }
        return false;
    }

    /** 供「我的」页迷你统计跳转统计 Tab。 */
    public void navigateToStatisticsTab() {
        navigateToTopLevelDestination(R.id.nav_statistics);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == AppBlockingEnabler.REQUEST_USAGE_STATS
                || requestCode == AppBlockingEnabler.REQUEST_OVERLAY_PERMISSION
                || requestCode == AppBlockingEnabler.REQUEST_QUERY_ALL_PACKAGES) {
            new Handler(Looper.getMainLooper()).postDelayed(
                    () -> AppBlockingEnabler.onPermissionActivityResult(
                            MainActivity.this, blockingEnablerHost, requestCode),
                    1000L);
        }
    }

    @Override
    protected void onDestroy() {
        if (isBound) {
            unbindService(connection);
            isBound = false;
            timerService = null;
        }
        super.onDestroy();
    }

    public int getSelectedNavigationId() {
        return selectedNavId;
    }

    public TimerService getTimerService() {
        return timerService;
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt("SELECTED_NAV", selectedNavId);
    }

    @Override
    protected void onRestoreInstanceState(@NonNull Bundle savedInstanceState) {
        super.onRestoreInstanceState(savedInstanceState);
        selectedNavId = savedInstanceState.getInt("SELECTED_NAV", R.id.nav_home);
    }

    private void applyBottomNavRipple(BottomNavigationView bottomNav) {
        if (bottomNav == null) {
            return;
        }
        bottomNav.post(() -> {
            if (bottomNav.getChildCount() == 0) {
                return;
            }
            View menuView = bottomNav.getChildAt(0);
            if (!(menuView instanceof ViewGroup)) {
                return;
            }

            int rippleColor = ContextCompat.getColor(this, R.color.bottom_nav_ripple);
            int radiusPx = getResources().getDimensionPixelSize(R.dimen.bottom_nav_ripple_radius);

            ViewGroup menuGroup = (ViewGroup) menuView;
            for (int i = 0; i < menuGroup.getChildCount(); i++) {
                Drawable background = menuGroup.getChildAt(i).getBackground();
                if (background instanceof RippleDrawable) {
                    RippleDrawable ripple = (RippleDrawable) background;
                    ripple.setColor(ColorStateList.valueOf(rippleColor));
                    ripple.setRadius(radiusPx);
                }
            }
        });
    }

    public void refreshBottomNavigation() {
        BottomNavigationView bottomNav = findViewById(R.id.bottom_navigation);
        if (bottomNav != null) {
            applyBottomNavRipple(bottomNav);
            bottomNav.invalidate();
            applyMainShellSystemBars(resolveToolbarBarColor());
        }
    }

    public void switchToHome() {
        navigateToTopLevelDestination(R.id.nav_home);
    }
}
