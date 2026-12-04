package ru.drivecopilot.mobile;

import android.app.Activity;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.PlaybackParams;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;
import android.util.LruCache;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

final class DriverVoice {
    enum State { IDLE, STARTING, WAITING_WAKE, LISTENING, CAPTURING, TRANSCRIBING, THINKING, PREPARING_REPLY, SPEAKING }

    interface Listener {
        void onVoiceState(State state);
        void onTranscript(String text, String endedAt);
        void onVoiceError(String message);
        default void onWakeDetected() {}
        default void onPlaybackStarted(String id,String time) {}
    }

    private static final int RATE = 16_000;
    private static final int FRAME = RATE / 50;
    private static final int FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int INPUT = AudioFormat.CHANNEL_IN_MONO;
    private static final long COMMAND_WINDOW_MS = 7_000;
    private static final long SPEECH_PREPARE_LIMIT_MS = 5_000;
    private static final long LOCAL_SPEECH_PREPARE_LIMIT_MS = 12_000;
    static final String DEFAULT_WAKE = "Копилот";
    static final String[] WAKE_NAMES = {DEFAULT_WAKE, "Помощник", "Ассистент"};
    private static final AudioAttributes SPEECH = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    private static final String MICROPHONE = "Микрофон недоступен. Проверьте доступ в настройках Android.";
    private static final String SILENCED = "Android отключил микрофон. Проверьте системный доступ и другие приложения.";

    private final Activity activity;
    private final DriveApi api;
    private final DriveApi speechEngine;
    private final Listener listener;
    private final AudioManager audio;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService recognition = Executors.newSingleThreadExecutor();
    private final ExecutorService replies = Executors.newFixedThreadPool(2);
    private final ExecutorService playbackLog = Executors.newSingleThreadExecutor();
    private final Set<String> played = new LinkedHashSet<>();
    private final LruCache<String, Pcm> clips = new LruCache<>(12);
    private final LocalSpeech localSpeech;
    private volatile Capture mic;
    private volatile Playback reply;
    private volatile boolean awaitingReply;
    private volatile long echoUntil;
    private volatile boolean closed;
    private volatile String recognitionProvider = "auto";
    private String wakeName = DEFAULT_WAKE;
    private float speed = 1f;
    private int speaker;
    private State published = State.IDLE;

    DriverVoice(Activity activity, DriveApi api, Listener listener) {
        this.activity = activity;
        this.api = api;
        speechEngine = activity.getApplication() instanceof DriveApi.DeviceProvider
                ? ((DriveApi.DeviceProvider) activity.getApplication()).openDevice() : api;
        this.listener = listener;
        audio = activity.getSystemService(AudioManager.class);
        localSpeech = new LocalSpeech();
    }

    boolean isListening() { return mic != null; }
    boolean supportsLocalVoice() { return speechEngine.isLocal(); }
    void prepareSpeech(boolean withVoice) { speechEngine.prepareSpeech(withVoice); }

    void setSpeaker(int selected) {
        if (speaker != selected) stopSpeaking();
        speaker = selected;
    }

    void setWakeName(String name) { wakeName = safeWakeName(name); }

    static String safeWakeName(String name) {
        for (String supported : WAKE_NAMES) if (supported.equals(name)) return supported;
        return DEFAULT_WAKE;
    }

    static float safeSpeed(float selected) {
        return Float.isFinite(selected) ? Math.max(.8f, Math.min(1.25f, selected)) : 1f;
    }

    void setSpeed(float selected) { speed = safeSpeed(selected); }

    void previewVoice() {
        if (!closed) enqueue(new Playback(null, speaker, speed), "Здравствуйте. Скажите, чем помочь.");
    }

    void setRecognitionProvider(String provider) {
        recognitionProvider = "zipformer".equals(provider) || "vosk".equals(provider) || "groq".equals(provider)
                ? provider : "auto";
    }

    void start() {
        start(false, false);
    }

    void startWake(boolean listenNow) {
        if (mic == null) start(true, !listenNow);
        else if (listenNow && mic.handsFree) waitForCommand(mic);
    }

    void returnToWake() {
        Capture source = mic;
        if (source == null || !source.handsFree) return;
        source.waitingForWake = true;
        source.state = State.WAITING_WAKE;
        publish();
    }

