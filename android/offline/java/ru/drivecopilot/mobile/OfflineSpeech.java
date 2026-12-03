package ru.drivecopilot.mobile;

import android.content.Context;
import android.os.Process;

import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.GenerationConfig;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONException;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

final class OfflineSpeech {
    private static final String ASR = "vosk-model-small-ru-0.22";
    private static final int SAMPLE_RATE = 16000;
    private static final int WAV_HEADER = 44;
    // The exported voice styles are sorted F1–F5, M1–M5.
    private static final int FEMALE_VOICE = 0;
    private static final int MALE_VOICE = 5;
    private static final int DRIVER_VOICE_STEPS = 4;
    // The Russian vocabulary spells the activation word as two known words.
    private static final String WAKE_GRAMMAR = "[\"ко пилот\", \"пилот\", \"автопилот\", \"[unk]\"]";
    private final Context context;
    private final File directory;
    private final Object recognitionLock = new Object(), speechLock = new Object();
    private final AtomicBoolean recognitionWarmup = new AtomicBoolean(), voiceWarmup = new AtomicBoolean();
    private Model model;
    private OfflineTts voice;

    OfflineSpeech(Context context) {
        this.context = context;
        directory = new File(context.getFilesDir(), "voice-models-v1");
    }

    void prepareInBackground(boolean withVoice) {
        if (recognitionWarmup.compareAndSet(false, true)) startWarmup("DriveLocalRecognizer", () -> {
            synchronized (recognitionLock) { loadRecognizer(); }
        });
        if (withVoice && voiceWarmup.compareAndSet(false, true))
            startWarmup("DriveLocalVoice", () -> synthesize("Слушаю.", 0));
    }

    private interface Preparation { void load() throws IOException; }

