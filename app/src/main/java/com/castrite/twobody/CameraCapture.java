package com.castrite.twobody;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 眼睛：两种模式。
 *
 *   1. 常驻（openResident）——用户主动打开后一直开着：一路预览流驱动 3A，
 *      定时（默认 1.5 秒）抽一帧 JPEG 存进 latestFrame。Python 的 look()
 *      拿的是最新那一帧，延迟接近零，不再是「每次开机再拍」。
 *   2. 一次性（takePhoto 且没开常驻）——只为拍一张：开相机、预热、拍两张、
 *      关相机。这是 v0.9 修黑帧时的那套逻辑。
 *
 * ===== 为什么以前拍出来一片漆黑 =====
 *
 * 只开一个 JPEG 输出流、配置完立刻 capture 一次就关，没有持续预览流，
 * 3A（AE/AF/AWB）没时间收敛，第一帧必然黑（OPPO/OnePlus 尤甚）。
 * 所以两种模式都保一路 YUV 预览流在跑；常驻模式下它顺便解决了「每次都要预热」。
 *
 * ===== 前后摄 =====
 *
 * setFacing() 决定用前置还是后置。看人用前置，看环境用后置。
 * 切换后需要重新 openResident() 才生效。
 */
public class CameraCapture {

    private final Context ctx;

    // ---- 常驻会话 ----
    private HandlerThread thread;
    private Handler handler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader jpegReader;
    private ImageReader previewReader;
    private volatile byte[] latestFrame;
    private volatile boolean changed;
    private byte[] prevDiffFrame;
    private volatile boolean resident;
    private Runnable frameTask;

    private int facing = CameraCharacteristics.LENS_FACING_FRONT;
    private int intervalMs = 1500;

    public CameraCapture(Context ctx) {
        this.ctx = ctx;
    }

