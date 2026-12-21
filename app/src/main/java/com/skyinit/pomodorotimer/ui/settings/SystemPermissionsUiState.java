package com.skyinit.pomodorotimer.ui.settings;

import androidx.annotation.NonNull;

import com.skyinit.pomodorotimer.util.SettingsPermissionHelper;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/**
 * 系统权限页不可变 UI 快照。
 */
public final class SystemPermissionsUiState {

    /**
     * 「无需授权」不同于「已授权」：权限在此系统版本上不适用，不代表系统授予过它。
     * “Not required” is not “granted”: the permission does not apply on this Android version.
     */
    public enum PermissionStatus {
        GRANTED,
        NOT_GRANTED,
        NOT_REQUIRED
    }

    /**
     * 是否披露、是否已授权、是否有授权入口分别建模；未授权的安装时权限仍可只读展示。
     * Visibility, grant status, and actionability are independent; an ungranted install-time
     * permission can still be shown as a read-only row.
     */
    public static final class PermissionRow {
        public final boolean visible;
        @NonNull public final PermissionStatus status;
        public final boolean actionable;

        public PermissionRow(boolean visible, @NonNull PermissionStatus status, boolean actionable) {
            this.visible = visible;
            this.status = status;
            this.actionable = actionable;
        }
    }

    public final boolean permissionRequestInFlight;
    @NonNull
    public final Map<SettingsPermissionHelper.Kind, PermissionRow> permissions;

    public SystemPermissionsUiState(boolean permissionRequestInFlight,
                                    @NonNull Map<SettingsPermissionHelper.Kind, PermissionRow> permissions) {
        this.permissionRequestInFlight = permissionRequestInFlight;
        this.permissions = Collections.unmodifiableMap(new EnumMap<>(permissions));
    }

    @NonNull
    public PermissionRow permission(@NonNull SettingsPermissionHelper.Kind kind) {
        PermissionRow row = permissions.get(kind);
        if (row == null) {
            return new PermissionRow(false, PermissionStatus.NOT_REQUIRED, false);
        }
        return row;
    }

    @NonNull
    public SystemPermissionsUiState withPermissionInFlight(boolean inFlight) {
        return new SystemPermissionsUiState(inFlight, permissions);
    }
}
