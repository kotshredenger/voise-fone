package org.vlauncher.phone;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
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
 * по сдвигу картинки (по сетке из 20 опорных блоков, см. FlowCore) считается движение телефона. Картинка с камеры нигде не показывается: кадры идут
 * только в ImageReader, окна предпросмотра нет.
 *
 * Тот же набор методов, что у Motion: start(), stop(), take(), recenter(). Дополнительно release()
 * (палец убрали с области) и getState() / getError() для подсказки на экране.
 * Нужно разрешение CAMERA: Python запрашивает его до start().
 */
public class Flow {
    private static final long EXP_TARGET_NS = 5000000L;  // короткая выдержка: 1/200 с, чтобы не было смаза при движении
    private static final int ISO_CAP = 1600;              // выше этого чувствительность не поднимаем: слишком шумно
    private static final float FOCUS_DIOPTERS = 3.0f;     // фиксированный фокус: около 30 см (1 / метры)
    private static final int METER_MIN_FRAMES = 8;        // сколько кадров автоэкспозиция «осматривается» перед фиксацией
    private static final int METER_MAX_FRAMES = 30;

    // Настройки (Python выставляет их через setOptions() до start()). Всё, что отличается от первой версии, можно выключить.
    private boolean optLegacy = false;       // true: первая версия слежения (один блок, кадр 60 точек)
    private boolean optHighFps = false;      // до 60 кадров/с, если камера даёт переменный диапазон
    private boolean optManualExp = false;    // короткая ручная выдержка после осмотра сцены
    private boolean optFixedFocus = false;   // фиксированный фокус вместо непрерывного автофокуса
    private boolean optStabOff = false;      // выключить оптическую и видеостабилизацию

    private FlowCore.Track tracker = new FlowCore.Tracker();

    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private Range<Integer> fpsRange;
    private boolean afContinuous;
    private boolean videoStabOff;
    private boolean manualSensor = false;   // камера умеет ручную выдержку и чувствительность
    private long expMin = 0;
    private long expMax = 0;
    private int isoMin = 0;
    private int isoMax = 0;
    private float focusMin = 0f;            // 0: фокус у камеры фиксированный
    private long frameNs = 33333333L;
    private Surface surface;
    private volatile boolean aeManual = false;
    private volatile long manualExp = 0;
    private volatile int manualIso = 0;
    private int meterCount = 0;
    private int settle = 0;
    private double lockSum = 0;
    private double lockMean = -1;
    private int drift = 0;
    private boolean opticalStabOff;
    private int dw;
    private int dh;
    private int orientation = 90;
    private volatile boolean running = false;
    private volatile boolean active = false;
    private volatile String error = "";
    private volatile long frames = 0;

    /** Включает отдельные улучшения. Вызывать до start(). */
    public synchronized void setOptions(boolean legacy, boolean highFps, boolean manualExp, boolean fixedFocus, boolean stabOff) {
        optLegacy = legacy;
        optHighFps = highFps;
        optManualExp = manualExp;
        optFixedFocus = fixedFocus;
        optStabOff = stabOff;
    }

