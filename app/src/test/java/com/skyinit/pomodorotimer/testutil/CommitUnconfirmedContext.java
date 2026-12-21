package com.skyinit.pomodorotimer.testutil;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 模拟 Android SharedPreferences 真实的"持久化未确认"语义：Editor 的修改照常进入内存（读取立即可见、
 * 监听器照常收到通知），但 {@code commit()} 返回 false。
 * <p>
 * 真实实现中 commit() 先 commitToMemory() 改内存 Map，再写磁盘；磁盘写入失败或等待被中断时返回 false，
 * 内存不会回滚。所以"返回 false 但什么都没改"的替身并不能代表真实情况。
 * <p>
 * Test double for the real "persistence not confirmed" semantics: edits land in memory (visible to
 * reads, listeners notified) yet {@code commit()} returns false — exactly what the platform does when
 * the disk write fails or the wait is interrupted.
 */
public final class CommitUnconfirmedContext extends ContextWrapper {

    private final AtomicInteger unconfirmedCommits = new AtomicInteger();

    public CommitUnconfirmedContext(Context base) {
        super(base);
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    @Override
    public SharedPreferences getSharedPreferences(String name, int mode) {
        return new UnconfirmedPrefs(getBaseContext().getSharedPreferences(name, mode));
    }

    /** 已返回 false 的 commit 次数。Number of commits that reported false. */
    public int unconfirmedCommitCount() {
        return unconfirmedCommits.get();
    }

    private final class UnconfirmedPrefs implements SharedPreferences {
        private final SharedPreferences delegate;

        UnconfirmedPrefs(SharedPreferences delegate) {
            this.delegate = delegate;
        }

        @Override public Map<String, ?> getAll() { return delegate.getAll(); }
        @Override public String getString(String k, String d) { return delegate.getString(k, d); }
        @Override public Set<String> getStringSet(String k, Set<String> d) { return delegate.getStringSet(k, d); }
        @Override public int getInt(String k, int d) { return delegate.getInt(k, d); }
        @Override public long getLong(String k, long d) { return delegate.getLong(k, d); }
        @Override public float getFloat(String k, float d) { return delegate.getFloat(k, d); }
        @Override public boolean getBoolean(String k, boolean d) { return delegate.getBoolean(k, d); }
        @Override public boolean contains(String k) { return delegate.contains(k); }

        @Override
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {
            delegate.registerOnSharedPreferenceChangeListener(l);
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {
            delegate.unregisterOnSharedPreferenceChangeListener(l);
        }

        @Override
        public Editor edit() {
            final Editor real = delegate.edit();
            return new Editor() {
                @Override public Editor putString(String k, String v) { real.putString(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { real.putStringSet(k, v); return this; }
                @Override public Editor putInt(String k, int v) { real.putInt(k, v); return this; }
                @Override public Editor putLong(String k, long v) { real.putLong(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { real.putFloat(k, v); return this; }
                @Override public Editor putBoolean(String k, boolean v) { real.putBoolean(k, v); return this; }
                @Override public Editor remove(String k) { real.remove(k); return this; }
                @Override public Editor clear() { real.clear(); return this; }

                @Override
                public boolean commit() {
                    // 内存照常生效（并通知监听器），但不确认持久化。Memory applied, persistence unconfirmed.
                    real.commit();
                    unconfirmedCommits.incrementAndGet();
                    return false;
                }

                @Override
                public void apply() {
                    real.apply();
                }
            };
        }
    }
}
