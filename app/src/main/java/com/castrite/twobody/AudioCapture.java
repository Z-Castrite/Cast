package com.castrite.twobody;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.ByteArrayOutputStream;
import java.util.List;

/**
 * 耳朵的第一层：自己录音 + 本地 DSP 观测。
 *
 * 不依赖任何系统识别服务（SpeechRecognizer 在国行 ColorOS 上没有），也不依赖云。
 * 它只做一件事：把这段声音的"形状"量出来——音高轮廓、音量起伏、停顿、气声比例
 * ——说成人话交给主意识。
 *
 * **它不给情绪结论。** 不说"他在生气"，只说"这句比前一句低、快、停顿长"。
 * 判断归主意识，测量归这里。
 *
 * 用法（像微信语音条那样点一下开始、再点一下结束）：
 *
 *     audio.start();          // 开始录，最长 60 秒自动停
 *     ...                   // 用户点结束
 *     audio.stopAndDescribe(); // 返回观测卡文字
 */
public class AudioCapture {

    private static final int SAMPLE_RATE = 16000;
    private static final int FRAME = 320;          // 20ms
    private static final double VOICE_RMS = 0.008; // 低于这个当静音（手机麦克风增益普遍偏低，别定太高）
    private static final int MIN_F0 = 60;          // Hz
    private static final int MAX_F0 = 400;         // Hz
    /** 单次录音上限：60 秒（微信语音条的长度）。 */
    public static final int MAX_SECONDS = 60;

    private final Context ctx;
    private volatile boolean recording;
    private AudioRecord rec;
    private Thread reader;
    private final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
    /** 最近一次录音的 PCM，给 ASR 词级时间戳对齐用。 */
    private volatile short[] lastPcm;

    /** 常驻通话：一段说完就回调整段 PCM。 */
    public interface UtteranceListener {
        void onUtterance(short[] pcm);
    }

    /** 常驻通话：每 100ms 一块 PCM，active 表示当前在说话段里（流式识别用）。 */
    public interface BlockListener {
        void onBlock(short[] pcm, boolean active);
    }

    private volatile boolean streaming;
    private volatile int recordRate = SAMPLE_RATE;
    private UtteranceListener utteranceListener;
    private volatile BlockListener blockListener;
    private AudioRecord streamRec;
    private Thread streamThread;

    public void setBlockListener(BlockListener listener) {
        this.blockListener = listener;
    }

    public AudioCapture(Context ctx) {
        this.ctx = ctx;
    }