    private static void startWarmup(String name, Preparation action) {
        Thread thread = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            try { action.load(); }
            catch (IOException | RuntimeException | LinkageError error) {
                android.util.Log.w("DriveCopilot", "Speech preparation failed", error);
            }
        }, name);
        thread.start();
    }

    private Model loadRecognizer() throws IOException {
        if (model == null) model = new Model(unpackRecognizer().getPath());
        return model;
    }

    String transcribe(byte[] wav) throws IOException {
        return transcribe(wav, WAV_HEADER);
    }

    private String transcribe(byte[] wav, int offset) throws IOException {
        if (wav.length <= offset) return "";
        synchronized (recognitionLock) {
            try {
                try (Recognizer recognizer = new Recognizer(loadRecognizer(), SAMPLE_RATE)) {
                    int step = 8000;
                    byte[] chunk = new byte[step];
                    StringBuilder text = new StringBuilder();
                    for (int pos = offset; pos < wav.length; pos += step) {
                        int length = Math.min(step, wav.length - pos);
                        System.arraycopy(wav, pos, chunk, 0, length);
                        if (recognizer.acceptWaveForm(chunk, length)) appendText(text, recognizer.getResult());
                    }
                    appendText(text, recognizer.getFinalResult());
                    return text.toString();
                }
            } catch (JSONException | RuntimeException | LinkageError error) {
                throw new IOException("Не удалось распознать речь на устройстве.", error);
            }
        }
    }

    String commandAfterWake(byte[] wav, String name) throws IOException {
        if (wav.length <= WAV_HEADER) return null;
        byte[] pcm = Arrays.copyOfRange(wav, WAV_HEADER, wav.length);
        String wake = DriverVoice.safeWakeName(name).toLowerCase(java.util.Locale.ROOT);
        boolean copilot = DriverVoice.DEFAULT_WAKE.equals(name);
        String grammar = copilot ? WAKE_GRAMMAR : new JSONArray().put(wake).put("[unk]").toString();
        double end;
        synchronized (recognitionLock) {
            try (Recognizer recognizer = new Recognizer(loadRecognizer(), SAMPLE_RATE, grammar)) {
                recognizer.setWords(true);
                JSONArray words = new JSONObject(recognizer.acceptWaveForm(pcm, pcm.length)
                        ? recognizer.getResult() : recognizer.getFinalResult()).optJSONArray("result");
                if (words == null || words.length() < (copilot ? 2 : 1)) return null;
                JSONObject start = words.getJSONObject(0), finish = words.getJSONObject(copilot ? 1 : 0);
                if (copilot ? !"ко".equals(start.optString("word")) || !"пилот".equals(finish.optString("word"))
                        : !wake.equals(start.optString("word"))) return null;
                end = finish.getDouble("end");
                double onset = start.getDouble("start");
                if (onset > 0.42 || (copilot && finish.getDouble("start") - start.getDouble("end") > 0.18) ||
                        end - onset < 0.32 || end - onset > 1.25 ||
                        start.optDouble("conf", 0) < 0.54 || finish.optDouble("conf", 0) < 0.75) return null;
            } catch (JSONException | RuntimeException | LinkageError error) {
                throw new IOException("Не удалось включить активацию по слову.", error);
            }
        }
        int offset = WAV_HEADER + (int) Math.max(0, (end - 0.025) * SAMPLE_RATE) * 2;
        if (wav.length - offset < (int) (0.36 * SAMPLE_RATE) * 2) return "";
        return transcribe(wav, offset);
    }

    private static void appendText(StringBuilder text, String result) throws JSONException {
        String part = new JSONObject(result).optString("text").trim();
        if (!part.isEmpty()) {
            if (text.length() > 0) text.append(' ');
            text.append(part);
        }
    }

    byte[] synthesize(String text, int speakerId) throws IOException {
        synchronized (speechLock) {
            try {
                String expanded = OfflineApplication.python(context).getModule("backend.drive_copilot.ai")
                        .callAttr("speech_text", text).toString();
                if (expanded.isBlank()) throw new IOException("Для этой фразы нет озвучки.");
                GenerationConfig generation = new GenerationConfig();
                generation.setSid(speakerId == 1 ? MALE_VOICE : FEMALE_VOICE);
                generation.setSpeed(1.05f);
                generation.setNumSteps(DRIVER_VOICE_STEPS);
                generation.setExtra(Collections.singletonMap("lang", "ru"));
                GeneratedAudio audio = loadVoice().generateWithConfig(expanded, generation);
                return wave(audio.getSamples(), audio.getSampleRate());
            } catch (RuntimeException | LinkageError error) {
                throw new IOException("Голос устройства недоступен.", error);
            }
        }
    }

    private OfflineTts loadVoice() throws IOException {
        if (voice == null) {
            OfflineTtsSupertonicModelConfig paths = new OfflineTtsSupertonicModelConfig(
                    copyAsset("supertonic/duration_predictor.int8.onnx").toString(),
                    copyAsset("supertonic/text_encoder.int8.onnx").toString(),
                    copyAsset("supertonic/vector_estimator.int8.onnx").toString(),
                    copyAsset("supertonic/vocoder.int8.onnx").toString(),
                    copyAsset("supertonic/tts.json").toString(),
                    copyAsset("supertonic/unicode_indexer.bin").toString(),
                    copyAsset("supertonic/voice.bin").toString());
            OfflineTtsModelConfig modelConfig = new OfflineTtsModelConfig();
            modelConfig.setSupertonic(paths);
            modelConfig.setNumThreads(2);
            OfflineTtsConfig config = new OfflineTtsConfig();
            config.setModel(modelConfig);
            voice = new OfflineTts(null, config);
        }
        return voice;
    }

    private static byte[] wave(float[] samples, int sampleRate) throws IOException {
        if (sampleRate <= 0 || samples.length == 0 || samples.length > sampleRate * 40) throw new IOException("Некорректная длина ответа.");
        float peak = 0;
        for (float sample : samples) peak = Math.max(peak, Math.abs(sample));
        if (!Float.isFinite(peak) || peak == 0) throw new IOException("Не удалось озвучить ответ.");
        int length = samples.length * 2;
        ByteBuffer wav = ByteBuffer.allocate(WAV_HEADER + length).order(ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(36 + length).putInt(0x45564157);
        wav.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1);
        wav.putInt(sampleRate).putInt(sampleRate * 2).putShort((short) 2).putShort((short) 16);
        wav.putInt(0x61746164).putInt(length);
        float gain = 28000 / peak;
        for (float sample : samples) wav.putShort((short) Math.round(sample * gain));
        return wav.array();
    }

    private File unpackRecognizer() throws IOException {
        Path base = directory.toPath();
        Path modelDirectory = base.resolve(ASR);
        Path complete = modelDirectory.resolve(".ready");
        if (Files.isRegularFile(complete)) return modelDirectory.toFile();
        Files.createDirectories(modelDirectory);
        try (ZipInputStream zip = new ZipInputStream(context.getAssets().open("models/" + ASR + ".zip"))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                Path target = base.resolve(entry.getName()).normalize();
                if (!target.startsWith(modelDirectory)) continue;
                if (entry.isDirectory()) Files.createDirectories(target);
                else {
                    Files.createDirectories(target.getParent());
                    Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        if (!Files.isRegularFile(modelDirectory.resolve("conf/model.conf"))) {
            throw new IOException("Модель распознавания отсутствует.");
        }
        Files.createFile(complete);
        return modelDirectory.toFile();
    }

    private Path copyAsset(String file) throws IOException {
        Path target = directory.toPath().resolve(file);
        if (Files.isRegularFile(target)) return target;
        Files.createDirectories(target.getParent());
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        try (InputStream input = context.getAssets().open("models/" + file)) {
            Files.copy(input, temp, StandardCopyOption.REPLACE_EXISTING);
        }
        return Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
    }
}