    private void start(boolean handsFree, boolean waitingForWake) {
        if (mic != null || closed) return;
        Capture source = new Capture(handsFree, waitingForWake, wakeName);
        mic = source;
        publish();
        new Thread(() -> record(source), "DriveCopilotMic").start();
        if (handsFree && !waitingForWake) waitForCommand(source);
    }

    void stop() {
        Capture source = mic;
        mic = null;
        if (source != null) source.cancel();
        publish();
    }

    void speak(String id, String text) {
        if (closed || id == null || id.isEmpty() || text == null || text.trim().isEmpty() || played.contains(id)
                || (reply != null && id.equals(reply.id))) return;
        speakAgain(id, text);
    }

    void speakAgain(String id, String text) {
        speakAgain(id,text,()->true);
    }

    void speakAgain(String id, String text, java.util.function.BooleanSupplier valid) {
        if (closed || id == null || id.isEmpty() || text == null || text.trim().isEmpty()) return;
        Playback clip = new Playback(id, speaker, speed);
        clip.valid = valid;
        enqueue(clip, text);
    }

    boolean hasPlayback() { return reply != null; }

    private void enqueue(Playback clip, String text) {
        stopSpeaking();
        reply = clip;
        clip.queuedAt = SystemClock.elapsedRealtime();
        long prepareLimit = speechEngine.isLocal() ? LOCAL_SPEECH_PREPARE_LIMIT_MS : SPEECH_PREPARE_LIMIT_MS;
        clip.prepareDeadline = () -> {
            if (reply != clip || clip.started) return;
            finish(clip);
            CooDiagnostics.add(activity,"synthesis","timeout","device",prepareLimit);
            listener.onVoiceError("Голос не успел подготовиться.");
        };
        ui.postDelayed(clip.prepareDeadline,prepareLimit);
        publish();
        clip.work = replies.submit(() -> prepare(clip, text));
    }

    void setAwaitingReply(boolean awaiting) {
        awaitingReply = awaiting;
        publish();
    }

    void stopSpeaking() {
        Playback clip = reply;
        if (clip != null) finish(clip);
    }

    void shutdown() {
        if (closed) return;
        closed = true;
        stop();
        stopSpeaking();
        localSpeech.shutdown();
        recognition.shutdownNow();
        replies.shutdownNow();
        // Finish writing any start event already emitted by AudioTrack.
        playbackLog.shutdown();
    }

    private void publish() {
        if (closed) return;
        Playback clip = reply;
        Capture source = mic;
        State next;
        if (clip != null) next = clip.audible ? State.SPEAKING : State.PREPARING_REPLY;
        else if (awaitingReply) next = State.THINKING;
        else next = source != null ? source.state : State.IDLE;
        if (next == published) return;
        published = next;
        listener.onVoiceState(next);
    }

    private void captureState(Capture source, State state) {
        source.state = state;
        ui.post(() -> { if (mic == source) publish(); });
    }

    private void captureError(Capture source, String message) {
        ui.post(() -> {
            if (mic != source) return;
            stop();
            listener.onVoiceError(message);
        });
    }

    private void waitForCommand(Capture source) {
        source.waitingForWake = false;
        source.state = State.LISTENING;
        publish();
        long until = SystemClock.elapsedRealtime() + COMMAND_WINDOW_MS;
        source.commandDeadline = until;
        ui.postDelayed(() -> {
            if (mic != source || source.commandDeadline != until || source.waitingForWake ||
                    source.state == State.CAPTURING || source.transcribing) return;
            returnToWake();
        }, COMMAND_WINDOW_MS);
    }

