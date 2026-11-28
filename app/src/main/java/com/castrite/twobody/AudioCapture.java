package com.castrite.twobody;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

/**
 * 耳朵的第一层：自己录音 + 本地 DSP 观测。
 *
 * 不依赖任何系统识别服务（SpeechRecognizer 在国行 ColorOS 上没有），
 * 也不依赖云。它只做一件事：把这段声音的"形状"量出来——
 * 音高轮廓、音量起伏、停顿、气声比例——说成人话交给主意识。
 *
 * **它不给情绪结论。** 不说"他在生气"，只说"这句比前一句低、快、停顿长"。
 * 判断归主意识，测量归这里。
 *
 * 第二层（离线 ASR，sherpa-onnx）留给下一步：那需要 native 库 + 模型，
 * 这一层先把"听出语气"跑通。
 */
public class AudioCapture {

    private static final int SAMPLE_RATE = 16000;
    private static final int FRAME = 320;          // 20ms
    private static final double VOICE_RMS = 0.012; // 低于这个当静音
    private static final int MIN_F0 = 60;          // Hz
    private static final int MAX_F0 = 400;         // Hz

    private final Context ctx;

    public AudioCapture(Context ctx) {
        this.ctx = ctx;
    }

    public boolean hasPermission() {
        return ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 录 seconds 秒，返回观测卡文字；录不到返回 null。 */
    public String recordAndDescribe(int seconds) {
        if (!hasPermission()) {
            return null;
        }
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            minBuf = SAMPLE_RATE;
        }
        AudioRecord rec = null;
        short[] data = new short[SAMPLE_RATE * seconds];
        int read = 0;
        try {
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf * 2, SAMPLE_RATE));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                return "（麦克风打不开）";
            }
            rec.startRecording();
            while (read < data.length) {
                int n = rec.read(data, read, data.length - read);
                if (n <= 0) {
                    break;
                }
                read += n;
            }
        } catch (Exception e) {
            return "（录音失败：" + e.getClass().getSimpleName() + "）";
        } finally {
            if (rec != null) {
                try {
                    rec.stop();
                } catch (Exception ignored) {
                }
                try {
                    rec.release();
                } catch (Exception ignored) {
                }
            }
        }
        if (read < FRAME * 10) {
            return "（没录到声音）";
        }
        return describe(data, read);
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

        // F0 统计
        double f0Sum = 0;
        int f0Count = 0;
        for (double f : f0Arr) {
            if (f > 0) {
                f0Sum += f;
                f0Count++;
            }
        }
        double f0Mean = f0Count > 0 ? f0Sum / f0Count : 0;

        // 前后段 F0 对比：说话过程中是升还是降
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

        // 停顿：连续静音 >= 0.3 秒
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
        if (best < 0.3 || bestLag == 0) {
            return 0;
        }
        return SAMPLE_RATE / (double) bestLag;
    }
}
