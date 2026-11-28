package com.castrite.twobody;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.camera2.CameraCharacteristics;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity {

    private static final int REQ_RECALL = 100;
    private static final int REQ_PICK_IMAGE = 200;
    private static final int REQ_MIC = 300;
    private static final int REQ_NOTI = 400;
    private static final int REQ_CAM = 500;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private File files;
    private AgentDb agentDb;
    private long currentAgentId = 1;
    private final Map<Long, PyObject> engines = new HashMap<>();

    private volatile PyObject engine;
    private ChatDb db;
    private MessageAdapter adapter;
    private ListView list;
    private EditText input;
    private Button send;
    private Button callBtn;
    private TextView status;
    private TextView nameView;
    private boolean busy = false;
    private boolean foreground = false;
    private boolean pendingRewrite = false;
    private boolean voiceEnabled = false;
    private static final String CH_PROACTIVE = "proactive";
    private static final int NOTI_PROACTIVE = 9001;

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private SpeechRecognizer recognizer;

    /** 眼睛：常驻会话和一次性拍照都走它。 */
    private volatile CameraCapture camera;
    /** 耳朵：本地录音 + DSP 观测。 */
    private AudioCapture audio;
    /** 离线 ASR：Vosk，给词级时间戳。 */
    private VoskAsr asr;
    private boolean cameraResident = true;      // 设置：常驻 or 只看一眼
    private int cameraFacing = CameraCharacteristics.LENS_FACING_FRONT;
    private boolean cameraWasOn = false;        // 切后台前是否开着，回前台重开
    private volatile boolean watchRunning = false;
    private Thread watchThread;
    private boolean callMode = false;
    /** 常驻语音通话（录音分段 + 离线识别 + 听觉链路）。 */
    private volatile boolean voiceCall = false;
    private final Object callLock = new Object();
    private VoskAsr.Stream callStream;
    private long lastPartialAt = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        applyInsets();

        files = getFilesDir();
        list = findViewById(R.id.messages);
        input = findViewById(R.id.input);
        send = findViewById(R.id.send);
        status = findViewById(R.id.status);
        callBtn = findViewById(R.id.call);
        nameView = findViewById(R.id.name);

        adapter = new MessageAdapter(this);
        adapter.setOnSpeakListener(this::speakAloud);
        list.setAdapter(adapter);

        // 第一次启动：把打包进来的两套记忆导出来（陈长生 / 烬衫）
        SeedImporter.seedIfNeeded(this);

        // 谁在说话：登记表 + 各自独立的目录
        agentDb = new AgentDb(this);
        currentAgentId = agentDb.ensureDefault("烬衫");
        migrateToAgent(currentAgentId);

        Agent me = agentDb.get(currentAgentId);
        nameView.setText(me == null ? "烬衫" : me.name);
        nameView.setOnClickListener(v -> showAgentPicker());

        db = new ChatDb(this);
        loadHistory(currentAgentId);
        readVoiceEnabled();
        readCameraPrefs();
        startEngine(currentAgentId);

        initTts();

        send.setOnClickListener(v -> send());
        findViewById(R.id.peek).setOnClickListener(v -> peek());
        findViewById(R.id.mic).setOnClickListener(v -> startListen());
        findViewById(R.id.pick).setOnClickListener(v -> pickImage());
        findViewById(R.id.settings).setOnClickListener(v -> openSettings());
        findViewById(R.id.recall).setOnClickListener(v -> openRecall());
        callBtn.setOnClickListener(v -> toggleCall());
        findViewById(R.id.diary).setOnClickListener(v -> openDiary());
        Button camBtn = findViewById(R.id.camera);
        camBtn.setOnClickListener(v -> toggleCamera());
        // 长按 📷：随时切前后摄（不用进设置页）
        camBtn.setOnLongClickListener(v -> {
            switchCameraFacing();
            return true;
        });

        startKeepAlive();

        // 摄像头权限：它想自己看一眼的时候要用
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAM);
        }

        // 每晚 21 点后写日记
        startDiaryScheduler();

        // 主动搭话：后台攒着的消息，拉出来显示
        startProactivePoller();

        // 离线 ASR：模型是「插件」，第一次用到时下载 43MB 到 filesDir（不再打进 APK 让系统自解压）
        asr = new VoskAsr(this);
        if (asr.modelFilesExist()) {
            asr.loadModel();
        } else {
            addMessage(new Message(false,
                    "（语音模型还没下载，先拉 43MB，第一次用要等一会）",
                    System.currentTimeMillis(), null), false);
            asr.downloadModel(new VoskAsr.DownloadListener() {
                @Override
                public void onProgress(int percent) {
                    ui.post(() -> setStatus("下载语音模型 " + percent + "%"));
                }

                @Override
                public void onDone(boolean ok, String message) {
                    if (ok) {
                        asr.loadModel();
                        ui.post(() -> {
                            setStatus("空闲");
                            addMessage(new Message(false, "（语音模型就绪）",
                                    System.currentTimeMillis(), null), false);
                        });
                    } else {
                        ui.post(() -> {
                            setStatus("空闲");
                            addMessage(new Message(false, "（语音模型下载失败：" + message + "）",
                                    System.currentTimeMillis(), null), false);
                        });
                    }
                }
            });
        }

        // 冷启动就带着"重写日记"的请求（比如从日记页点按钮时 Main 已被回收）
        Intent start = getIntent();
        if (start != null && start.getBooleanExtra("rewrite_diary", false)) {
            start.removeExtra("rewrite_diary");
            pendingRewrite = true;   // 等引擎就绪再执行
        }
    }

    /** 每 30 秒问一次引擎：有没有它自己开口说的话。 */
    private void startProactivePoller() {
        new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(30 * 1000L);
                    final PyObject eng = engine;
                    if (eng == null) {
                        continue;
                    }
                    PyObject out = eng.callAttr("poll");
                    int n = out.callAttr("__len__").toInt();
                    for (int i = 0; i < n; i++) {
                        PyObject m = out.callAttr("__getitem__", i);
                        String text = m.callAttr("get", "text").toString();
                        String emo = m.callAttr("get", "emotions_text").toString();
                        final String e = (emo == null || emo.equals("None") || emo.isEmpty())
                                ? null : emo;
                        final String t = (text == null) ? "" : text;
                        if (!t.isEmpty()) {
                            final boolean fg = foreground;
                            ui.post(() -> {
                                addMessage(new Message(false, t,
                                        System.currentTimeMillis(), e), true);
                                if (!fg) {
                                    notifyProactive(t, e);
                                }
                            });
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }).start();
    }

    // ------------------------------------------------------------ 耳朵

    /** 麦克风按钮：点一下开始录（最长 60 秒），再点一下结束。 */
    private void startListen() {
        if (audio == null) {
            audio = new AudioCapture(this);
        }
        if (!audio.hasPermission()) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        if (audio.isRecording()) {
            final String obs = audio.stopAndDescribe();
            setStatus("识别中…");
            // 离线识别 + 逐词打声学标签：ASR 给词和起止时间，DSP 给每段声音的样子
            new Thread(() -> {
                List<VoskAsr.Word> words = null;
                String asrError = "";
                try {
                    if (asr == null) {
                        asr = new VoskAsr(MainActivity.this);
                    }
                    if (!asr.modelFilesExist()) {
                        asrError = "模型还没下载";
                    } else {
                        if (!asr.isReady()) {
                            asr.loadModel();
                        }
                        // 模型加载要几秒：最多等 15 秒
                        for (int i = 0; i < 30 && !asr.isReady(); i++) {
                            Thread.sleep(500);
                        }
                        if (asr.isReady()) {
                            words = asr.recognize(audio.pcm());
                        } else {
                            asrError = asr.error();
                        }
                    }
                } catch (Throwable e) {
                    asrError = String.valueOf(e.getMessage());
                }
                final String userText = joinWords(words);
                final String perWord = (userText == null)
                        ? null : audio.describeWithWords(words);
                final String internal = (perWord != null && !perWord.isEmpty())
                        ? perWord + "\n\n" + (obs == null ? "" : obs)
                        : (obs == null ? "" : obs);
                final String errText = asrError;
                ui.post(() -> {
                    setStatus("空闲");
                    if (userText != null) {
                        // 识别出来的话是用户说的 → 放用户侧（右侧气泡）
                        addMessage(new Message(true, userText,
                                System.currentTimeMillis(), null), true);
                    } else if (obs == null) {
                        addMessage(new Message(false, "（没录到声音）",
                                System.currentTimeMillis(), null), false);
                        return;
                    } else if (!errText.isEmpty()) {
                        addMessage(new Message(false, "（识别模型没就绪：" + errText + "）",
                                System.currentTimeMillis(), null), false);
                    } else {
                        addMessage(new Message(false, "（没听清，只听到声音的形状）",
                                System.currentTimeMillis(), null), false);
                    }
                    // 声学观测/逐词标签是内部信息：只给模型，不进聊天记录
                    sendInternal(internal);
                });
            }).start();
            return;
        }
        boolean ok = audio.start();
        if (!ok) {
            addMessage(new Message(false, "（麦克风打不开）",
                    System.currentTimeMillis(), null), false);
            return;
        }
        setStatus("录音中");
        addMessage(new Message(false, "（听着…再点 🎤 结束，最长 60 秒）",
                System.currentTimeMillis(), null), false);
    }

    /** 词列表拼成一句话（中文直接连写）。没有词返回 null。 */
    private static String joinWords(List<VoskAsr.Word> words) {
        if (words == null || words.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (VoskAsr.Word w : words) {
            sb.append(w.text);
        }
        String s = sb.toString().trim();
        return s.isEmpty() ? null : s;
    }

    /** 它自己说「算了」= 不出声。代码只认这个出口，不猜关键词。 */
    private static boolean isSilentReply(String reply) {
        if (reply == null || reply.trim().isEmpty()) {
            return true;
        }
        return "算了".equals(reply.replaceAll("[。，！!？?、\\s\"'「」]", ""));
    }

    /**
     * 把「内部观察」交给主意识：先过情绪模型（heard_voice 场景），再走回复。
     * 内部观察（声学形状/逐词标签）本身不进聊天记录，只进模型。
     */
    private void sendInternal(String input) {
        if (input == null || input.trim().isEmpty()) {
            return;
        }
        final PyObject eng = engine;
        if (eng == null) {
            addMessage(new Message(false, "（引擎还没就绪，等它加载完再听）",
                    System.currentTimeMillis(), null), false);
            return;
        }
        busy = true;
        new Thread(() -> {
            try {
                // 第 4 个参数：这一轮是「听到一段声音」，不是「读到一句话」
                PyObject r = eng.callAttr("turn", input, (Object) null, "听觉", "heard_voice");
                String reply = r.callAttr("get", "reply").toString();
                String err = r.callAttr("get", "error").toString();
                String emo = r.callAttr("get", "emotions_text").toString();
                ui.post(() -> {
                    busy = false;
                    boolean failed = err != null && !err.isEmpty() && !err.equals("None");
                    if (failed) {
                        addMessage(new Message(false, "（" + err + "）",
                                System.currentTimeMillis(), null), false);
                        return;
                    }
                    if (isSilentReply(reply)) {
                        return;   // 「算了」= 它选择不出声
                    }
                    String e = (emo == null || emo.equals("None") || emo.isEmpty())
                            ? null : emo;
                    addMessage(new Message(false, reply, System.currentTimeMillis(), e), true);
                    if ((voiceEnabled || voiceCall) && ttsReady) {
                        tts.speak(reply, TextToSpeech.QUEUE_FLUSH, null, "speak");
                    }
                });
            } catch (Throwable e) {
                final String msg = describe(e);
                ui.post(() -> {
                    busy = false;
                    addMessage(new Message(false, "（听的时候断了：" + msg + "）",
                            System.currentTimeMillis(), null), false);
                });
            }
        }).start();
    }

    private void openDiary() {
        Intent i = new Intent(this, DiaryActivity.class);
        i.putExtra("agent_id", currentAgentId);
        startActivity(i);
    }

    /**
     * 用户的名字：写日记时「致：」后面用，设置页可改。
     *
     * 不写死任何默认名字——写死的名字换不了人。没有就返回空，
     * Python 那边会干脆不写称呼（宁可没有称呼，也不要凭空安一个）。
     */
    private String readUserName() {
        File f = new File(getFilesDir(), "user_name.txt");
        if (f.exists()) {
            try {
                String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8").trim();
                if (!s.isEmpty()) {
                    return s;
                }
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    /**
     * 语音朗读开关：读当前智能体 config.json 的 voice.enabled。
     * 设置页改完回来 onResume 会重读，不用重启 App。
     */
    private void readVoiceEnabled() {
        try {
            File f = new File(agentDir(currentAgentId), "config.json");
            if (!f.exists()) {
                voiceEnabled = false;
                return;
            }
            String raw = new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
            if (raw.startsWith("\uFEFF")) {
                raw = raw.substring(1);      // 带 BOM 的 config 会让 JSONObject 直接抛
            }
            JSONObject o = new JSONObject(raw.trim());
            JSONObject v = o.optJSONObject("voice");
            voiceEnabled = v != null && v.optBoolean("enabled", false);
        } catch (Throwable ignored) {
            voiceEnabled = false;
        }
    }

    /** 念一段话：长按气泡（单条）和自动朗读都走这里。 */
    private void speakAloud(String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        if (!ttsReady) {
            addMessage(new Message(false, "（语音没就绪：TTS 初始化失败，见启动时的提示）",
                    System.currentTimeMillis(), null), false);
            return;
        }
        try {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "speak");
        } catch (Throwable e) {
            addMessage(new Message(false, "（念不出来：" + describe(e) + "）",
                    System.currentTimeMillis(), null), false);
        }
    }

    /**
     * 21 点后：今天没写，就让它写。
     * 每 60 秒问一次，而不是 5 分钟——引擎是异步加载的，打开 App 那一下 engine 往往还是 null，
     * 以前第一轮跳过、要等 5 分钟，中间把 App 划掉就永远不写了。
     */
    private void startDiaryScheduler() {
        new Thread(() -> {
            while (true) {
                try {
                    maybeWriteDiary();
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(60 * 1000L);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }).start();
    }

    private final Object diaryLock = new Object();
    private String diaryNoticeDay = "";

    /** 写今天的日记；不满足条件就什么都不做。线程安全，可以被多处调用。 */
    private void maybeWriteDiary() {
        synchronized (diaryLock) {
            java.util.Calendar c = java.util.Calendar.getInstance();
            if (c.get(java.util.Calendar.HOUR_OF_DAY) < 21) {
                return;
            }
            final PyObject eng = engine;
            if (eng == null) {
                return;
            }
            final String today = new java.text.SimpleDateFormat(
                    "yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
            File f = new File(getFilesDir(),
                    "agents/a" + currentAgentId + "/diary/" + today + ".md");
            if (f.exists()) {
                return;
            }
            try {
                PyObject r = eng.callAttr("write_diary", readUserName());
                if ("True".equals(String.valueOf(r.callAttr("get", "ok")))) {
                    diaryNoticeDay = today;
                    ui.post(() -> addMessage(new Message(false,
                            "（今晚的日记写好了）",
                            System.currentTimeMillis(), null), false));
                    return;
                }
                String why;
                try {
                    why = String.valueOf(r.callAttr("get", "reason"));
                } catch (Throwable ignored) {
                    why = "未知原因";
                }
                diaryNotice(today, "（今晚的日记没写成：" + why + "）");
            } catch (Throwable e) {
                diaryNotice(today, "（今晚的日记没写成：" + describe(e) + "）");
            }
        }
    }

    /** 同一天只提示一次，免得每分钟刷屏；也让人知道到底为什么没写。 */
    private void diaryNotice(final String day, final String text) {
        if (day.equals(diaryNoticeDay)) {
            return;
        }
        diaryNoticeDay = day;
        ui.post(() -> addMessage(new Message(false, text,
                System.currentTimeMillis(), null), false));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("rewrite_diary", false)) {
            rewriteDiaryNow();
        }
    }

    /** 用户手动要求重写今天的日记（日记页右上角「重写今天」）。 */
    private void rewriteDiaryNow() {
        final PyObject eng = engine;
        if (eng == null) {
            addMessage(new Message(false, "（引擎还没就绪，等它加载完再点一次）",
                    System.currentTimeMillis(), null), false);
            return;
        }
        addMessage(new Message(false, "（我在重写今天的日记……）",
                System.currentTimeMillis(), null), false);
        new Thread(() -> {
            try {
                PyObject r = eng.callAttr("write_diary", readUserName(), true);
                if ("True".equals(String.valueOf(r.callAttr("get", "ok")))) {
                    ui.post(() -> addMessage(new Message(false,
                            "（今天的日记重写好了）",
                            System.currentTimeMillis(), null), false));
                    return;
                }
                String why;
                try {
                    why = String.valueOf(r.callAttr("get", "reason"));
                } catch (Throwable ignored) {
                    why = "未知原因";
                }
                final String w = why;
                ui.post(() -> addMessage(new Message(false,
                        "（重写没做成：" + w + "）",
                        System.currentTimeMillis(), null), false));
            } catch (Throwable e) {
                final String msg = describe(e);
                ui.post(() -> addMessage(new Message(false,
                        "（重写没做成：" + msg + "）",
                        System.currentTimeMillis(), null), false));
            }
        }).start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        readVoiceEnabled();
        readCameraPrefs();
        // 从后台回来：如果刚才开着，按设置重开（只看一眼模式不重开）
        if (cameraWasOn) {
            cameraWasOn = false;
            CameraCapture cam = camera;
            if (cam != null && cameraResident) {
                boolean ok = cam.openResident();
                setCameraUi(ok);
                if (ok) {
                    startWatching();
                }
            }
        }
        // 从设置页改名回来，顶栏要跟上
        if (agentDb != null && nameView != null) {
            Agent a = agentDb.get(currentAgentId);
            if (a != null) {
                nameView.setText(a.name);
                adapter.setPeerName(a.name);
                adapter.notifyDataSetChanged();
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        foreground = false;
        // 切后台时相机必须关：Android 9+ 后台用相机会被系统拒绝/黑帧，
        // 留着反而多一个耗电的坑。回前台再按开关重开。
        CameraCapture cam = camera;
        if (cam != null && cam.isResident()) {
            cameraWasOn = true;
            cam.close();
            setCameraUi(false);
        }
        stopWatching();
        if (voiceCall) {
            stopVoiceCall();   // 后台不让一直占麦克风
        }
    }

    @Override
    protected void onDestroy() {
        if (tts != null) {
            tts.stop();
            tts.shutdown();
        }
        if (recognizer != null) {
            recognizer.destroy();
        }
        if (audio != null) {
            audio.stopStreaming();
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------ 智能体

    private File agentDir(long id) {
        return new File(files, "agents/a" + id);
    }

    /** 第一次升级到多智能体时，把老的单体目录搬进来。 */
    private void migrateToAgent(long id) {
        File dir = agentDir(id);
        dir.mkdirs();

        File cfg = new File(dir, "config.json");
        if (!cfg.exists()) {
            File old = new File(files, "config.json");
            if (old.exists() && !old.renameTo(cfg)) {
                copyAsset("config.json", cfg);
            } else if (!cfg.exists()) {
                copyAsset("config.json", cfg);
            }
        }

        File persona = new File(dir, "persona.txt");
        if (!persona.exists()) {
            File old = new File(files, "persona.txt");
            if (old.exists() && !old.renameTo(persona)) {
                copyAsset("persona.txt", persona);
            } else if (!persona.exists()) {
                copyAsset("persona.txt", persona);
            }
        }

        File store = new File(dir, "memory_store");
        if (!store.exists()) {
            File old = new File(files, "memory_store");
            if (old.exists() && !old.renameTo(store)) {
                // 搬不动就算了，Python 会重建
            }
        }
    }

    private void startEngine(long agentId) {
        if (engines.containsKey(agentId)) {
            engine = engines.get(agentId);
            applySelfName(engines.get(agentId), agentId);
            setStatus("空闲");
            return;
        }
        setStatus("加载中…");
        final File dir = agentDir(agentId);
        final Agent meAgent = agentDb.get(agentId);
        final String selfName = meAgent == null ? "" : meAgent.name;
        new Thread(() -> {
            try {
                if (!Python.isStarted()) {
                    Python.start(new AndroidPlatform(MainActivity.this));
                }
                PyObject eng = Python.getInstance()
                        .getModule("engine")
                        .callAttr("Engine", dir.getAbsolutePath());
                PyObject st = eng.callAttr("start");
                // 把拍照器交给它——主意识自己想看的时候调 look
                final CameraCapture cam = new CameraCapture(MainActivity.this);
                cam.setFacing(cameraFacing);
                camera = cam;
                try {
                    eng.callAttr("set_camera", cam);
                } catch (Throwable ignored) {
                }
                // 它自己的名字：日记落款要用，不然落款就是字面的「我的名字」
                try {
                    eng.callAttr("set_self_name", selfName);
                } catch (Throwable ignored) {
                }
                String total = st.callAttr("get", "total").toString();
                engines.put(agentId, eng);
                ui.post(() -> {
                    if (agentId == currentAgentId) {
                        engine = eng;
                        setStatus("空闲");
                        addMessage(new Message(false,
                                "引擎就绪，记忆 " + total + " 条。",
                                System.currentTimeMillis(), null), false);
                        // 引擎刚就绪，如果已经过了 21 点、今天还没写，马上补——别等下一次轮询
                        new Thread(this::maybeWriteDiary).start();
                        if (pendingRewrite) {
                            pendingRewrite = false;
                            rewriteDiaryNow();
                        }
                    }
                });
            } catch (Throwable e) {
                ui.post(() -> {
                    if (agentId == currentAgentId) {
                        setStatus("启动失败");
                        addMessage(new Message(false, "引擎启动失败：" + describe(e),
                                System.currentTimeMillis(), null), false);
                    }
                });
            }
        }).start();
    }

    /** 把智能体的名字同步给 Python（日记落款用）。改名之后也能拿到最新值。 */
    private void applySelfName(PyObject eng, long agentId) {
        if (eng == null) {
            return;
        }
        Agent a = agentDb.get(agentId);
        try {
            eng.callAttr("set_self_name", a == null ? "" : a.name);
        } catch (Throwable ignored) {
        }
    }

    private void loadHistory(long agentId) {
        Agent a = agentDb.get(agentId);
        adapter.setPeerName(a == null ? "" : a.name);
        adapter.clear();
        for (Message m : db.recent(agentId, 200)) {
            adapter.add(m);
        }
        adapter.notifyDataSetChanged();
        if (adapter.getCount() > 0) {
            list.setSelection(adapter.getCount() - 1);
        }
    }

    private void switchAgent(long id) {
        currentAgentId = id;
        readVoiceEnabled();
        agentDb.touch(id);
        Agent a = agentDb.get(id);
        nameView.setText(a == null ? "烬衫" : a.name);
        engine = engines.get(id);
        loadHistory(id);
        if (engine == null) {
            startEngine(id);
        } else {
            setStatus(callMode ? "通话中" : "空闲");
        }
    }

    private void showAgentPicker() {
        final List<Agent> agents = agentDb.all();
        final List<Conversation> groups = new ConversationDb(this).groups();
        final int n = agents.size() + groups.size() + 2;

        String[] names = new String[n];
        int k = 0;
        for (Agent a : agents) {
            names[k++] = a.name;
        }
        for (Conversation c : groups) {
            names[k++] = "👥 " + c.title;
        }
        names[k++] = "＋ 新建一个";
        names[k] = "👥 新建群聊";

        new AlertDialog.Builder(this)
                .setTitle("和谁说话")
                .setItems(names, (dialog, which) -> {
                    if (which < agents.size()) {
                        switchAgent(agents.get(which).id);
                    } else if (which < agents.size() + groups.size()) {
                        openGroup(groups.get(which - agents.size()).id);
                    } else if (which == n - 1) {
                        promptNewGroup();
                    } else {
                        promptNewAgent();
                    }
                })
                .show();
    }

    private void openGroup(long convId) {
        Intent i = new Intent(this, GroupChatActivity.class);
        i.putExtra("conv_id", convId);
        startActivity(i);
    }

    private void promptNewGroup() {
        final List<Agent> agents = agentDb.all();
        if (agents.size() < 2) {
            new AlertDialog.Builder(this)
                    .setMessage("至少要两个它才能建群。先点「＋ 新建一个」。")
                    .setPositiveButton("好", null)
                    .show();
            return;
        }
        String[] names = new String[agents.size()];
        final boolean[] checked = new boolean[agents.size()];
        for (int i = 0; i < agents.size(); i++) {
            names[i] = agents.get(i).name;
        }
        new AlertDialog.Builder(this)
                .setTitle("选几个它进群")
                .setMultiChoiceItems(names, checked,
                        (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("建群", (dialog, which) -> {
                    List<Long> ids = new ArrayList<>();
                    for (int i = 0; i < checked.length; i++) {
                        if (checked[i]) {
                            ids.add(agents.get(i).id);
                        }
                    }
                    if (ids.size() < 2) {
                        return;
                    }
                    ConversationDb cdb = new ConversationDb(MainActivity.this);
                    long convId = cdb.create("群聊", ids, true);
                    Intent i = new Intent(MainActivity.this, GroupChatActivity.class);
                    i.putExtra("conv_id", convId);
                    startActivity(i);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void promptNewAgent() {
        final EditText et = new EditText(this);
        et.setHint("名字");
        new AlertDialog.Builder(this)
                .setTitle("新建智能体")
                .setView(et)
                .setPositiveButton("创建", (dialog, which) -> {
                    String name = et.getText().toString().trim();
                    if (name.isEmpty()) {
                        return;
                    }
                    long id = agentDb.create(name);
                    File dir = agentDir(id);
                    dir.mkdirs();
                    copyAsset("config.json", new File(dir, "config.json"));
                    copyAsset("persona.txt", new File(dir, "persona.txt"));
                    switchAgent(id);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------ 系统栏

    /** 让内容铺到状态栏和导航栏后面，只留安全边距——这样刘海那一条不再是一条灰带。 */
    private void applyInsets() {
        final View toolbar = findViewById(R.id.toolbar);
        final View inputRow = findViewById(R.id.input_row);

        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                // 背景固定纯黑，系统栏图标永远用亮色（白）。
                c.setSystemBarsAppearance(0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }

        final View root = findViewById(R.id.root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            int ime = 0;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                top = bars.top;
                bottom = bars.bottom;
                ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            toolbar.setPadding(toolbar.getPaddingLeft(), top,
                    toolbar.getPaddingRight(), toolbar.getPaddingBottom());
            // 键盘弹起：输入区整体上移到键盘顶，列表底部同步让出同样高度。
            // 不用 padding 硬撑输入区（会重排、断输入法连接），用 translationY。
            int lift = Math.max(0, ime);
            inputRow.setPadding(inputRow.getPaddingLeft(), inputRow.getPaddingTop(),
                    inputRow.getPaddingRight(), bottom);
            inputRow.setTranslationY(-lift);
            View msgs = findViewById(R.id.messages);
            if (msgs != null) {
                msgs.setPadding(msgs.getPaddingLeft(), msgs.getPaddingTop(),
                        msgs.getPaddingRight(), lift);
            }
            return insets;
        });
    }

    // ------------------------------------------------------------ 语音

    private void initTts() {
        tts = new TextToSpeech(this, status -> {
            ttsReady = status == TextToSpeech.SUCCESS;
            if (!ttsReady) {
                // 以前这里是静默 return，结果"没声音"查都查不到。
                // 失败原因大概率是：Android 11+ 包可见性把引擎藏了（见 manifest 的 <queries>），
                // 或者系统里真的一个引擎都没有。
                ui.post(() -> addMessage(new Message(false,
                        "（TTS 初始化失败，系统可枚举的引擎：" + ttsEngineList() + "）",
                        System.currentTimeMillis(), null), false));
                return;
            }
            int lang = tts.setLanguage(Locale.CHINA);
            if (lang == TextToSpeech.LANG_MISSING_DATA
                    || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                ui.post(() -> addMessage(new Message(false,
                        "（TTS 引擎不支持中文，或缺中文语音数据）",
                        System.currentTimeMillis(), null), false));
            }
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) {
                }

                @Override
                public void onError(String utteranceId) {
                    ui.post(() -> {
                        if (callMode) {
                            startListening();
                        }
                    });
                }

                @Override
                public void onDone(String utteranceId) {
                    // 说完一句，接着听——像打电话那样
                    ui.post(() -> {
                        if (callMode) {
                            startListening();
                        }
                    });
                }
            });
        });
    }

    /** 系统里能枚举到的 TTS 引擎。诊断用：Android 11+ 没 <queries> 时这里会是 0 个。 */
    private String ttsEngineList() {
        try {
            java.util.List<android.content.pm.ResolveInfo> list =
                    getPackageManager().queryIntentServices(
                            new Intent("android.intent.action.TTS_SERVICE"), 0);
            if (list == null || list.isEmpty()) {
                return "0 个";
            }
            StringBuilder sb = new StringBuilder();
            for (android.content.pm.ResolveInfo ri : list) {
                if (sb.length() > 0) {
                    sb.append("、");
                }
                sb.append(ri.serviceInfo.packageName);
            }
            return list.size() + " 个（" + sb + "）";
        } catch (Throwable e) {
            return "查不了";
        }
    }

    /**
     * 语音通话（常驻）：开着就一直听，说一句处理一句——
     * 录音 → 离线识别 → 词级声学标签 → heard_voice 情绪模型 → 主意识 → TTS 朗读。
     * 再点一次关。
     */
    private void toggleCall() {
        if (voiceCall) {
            stopVoiceCall();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        startVoiceCall();
    }

    private void startVoiceCall() {
        if (audio == null) {
            audio = new AudioCapture(this);
        }
        // 流式识别：每 100ms 喂一块，段内实时出临时文字（显示在状态栏）
        audio.setBlockListener((pcm, active) -> {
            if (!voiceCall || !active) {
                return;
            }
            synchronized (callLock) {
                if (callStream == null && asr != null && asr.isReady()) {
                    callStream = asr.newStream();
                }
                if (callStream != null) {
                    String partial = callStream.feed(pcm);
                    long now = System.currentTimeMillis();
                    if (partial != null && !partial.isEmpty() && now - lastPartialAt > 600) {
                        lastPartialAt = now;
                        final String p = partial.length() > 10
                                ? partial.substring(partial.length() - 10) : partial;
                        ui.post(() -> setStatus("听：" + p));
                    }
                }
            }
        });
        boolean ok = audio.startStreaming(this::onCallUtterance);
        if (!ok) {
            addMessage(new Message(false, "（麦克风打不开）",
                    System.currentTimeMillis(), null), false);
            return;
        }
        voiceCall = true;
        callBtn.setText("⏹");
        setStatus("通话中");
        addMessage(new Message(false, "（通话开着，你直接说；说完一句我回一句，再点 ⏹ 关）",
                System.currentTimeMillis(), null), false);
    }

    private void stopVoiceCall() {
        voiceCall = false;
        synchronized (callLock) {
            if (callStream != null) {
                callStream.close();
                callStream = null;
            }
        }
        if (audio != null) {
            audio.setBlockListener(null);
            audio.stopStreaming();
        }
        callBtn.setText("🎧");
        setStatus("空闲");
    }

    /** 通话里说完一句：收流式结果（词级时间戳），再走听觉链路。没识别到人话就忽略。 */
    private void onCallUtterance(short[] pcm) {
        if (!voiceCall) {
            return;
        }
        new Thread(() -> {
            List<VoskAsr.Word> words = null;
            synchronized (callLock) {
                if (callStream != null) {
                    words = callStream.finish();
                    callStream = null;
                }
            }
            if ((words == null || words.isEmpty()) && asr != null && asr.isReady()) {
                words = asr.recognize(pcm);   // 兜底：流式没结果再整段识别
            }
            final String text = joinWords(words);
            if (text == null) {
                return;   // 咳嗽/杂音，别刷屏
            }
            final String perWord = audio.describeWithWords(words, pcm);
            ui.post(() -> addMessage(new Message(true, text,
                    System.currentTimeMillis(), null), true));
            sendInternal((perWord == null ? "" : perWord + "\n\n") + "（通话里听到一句）");
        }).start();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startCall();
        }
    }

    private void startCall() {
        callMode = true;
        callBtn.setText("⏹");
        setStatus("通话中");
        addMessage(new Message(false, "（通话已接通，说话就行）",
                System.currentTimeMillis(), null), false);
        startListening();
    }

    private void stopCall() {
        callMode = false;
        callBtn.setText("🎧");
        if (recognizer != null) {
            try {
                recognizer.stopListening();
            } catch (Exception ignored) {
            }
        }
        if (ttsReady) {
            tts.stop();
        }
        setStatus("空闲");
    }

    private void startListening() {
        if (!callMode) {
            return;
        }
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override
                public void onReadyForSpeech(Bundle params) {
                }

                @Override
                public void onBeginningOfSpeech() {
                }

                @Override
                public void onRmsChanged(float rmsdB) {
                }

                @Override
                public void onBufferReceived(byte[] buffer) {
                }

                @Override
                public void onEndOfSpeech() {
                }

                @Override
                public void onError(int error) {
                    // 没听清/超时：过一会儿再听，别死循环
                    ui.postDelayed(() -> {
                        if (callMode) {
                            startListening();
                        }
                    }, 1200);
                }

                @Override
                public void onResults(Bundle results) {
                    ArrayList<String> list = results.getStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION);
                    if (list == null || list.isEmpty()) {
                        return;
                    }
                    String text = list.get(0);
                    if (text == null || text.trim().isEmpty()) {
                        return;
                    }
                    ui.post(() -> {
                        input.setText(text.trim());
                        send();
                    });
                }

                @Override
                public void onPartialResults(Bundle partialResults) {
                }

                @Override
                public void onEvent(int eventType, Bundle params) {
                }
            });
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
        try {
            recognizer.startListening(i);
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------ 眼睛

    /** 顶栏相机按钮：常驻模式是开关；只看一眼模式是拍一张就结束。 */
    private void toggleCamera() {
        final CameraCapture cam = camera;
        if (cam == null) {
            addMessage(new Message(false, "（相机还没接上，等引擎就绪再点）",
                    System.currentTimeMillis(), null), false);
            return;
        }
        if (!cam.hasPermission()) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAM);
            return;
        }
        if (cam.isResident()) {
            cam.close();
            setCameraUi(false);
            stopWatching();
            addMessage(new Message(false, "（摄像头关了）",
                    System.currentTimeMillis(), null), false);
            return;
        }
        readCameraPrefs();
        if (!cameraResident) {
            // 只看一眼：拍一张就结束，不留常驻会话
            addMessage(new Message(false, "（看一眼…）",
                    System.currentTimeMillis(), null), false);
            new Thread(() -> {
                byte[] f = cam.takePhoto();
                ui.post(() -> addMessage(new Message(false,
                        f == null ? "（拍不到）" : "（看了一眼）",
                        System.currentTimeMillis(), null), false));
            }).start();
            return;
        }
        boolean ok = cam.openResident();
        setCameraUi(ok);
        addMessage(new Message(false, ok ? "（摄像头开着，我在看）" : "（摄像头打不开）",
                System.currentTimeMillis(), null), false);
        if (ok) {
            startWatching();
        }
    }

    /** 长按 📷：随时切前后摄，常驻时立刻重开一路，并写回 config。 */
    private void switchCameraFacing() {
        CameraCapture cam = camera;
        if (cam == null) {
            return;
        }
        boolean toFront = cam.getFacing() != CameraCharacteristics.LENS_FACING_FRONT;
        cameraFacing = toFront
                ? CameraCharacteristics.LENS_FACING_FRONT
                : CameraCharacteristics.LENS_FACING_BACK;
        cam.setFacing(cameraFacing);
        writeCameraFacing(toFront ? "front" : "back");
        if (cam.isResident()) {
            cam.close();
            boolean ok = cam.openResident();
            setCameraUi(ok);
        }
        addMessage(new Message(false, toFront ? "（切到前置）" : "（切到后置）",
                System.currentTimeMillis(), null), false);
    }

    private void writeCameraFacing(String facing) {
        try {
            File f = new File(agentDir(currentAgentId), "config.json");
            if (!f.exists()) {
                return;
            }
            String raw = new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
            if (raw.startsWith("\uFEFF")) {
                raw = raw.substring(1);
            }
            JSONObject o = new JSONObject(raw.trim());
            JSONObject c = o.optJSONObject("camera");
            if (c == null) {
                c = new JSONObject();
                o.put("camera", c);
            }
            c.put("facing", facing);
            java.nio.file.Files.write(f.toPath(), o.toString(2).getBytes("UTF-8"));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 常驻时：每 5 秒问一次「画面变了没」，变了才让主意识看一眼、自己决定开不开口。
     *
     * 参照桌面版 D:\twobody 的 sensors.py + run.py：
     *   感知常驻、理解按需——取帧便宜，变化检测便宜，视觉模型和主意识只在真变了才叫；
     *   它不说就回「算了」，代码不替它判断（只看这个出口）。
     */
    private void startWatching() {
        if (watchRunning) {
            return;
        }
        watchRunning = true;
        watchThread = new Thread(() -> {
            while (watchRunning) {
                try {
                    Thread.sleep(5_000L);
                } catch (InterruptedException e) {
                    return;
                }
                if (!watchRunning) {
                    return;
                }
                CameraCapture cam = camera;
                if (cam == null || !cam.isResident()) {
                    continue;
                }
                // 便宜的那层：画面没变就不惊动模型（桌面版同样的省法）
                if (!cam.consumeChanged()) {
                    continue;
                }
                final PyObject eng = engine;
                if (eng == null) {
                    continue;
                }
                try {
                    PyObject r = eng.callAttr("watch_once");
                    String silent = "False";
                    try {
                        silent = String.valueOf(r.callAttr("get", "silent"));
                    } catch (Throwable ignored) {
                    }
                    if ("True".equals(silent)) {
                        continue;   // 它自己决定不出声
                    }
                    String reply = r.callAttr("get", "reply").toString();
                    if (reply == null || reply.trim().isEmpty()
                            || "None".equals(reply) || isSilentReply(reply)) {
                        continue;
                    }
                    final String text = reply;
                    ui.post(() -> {
                        addMessage(new Message(false, text,
                                System.currentTimeMillis(), null), true);
                        if (voiceEnabled && ttsReady) {
                            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "speak");
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        }, "twobody-watch");
        watchThread.start();
    }

    private void stopWatching() {
        watchRunning = false;
        if (watchThread != null) {
            watchThread.interrupt();
            watchThread = null;
        }
    }

    private void setCameraUi(boolean on) {
        Button b = findViewById(R.id.camera);
        if (b != null) {
            b.setText(on ? "📸" : "📷");
        }
    }

    /** 设置页的摄像头偏好：常驻/只看一眼、前置/后置。每次现读，不缓存。 */
    private void readCameraPrefs() {
        cameraResident = true;
        cameraFacing = CameraCharacteristics.LENS_FACING_FRONT;
        try {
            File f = new File(agentDir(currentAgentId), "config.json");
            if (f.exists()) {
                String raw = new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
                if (raw.startsWith("\uFEFF")) {
                    raw = raw.substring(1);
                }
                JSONObject o = new JSONObject(raw.trim());
                JSONObject c = o.optJSONObject("camera");
                if (c != null) {
                    cameraResident = c.optBoolean("resident", true);
                    cameraFacing = "back".equals(c.optString("facing", "front"))
                            ? CameraCharacteristics.LENS_FACING_BACK
                            : CameraCharacteristics.LENS_FACING_FRONT;
                }
            }
        } catch (Throwable ignored) {
        }
        CameraCapture cam = camera;
        if (cam != null) {
            cam.setFacing(cameraFacing);
        }
    }

    // ------------------------------------------------------------ 常驻

    /** 常驻服务：进程活着，Python 的连续性才在。 */
    private void startKeepAlive() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTI);
        }
        Intent svc = new Intent(this, KeepAliveService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
    }

    // ------------------------------------------------------------ 对话

    /** 人在输入区点「👁」：拍一张，让它看，然后针对看到的说一句。 */
    private void peek() {
        if (busy || engine == null) {
            return;
        }
        busy = true;
        setStatus("正在看…");
        new Thread(() -> {
            try {
                PyObject r = engine.callAttr("peek");
                String reply = r.callAttr("get", "reply").toString();
                String emo = r.callAttr("get", "emotions_text").toString();
                ui.post(() -> {
                    busy = false;
                    setStatus("空闲");
                    String e = (emo == null || emo.equals("None") || emo.isEmpty())
                            ? null : emo;
                    String text = (reply == null || reply.isEmpty() || "None".equals(reply))
                            ? "（看完了，没什么想说的）" : reply;
                    addMessage(new Message(false, text,
                            System.currentTimeMillis(), e), true);
                });
            } catch (Throwable e) {
                ui.post(() -> {
                    busy = false;
                    setStatus("空闲");
                    addMessage(new Message(false, "（看不了：" + e + "）",
                            System.currentTimeMillis(), null), false);
                });
            }
        }).start();
    }

    /** App 在后台时，它说的话靠通知提醒。 */
    private void notifyProactive(String text, String emotions) {
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                android.app.NotificationChannel ch = new android.app.NotificationChannel(
                        CH_PROACTIVE, "它主动说的话",
                        android.app.NotificationManager.IMPORTANCE_DEFAULT);
                nm.createNotificationChannel(ch);
            }
            android.app.Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                    ? new android.app.Notification.Builder(this, CH_PROACTIVE)
                    : new android.app.Notification.Builder(this);
            b.setSmallIcon(android.R.drawable.ic_dialog_info);
            b.setContentTitle(nameView.getText() + " 说");
            b.setContentText(text.length() > 80 ? text.substring(0, 80) + "…" : text);
            b.setAutoCancel(true);
            if (emotions != null && !emotions.isEmpty()) {
                b.setSubText(emotions);
            }
            Intent i = new Intent(this, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            b.setContentIntent(android.app.PendingIntent.getActivity(this, 0, i,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                            | android.app.PendingIntent.FLAG_IMMUTABLE));
            nm.notify(NOTI_PROACTIVE, b.build());
        } catch (Throwable ignored) {
        }
    }

    private void pickImage() {
        if (busy) {
            return;
        }
        Intent i = new Intent(Intent.ACTION_PICK);
        i.setType("image/*");
        startActivityForResult(i, REQ_PICK_IMAGE);
    }

    private void openSettings() {
        Intent i = new Intent(this, SettingsActivity.class);
        i.putExtra("agent_id", currentAgentId);
        startActivity(i);
    }

    private void openRecall() {
        Intent i = new Intent(this, RecallActivity.class);
        i.putExtra("agent_id", currentAgentId);
        startActivityForResult(i, REQ_RECALL);
    }

    private void send() {
        if (busy) {
            return;
        }
        String text = input.getText().toString().trim();
        if (text.isEmpty() || engine == null) {
            return;
        }

        input.setText("");
        addMessage(new Message(true, text, System.currentTimeMillis(), null), true);

        busy = true;
        setStatus("正在想…");
        if (callMode && recognizer != null) {
            try {
                recognizer.stopListening();
            } catch (Exception ignored) {
            }
        }

        new Thread(() -> runTurn(text, null)).start();
    }

    private void sendImage(Uri uri) {
        if (busy || engine == null) {
            return;
        }
        final byte[] bytes = compress(uri);
        if (bytes == null) {
            return;
        }

        addMessage(new Message(true, "（发了一张图片）", System.currentTimeMillis(), null), true);

        busy = true;
        setStatus("正在看…");
        if (callMode && recognizer != null) {
            try {
                recognizer.stopListening();
            } catch (Exception ignored) {
            }
        }

        new Thread(() -> runTurn("", bytes)).start();
    }

    /** 一轮对话的公共收尾：调引擎、判情绪、落库、回填界面。 */
    private void runTurn(String text, byte[] imageBytes) {
        try {
            PyObject r = imageBytes == null
                    ? engine.callAttr("turn", text)
                    : engine.callAttr("turn", text, imageBytes);
            String reply = r.callAttr("get", "reply").toString();
            String err = r.callAttr("get", "error").toString();
            String emo = r.callAttr("get", "emotions_text").toString();

            ui.post(() -> {
                busy = false;
                boolean failed = err != null && !err.isEmpty() && !err.equals("None");
                if (failed) {
                    setStatus(callMode ? "通话中" : "出错");
                    addMessage(new Message(false, "（" + err + "）",
                            System.currentTimeMillis(), null), false);
                    if (callMode) {
                        startListening();
                    }
                } else {
                    setStatus(callMode ? "通话中" : "空闲");
                    String e = (emo == null || emo.equals("None") || emo.isEmpty())
                            ? null : emo;
                    addMessage(new Message(false, reply,
                            System.currentTimeMillis(), e), true);
                    if ((callMode || voiceEnabled) && ttsReady) {
                        tts.speak(reply, TextToSpeech.QUEUE_FLUSH, null, "reply");
                    }
                }
            });
        } catch (Throwable e) {
            ui.post(() -> {
                busy = false;
                setStatus("断线");
                addMessage(new Message(false, "（调用失败：" + describe(e) + "）",
                        System.currentTimeMillis(), null), false);
                if (callMode) {
                    startListening();
                }
            });
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) {
            return;
        }
        if (requestCode == REQ_RECALL) {
            long ts = data.getLongExtra("ts", 0);
            if (ts > 0) {
                for (int i = 0; i < adapter.getCount(); i++) {
                    Message m = (Message) adapter.getItem(i);
                    if (m.ts >= ts) {
                        list.setSelection(i);
                        break;
                    }
                }
            }
        } else if (requestCode == REQ_PICK_IMAGE) {
            Uri uri = data.getData();
            if (uri != null) {
                sendImage(uri);
            }
        }
    }

    /** 相册图可能几千万像素，缩到 1024 以内再送——省流量也省 token。 */
    private byte[] compress(Uri uri) {
        try {
            InputStream in = getContentResolver().openInputStream(uri);
            Bitmap bmp = BitmapFactory.decodeStream(in);
            if (bmp == null) {
                return null;
            }
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int max = 1024;
            if (w > max || h > max) {
                float s = Math.min((float) max / w, (float) max / h);
                bmp = Bitmap.createScaledBitmap(bmp,
                        Math.max(1, (int) (w * s)), Math.max(1, (int) (h * s)), true);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 80, out);
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private void addMessage(Message m, boolean persist) {
        adapter.add(m);
        adapter.notifyDataSetChanged();
        if (persist && db != null) {
            db.insert(currentAgentId, m.mine, m.text, m.ts, m.emotions);
        }
        list.smoothScrollToPosition(adapter.getCount() - 1);
    }

    private void setStatus(String s) {
        status.setText(s);
    }

    private String describe(Throwable e) {
        String msg = e.getMessage();
        return e.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
    }

    private void copyAsset(String name, File dest) {
        if (dest.exists()) {
            return;
        }
        try (InputStream in = getAssets().open(name);
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } catch (IOException ignored) {
            // 没有这个 asset 就算了，Python 侧有兜底
        }
    }
}
