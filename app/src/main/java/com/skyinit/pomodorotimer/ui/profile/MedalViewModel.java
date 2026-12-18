package com.skyinit.pomodorotimer.ui.profile;

import androidx.annotation.NonNull;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModel;

import com.skyinit.pomodorotimer.data.entity.User;
import com.skyinit.pomodorotimer.data.repository.StatisticsRepository;
import com.skyinit.pomodorotimer.data.repository.UserSessionRepository;
import com.skyinit.pomodorotimer.domain.medal.MedalReport;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 「我的勋章」页 ViewModel：读取当前档案勋章进度，切号/会话变化时自动刷新。
 */
public class MedalViewModel extends ViewModel {

    private final StatisticsRepository statisticsRepository;
    private final UserSessionRepository sessionRepository;

    private final MutableLiveData<MedalReport> report = new MutableLiveData<>();
    private final AtomicInteger generation = new AtomicInteger(0);

    private final Observer<User> activeUserObserver = user -> loadReport();
    private final Observer<Integer> sessionVersionObserver = unused -> loadReport();

    public MedalViewModel(StatisticsRepository statisticsRepository,
                          UserSessionRepository sessionRepository) {
        this.statisticsRepository = statisticsRepository;
        this.sessionRepository = sessionRepository;
        sessionRepository.getActiveUser().observeForever(activeUserObserver);
        sessionRepository.getSessionVersion().observeForever(sessionVersionObserver);
        loadReport();
    }

    @NonNull
    public LiveData<MedalReport> getReport() {
        return report;
    }

    public void refresh() {
        loadReport();
    }

    private void loadReport() {
        final int expected = generation.incrementAndGet();
        statisticsRepository.loadMedalReport(result -> {
            if (expected != generation.get()) {
                return;
            }
            report.setValue(result);
        });
    }

    @Override
    protected void onCleared() {
        sessionRepository.getActiveUser().removeObserver(activeUserObserver);
        sessionRepository.getSessionVersion().removeObserver(sessionVersionObserver);
        super.onCleared();
    }
}
