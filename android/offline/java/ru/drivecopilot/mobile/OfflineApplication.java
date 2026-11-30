package ru.drivecopilot.mobile;

import android.app.Application;

public final class OfflineApplication extends Application implements DriveApi.DeviceProvider {
    private OfflineDriveApi device;

    @Override public synchronized DriveApi openDevice() {
        if (device == null) device = new OfflineDriveApi(this);
        return device;
    }
}
