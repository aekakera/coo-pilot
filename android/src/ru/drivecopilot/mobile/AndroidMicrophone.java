package ru.drivecopilot.mobile;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.util.Base64;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebView;
import java.util.concurrent.Semaphore;

final class AndroidMicrophone {
    static final int PERMISSION_REQUEST = 24;
    private static final int RATE = 16_000;
    private static final int CHANNEL = AudioFormat.CHANNEL_IN_MONO;
    private static final int FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int FRAME_BYTES = RATE * 40 / 1000 * 2;
    private static final String PERMISSION_ERROR = "Разрешите Drive Copilot доступ к микрофону в настройках Android.";
    private static final String CAPTURE_ERROR = "Android остановил запись. Проверьте системный доступ к микрофону и попробуйте снова.";

    private final Activity activity;
    private WebMessagePort port;
    private Capture capture;
    private String requested;
    private boolean foreground;
    private boolean awaitingPermission;

    AndroidMicrophone(Activity activity) {
        this.activity = activity;
    }

    void connect(WebView view, String origin) {
        if (port != null) return;
        WebMessagePort[] channel = view.createWebMessageChannel();
        port = channel[0];
        port.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
            @Override public void onMessage(WebMessagePort sender, WebMessage message) {
                if (sender != port || !origin.equals(MainActivity.origin(view.getUrl()))) return;
                String command = message.getData();
                if (command == null) return;
                if (command.matches("start:[0-9]{1,12}")) requestRecording(command.substring(6));
                if (requested != null && command.equals("stop:" + requested)) stop();
            }
        });
        view.postWebMessage(new WebMessage("drive:microphone:v1", new WebMessagePort[]{channel[1]}), Uri.parse(origin));
    }

    void disconnect() {
        stop();
        if (port != null) {
            port.close();
            port = null;
        }
    }

    void resume() {
        foreground = true;
        startIfReady();
    }

    void pause() {
        foreground = false;
        if (capture != null) {
            send(capture.id, "paused");
            stop();
        }
    }

    void onPermissionResult() {
        awaitingPermission = false;
        if (requested == null) return;
        if (hasPermission()) startIfReady();
        else fail(PERMISSION_ERROR);
    }

    private boolean hasPermission() {
        return activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRecording(String id) {
        if (id.equals(requested)) return;
        stop();
        if (!foreground) {
            send(id, "paused");
            return;
        }
        requested = id;
        if (awaitingPermission) return;
        if (hasPermission()) startIfReady();
        else {
            awaitingPermission = true;
            activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERMISSION_REQUEST);
        }
    }

    private void startIfReady() {
        if (!foreground || requested == null || awaitingPermission || capture != null || !hasPermission()) return;
        AudioRecord recorder = null;
        try {
            int minimum = AudioRecord.getMinBufferSize(RATE, CHANNEL, FORMAT);
            if (minimum <= 0) {
                fail(CAPTURE_ERROR);
                return;
            }
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, CHANNEL, FORMAT,
                    Math.max(minimum * 2, FRAME_BYTES * 4));
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException();
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException();
        } catch (RuntimeException error) {
            if (recorder != null) recorder.release();
            fail(error instanceof SecurityException ? PERMISSION_ERROR : CAPTURE_ERROR);
            return;
        }
        Capture active = new Capture(requested, recorder);
        capture = active;
        send(active.id, "started");
        new Thread(() -> read(active), "DriveCopilotMicrophone").start();
    }

    private void read(Capture active) {
        byte[] frame = new byte[FRAME_BYTES];
        try {
            while (active.running) {
                int count = active.recorder.read(frame, 0, frame.length, AudioRecord.READ_BLOCKING);
                if (count <= 0) break;
                if (!active.pending.tryAcquire()) continue;
                String pcm = Base64.encodeToString(frame, 0, count, Base64.NO_WRAP);
                activity.runOnUiThread(() -> {
                    active.pending.release();
                    if (capture == active) send(active.id, "pcm:" + pcm);
                });
            }
        } finally {
            active.release();
            activity.runOnUiThread(() -> {
                if (capture == active) fail(CAPTURE_ERROR);
            });
        }
    }

    private void send(String id, String message) {
        if (port != null) port.postMessage(new WebMessage(id + ":" + message));
    }

    private void fail(String message) {
        send(requested, "error:" + message);
        stop();
    }

    private void stop() {
        requested = null;
        Capture active = capture;
        capture = null;
        if (active != null) active.stop();
    }

    private static final class Capture {
        final String id;
        final AudioRecord recorder;
        final Semaphore pending = new Semaphore(4);
        volatile boolean running = true;

        Capture(String id, AudioRecord recorder) {
            this.id = id;
            this.recorder = recorder;
        }

        synchronized void stop() {
            if (!running) return;
            running = false;
            recorder.stop();
        }

        synchronized void release() {
            running = false;
            recorder.release();
        }
    }
}
