package ru.drivecopilot.mobile;

import android.app.Application;
import android.content.Context;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

public final class OfflineApplication extends Application implements DriveApi.DeviceProvider {
    private OfflineDriveApi device;

    static synchronized Python python(Context context) {
        if (!Python.isStarted()) Python.start(new AndroidPlatform(context.getApplicationContext()));
        return Python.getInstance();
    }

    @Override public synchronized DriveApi openDevice() {
        if (device == null) device = new OfflineDriveApi(this);
        return device;
    }
}
