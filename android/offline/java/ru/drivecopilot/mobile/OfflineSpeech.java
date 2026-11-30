package ru.drivecopilot.mobile;

import android.content.Context;
import android.os.Process;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.chaquo.python.Python;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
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
    // The Russian vocabulary spells the activation word as two known words.
    private static final String WAKE_GRAMMAR = "[\"ко пилот\", \"пилот\", \"автопилот\", \"[unk]\"]";
    private final Context context;
    private final File directory;
    private final Object recognitionLock = new Object(), speechLock = new Object();
    private final AtomicBoolean recognitionWarmup = new AtomicBoolean(), voiceWarmup = new AtomicBoolean();
    private Model model;
    private OrtSession voice;
    private JSONObject vocabulary;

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

    String commandAfterWake(byte[] wav) throws IOException {
        if (wav.length <= WAV_HEADER) return null;
        byte[] pcm = Arrays.copyOfRange(wav, WAV_HEADER, wav.length);
        double end;
        synchronized (recognitionLock) {
            try (Recognizer recognizer = new Recognizer(loadRecognizer(), SAMPLE_RATE, WAKE_GRAMMAR)) {
                recognizer.setWords(true);
                JSONArray words = new JSONObject(recognizer.acceptWaveForm(pcm, pcm.length)
                        ? recognizer.getResult() : recognizer.getFinalResult()).optJSONArray("result");
                if (words == null || words.length() < 2) return null;
                JSONObject start = words.getJSONObject(0), finish = words.getJSONObject(1);
                if (!"ко".equals(start.optString("word")) || !"пилот".equals(finish.optString("word"))) return null;
                end = finish.getDouble("end");
                double onset = start.getDouble("start");
                if (onset > 0.35 || finish.getDouble("start") - start.getDouble("end") > 0.09 ||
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
                OrtEnvironment runtime = OrtEnvironment.getEnvironment();
                if (voice == null) {
                    Path weights = copyAsset("voice.onnx");
                    Path dictionary = copyAsset("vocab.json");
                    vocabulary = new JSONObject(new String(Files.readAllBytes(dictionary), StandardCharsets.UTF_8));
                    try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
                        options.setIntraOpNumThreads(2);
                        options.setInterOpNumThreads(1);
                        voice = runtime.createSession(weights.toString(), options);
                    }
                }
                long[] tokens = tokenize(text);
                if (tokens.length < 3) throw new IOException("Для этой фразы нет озвучки.");
                long[] mask = new long[tokens.length];
                Arrays.fill(mask, 1);
                try (OnnxTensor ids = OnnxTensor.createTensor(runtime, new long[][]{tokens});
                     OnnxTensor weights = OnnxTensor.createTensor(runtime, new long[][]{mask});
                     OnnxTensor speaker = OnnxTensor.createTensor(runtime, new long[]{speakerId == 1 ? 1 : 0})) {
                    Map<String, OnnxTensor> inputs = new HashMap<>();
                    inputs.put("input_ids", ids);
                    inputs.put("attention_mask", weights);
                    inputs.put("sid", speaker);
                    try (OrtSession.Result result = voice.run(inputs)) {
                        float[][] output = (float[][]) result.get(0).getValue();
                        return wave(output[0]);
                    }
                }
            } catch (OrtException | JSONException | RuntimeException | LinkageError error) {
                throw new IOException("Голос устройства недоступен.", error);
            }
        }
    }

    private long[] tokenize(String original) throws JSONException {
        String expanded = Python.getInstance().getModule("device_replay").callAttr("tts_words", original).toString();
        StringBuilder familiar = new StringBuilder(expanded.length());
        for (int i = 0; i < expanded.length(); i++) {
            char c = expanded.charAt(i);
            familiar.append(vocabulary.has(String.valueOf(c)) ? c : ' ');
        }
        String clean = familiar.toString().trim().replaceAll(" +", " ");
        long[] tokens = new long[2 * clean.length() + 1];
        for (int i = 0; i < clean.length(); i++) tokens[2 * i + 1] = vocabulary.getInt(String.valueOf(clean.charAt(i)));
        return tokens;
    }

    private static byte[] wave(float[] samples) throws IOException {
        if (samples.length == 0 || samples.length > SAMPLE_RATE * 40) throw new IOException("Некорректная длина ответа.");
        float peak = 0;
        for (float sample : samples) peak = Math.max(peak, Math.abs(sample));
        if (!Float.isFinite(peak) || peak == 0) throw new IOException("Не удалось озвучить ответ.");
        int length = samples.length * 2;
        ByteBuffer wav = ByteBuffer.allocate(WAV_HEADER + length).order(ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(36 + length).putInt(0x45564157);
        wav.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1);
        wav.putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort((short) 2).putShort((short) 16);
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
        Path temp = target.resolveSibling(file + ".tmp");
        try (InputStream input = context.getAssets().open("models/" + file)) {
            Files.copy(input, temp, StandardCopyOption.REPLACE_EXISTING);
        }
        return Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
    }
}