    private void record(Capture source) {
        AudioRecord recorder = null;
        NoiseSuppressor noise = null;
        try {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO); }
            catch (SecurityException ignored) {}
            if (audio.isMicrophoneMute()) {
                captureError(source, SILENCED);
                return;
            }
            recorder = openRecorder();
            if (recorder == null) {
                captureError(source, MICROPHONE);
                return;
            }
            if (!source.attach(recorder)) return;
            if (NoiseSuppressor.isAvailable()) {
                try {
                    noise = NoiseSuppressor.create(recorder.getAudioSessionId());
                    if (noise != null) noise.setEnabled(true);
                } catch (RuntimeException ignored) {
                    // Some routes do not support audio effects on this input source.
                }
            }
            captureState(source, source.idleState());
            Segmenter vad = new Segmenter();
            short[] frame = new short[FRAME];
            int used = 0;
            int frames = 0;
            boolean waitingForWake = source.waitingForWake;
            while (!source.cancelled) {
                int read = recorder.read(frame, used, frame.length - used, AudioRecord.READ_BLOCKING);
                if (read <= 0) {
                    if (!source.cancelled) captureError(source, MICROPHONE);
                    return;
                }
                used += read;
                if (used < FRAME) continue;
                used = 0;
                if (++frames % 25 == 0 && (audio.isMicrophoneMute() || recordingSilenced(recorder))) {
                    captureError(source, SILENCED);
                    return;
                }
                if (source.transcribing || awaitingReply || echoBlocked()) {
                    if (vad.capturing()) captureState(source, source.transcribing && !source.waitingForWake
                            ? State.TRANSCRIBING : source.idleState());
                    vad.reset();
                    continue;
                }
                if (waitingForWake != source.waitingForWake) {
                    waitingForWake = source.waitingForWake;
                    vad.reset();
                }
                boolean previouslyCapturing = vad.capturing();
                Segment phrase = vad.feed(frame);
                if (!waitingForWake && !previouslyCapturing && vad.capturing()) {
                    captureState(source, State.CAPTURING);
                    Playback current = reply;
                    if (current != null && current.isolated) ui.post(() -> {
                        if (mic == source && reply == current) finish(current);
                    });
                }
                if (phrase != null) {
                    requestTranscript(source, phrase);
                } else if (previouslyCapturing && !vad.capturing()) {
                    if (source.handsFree && SystemClock.elapsedRealtime() >= source.commandDeadline) source.waitingForWake = true;
                    captureState(source, source.idleState());
                }
            }
        } catch (SecurityException failure) {
            captureError(source, "Разрешите Drive Copilot доступ к микрофону.");
        } catch (RuntimeException failure) {
            captureError(source, MICROPHONE);
        } finally {
            if (noise != null) noise.release();
            if (recorder != null) source.release(recorder);
        }
    }

    private static boolean recordingSilenced(AudioRecord record) {
        if (Build.VERSION.SDK_INT < 29) return false;
        AudioRecordingConfiguration config = record.getActiveRecordingConfiguration();
        return config != null && config.isClientSilenced();
    }

    private static AudioRecord openRecorder() {
        int minimum = AudioRecord.getMinBufferSize(RATE, INPUT, FORMAT);
        if (minimum <= 0) return null;
        for (int input : new int[]{MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC}) {
            AudioRecord candidate = null;
            try {
                candidate = new AudioRecord(input, RATE, INPUT, FORMAT, Math.max(minimum * 2, FRAME * 8));
                if (candidate.getState() == AudioRecord.STATE_INITIALIZED) {
                    candidate.startRecording();
                    if (candidate.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        AudioRecord ready = candidate;
                        candidate = null;
                        return ready;
                    }
                }
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // Try the device's ordinary microphone source next.
            } finally {
                if (candidate != null) candidate.release();
            }
        }
        return null;
    }

    private boolean echoBlocked() {
        Playback playing = reply;
        return SystemClock.elapsedRealtime() < echoUntil
                || (playing != null && playing.started && !playing.isolated);
    }

    private void requestTranscript(Capture source, Segment phrase) {
        if (source.cancelled || closed) return;
        source.transcribing = true;
        String provider = recognitionProvider;
        boolean wakeCheck = source.waitingForWake;
        if (!wakeCheck) captureState(source, State.TRANSCRIBING);
        try {
            recognition.execute(() -> {
                String text = "";
                String problem = null;
                long inferenceAt = SystemClock.elapsedRealtime();
                try {
                    if (source.cancelled) return;
                    text = wakeCheck ? speechEngine.commandAfterWake(phrase.wav(), source.wakeName)
                            : speechEngine.transcribe(phrase.wav(), provider).trim();
                } catch (IOException failure) {
                    problem = message(failure, "Распознавание недоступно. Повторите фразу.");
                }
                String recognized = text;
                String error = problem;
                long recognitionMs = SystemClock.elapsedRealtime()-inferenceAt;
                ui.post(() -> {
                    if (mic != source) return;
                    source.transcribing = false;
                    if (awaitingReply || wakeCheck != source.waitingForWake) {
                        source.state = source.idleState();
                        publish();
                        return;
                    }
                    if (wakeCheck) {
                        if (error != null) captureError(source, error);
                        else if (recognized != null) {
                            stopSpeaking();
                            listener.onWakeDetected();
                            if (recognized.isEmpty()) waitForCommand(source);
                            else listener.onTranscript(recognized, phrase.endedAt);
                        }
                        return;
                    }
                    CooDiagnostics.add(activity,"recognition",error!=null?"error":
                            recognized.isEmpty()?"empty":"complete",provider,recognitionMs);
                    if (source.handsFree) source.waitingForWake = true;
                    source.state = source.idleState();
                    publish();
                    if (error != null) listener.onVoiceError(error);
                    else if (recognized.isEmpty()) listener.onVoiceError("Не удалось разобрать фразу. Повторите.");
                    else listener.onTranscript(recognized, phrase.endedAt);
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Activity closed while this sample was being recorded.
        }
    }

    private void prepare(Playback clip, String text) {
        AudioTrack track = null;
        try {
            String cacheKey = clip.speaker + "\n" + text;
            Pcm pcm = clips.get(cacheKey);
            if (pcm == null && reply == clip) {
                try {
                    pcm = Pcm.decode(speechEngine.synthesize(text, clip.speaker));
                } catch (IOException error) {
                    if (error instanceof DriveApi.HttpError && ((DriveApi.HttpError) error).status == 404) {
                        ui.post(() -> finish(clip));
                        return;
                    }
                    if (reply != clip) return;
                    try {
                        pcm = localSpeech.render(text);
                    } catch (IOException fallback) {
                        error.addSuppressed(fallback);
                        throw error;
                    }
                }
                clips.put(cacheKey, pcm);
            }
            if (pcm == null || reply != clip || Thread.currentThread().isInterrupted()) return;
            int channels = pcm.channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            track = new AudioTrack.Builder().setAudioAttributes(SPEECH)
                    .setAudioFormat(new AudioFormat.Builder().setChannelMask(channels)
                            .setSampleRate(pcm.rate).setEncoding(FORMAT).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.length).build();
            if (track.write(pcm.bytes, pcm.offset, pcm.length) != pcm.length
                    || track.getState() != AudioTrack.STATE_INITIALIZED) throw new IOException("Android не загрузил звук ответа.");
            if (reply != clip || (clip.id != null && !clip.id.startsWith("coo-") && !api.validateSpeech(clip.id))) {
                ui.post(() -> finish(clip));
                return;
            }
            Pcm ready = pcm;
            AudioTrack prepared = track;
            track = null;
            ui.post(() -> play(clip, prepared, ready));
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException | LinkageError failure) {
            ui.post(() -> {
                if (reply != clip) return;
                finish(clip);
                listener.onVoiceError(failure instanceof Exception
                        ? message((Exception) failure, "Не удалось озвучить ответ.") : "Голос устройства недоступен.");
            });
        } finally {
            if (track != null) track.release();
        }
    }

    private void play(Playback clip, AudioTrack track, Pcm pcm) {
        if (reply != clip || closed) {
            track.release();
            return;
        }
        if (!clip.valid.getAsBoolean()) {
            track.release();
            finish(clip);
            return;
        }
        clip.track = track;
        ui.removeCallbacks(clip.prepareDeadline);
        CooDiagnostics.add(activity,"synthesis","complete","device",SystemClock.elapsedRealtime()-clip.queuedAt);
        clip.focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(SPEECH).setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(change -> {
                    if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                            || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) finish(clip);
                }, ui).build();
        try {
            if (audio.requestAudioFocus(clip.focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                throw new IOException("Звук занят другим приложением.");
            applySpeed(track, clip.speed);
            track.addOnRoutingChangedListener(router -> clip.isolated = isHeadphones(track.getRoutedDevice()), ui);
            clip.started = true;
            track.setPlaybackPositionUpdateListener(new AudioTrack.OnPlaybackPositionUpdateListener() {
                @Override public void onMarkerReached(AudioTrack source) { speechStarted(clip); }
                @Override public void onPeriodicNotification(AudioTrack source) {}
            }, ui);
            track.setNotificationMarkerPosition(pcm.onset);
            track.play();
            long deadline = SystemClock.elapsedRealtime() + Math.round(pcm.frames * 1000.0 / pcm.rate / clip.speed) + 1800;
            monitor(clip, pcm, deadline);
        } catch (IOException | RuntimeException failure) {
            finish(clip);
            listener.onVoiceError(message(failure, "Не удалось воспроизвести ответ."));
        }
    }

    static void applySpeed(AudioTrack track, float speed) {
        if (speed != 1f) track.setPlaybackParams(new PlaybackParams().allowDefaults().setSpeed(speed).setPitch(1f));
    }

    private void speechStarted(Playback clip) {
        if (reply != clip || clip.audible) return;
        clip.audible = true;
        if (clip.id != null) {
            played.add(clip.id);
            if (played.size() > 256) played.remove(played.iterator().next());
        }
        clip.isolated = isHeadphones(clip.track.getRoutedDevice());
        String startedAt = Instant.now().toString();
        if (clip.id != null) listener.onPlaybackStarted(clip.id, startedAt);
        if (clip.id != null && !clip.id.startsWith("coo-")) playbackLog.execute(() -> {
            try { api.markSpeechStarted(clip.id, startedAt); }
            catch (IOException failure) { Log.w("DriveCopilotVoice", "Could not record audio start"); }
        });
        publish();
    }

    private void monitor(Playback clip, Pcm pcm, long deadline) {
        if (reply != clip) return;
        int position = clip.track.getPlaybackHeadPosition();
        if (position >= pcm.onset) speechStarted(clip);
        if (position >= pcm.frames || SystemClock.elapsedRealtime() >= deadline) {
            finish(clip);
            if (!clip.audible) listener.onVoiceError("Android не начал воспроизводить ответ.");
        } else {
            ui.postDelayed(() -> monitor(clip, pcm, deadline), 30);
        }
    }

    private void finish(Playback clip) {
        if (reply != clip) return;
        if (clip.prepareDeadline!=null) ui.removeCallbacks(clip.prepareDeadline);
        if (clip.started && !clip.isolated) echoUntil = SystemClock.elapsedRealtime() + 200;
        reply = null;
        if (clip.work != null) clip.work.cancel(true);
        if (clip.track != null) {
            try {
                clip.track.pause();
                clip.track.flush();
            } catch (IllegalStateException ignored) {
                // A failed player can be released even when it cannot be paused.
            }
            clip.track.release();
        }
        if (clip.focus != null) audio.abandonAudioFocusRequest(clip.focus);
        publish();
    }

    private static boolean isHeadphones(AudioDeviceInfo device) {
        if (device == null) return false;
        int type = device.getType();
        // Bluetooth can also be a car loudspeaker. Allow barge-in only on
        // routes Android positively identifies as isolated.
        return type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                || type == AudioDeviceInfo.TYPE_USB_HEADSET || type == AudioDeviceInfo.TYPE_BLE_HEADSET;
    }

    private static String message(Exception failure, String backup) {
        String detail = failure.getMessage();
        if (failure instanceof java.net.SocketTimeoutException) return "Сервер отвечает слишком долго. Повторите.";
        if (failure instanceof java.net.UnknownHostException || failure instanceof java.net.ConnectException)
            return "Не удалось подключиться. Проверьте интернет.";
        if (failure instanceof javax.net.ssl.SSLException) return "Не удалось проверить HTTPS-соединение.";
        return failure instanceof IOException && detail != null && !detail.trim().isEmpty() ? detail : backup;
    }

    private static final class Capture {
        final boolean handsFree;
        final String wakeName;
        volatile boolean cancelled;
        volatile boolean transcribing;
        volatile boolean waitingForWake;
        volatile long commandDeadline;
        volatile State state = State.STARTING;
        private AudioRecord recorder;

        Capture(boolean handsFree, boolean waitingForWake, String wakeName) {
            this.handsFree = handsFree;
            this.waitingForWake = waitingForWake;
            this.wakeName = wakeName;
        }

        State idleState() { return waitingForWake ? State.WAITING_WAKE : State.LISTENING; }

        synchronized boolean attach(AudioRecord record) {
            if (cancelled) return false;
            recorder = record;
            return true;
        }

        synchronized void cancel() {
            cancelled = true;
            if (recorder != null) {
                try { recorder.stop(); }
                catch (IllegalStateException ignored) {}
            }
        }

        synchronized void release(AudioRecord record) {
            recorder = null;
            record.release();
        }
    }

    private static final class Playback {
        final String id;
        final int speaker;
        final float speed;
        volatile boolean started;
        volatile boolean isolated;
        boolean audible;
        long queuedAt;
        Runnable prepareDeadline;
        java.util.function.BooleanSupplier valid = () -> true;
        Future<?> work;
        AudioTrack track;
        AudioFocusRequest focus;

        Playback(String id, int speaker, float speed) { this.id = id; this.speaker = speaker; this.speed = speed; }
    }

    private static final class Segment {
        final short[] samples;
        final String endedAt;

        Segment(short[] samples, long endedAt) {
            this.samples = samples;
            this.endedAt = Instant.ofEpochMilli(endedAt).toString();
        }

        byte[] wav() {
            int bytes = samples.length * 2;
            ByteBuffer out = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
            out.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157);
            out.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1);
            out.putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16);
            out.putInt(0x61746164).putInt(bytes);
            int peak = 1;
            for (short sample : samples) peak = Math.max(peak, Math.abs((int) sample));
            double gain = peak < 9_830 ? Math.min(4.0, 9_830.0 / peak) : 1.0;
            for (short sample : samples) out.putShort((short) Math.round(sample * gain));
            return out.array();
        }
    }

    private static final class Segmenter {
        private final short[] lead = new short[FRAME * 8];
        private final short[] samples = new short[RATE * 12];
        private int nextLead;
        private int leadSize;
        private int length;
        private int voiced;
        private int quiet;
        private long lastVoice;
        private double noise = 50;
        private double speechBand;
        private short previous;

        boolean capturing() { return length > 0; }

        Segment feed(short[] frame) {
            double sum = 0;
            double fullBand = 0;
            for (short sample : frame) {
                // Ignore steady low-frequency interference when detecting speech.
                speechBand = 0.94 * (speechBand + sample - previous);
                previous = sample;
                sum += speechBand * speechBand;
                fullBand += (double) sample * sample;
            }
            double level = Math.sqrt(sum / frame.length);
            boolean speech = sum >= fullBand * 0.09 && level > Math.max(180, noise * (capturing() ? 1.8 : 2.7));
            if (!capturing()) {
                System.arraycopy(frame, 0, lead, nextLead, FRAME);
                nextLead = (nextLead + FRAME) % lead.length;
                leadSize = Math.min(leadSize + FRAME, lead.length);
                voiced = speech ? voiced + 1 : 0;
                if (!speech) noise = noise * 0.95 + level * 0.05;
                if (voiced < 3) return null;
                int start = (nextLead - leadSize + lead.length) % lead.length;
                int first = Math.min(leadSize, lead.length - start);
                System.arraycopy(lead, start, samples, 0, first);
                System.arraycopy(lead, 0, samples, first, leadSize - first);
                length = leadSize;
            } else {
                System.arraycopy(frame, 0, samples, length, FRAME);
                length += FRAME;
                if (speech) voiced++;
            }
            quiet = speech ? 0 : quiet + 1;
            if (speech) lastVoice = System.currentTimeMillis();
            if (quiet < 16 && length < samples.length) return null;
            Segment clip = voiced >= 6 ? new Segment(Arrays.copyOf(samples, length), lastVoice) : null;
            reset();
            return clip;
        }

        void reset() {
            nextLead = leadSize = length = voiced = quiet = 0;
            speechBand = 0;
            previous = 0;
        }
    }

    private static final class Pcm {
        final byte[] bytes;
        final int channels, rate, offset, length, frames, onset;

        private Pcm(byte[] bytes, int channels, int rate, int offset, int length, int onset) {
            this.bytes = bytes;
            this.channels = channels;
            this.rate = rate;
            this.offset = offset;
            this.length = length;
            this.frames = length / (channels * 2);
            this.onset = onset;
        }

        static Pcm decode(byte[] bytes) throws IOException {
            if (bytes == null || bytes.length < 44) throw new IOException("Сервер вернул пустой звук.");
            ByteBuffer wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            if (wav.getInt(0) != 0x46464952 || wav.getInt(8) != 0x45564157)
                throw new IOException("Ожидался ответ в формате WAV.");
            int format = 0, channels = 0, rate = 0, bits = 0, offset = 0, length = 0;
            for (int pos = 12; pos + 8 <= bytes.length; ) {
                int tag = wav.getInt(pos);
                int count = wav.getInt(pos + 4);
                int start = pos + 8;
                if (count < 0 || count > bytes.length - start) throw new IOException("Файл озвучивания повреждён.");
                if (tag == 0x20746d66 && count >= 16) {
                    format = wav.getShort(start);
                    channels = wav.getShort(start + 2);
                    rate = wav.getInt(start + 4);
                    bits = wav.getShort(start + 14);
                } else if (tag == 0x61746164) {
                    offset = start;
                    length = count;
                }
                pos = start + count + (count & 1);
            }
            if (format != 1 || (channels != 1 && channels != 2) || rate < 8_000 || rate > 96_000
                    || bits != 16 || length < channels * 2 || length % (channels * 2) != 0)
                throw new IOException("Android не поддерживает формат озвучивания.");
            for (int pos = offset; pos < offset + length; pos += 2) {
                if (Math.abs((int) wav.getShort(pos)) >= 80)
                    return new Pcm(bytes, channels, rate, offset, length, (pos - offset) / (channels * 2) + 1);
            }
            throw new IOException("Ответ не содержит звука.");
        }
    }

    private final class LocalSpeech {
        private final ConcurrentHashMap<String, CountDownLatch> pending = new ConcurrentHashMap<>();
        private final Set<String> succeeded = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
        private final CountDownLatch initialized = new CountDownLatch(1);
        private final TextToSpeech engine;
        private volatile boolean ready;

        LocalSpeech() {
            engine = new TextToSpeech(activity.getApplicationContext(), result -> ui.post(() -> initialize(result)));
        }

        private void initialize(int result) {
            try {
                if (closed || result != TextToSpeech.SUCCESS) return;
                Set<Voice> voices = engine.getVoices();
                if (voices == null) return;
                for (Voice voice : voices) {
                    if (!voice.isNetworkConnectionRequired() && "ru".equals(voice.getLocale().getLanguage())
                            && (voice.getFeatures() == null || !voice.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))
                            && engine.setVoice(voice) == TextToSpeech.SUCCESS) {
                        ready = true;
                        break;
                    }
                }
                if (!ready) return;
                engine.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) {}
                    @Override public void onDone(String id) { complete(id, true); }
                    @Override public void onError(String id) { complete(id, false); }
                    @Override public void onStop(String id, boolean interrupted) { complete(id, false); }
                });
            } catch (RuntimeException failure) {
                ready = false;
            } finally {
                initialized.countDown();
            }
        }

        private void complete(String id, boolean successful) {
            CountDownLatch done = pending.get(id);
            if (done == null) return;
            if (successful) succeeded.add(id);
            done.countDown();
        }

        Pcm render(String text) throws IOException, InterruptedException {
            if (!initialized.await(1500, TimeUnit.MILLISECONDS) || !ready || closed)
                throw new IOException("Озвучивание недоступно. В Android можно установить русский голос.");
            File output = File.createTempFile("drive-speech-", ".wav", activity.getCacheDir());
            String id = output.getName();
            try {
                CountDownLatch done = new CountDownLatch(1);
                pending.put(id, done);
                if (engine.synthesizeToFile(text, null, output, id) != TextToSpeech.SUCCESS
                        || !done.await(4, TimeUnit.SECONDS) || !succeeded.remove(id))
                    throw new IOException("Не удалось озвучить ответ.");
                return Pcm.decode(Files.readAllBytes(output.toPath()));
            } finally {
                pending.remove(id);
                succeeded.remove(id);
                if (!output.delete()) output.deleteOnExit();
            }
        }

        void shutdown() {
            for (CountDownLatch latch : pending.values()) latch.countDown();
            engine.stop();
            engine.shutdown();
        }
    }
}