    public boolean hasPermission() {
        return ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    public boolean isRecording() {
        return recording;
    }

    /** 开始录。返回 false = 没权限 / 打不开。 */
    public synchronized boolean start() {
        if (recording) {
            return true;
        }
        if (!hasPermission()) {
            return false;
        }
        // 手机麦克风多数原生 48k；直接要 16k 时系统可能给的是质量很差的重采样，
        // Vosk 拿到就识别成一堆乱码。所以按 48k 录，自己降到 16k。
        final int rate = pickRecordRate();
        int minBuf = AudioRecord.getMinBufferSize(rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            minBuf = rate;
        }
        try {
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf * 2, rate));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                rec.release();
                rec = null;
                return false;
            }
            pcm.reset();
            recording = true;
            rec.startRecording();
            final AudioRecord r = rec;
            reader = new Thread(() -> {
                short[] raw = new short[Math.max(1600, rate / 10)];   // 100ms
                long maxSamples = (long) SAMPLE_RATE * MAX_SECONDS;  // 按 16k 计
                long total = 0;
                while (recording && total < maxSamples) {
                    int n = r.read(raw, 0, raw.length);
                    if (n <= 0) {
                        break;
                    }
                    short[] block = toTargetRate(raw, n, rate);
                    writeShorts(pcm, block, block.length);
                    total += block.length;
                }
                recording = false;                    // 到 60 秒自动停
            }, "twobody-ear");
            reader.start();
            return true;
        } catch (Exception e) {
            try {
                if (rec != null) {
                    rec.release();
                }
            } catch (Exception ignored) {
            }
            rec = null;
            recording = false;
            return false;
        }
    }

    /** 停止并分析。返回观测卡；没录到返回 null。 */
    public synchronized String stopAndDescribe() {
        recording = false;
        try {
            if (rec != null) {
                rec.stop();
            }
        } catch (Exception ignored) {
        }
        try {
            if (rec != null) {
                rec.release();
            }
        } catch (Exception ignored) {
        }
        rec = null;
        try {
            if (reader != null) {
                reader.join(800);
            }
        } catch (InterruptedException ignored) {
        }
        reader = null;

        byte[] bytes = pcm.toByteArray();
        if (bytes.length < FRAME * 10 * 2) {
            return null;
        }
        short[] data = new short[bytes.length / 2];
        for (int i = 0; i < data.length; i++) {
            data[i] = (short) ((bytes[2 * i] & 0xFF) | ((bytes[2 * i + 1] & 0xFF) << 8));
        }
        lastPcm = data;
        return describe(data, data.length);
    }

    /** 最近一次录音的 PCM（16k 单声道）。 */
    public short[] pcm() {
        return lastPcm;
    }

    // ------------------------------------------------------------ 常驻通话

    /**
     * 常驻听：一直录，按"有声/静音"断句，每说完一句回调一整段 PCM。
     *
     * 断句规则（故意简单，先能用）：
     *   · 连续 0.2 秒有声 → 开一段
     *   · 段内连续 0.8 秒静音 → 收一段（短于 0.5 秒的丢掉）
     *   · 单段最长 15 秒，强制收
     */
    public synchronized boolean startStreaming(UtteranceListener listener) {
        if (streaming) {
            return true;
        }
        if (recording || !hasPermission()) {
            return false;
        }
        recordRate = pickRecordRate();
        int minBuf = AudioRecord.getMinBufferSize(recordRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            minBuf = recordRate;
        }
        try {
            streamRec = new AudioRecord(MediaRecorder.AudioSource.MIC, recordRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf * 2, recordRate));
            if (streamRec.getState() != AudioRecord.STATE_INITIALIZED) {
                streamRec.release();
                streamRec = null;
                return false;
            }
            utteranceListener = listener;
            streaming = true;
            streamRec.startRecording();
            streamThread = new Thread(this::streamLoop, "twobody-call");
            streamThread.start();
            return true;
        } catch (Exception e) {
            try {
                if (streamRec != null) {
                    streamRec.release();
                }
            } catch (Exception ignored) {
            }
            streamRec = null;
            streaming = false;
            return false;
        }
    }

    public synchronized void stopStreaming() {
        streaming = false;
        try {
            if (streamRec != null) {
                streamRec.stop();
            }
        } catch (Exception ignored) {
        }
        try {
            if (streamRec != null) {
                streamRec.release();
            }
        } catch (Exception ignored) {
        }
        streamRec = null;
        utteranceListener = null;
    }

    public boolean isStreaming() {
        return streaming;
    }

    private void streamLoop() {
        short[] raw = new short[Math.max(1600, recordRate / 10)];   // 100ms @ 录音率
        ByteArrayOutputStream seg = new ByteArrayOutputStream();
        ByteArrayOutputStream pre = new ByteArrayOutputStream();
        int voicedBlocks = 0;
        int silentBlocks = 0;
        int segBlocks = 0;
        boolean active = false;
        AudioRecord r = streamRec;
        if (r == null) {
            return;
        }
        while (streaming && r == streamRec) {
            int n;
            try {
                n = r.read(raw, 0, raw.length);
            } catch (Exception e) {
                break;
            }
            if (n <= 0) {
                break;
            }
            short[] buf = toTargetRate(raw, n, recordRate);   // 统一降到 16k
            n = buf.length;
            double rms = 0;
            for (int i = 0; i < n; i++) {
                double v = buf[i] / 32768.0;
                rms += v * v;
            }
            rms = Math.sqrt(rms / Math.max(1, n));

            // 流式识别要每一块音频（含静音），active 表示这一块在处理前是否已经在段内
            BlockListener bl = blockListener;
            if (bl != null) {
                short[] copy = new short[n];
                System.arraycopy(buf, 0, copy, 0, n);
                try {
                    bl.onBlock(copy, active);
                } catch (Throwable ignored) {
                }
            }

            if (!active) {
                if (rms > VOICE_RMS) {
                    voicedBlocks++;
                    if (voicedBlocks >= 2) {            // 0.2s 有声：开一段
                        active = true;
                        seg.reset();
                        // 预缓冲：把触发前那几块也带上，别把首字切掉（Vosk 对开头很敏感）
                        short[] preS = toShorts(pre.toByteArray());
                        if (preS.length > 0) {
                            writeShorts(seg, preS, preS.length);
                        }
                        writeShorts(seg, buf, n);
                        segBlocks = 1;
                        silentBlocks = 0;
                        pre.reset();
                    }
                } else {
                    voicedBlocks = 0;
                    writePre(pre, buf, n);
                }
                continue;
            }

            writeShorts(seg, buf, n);
            segBlocks++;
            if (rms > VOICE_RMS) {
                silentBlocks = 0;
            } else {
                silentBlocks++;
            }

            boolean tooLong = segBlocks >= 150;         // 15s
            boolean ended = silentBlocks >= 8;          // 0.8s 静音
            if (tooLong || ended) {
                active = false;
                voicedBlocks = 0;
                if (segBlocks >= 5) {                   // 短于 0.5 秒的不要
                    final short[] pcm = toShorts(seg.toByteArray());
                    final UtteranceListener l = utteranceListener;
                    if (l != null && pcm.length > SAMPLE_RATE / 4) {
                        new Thread(() -> l.onUtterance(pcm), "twobody-utt").start();
                    }
                }
                seg.reset();
                segBlocks = 0;
                silentBlocks = 0;
            }
        }
        try {
            r.stop();
        } catch (Exception ignored) {
        }
    }

    /** 选一个手机真正支持的录音采样率：优先 48k（原生），不行退 16k。 */
    private static int pickRecordRate() {
        for (int rate : new int[]{48000, 44100, 16000}) {
            int b = AudioRecord.getMinBufferSize(rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (b > 0) {
                return rate;
            }
        }
        return SAMPLE_RATE;
    }

    /** 把录音率降到 16k（Vosk / DSP 都按 16k 算）。只做整数倍抽取，简单可靠。 */
    private static short[] toTargetRate(short[] in, int n, int rate) {
        if (rate == SAMPLE_RATE) {
            short[] out = new short[n];
            System.arraycopy(in, 0, out, 0, n);
            return out;
        }
        if (rate == 48000) {
            int m = n / 3;
            short[] out = new short[m];
            for (int i = 0; i < m; i++) {
                int a = in[3 * i];
                int b = in[3 * i + 1];
                int c = in[3 * i + 2];
                out[i] = (short) ((a + b + c) / 3);
            }
            return out;
        }
        // 44100 不是整数倍：线性插值到 16k
        double step = rate / (double) SAMPLE_RATE;
        int m = (int) (n / step);
        short[] out = new short[m];
        for (int i = 0; i < m; i++) {
            double pos = i * step;
            int i0 = (int) pos;
            int i1 = Math.min(i0 + 1, n - 1);
            double f = pos - i0;
            out[i] = (short) ((in[i0] * (1 - f)) + (in[i1] * f));
        }
        return out;
    }

    private static void writeShorts(ByteArrayOutputStream out, short[] data, int n) {
        for (int i = 0; i < n; i++) {
            int v = data[i];
            out.write(v & 0xFF);
            out.write((v >> 8) & 0xFF);
        }
    }

    /** 只保留最近约 0.3 秒（3 块）作为下一段的预缓冲。 */
    private static void writePre(ByteArrayOutputStream pre, short[] data, int n) {
        writeShorts(pre, data, n);
        byte[] all = pre.toByteArray();
        int keep = 3200 * 3;
        if (all.length > keep) {
            pre.reset();
            pre.write(all, all.length - keep, keep);
        }
    }

    private static short[] toShorts(byte[] bytes) {
        short[] data = new short[bytes.length / 2];
        for (int i = 0; i < data.length; i++) {
            data[i] = (short) ((bytes[2 * i] & 0xFF) | ((bytes[2 * i + 1] & 0xFF) << 8));
        }
        return data;
    }

    /**
     * 按 ASR 的词级时间戳，给每个词打上"念它时的声音"标签。
     *
     * 这是「同一个字不同语气」的落点：文字来自 ASR，标签来自 DSP，
     * 两边按时间戳对齐，一个字都不许错位。
     *
     * 输出示例：你[高·大] 今天[平·平] 又[高·大·停顿0.4s] 熬夜[低·小·拖长]
     */
    public String describeWithWords(List<VoskAsr.Word> words) {
        return describeWithWords(words, lastPcm);
    }

    /** 同上，但用指定的一段 PCM（常驻通话里每句话各算各的）。 */
    public String describeWithWords(List<VoskAsr.Word> words, short[] data) {
        if (data == null || data.length < FRAME || words == null || words.isEmpty()) {
            return null;
        }
        int frames = data.length / FRAME;
        double[] f0 = new double[frames];
        double[] rms = new double[frames];
        for (int i = 0; i < frames; i++) {
            int off = i * FRAME;
            double sum = 0;
            for (int j = 0; j < FRAME; j++) {
                double v = data[off + j] / 32768.0;
                sum += v * v;
            }
            rms[i] = Math.sqrt(sum / FRAME);
            f0[i] = rms[i] > VOICE_RMS ? estimateF0(data, off) : 0;
        }
        double medF0 = medianPositive(f0);
        double medRms = medianPositive(rms);

        StringBuilder sb = new StringBuilder();
        sb.append("我听到的话（每个词后面括号里，是念它时声音的样子）：\n");
        float prevEnd = 0;
        for (VoskAsr.Word w : words) {
            int i0 = Math.max(0, (int) Math.floor(w.start * 50));      // 20ms/帧 = 50 帧/秒
            int i1 = Math.min(frames - 1, (int) Math.ceil(w.end * 50));
            if (i1 < i0) {
                i1 = i0;
            }
            double fSum = 0;
            double rSum = 0;
            int n = 0;
            for (int i = i0; i <= i1 && i < frames; i++) {
                if (f0[i] > 0) {
                    fSum += f0[i];
                }
                rSum += rms[i];
                n++;
            }
            double mf = n > 0 ? fSum / n : 0;
            double mr = n > 0 ? rSum / n : 0;

            String pitch = "无音高";
            if (mf > 0 && medF0 > 0) {
                double d = (mf - medF0) / medF0;
                pitch = d > 0.10 ? "高" : (d < -0.10 ? "低" : "平");
            }
            String vol = "平";
            if (medRms > 0) {
                double d = (mr - medRms) / medRms;
                vol = d > 0.15 ? "大" : (d < -0.15 ? "小" : "平");
            }
            StringBuilder extra = new StringBuilder();
            if (w.end - w.start > 0.6) {
                extra.append("·拖长");
            }
            if (w.start - prevEnd > 0.3) {
                extra.append("·停顿").append(String.format("%.1f", w.start - prevEnd)).append("s");
            }
            prevEnd = w.end;

            sb.append(w.text).append("[").append(pitch).append("·").append(vol)
                    .append(extra).append("] ");
        }
        return sb.toString().trim();
    }

    /** 只取正数的中位数（音高/音量偶尔为 0，别把中位数带偏）。 */
    private static double medianPositive(double[] arr) {
        int n = 0;
        for (double v : arr) {
            if (v > 0) {
                n++;
            }
        }
        if (n == 0) {
            return 0;
        }
        double[] tmp = new double[n];
        int k = 0;
        for (double v : arr) {
            if (v > 0) {
                tmp[k++] = v;
            }
        }
        java.util.Arrays.sort(tmp);
        return tmp[n / 2];
    }

    /** 把 PCM 变成一段描述。只描述形状，不下结论。 */
    private String describe(short[] data, int n) {
        int frames = n / FRAME;
        double[] rmsArr = new double[frames];
        double[] f0Arr = new double[frames];
        double[] zcrArr = new double[frames];
        boolean[] voiced = new boolean[frames];

        for (int i = 0; i < frames; i++) {
            int off = i * FRAME;
            double sum = 0;
            int zc = 0;
            for (int j = 0; j < FRAME; j++) {
                double v = data[off + j] / 32768.0;
                sum += v * v;
                if (j > 0 && ((data[off + j] >= 0) != (data[off + j - 1] >= 0))) {
                    zc++;
                }
            }
            double rms = Math.sqrt(sum / FRAME);
            rmsArr[i] = rms;
            zcrArr[i] = zc / (double) FRAME;
            voiced[i] = rms > VOICE_RMS;
            f0Arr[i] = voiced[i] ? estimateF0(data, off) : 0;
        }

        double dur = n / (double) SAMPLE_RATE;
        int voicedFrames = 0;
        double rmsSum = 0;
        double zcrSum = 0;
        for (int i = 0; i < frames; i++) {
            if (voiced[i]) {
                voicedFrames++;
                rmsSum += rmsArr[i];
                zcrSum += zcrArr[i];
            }
        }
        if (voicedFrames == 0) {
            return "（这段声音里没听到明显人声，可能只是环境噪音）";
        }
        double voicedDur = voicedFrames * FRAME / (double) SAMPLE_RATE;
        double rmsMean = rmsSum / voicedFrames;
        double rmsStd = 0;
        for (int i = 0; i < frames; i++) {
            if (voiced[i]) {
                double d = rmsArr[i] - rmsMean;
                rmsStd += d * d;
            }
        }
        rmsStd = Math.sqrt(rmsStd / voicedFrames);

        double f0Sum = 0;
        int f0Count = 0;
        for (double f : f0Arr) {
            if (f > 0) {
                f0Sum += f;
                f0Count++;
            }
        }
        double f0Mean = f0Count > 0 ? f0Sum / f0Count : 0;

        double frontSum = 0, backSum = 0;
        int frontN = 0, backN = 0;
        for (int i = 0; i < frames; i++) {
            if (f0Arr[i] <= 0) {
                continue;
            }
            if (i < frames / 2) {
                frontSum += f0Arr[i];
                frontN++;
            } else {
                backSum += f0Arr[i];
                backN++;
            }
        }
        double frontF0 = frontN > 0 ? frontSum / frontN : 0;
        double backF0 = backN > 0 ? backSum / backN : 0;

        int pauses = 0;
        double longestPause = 0;
        int run = 0;
        for (int i = 0; i < frames; i++) {
            if (!voiced[i]) {
                run++;
            } else {
                if (run * FRAME / (double) SAMPLE_RATE >= 0.3) {
                    pauses++;
                    longestPause = Math.max(longestPause, run * FRAME / (double) SAMPLE_RATE);
                }
                run = 0;
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("（我刚听到一段声音：共 ").append(String.format("%.1f", dur)).append(" 秒，")
                .append("出声约 ").append(String.format("%.1f", voicedDur)).append(" 秒");

        if (f0Mean > 0) {
            sb.append("；音高平均约 ").append(Math.round(f0Mean)).append(" Hz");
            if (frontF0 > 0 && backF0 > 0) {
                double pct = (backF0 - frontF0) / frontF0 * 100;
                if (Math.abs(pct) >= 6) {
                    sb.append("，后半段比前半段").append(pct > 0 ? "升高" : "降低")
                            .append("约 ").append(Math.round(Math.abs(pct))).append("%");
                }
            }
        } else {
            sb.append("；没抓到稳定的音高");
        }

        if (rmsStd / Math.max(rmsMean, 1e-6) > 0.6) {
            sb.append("；音量起伏较大");
        }

        sb.append("；");
        if (pauses > 0) {
            sb.append("中间停了 ").append(pauses).append(" 次，最长约 ")
                    .append(String.format("%.1f", longestPause)).append(" 秒");
        } else {
            sb.append("中间几乎没停");
        }

        double zcrMean = zcrSum / voicedFrames;
        if (zcrMean > 0.18) {
            sb.append("；气声比例偏高（说话气息重）");
        } else if (zcrMean < 0.07) {
            sb.append("；声音比较实");
        }

        sb.append("。这只是我听到的形状，不是结论。）");
        return sb.toString();
    }

    /** 自相关估 F0；估不出来返回 0。 */
    private double estimateF0(short[] data, int off) {
        int minLag = SAMPLE_RATE / MAX_F0;
        int maxLag = SAMPLE_RATE / MIN_F0;
        if (off + FRAME < maxLag) {
            return 0;
        }
        double best = 0;
        int bestLag = 0;
        int limit = Math.min(maxLag, FRAME - 1);
        for (int lag = minLag; lag <= limit; lag++) {
            double corr = 0;
            for (int i = 0; i < FRAME - lag; i++) {
                corr += (data[off + i] / 32768.0) * (data[off + i + lag] / 32768.0);
            }
            corr /= (FRAME - lag);
            if (corr > best) {
                best = corr;
                bestLag = lag;
            }
        }
        if (best < 0.25 || bestLag == 0) {
            return 0;
        }
        return SAMPLE_RATE / (double) bestLag;
    }
}
