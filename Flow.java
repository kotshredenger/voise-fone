package org.vlauncher.phone;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import java.util.Arrays;

/**
 * Управление курсором по камере, как у оптической мыши. Задняя камера смотрит на стол, пол или стену,
 * по сдвигу картинки считается движение телефона. Картинка с камеры нигде не показывается: кадры идут
 * только в ImageReader, окна предпросмотра нет.
 *
 * Тот же набор методов, что у Motion: start(), stop(), take(), recenter(). Дополнительно release()
 * (палец убрали с области) и getState() / getError() для подсказки на экране.
 * Нужно разрешение CAMERA: Python запрашивает его до start().
 */
public class Flow {
    private final FlowCore.Tracker tracker = new FlowCore.Tracker();

    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private Range<Integer> fpsRange;
    private boolean afContinuous;
    private int dw;
    private int dh;
    private int orientation = 90;
    private volatile boolean running = false;
    private volatile boolean active = false;
    private volatile String error = "";
    private volatile long frames = 0;

    public synchronized boolean start(Context context) {
        stop();
        error = "";
        frames = 0;
        active = false;
        tracker.reset();
        tracker.state = 0;
        try {
            CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) {
                error = "no_camera";
                return false;
            }
            String id = null;
            for (String cid : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(cid);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    id = cid;
                    break;
                }
            }
            if (id == null) {
                error = "no_camera";
                return false;
            }
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            orientation = so == null ? 90 : so;
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size size = pickSize(map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888));
            if (size == null) {
                error = "no_size";
                return false;
            }
            int[] fs = FlowCore.frameSize(size.getWidth(), size.getHeight());
            dw = fs[0];
            dh = fs[1];
            fpsRange = pickFps(ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES));
            afContinuous = false;
            int[] af = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            if (af != null) {
                for (int m : af) {
                    if (m == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) {
                        afContinuous = true;
                    }
                }
            }
            thread = new HandlerThread("vl-flow");
            thread.start();
            handler = new Handler(thread.getLooper());
            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader r) {
                    onFrame(r);
                }
            }, handler);
            running = true;
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    if (!running) {
                        camera.close();
                        return;
                    }
                    device = camera;
                    createSession();
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    error = "disconnected";
                    camera.close();
                }

                @Override
                public void onError(CameraDevice camera, int code) {
                    error = "error_" + code;
                    camera.close();
                }
            }, handler);
            return true;
        } catch (SecurityException e) {
            error = "no_permission";
            stop();
            return false;
        } catch (Exception e) {
            error = "open_failed";
            stop();
            return false;
        }
    }

    private static Size pickSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) {
            return null;
        }
        Size best = null;
        for (Size s : sizes) {
            int small = Math.min(s.getWidth(), s.getHeight());
            if (small < 240) {
                continue;
            }
            if (best == null || s.getWidth() * s.getHeight() < best.getWidth() * best.getHeight()) {
                best = s;
            }
        }
        if (best == null) {
            for (Size s : sizes) {
                if (best == null || s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight()) {
                    best = s;
                }
            }
        }
        return best;
    }

    private static Range<Integer> pickFps(Range<Integer>[] ranges) {
        if (ranges == null) {
            return null;
        }
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {
            if (r.getUpper() > 30) {
                continue;
            }
            if (best == null || r.getUpper() > best.getUpper()
                    || (r.getUpper().equals(best.getUpper()) && r.getLower() > best.getLower())) {
                best = r;
            }
        }
        return best;
    }

    private void createSession() {
        try {
            final Surface surface = reader.getSurface();
            device.createCaptureSession(Arrays.asList(surface), new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (!running) {
                        s.close();
                        return;
                    }
                    session = s;
                    try {
                        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        b.addTarget(surface);
                        if (fpsRange != null) {
                            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
                        }
                        if (afContinuous) {
                            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                        }
                        s.setRepeatingRequest(b.build(), null, handler);
                    } catch (Exception e) {
                        error = "session_failed";
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    error = "session_failed";
                }
            }, handler);
        } catch (Exception e) {
            error = "session_failed";
        }
    }

    private void onFrame(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) {
                return;
            }
            frames++;
            if (!active) {
                return;  // палец не на области: кадр не считаем
            }
            Image.Plane p = img.getPlanes()[0];
            float[] gray = new float[dw * dh];
            FlowCore.downscaleY(p.getBuffer(), p.getRowStride(), p.getPixelStride(),
                    img.getWidth(), img.getHeight(), dw, dh, gray);
            synchronized (this) {
                if (active) {
                    tracker.feed(gray, dw, dh, orientation);
                }
            }
        } catch (Exception e) {
            // один плохой кадр не должен ронять слежение
        } finally {
            if (img != null) {
                img.close();
            }
        }
    }

    public synchronized void stop() {
        running = false;
        active = false;
        try {
            if (session != null) {
                session.close();
            }
        } catch (Exception e) {
            // ничего
        }
        session = null;
        try {
            if (device != null) {
                device.close();
            }
        } catch (Exception e) {
            // ничего
        }
        device = null;
        try {
            if (reader != null) {
                reader.close();
            }
        } catch (Exception e) {
            // ничего
        }
        reader = null;
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
        handler = null;
    }

    /** Палец лёг на область: начинаем слежение с чистого листа. */
    public synchronized void recenter() {
        tracker.reset();
        active = true;
    }

    /** Палец убран с области: кадры не считаем. */
    public synchronized void release() {
        active = false;
        tracker.reset();
    }

    /** Накопленное движение курсора {dx, dy} в точках кадра (80 точек в ширину) с прошлого вызова. */
    public synchronized double[] take() {
        double[] r = new double[]{tracker.ax, tracker.ay};
        tracker.ax = 0;
        tracker.ay = 0;
        return r;
    }

    public boolean isTilt() {
        return false;
    }

    /** 0 кадров ещё нет, 1 слежу хорошо, 2 мало деталей или слишком быстро. */
    public synchronized int getState() {
        return tracker.state;
    }

    public long getFrames() {
        return frames;
    }

    /** Код ошибки камеры или пустая строка. */
    public String getError() {
        return error;
    }
}
