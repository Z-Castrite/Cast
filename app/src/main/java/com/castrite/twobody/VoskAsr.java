package com.castrite.twobody;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.StorageService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 离线 ASR：Vosk + 中文小模型（assets/model-cn，CI 构建时下载）。
 *
 * 它只做一件事：把 PCM 变成「词 + 起止时间」。
 * 时间戳是给下一层用的——DSP 要按每个词的 [start, end] 去取它那段时间的
 * 音高/音量，给每个词打上声学标签，再交给情绪模型和主意识。
 *
 * 为什么是 Vosk 而不是 sherpa-onnx：
 *   1. 它直接给词级时间戳（result 数组里每个 word 带 start/end），不用自己做对齐；
 *   2. Android 依赖干净（Maven Central 的 aar + JNA），不用 CMake/native 编译；
 *   3. 中文小模型只有 43MB，够用于「一句话」识别。
 *   代价是精度不如云端，但离线、不依赖任何系统识别服务。
 */
public class VoskAsr {

    /** 一个词和它被念出来的时间窗（秒）。 */
    public static class Word {
        public final String text;
        public final float start;
        public final float end;

        public Word(String text, float start, float end) {
            this.text = text;
            this.start = start;
            this.end = end;
        }
    }

    private final Context ctx;
    private volatile Model model;
    private volatile boolean ready;
    private volatile String error = "";

    public VoskAsr(Context ctx) {
        this.ctx = ctx;
    }

    public boolean isReady() {
        return ready;
    }

    public String error() {
        return error;
    }

    /** 首次调用会把 assets 里的 model-cn 解压到 filesDir（43MB，几秒到几十秒）。 */
    public void init() {
        if (ready || model != null) {
            return;
        }
        try {
            // 用匿名类而不是 lambda：StorageService.Callback 是嵌套泛型接口，
            // javac 对双 lambda 的类型推断会犯迷糊（CI 里报过 incompatible parameter types）。
            StorageService.unpack(ctx, "model-cn", "model-cn",
                    new StorageService.Callback<Model>() {
                        @Override
                        public void onComplete(Model m) {
                            model = m;
                            ready = true;
                            error = "";
                        }
                    },
                    new StorageService.Callback<IOException>() {
                        @Override
                        public void onComplete(IOException e) {
                            error = String.valueOf(e == null ? "unknown" : e.getMessage());
                        }
                    });
        } catch (Throwable e) {
            error = String.valueOf(e.getMessage());
        }
    }

    /** 识别一段 16k 单声道 PCM。没就绪 / 失败返回 null。 */
    public List<Word> recognize(short[] pcm) {
        if (!ready || model == null || pcm == null || pcm.length == 0) {
            return null;
        }
        Recognizer rec = null;
        try {
            rec = new Recognizer(model, 16000.0f);
            byte[] bytes = new byte[pcm.length * 2];
            for (int i = 0; i < pcm.length; i++) {
                bytes[2 * i] = (byte) (pcm[i] & 0xFF);
                bytes[2 * i + 1] = (byte) ((pcm[i] >> 8) & 0xFF);
            }
            rec.acceptWaveForm(bytes, bytes.length);
            String json = rec.getFinalResult();
            return parse(json);
        } catch (Throwable e) {
            error = String.valueOf(e.getMessage());
            return null;
        } finally {
            if (rec != null) {
                try {
                    rec.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private List<Word> parse(String json) {
        List<Word> out = new ArrayList<>();
        try {
            JSONObject o = new JSONObject(json == null ? "{}" : json);
            JSONArray arr = o.optJSONArray("result");
            if (arr == null) {
                return out;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject w = arr.getJSONObject(i);
                String t = w.optString("word", "").trim();
                if (t.isEmpty()) {
                    continue;
                }
                out.add(new Word(t,
                        (float) w.optDouble("start", 0),
                        (float) w.optDouble("end", 0)));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }
}
