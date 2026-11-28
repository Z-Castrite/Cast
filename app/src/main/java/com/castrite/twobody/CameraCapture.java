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
 * 极简拍照器：Camera2 抓一张 JPEG，同步返回字节。
 *
 * 不给可见预览、不常驻——拍完就关。它想看一眼的时候才开，省电，
 * 也少一个后台一直亮着的摄像头。
 *
 * ===== 为什么之前拍出来一片漆黑 =====
 *
 * 原来只开一个 JPEG 输出流，配置好 session 立刻 capture 一次就关。
 * 问题是：**没有一个持续在跑的预览流，3A（AE 自动曝光 / AF 对焦 / AWB 白平衡）
 * 根本没时间收敛**。传感器刚上电，曝光参数还是默认值，第一帧就是黑的——
 * 在 OPPO/OnePlus 这类机器上几乎是必然。
 *
 * 现在改成：
 *   1. 加一路 YUV 小预览流（不需要 SurfaceView，用 ImageReader 吃掉帧，
 *      它只负责让相机持续出图，帧直接丢弃）；
 *   2. setRepeatingRequest 让它先跑 0.9 秒，AE/AF 收敛；
 *   3. 再发两次 STILL_CAPTURE，取最后一张——第一次常偏暗，第二次是稳的。
 *
 * 代价是多花 1 秒多，但"看一眼"本来就要等视觉模型，这点延迟不算什么。
 */
public class CameraCapture {

    private final Context ctx;

    public CameraCapture(Context ctx) {
        this.ctx = ctx;
    }

    public boolean hasPermission() {
        return ctx.checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 拍一张，返回 JPEG 字节；失败返回 null。会阻塞到拍完或超时。 */
    public byte[] takePhoto() {
        if (!hasPermission()) {
            return null;
        }
        final AtomicReference<byte[]> out = new AtomicReference<>();
        // 等两帧 STILL_CAPTURE；只到一帧也不亏（超时后 out 里那帧照样能用）
        final CountDownLatch gotFrames = new CountDownLatch(2);

        HandlerThread thread = new HandlerThread("twobody-cam");
        thread.start();
        final Handler handler = new Handler(thread.getLooper());

        CameraManager mgr = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        final CameraDevice[] devRef = new CameraDevice[1];
        final CameraCaptureSession[] sessRef = new CameraCaptureSession[1];
        ImageReader jpegReader = null;
        ImageReader previewReader = null;

        try {
            String id = pickCamera(mgr);
            if (id == null) {
                return null;
            }

            Size jpegSize = pickSize(mgr, id);
            Size previewSize = pickPreviewSize(mgr, id);

            jpegReader = ImageReader.newInstance(
                    jpegSize.getWidth(), jpegSize.getHeight(), ImageFormat.JPEG, 2);
            final ImageReader jr = jpegReader;
            jr.setOnImageAvailableListener(r -> {
                try (Image img = r.acquireLatestImage()) {
                    if (img != null) {
                        ByteBuffer buf = img.getPlanes()[0].getBuffer();
                        byte[] data = new byte[buf.remaining()];
                        buf.get(data);
                        // 太小的不叫照片，可能是空帧
                        if (data.length > 2048) {
                            out.set(data);
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    gotFrames.countDown();
                }
            }, handler);

            previewReader = ImageReader.newInstance(
                    previewSize.getWidth(), previewSize.getHeight(),
                    ImageFormat.YUV_420_888, 2);
            final ImageReader pr = previewReader;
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
            }, handler);

            mgr.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    devRef[0] = camera;
                    List<Surface> targets = new ArrayList<>();
                    targets.add(pr.getSurface());
                    targets.add(jr.getSurface());
                    try {
                        camera.createCaptureSession(targets,
                                new CameraCaptureSession.StateCallback() {
                                    @Override
                                    public void onConfigured(CameraCaptureSession session) {
                                        sessRef[0] = session;
                                        // 1) 先让预览流跑起来，AE/AF 需要这几百毫秒
                                        try {
                                            CaptureRequest.Builder pv = camera.createCaptureRequest(
                                                    CameraDevice.TEMPLATE_PREVIEW);
                                            pv.addTarget(pr.getSurface());
                                            pv.set(CaptureRequest.CONTROL_AF_MODE,
                                                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                            session.setRepeatingRequest(pv.build(), null, handler);
                                        } catch (Exception e) {
                                            gotFrames.countDown();
                                            gotFrames.countDown();
                                            return;
                                        }
                                        // 2) 收敛之后再拍，拍两张，第二张才是稳的
                                        handler.postDelayed(() -> stillCapture(
                                                camera, session, pr.getSurface(), jr.getSurface(), handler), 900);
                                        handler.postDelayed(() -> stillCapture(
                                                camera, session, pr.getSurface(), jr.getSurface(), handler), 1400);
                                    }

                                    @Override
                                    public void onConfigureFailed(CameraCaptureSession session) {
                                        gotFrames.countDown();
                                        gotFrames.countDown();
                                    }
                                }, handler);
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
            }, handler);

            // 900ms 预热 + 两张 + 收尾余量；超时就用已经拿到的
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
            if (jpegReader != null) {
                try {
                    jpegReader.close();
                } catch (Exception ignored) {
                }
            }
            if (previewReader != null) {
                try {
                    previewReader.close();
                } catch (Exception ignored) {
                }
            }
            thread.quitSafely();
        }
        return out.get();
    }

    /** 发一次静态拍照。两张之间靠时间差，不排队。 */
    private void stillCapture(CameraDevice camera, CameraCaptureSession session,
                              Surface previewSurface, Surface jpegSurface, Handler handler) {
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(jpegSurface);
            b.addTarget(previewSurface);   // 拍照瞬间保持预览流不断，曝光才稳
            b.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            session.capture(b.build(), null, handler);
        } catch (Exception ignored) {
        }
    }

    private String pickCamera(CameraManager mgr) throws Exception {
        String[] ids = mgr.getCameraIdList();
        for (String id : ids) {
            Integer facing = mgr.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id;
            }
        }
        return ids.length > 0 ? ids[0] : null;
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
        // 1600 宽以内最大的一张；没有就取最小的那一档（别拿 4:3 的 4000px 巨图）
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