    public boolean hasPermission() {
        return ctx.checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    public synchronized void setFacing(int facing) {
        this.facing = facing;
    }

    /** Python 侧用字符串开口子：front / back。 */
    public synchronized void setFacingByName(String name) {
        if ("back".equalsIgnoreCase(name)) {
            this.facing = CameraCharacteristics.LENS_FACING_BACK;
        } else {
            this.facing = CameraCharacteristics.LENS_FACING_FRONT;
        }
    }

    public synchronized int getFacing() {
        return facing;
    }

    public synchronized void setFrameIntervalMs(int ms) {
        this.intervalMs = Math.max(500, ms);
    }

    public boolean isResident() {
        return resident;
    }

    public byte[] latestFrame() {
        return latestFrame;
    }

    /** 画面变化过没有：取一次并清除。没变就别惊动模型（省 token 的根）。 */
    public boolean consumeChanged() {
        boolean c = changed;
        changed = false;
        return c;
    }

    /** 两张 JPEG 差得够不够多。抽样比字节，不解码——这层必须便宜。 */
    private static boolean differs(byte[] a, byte[] b, double threshold) {
        if (a == null || b == null) {
            return true;
        }
        int n = Math.min(a.length, b.length);
        if (n < 100) {
            return true;
        }
        int step = Math.max(1, n / 3000);
        long total = 0;
        int cnt = 0;
        for (int i = 0; i < n; i += step) {
            total += Math.abs((a[i] & 0xFF) - (b[i] & 0xFF));
            cnt++;
        }
        return (total / (double) Math.max(cnt, 1)) > threshold;
    }

    // ------------------------------------------------------------ 常驻

    /** 打开常驻：一路预览流 + 定时抽 JPEG 帧。成功返回 true。 */
    public synchronized boolean openResident() {
        if (!hasPermission()) {
            return false;
        }
        if (resident) {
            return true;
        }
        close();

        HandlerThread t = new HandlerThread("twobody-cam-resident");
        t.start();
        final Handler h = new Handler(t.getLooper());
        this.thread = t;
        this.handler = h;

        final CameraManager mgr =
                (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        final String id;
        final Size jpegSize;
        final Size previewSize;
        try {
            id = pickCamera(mgr, facing);
            if (id == null) {
                close();
                return false;
            }
            jpegSize = pickSize(mgr, id);
            previewSize = pickPreviewSize(mgr, id);
        } catch (Exception e) {
            close();
            return false;
        }

        final ImageReader jr = ImageReader.newInstance(
                jpegSize.getWidth(), jpegSize.getHeight(), ImageFormat.JPEG, 2);
        final ImageReader pr = ImageReader.newInstance(
                previewSize.getWidth(), previewSize.getHeight(),
                ImageFormat.YUV_420_888, 2);
        this.jpegReader = jr;
        this.previewReader = pr;

        jr.setOnImageAvailableListener(r -> {
            try (Image img = r.acquireLatestImage()) {
                if (img != null) {
                    ByteBuffer buf = img.getPlanes()[0].getBuffer();
                    byte[] data = new byte[buf.remaining()];
                    buf.get(data);
                    if (data.length > 2048) {
                        // 便宜的那层：和上一帧抽样比字节，变了才标记。
                        // 照桌面版 sensors.py：不解码，只看抽样差分。
                        byte[] prev = prevDiffFrame;
                        if (prev == null || differs(prev, data, 14.0)) {
                            changed = true;
                        }
                        prevDiffFrame = data;
                        latestFrame = data;
                    }
                }
            } catch (Exception ignored) {
            }
        }, h);

        pr.setOnImageAvailableListener(r -> {
            Image img = null;
            try {
                img = r.acquireLatestImage();
            } catch (Exception ignored) {
            } finally {
                if (img != null) {
                    img.close();
                }
            }
        }, h);

        final CountDownLatch opened = new CountDownLatch(1);
        final boolean[] ok = {false};
        try {
            mgr.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    device = camera;
                    List<Surface> targets = new ArrayList<>();
                    targets.add(pr.getSurface());
                    targets.add(jr.getSurface());
                    try {
                        camera.createCaptureSession(targets,
                                new CameraCaptureSession.StateCallback() {
                                    @Override
                                    public void onConfigured(CameraCaptureSession s) {
                                        session = s;
                                        try {
                                            CaptureRequest.Builder b = camera.createCaptureRequest(
                                                    CameraDevice.TEMPLATE_PREVIEW);
                                            b.addTarget(pr.getSurface());
                                            b.set(CaptureRequest.CONTROL_AF_MODE,
                                                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                            s.setRepeatingRequest(b.build(), null, h);
                                            resident = true;
                                            ok[0] = true;
                                            scheduleFrame();
                                        } catch (Exception ignored) {
                                        } finally {
                                            opened.countDown();
                                        }
                                    }

                                    @Override
                                    public void onConfigureFailed(CameraCaptureSession s) {
                                        opened.countDown();
                                    }
                                }, h);
                    } catch (Exception e) {
                        opened.countDown();
                    }
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    opened.countDown();
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    camera.close();
                    opened.countDown();
                }
            }, h);
            opened.await(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
        if (!ok[0]) {
            close();
            return false;
        }
        return true;
    }

    /** 关掉常驻会话。可以随时调，没开也不会炸。 */
    public synchronized void close() {
        resident = false;
        changed = false;
        prevDiffFrame = null;
        if (handler != null && frameTask != null) {
            handler.removeCallbacks(frameTask);
        }
        frameTask = null;
        if (session != null) {
            try {
                session.close();
            } catch (Exception ignored) {
            }
            session = null;
        }
        if (device != null) {
            try {
                device.close();
            } catch (Exception ignored) {
            }
            device = null;
        }
        if (jpegReader != null) {
            try {
                jpegReader.close();
            } catch (Exception ignored) {
            }
            jpegReader = null;
        }
        if (previewReader != null) {
            try {
                previewReader.close();
            } catch (Exception ignored) {
            }
            previewReader = null;
        }
        if (thread != null) {
            thread.quitSafely();
            thread = null;
            handler = null;
        }
        latestFrame = null;
    }

    /** 定时抽帧：先等 800ms 让 AE 收敛，之后每 intervalMs 抓一张。 */
    private void scheduleFrame() {
        if (handler == null) {
            return;
        }
        frameTask = new Runnable() {
            @Override
            public void run() {
                if (!resident || session == null || device == null
                        || jpegReader == null || previewReader == null) {
                    return;
                }
                try {
                    CaptureRequest.Builder b = device.createCaptureRequest(
                            CameraDevice.TEMPLATE_STILL_CAPTURE);
                    b.addTarget(jpegReader.getSurface());
                    b.addTarget(previewReader.getSurface());
                    b.set(CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                    session.capture(b.build(), null, handler);
                } catch (Exception ignored) {
                }
                if (handler != null) {
                    handler.postDelayed(this, intervalMs);
                }
            }
        };
        handler.postDelayed(frameTask, 800);
    }

    // ------------------------------------------------------------ 一次性

    /**
     * 给 Python 的 look() 用：常驻开着就返回最新帧（毫秒级）；
     * 没开就现拍一张（1~2 秒，含预热）。
     */
    public byte[] takePhoto() {
        if (resident && latestFrame != null) {
            return latestFrame;
        }
        return oneShot();
    }

    /** 拍一张，返回 JPEG 字节；失败返回 null。会阻塞到拍完或超时。 */
    private byte[] oneShot() {
        if (!hasPermission()) {
            return null;
        }
        final AtomicReference<byte[]> out = new AtomicReference<>();
        final CountDownLatch gotFrames = new CountDownLatch(2);

        HandlerThread t = new HandlerThread("twobody-cam");
        t.start();
        final Handler h = new Handler(t.getLooper());

        CameraManager mgr = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        final CameraDevice[] devRef = new CameraDevice[1];
        final CameraCaptureSession[] sessRef = new CameraCaptureSession[1];
        ImageReader jr = null;
        ImageReader pr = null;

        try {
            String id = pickCamera(mgr, facing);
            if (id == null) {
                return null;
            }

            Size jpegSize = pickSize(mgr, id);
            Size previewSize = pickPreviewSize(mgr, id);

            jr = ImageReader.newInstance(
                    jpegSize.getWidth(), jpegSize.getHeight(), ImageFormat.JPEG, 2);
            final ImageReader jf = jr;
            jf.setOnImageAvailableListener(r -> {
                try (Image img = r.acquireLatestImage()) {
                    if (img != null) {
                        ByteBuffer buf = img.getPlanes()[0].getBuffer();
                        byte[] data = new byte[buf.remaining()];
                        buf.get(data);
                        if (data.length > 2048) {
                            out.set(data);
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    gotFrames.countDown();
                }
            }, h);

            pr = ImageReader.newInstance(
                    previewSize.getWidth(), previewSize.getHeight(),
                    ImageFormat.YUV_420_888, 2);
            final ImageReader pf = pr;
            pf.setOnImageAvailableListener(r -> {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                } catch (Exception ignored) {
                } finally {
                    if (img != null) {
                        img.close();
                    }
                }
            }, h);

            mgr.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    devRef[0] = camera;
                    List<Surface> targets = new ArrayList<>();
                    targets.add(pf.getSurface());
                    targets.add(jf.getSurface());
                    try {
                        camera.createCaptureSession(targets,
                                new CameraCaptureSession.StateCallback() {
                                    @Override
                                    public void onConfigured(CameraCaptureSession s) {
                                        sessRef[0] = s;
                                        try {
                                            CaptureRequest.Builder b = camera.createCaptureRequest(
                                                    CameraDevice.TEMPLATE_PREVIEW);
                                            b.addTarget(pf.getSurface());
                                            b.set(CaptureRequest.CONTROL_AF_MODE,
                                                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                            s.setRepeatingRequest(b.build(), null, h);
                                        } catch (Exception e) {
                                            gotFrames.countDown();
                                            gotFrames.countDown();
                                            return;
                                        }
                                        h.postDelayed(() -> stillCapture(
                                                camera, s, pf.getSurface(), jf.getSurface(), h), 900);
                                        h.postDelayed(() -> stillCapture(
                                                camera, s, pf.getSurface(), jf.getSurface(), h), 1400);
                                    }

                                    @Override
                                    public void onConfigureFailed(CameraCaptureSession s) {
                                        gotFrames.countDown();
                                        gotFrames.countDown();
                                    }
                                }, h);
                    } catch (Exception e) {
                        gotFrames.countDown();
                        gotFrames.countDown();
                    }
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    gotFrames.countDown();
                    gotFrames.countDown();
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    camera.close();
                    gotFrames.countDown();
                    gotFrames.countDown();
                }
            }, h);

            gotFrames.await(8, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        } finally {
            if (sessRef[0] != null) {
                try {
                    sessRef[0].close();
                } catch (Exception ignored) {
                }
            }
            if (devRef[0] != null) {
                try {
                    devRef[0].close();
                } catch (Exception ignored) {
                }
            }
            if (jr != null) {
                try {
                    jr.close();
                } catch (Exception ignored) {
                }
            }
            if (pr != null) {
                try {
                    pr.close();
                } catch (Exception ignored) {
                }
            }
            t.quitSafely();
        }
        return out.get();
    }

    private void stillCapture(CameraDevice camera, CameraCaptureSession session,
                              Surface previewSurface, Surface jpegSurface, Handler h) {
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(jpegSurface);
            b.addTarget(previewSurface);
            b.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            session.capture(b.build(), null, h);
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------ 工具

    /** 按 facing 选相机；没有就退到第一个。 */
    private String pickCamera(CameraManager mgr, int wantFacing) throws Exception {
        String[] ids = mgr.getCameraIdList();
        String fallback = ids.length > 0 ? ids[0] : null;
        for (String id : ids) {
            Integer f = mgr.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING);
            if (f != null && f == wantFacing) {
                return id;
            }
        }
        return fallback;
    }

    private Size pickSize(CameraManager mgr, String id) throws Exception {
        CameraCharacteristics ch = mgr.getCameraCharacteristics(id);
        android.hardware.camera2.params.StreamConfigurationMap map =
                ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) {
            return new Size(1280, 720);
        }
        Size[] sizes = map.getOutputSizes(ImageFormat.JPEG);
        if (sizes == null || sizes.length == 0) {
            return new Size(1280, 720);
        }
        Size best = null;
        for (Size s : sizes) {
            if (s.getWidth() <= 1600) {
                if (best == null || s.getWidth() > best.getWidth()) {
                    best = s;
                }
            }
        }
        if (best == null) {
            best = sizes[sizes.length - 1];
        }
        return best;
    }

    /** 预览流只为了驱动 3A，不需要清晰：取最小的一档。 */
    private Size pickPreviewSize(CameraManager mgr, String id) throws Exception {
        CameraCharacteristics ch = mgr.getCameraCharacteristics(id);
        android.hardware.camera2.params.StreamConfigurationMap map =
                ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) {
            return new Size(320, 240);
        }
        Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
        if (sizes == null || sizes.length == 0) {
            return new Size(320, 240);
        }
        Size best = sizes[0];
        for (Size s : sizes) {
            if (s.getWidth() * s.getHeight() < best.getWidth() * best.getHeight()) {
                best = s;
            }
        }
        return best;
    }
}