    public synchronized boolean start(Context context) {
        stop();
        tracker = optLegacy ? new FlowCore.LegacyTracker() : new FlowCore.Tracker();
        error = "";
        frames = 0;
        active = false;
        tracker.reset();
        tracker.state = 0;
        aeManual = false;
        manualSensor = false;
        meterCount = 0;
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
            int[] fs = FlowCore.frameSize(size.getWidth(), size.getHeight(), optLegacy ? 60 : FlowCore.SHORT_SIDE);
            dw = fs[0];
            dh = fs[1];
            fpsRange = pickFps(ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES), optHighFps);
            afContinuous = false;
            int[] af = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            if (af != null) {
                for (int m : af) {
                    if (m == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) {
                        afContinuous = true;
                    }
                }
            }
            // Ручная выдержка и фокус: без них автоэкспозиция тянет выдержку и смазывает картинку при движении,
            // а непрерывный автофокус «дышит» и меняет масштаб картинки, который слежение принимает за движение
            frameNs = fpsRange != null ? 1000000000L / Math.max(1, fpsRange.getUpper()) : 33333333L;
            Float fm = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            focusMin = (fm == null || !optFixedFocus) ? 0f : fm;
            int[] caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            boolean hasManual = false;
            if (caps != null) {
                for (int cp : caps) {
                    if (cp == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) {
                        hasManual = true;
                    }
                }
            }
            Range<Long> er = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            Range<Integer> ir = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            if (optManualExp && hasManual && er != null && ir != null) {
                expMin = er.getLower();
                expMax = er.getUpper();
                isoMin = ir.getLower();
                isoMax = ir.getUpper();
                manualSensor = true;
            }
            // Стабилизация гасит движение телефона в самой картинке: слежение видело бы его заниженным и с запозданием
            videoStabOff = false;
            int[] vs = ch.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
            if (optStabOff && vs != null) {
                for (int m : vs) {
                    if (m == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) {
                        videoStabOff = true;
                    }
                }
            }
            opticalStabOff = false;
            int[] os = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
            if (optStabOff && os != null) {
                for (int m : os) {
                    if (m == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF) {
                        opticalStabOff = true;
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

    private static Range<Integer> pickFps(Range<Integer>[] ranges, boolean allowFast) {
        if (ranges == null) {
            return null;
        }
        // Чем больше кадров в секунду, тем меньше задержка, короче выдержка (меньше смаз) и меньше сдвиг между кадрами.
        // Берём диапазон до 60 к/с, но только переменный (нижняя граница не выше 30): в темноте камера сама
        // замедлится и наберёт света, а не выдаст тёмную шумную картинку.
        Range<Integer> fast = null;
        for (Range<Integer> r : ranges) {
            if (r.getUpper() > 30 && r.getUpper() <= 60 && r.getLower() <= 30) {
                if (fast == null || r.getUpper() > fast.getUpper()
                        || (r.getUpper().equals(fast.getUpper()) && r.getLower() < fast.getLower())) {
                    fast = r;
                }
            }
        }
        if (allowFast && fast != null) {
            return fast;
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

    /** Запрос кадров. manual = false: автоэкспозиция (осмотр сцены), true: зафиксированные короткая выдержка и ISO. */
    private CaptureRequest buildRequest(boolean manual) throws Exception {
        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        b.addTarget(surface);
        if (manual) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualExp);
            b.set(CaptureRequest.SENSOR_SENSITIVITY, manualIso);
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(frameNs, manualExp));
        } else if (fpsRange != null) {
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
        }
        if (videoStabOff) {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        }
        if (opticalStabOff) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
        }
        if (focusMin > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, Math.min(focusMin, FOCUS_DIOPTERS));
        } else if (afContinuous) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        }
        return b.build();
    }

    private final CameraCaptureSession.CaptureCallback meterCallback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request, TotalCaptureResult result) {
            onMeter(result);
        }
    };

    /** Автоэкспозиция осмотрела сцену: берём её яркость, но делаем выдержку короткой, а недостаток света добираем ISO. */
    private void onMeter(TotalCaptureResult res) {
        if (!running || !manualSensor || aeManual) {
            return;
        }
        Long t = res.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = res.get(CaptureResult.SENSOR_SENSITIVITY);
        Integer st = res.get(CaptureResult.CONTROL_AE_STATE);
        if (t == null || iso == null || t <= 0 || iso <= 0) {
            return;
        }
        meterCount++;
        boolean converged = st != null && (st == CaptureResult.CONTROL_AE_STATE_CONVERGED
                || st == CaptureResult.CONTROL_AE_STATE_LOCKED);
        if (meterCount >= METER_MAX_FRAMES || (meterCount >= METER_MIN_FRAMES && converged)) {
            lockManual(t, iso);
        }
    }

    private void lockManual(long t, int iso) {
        double prod = (double) t * iso;  // «количество света», его сохраняем
        long tn = Math.max(expMin, Math.min(t, EXP_TARGET_NS));
        double isoN = prod / tn;
        int cap = Math.max(isoMin, Math.min(isoMax, ISO_CAP));
        if (isoN > cap) {
            isoN = cap;
            tn = (long) Math.min((double) t, prod / cap);
        }
        if (isoN < isoMin) {
            isoN = isoMin;
            tn = (long) (prod / isoMin);
        }
        tn = Math.max(expMin, Math.min(expMax, tn));
        manualExp = tn;
        manualIso = (int) Math.max(isoMin, Math.min(isoMax, Math.round(isoN)));
        settle = 0;
        lockSum = 0;
        lockMean = -1;
        drift = 0;
        try {
            if (session != null) {
                session.setRepeatingRequest(buildRequest(true), null, handler);
                aeManual = true;
            }
        } catch (Exception e) {
            aeManual = false;  // не вышло: остаёмся на автоэкспозиции
        }
    }

    /** Освещение сильно изменилось: возвращаемся на автоэкспозицию, она заново осмотрит сцену. */
    private void remeter() {
        meterCount = 0;
        aeManual = false;
        try {
            if (session != null) {
                session.setRepeatingRequest(buildRequest(false), meterCallback, handler);
            }
        } catch (Exception e) {
            // ничего
        }
    }

    /** Средняя яркость кадра по редкой сетке (0..255): сторожит, не изменился ли свет после фиксации выдержки. */
    private static double sampleMean(Image.Plane p, int w, int h) {
        java.nio.ByteBuffer buf = p.getBuffer();
        int rs = p.getRowStride();
        int ps = p.getPixelStride();
        long sum = 0;
        int n = 0;
        for (int y = 4; y < h; y += 8) {
            for (int x = 4; x < w; x += 8) {
                sum += buf.get(y * rs + x * ps) & 0xff;
                n++;
            }
        }
        return n == 0 ? 0 : (double) sum / n;
    }

    private void watchLight(double mean) {
        settle++;
        if (settle < 6) {
            return;  // первые кадры ещё со старыми настройками
        }
        if (lockMean < 0) {
            lockSum += mean;
            if (settle >= 10) {
                lockMean = lockSum / 5;
            }
            return;
        }
        if (Math.abs(mean - lockMean) > Math.max(25.0, 0.3 * lockMean)) {
            drift++;
        } else {
            drift = 0;
        }
        if (drift >= 8) {
            remeter();
        }
    }

    /** Коротко о режиме камеры для подсказки на экране. */
    public String getInfo() {
        if (!aeManual) {
            return "";
        }
        long inv = manualExp > 0 ? Math.round(1e9 / manualExp) : 0;
        return "1/" + inv + " с, ISO " + manualIso;
    }

    private void createSession() {
        try {
            surface = reader.getSurface();
            device.createCaptureSession(Arrays.asList(surface), new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (!running) {
                        s.close();
                        return;
                    }
                    session = s;
                    try {
                        meterCount = 0;
                        aeManual = false;
                        s.setRepeatingRequest(buildRequest(false), manualSensor ? meterCallback : null, handler);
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
            Image.Plane p = img.getPlanes()[0];
            if (aeManual) {
                watchLight(sampleMean(p, img.getWidth(), img.getHeight()));
            }
            if (!active) {
                return;  // палец не на области: кадр не считаем
            }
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

    /** Накопленное движение курсора {dx, dy} в точках кадра (80 точек по длинной стороне) с прошлого вызова. */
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
