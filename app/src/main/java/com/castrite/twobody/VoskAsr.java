package com.castrite.twobody;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 离线 ASR：Vosk + 中文小模型。
 *
 * 模型不再打进 APK 让系统自解压（那条路子不可靠，而且 APK 会涨到 67MB）。
 * 改成「插件下载」：第一次用到时下载 43MB 的 zip 到 filesDir，解压成 model-cn 目录，
 * 之后每次都直接从目录加载。APK 回到 16MB 左右。
 *
 * 两种用法：
 *   · recognize(pcm)     整段识别（🎤 录音条用）
 *   · newStream()        流式识别（语音通话用：边喂 PCM 边出临时文字，句末拿词级结果）
 *
 * 词级时间戳是给 DSP 对齐用的——每个词带 start/end，DSP 按这个去取那段时间的音高/音量。
 */
public class VoskAsr {

    /** 模型 zip（alphacephei 官方镜像，43MB）。 */
    public static final String MODEL_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip";
    private static final String MODEL_DIR = "model-cn";
    private static final String MODEL_ZIP_TOP = "vosk-model-small-cn-0.22/";
    private static final String MODEL_MARK = "am/final.mdl";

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

    /** 下载进度回调（percent 0~100）。 */
    public interface DownloadListener {
        void onProgress(int percent);

        void onDone(boolean ok, String message);
    }

    /** 流式识别会话：一句话一个。 */
    public class Stream {
        private final Recognizer rec;
        private boolean closed;

        Stream() throws Exception {
            rec = new Recognizer(model, 16000.0f);
        }

        /** 喂一块 PCM，返回当前的临时文字（可能为空）。 */
        public String feed(short[] pcm) {
            if (rec == null || closed || pcm == null || pcm.length == 0) {
                return null;
            }
            try {
                byte[] b = toBytes(pcm);
                rec.acceptWaveForm(b, b.length);
                JSONObject o = new JSONObject(rec.getPartialResult());
                String s = o.optString("partial", "").trim();
                return s.isEmpty() ? null : s;
            } catch (Throwable e) {
                return null;
            }
        }

        /** 结束这句，拿词级结果（带时间戳）。 */
        public List<Word> finish() {
            if (rec == null || closed) {
                return new ArrayList<>();
            }
            try {
                return parse(rec.getFinalResult());
            } catch (Throwable e) {
                return new ArrayList<>();
            } finally {
                close();
            }
        }

        public void close() {
            if (rec != null && !closed) {
                closed = true;
                try {
                    rec.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private final Context ctx;
    private volatile Model model;
    private volatile boolean ready;
    private volatile boolean loading;
    private volatile boolean downloading;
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

    public File modelDir() {
        return new File(ctx.getFilesDir(), MODEL_DIR);
    }

    /** 模型文件在不在（下载解压过）。 */
    public boolean modelFilesExist() {
        return new File(modelDir(), MODEL_MARK).exists();
    }

    /** 加载模型（后台线程，几秒）。模型文件不在就失败。 */
    public void loadModel() {
        if (ready || loading) {
            return;
        }
        if (!modelFilesExist()) {
            error = "模型还没下载";
            return;
        }
        loading = true;
        new Thread(() -> {
            try {
                model = new Model(modelDir().getAbsolutePath());
                ready = true;
                error = "";
            } catch (Throwable e) {
                error = String.valueOf(e.getMessage());
            } finally {
                loading = false;
            }
        }, "vosk-load").start();
    }

    /** 兼容旧调用。 */
    public void init() {
        loadModel();
    }

    /** 下载模型 zip 并解压到 model-cn。后台线程。 */
    public void downloadModel(DownloadListener listener) {
        if (downloading) {
            return;
        }
        if (modelFilesExist()) {
            if (listener != null) {
                listener.onDone(true, "已经有模型了");
            }
            return;
        }
        downloading = true;
        new Thread(() -> {
            File zip = new File(ctx.getFilesDir(), "vosk-model.zip");
            try {
                URL url = new URL(MODEL_URL);
                HttpURLConnection c = (HttpURLConnection) url.openConnection();
                c.setConnectTimeout(30_000);
                c.setReadTimeout(60_000);
                c.connect();
                if (c.getResponseCode() != 200) {
                    throw new IOException("HTTP " + c.getResponseCode());
                }
                long total = c.getContentLength();
                InputStream in = c.getInputStream();
                FileOutputStream out = new FileOutputStream(zip);
                byte[] buf = new byte[16384];
                long got = 0;
                int n;
                int lastPct = -1;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    got += n;
                    if (total > 0 && listener != null) {
                        int pct = (int) (got * 100 / total);
                        if (pct != lastPct) {
                            lastPct = pct;
                            listener.onProgress(pct);
                        }
                    }
                }
                out.close();
                in.close();
                c.disconnect();

                unzip(zip, modelDir());
                //noinspection ResultOfMethodCallIgnored
                zip.delete();

                if (modelFilesExist()) {
                    if (listener != null) {
                        listener.onDone(true, "ok");
                    }
                } else {
                    if (listener != null) {
                        listener.onDone(false, "解压后没找到模型文件");
                    }
                }
            } catch (Throwable e) {
                //noinspection ResultOfMethodCallIgnored
                zip.delete();
                if (listener != null) {
                    listener.onDone(false, String.valueOf(e.getMessage()));
                }
            } finally {
                downloading = false;
            }
        }, "vosk-download").start();
    }

    private void unzip(File zip, File dest) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        dest.mkdirs();
        ZipInputStream zin = new ZipInputStream(new FileInputStream(zip));
        ZipEntry e;
        byte[] buf = new byte[16384];
        while ((e = zin.getNextEntry()) != null) {
            String name = e.getName();
            if (name.startsWith(MODEL_ZIP_TOP)) {
                name = name.substring(MODEL_ZIP_TOP.length());
            }
            if (name.isEmpty()) {
                continue;
            }
            File f = new File(dest, name);
            if (e.isDirectory()) {
                //noinspection ResultOfMethodCallIgnored
                f.mkdirs();
                continue;
            }
            File parent = f.getParentFile();
            if (parent != null) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            FileOutputStream out = new FileOutputStream(f);
            int n;
            while ((n = zin.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.close();
        }
        zin.close();
    }

    /** 整段识别（🎤 录音条）。没就绪 / 失败返回 null。 */
    public List<Word> recognize(short[] pcm) {
        if (!ready || model == null || pcm == null || pcm.length == 0) {
            return null;
        }
        Recognizer rec = null;
        try {
            rec = new Recognizer(model, 16000.0f);
            byte[] bytes = toBytes(pcm);
            rec.acceptWaveForm(bytes, bytes.length);
            return parse(rec.getFinalResult());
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

    /** 新开一个流式会话。模型没好返回 null。 */
    public Stream newStream() {
        if (!ready || model == null) {
            return null;
        }
        try {
            return new Stream();
        } catch (Throwable e) {
            error = String.valueOf(e.getMessage());
            return null;
        }
    }

    private static byte[] toBytes(short[] pcm) {
        byte[] bytes = new byte[pcm.length * 2];
        for (int i = 0; i < pcm.length; i++) {
            bytes[2 * i] = (byte) (pcm[i] & 0xFF);
            bytes[2 * i + 1] = (byte) ((pcm[i] >> 8) & 0xFF);
        }
        return bytes;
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
