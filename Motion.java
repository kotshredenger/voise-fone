package org.vlauncher.phone;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

/**
 * Движение телефона для управления мышью. Python вызывает start(), потом часто take() и в конце stop().
 *
 * С гироскопом: накапливает повороты в радианах. dx: поворот вокруг вертикали (вправо = плюс),
 * dy: наклон носом вверх/вниз (вниз = плюс). Вертикаль определяется по гравитации.
 *
 * Без гироскопа (у многих недорогих телефонов его нет, например у Redmi 15 5G): режим наклона по
 * акселерометру, как джойстик. recenter() запоминает положение телефона как «ноль», а take() отдаёт
 * "радианы", пропорциональные тому, насколько телефон наклонён от нуля, умноженному на время:
 * чем сильнее наклон, тем быстрее едет курсор. Вправо = плюс, носом вниз = плюс.
 * Телефон можно держать как угодно: оси считаются относительно положения при recenter().
 *
 * Режим «по столу» (setTable(true) до start()): телефон лежит на столе и двигается по нему как мышь.
 * Только акселерометр: ускорение интегрируется в скорость и смещение. Дрейф гасится так: когда телефон
 * неподвижен (ускорение около нуля) скорость обнуляется, а смещение датчика («нулевое» ускорение) подстраивается.
 * take() отдаёт смещение в САНТИМЕТРАХ с прошлого вызова: {вправо = плюс, вперёд от себя = плюс}.
 * Работают быстрые короткие движения; очень медленные ползущие датчик не чувствует.
 */
public class Motion implements SensorEventListener {
    private static final double TILT_DEAD = 0.05;   // мёртвая зона наклона, рад (около 3 градусов)
    private static final double TILT_MAX = 0.5;     // после этого наклона скорость не растёт, рад
    private static final double TILT_RATE = 2.0;    // «радиан в секунду» на радиан наклона сверх мёртвой зоны

    private SensorManager manager;
    private boolean gravityIsAccel = false;
    private boolean tiltMode = false;
    private final float[] up = {0f, 0f, 1f};
    private final float[] ref = {0f, 0f, 1f};
    private boolean haveUp = false;
    private boolean needRef = true;
    private int refCount = 0;
    private final double[] refSum = {0, 0, 0};

    // режим «по столу»
    private static final double TABLE_STILL = 0.12;    // м/с^2: слабее этого считаем, что телефон не ускоряется
    private static final int TABLE_QUIET = 5;          // столько спокойных отсчётов подряд = телефон стоит
    private static final double TABLE_LEAK = 1.5;      // с: постоянная времени утечки скорости (гасит дрейф)
    private static final int TABLE_BIAS_SAMPLES = 12;  // отсчётов для оценки «нуля» и шума после recenter()
    private static final double TABLE_NOISE_MULT = 3.5; // порог покоя = во столько раз больше шума датчика
    private boolean tableRequested = false;
    private boolean tableMode = false;
    private final double[] tbias = {0, 0, 0};
    private int tbiasCount = 0;
    private boolean tbiasReady = false;
    private final double[][] cal = new double[3][TABLE_BIAS_SAMPLES];
    private double noise = 0;      // средний размах шума датчика в покое, м/с^2
    private int quiet = 0;
    private long lastAccNs = 0;
    private double tvx = 0;
    private double tvy = 0;
    private double tdx = 0;
    private double tdy = 0;
    private long lastNs = 0;
    private long lastTakeNs = 0;
    private double dx = 0;
    private double dy = 0;

    /** Включает режим «по столу». Вызывать до start(). */
    public synchronized void setTable(boolean on) {
        tableRequested = on;
    }

    public synchronized boolean start(Context context) {
        stop();
        try {
            manager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
            if (manager == null) {
                return false;
            }
            if (tableRequested) {
                Sensor acc = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                if (acc == null) {
                    manager = null;
                    return false;
                }
                tableMode = true;
                tiltMode = false;
                resetTable();
                if (!manager.registerListener(this, acc, 10000)) {
                    stop();
                    return false;
                }
                return true;
            }
            tableMode = false;
            Sensor gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            Sensor grav = manager.getDefaultSensor(Sensor.TYPE_GRAVITY);
            gravityIsAccel = false;
            if (grav == null) {
                grav = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                gravityIsAccel = true;
            }
            if (grav == null) {
                manager = null;
                return false;
            }
            tiltMode = (gyro == null);
            lastNs = 0;
            lastTakeNs = 0;
            dx = 0;
            dy = 0;
            haveUp = false;
            needRef = true;
            refCount = 0;
            refSum[0] = 0;
            refSum[1] = 0;
            refSum[2] = 0;
            up[0] = 0f;
            up[1] = 0f;
            up[2] = 1f;
            boolean ok;
            if (tiltMode) {
                ok = manager.registerListener(this, grav, SensorManager.SENSOR_DELAY_GAME);
            } else {
                ok = manager.registerListener(this, gyro, 10000);
                manager.registerListener(this, grav, 20000);
            }
            if (!ok) {
                stop();
                return false;
            }
            return true;
        } catch (Exception e) {
            manager = null;
            return false;
        }
    }

    public synchronized void stop() {
        if (manager != null) {
            try {
                manager.unregisterListener(this);
            } catch (Exception e) {
                // ничего
            }
            manager = null;
        }
    }

    private void resetTable() {
        tbias[0] = 0;
        tbias[1] = 0;
        tbias[2] = 0;
        tbiasCount = 0;
        tbiasReady = false;
        noise = 0;
        quiet = 0;
        lastAccNs = 0;
        tvx = 0;
        tvy = 0;
        tdx = 0;
        tdy = 0;
    }

    /** true, если работает режим «по столу». */
    public synchronized boolean isTable() {
        return tableMode;
    }

    /** true, если гироскопа нет и работает режим наклона. */
    public synchronized boolean isTilt() {
        return tiltMode;
    }

    /** Запоминает текущее положение как «ноль» наклона (в режиме с гироскопом ничего не делает). */
    public synchronized void recenter() {
        if (tableMode) {
            resetTable();
            return;
        }
        needRef = true;
        refCount = 0;
        refSum[0] = 0;
        refSum[1] = 0;
        refSum[2] = 0;
        haveUp = false;
        lastTakeNs = 0;
    }

    /** Возвращает накопленные повороты {dx, dy} в радианах и обнуляет их (в режиме наклона: за время с прошлого вызова). */
    public synchronized double[] take() {
        if (tableMode) {
            double[] r = new double[]{tdx, tdy};
            tdx = 0;
            tdy = 0;
            return r;
        }
        if (tiltMode) {
            return takeTilt();
        }
        double[] r = new double[]{dx, dy};
        dx = 0;
        dy = 0;
        return r;
    }

    private double[] takeTilt() {
        long now = System.nanoTime();
        double dt = lastTakeNs == 0 ? 0 : (now - lastTakeNs) * 1e-9;
        lastTakeNs = now;
        if (dt > 0.1) {
            dt = 0.1;
        }
        if (needRef || !haveUp || dt <= 0) {
            return new double[]{0, 0};
        }
        double rx = ref[0];
        double ry = ref[1];
        double rz = ref[2];
        // a: ось телефона «вправо», приведённая к горизонтали (перпендикулярно вертикали в нулевом положении)
        double ax = 1 - rx * rx;
        double ay = -rx * ry;
        double az = -rx * rz;
        double an = Math.sqrt(ax * ax + ay * ay + az * az);
        if (an < 0.2) {
            // телефон лежит на боку: «вправо» почти совпадает с вертикалью, берём ось «вверх по экрану»
            ax = -ry * rx;
            ay = 1 - ry * ry;
            az = -ry * rz;
            an = Math.sqrt(ax * ax + ay * ay + az * az);
        }
        ax /= an;
        ay /= an;
        az /= an;
        // b: вторая горизонтальная ось, b = ref x a
        double bx = ry * az - rz * ay;
        double by = rz * ax - rx * az;
        double bz = rx * ay - ry * ax;
        double ux = up[0] - rx;
        double uy = up[1] - ry;
        double uz = up[2] - rz;
        double tx = ux * ax + uy * ay + uz * az;
        double ty = ux * bx + uy * by + uz * bz;
        // правый край вниз: вертикаль в телефоне уходит в минус по x, курсор должен ехать вправо, поэтому минус
        return new double[]{shape(-tx) * TILT_RATE * dt, shape(-ty) * TILT_RATE * dt};
    }

    private static double shape(double v) {
        double m = Math.abs(v);
        if (m < TILT_DEAD) {
            return 0;
        }
        m = Math.min(m - TILT_DEAD, TILT_MAX);
        return v < 0 ? -m : m;
    }

    private void tableSample(SensorEvent e) {
        double ax = e.values[0];
        double ay = e.values[1];
        double az = e.values[2];
        if (!tbiasReady) {
            // сразу после recenter() телефон считаем неподвижным: среднее первых отсчётов = «нулевое» ускорение
            cal[0][tbiasCount] = ax;
            cal[1][tbiasCount] = ay;
            cal[2][tbiasCount] = az;
            tbiasCount++;
            lastAccNs = e.timestamp;
            if (tbiasCount >= TABLE_BIAS_SAMPLES) {
                double var = 0;
                for (int k = 0; k < 3; k++) {
                    double mean = 0;
                    for (int i = 0; i < tbiasCount; i++) {
                        mean += cal[k][i];
                    }
                    mean /= tbiasCount;
                    tbias[k] = mean;
                    for (int i = 0; i < tbiasCount; i++) {
                        var += (cal[k][i] - mean) * (cal[k][i] - mean);
                    }
                }
                noise = Math.sqrt(var / tbiasCount);
                tbiasReady = true;
            }
            return;
        }
        double dt = (e.timestamp - lastAccNs) * 1e-9;
        lastAccNs = e.timestamp;
        if (dt <= 0 || dt > 0.1) {
            return;
        }
        double hx = ax - tbias[0];
        double hy = ay - tbias[1];
        double hz = az - tbias[2];
        double mag = Math.sqrt(hx * hx + hy * hy + hz * hz);
        double still = Math.max(TABLE_STILL, TABLE_NOISE_MULT * noise);
        if (mag < still) {
            quiet++;
        } else {
            quiet = 0;
        }
        if (quiet >= TABLE_QUIET) {
            // телефон стоит: гасим скорость и подтягиваем «ноль» к текущему показанию
            tvx = 0;
            tvy = 0;
            tbias[0] += (ax - tbias[0]) * 0.1;
            tbias[1] += (ay - tbias[1]) * 0.1;
            tbias[2] += (az - tbias[2]) * 0.1;
            noise += (mag - noise) * 0.02;  // оценка шума следит за состоянием датчика в покое
            return;
        }
        tvx += hx * dt;
        tvy += hy * dt;
        double k = Math.exp(-dt / TABLE_LEAK);
        tvx *= k;
        tvy *= k;
        tdx += tvx * dt * 100.0;   // метры в сантиметры
        tdy += tvy * dt * 100.0;
    }

    @Override
    public synchronized void onSensorChanged(SensorEvent e) {
        int type = e.sensor.getType();
        if (tableMode) {
            if (type == Sensor.TYPE_ACCELEROMETER) {
                tableSample(e);
            }
            return;
        }
        if (type == Sensor.TYPE_GYROSCOPE) {
            if (lastNs != 0) {
                double dt = (e.timestamp - lastNs) * 1e-9;
                if (dt > 0 && dt < 0.2) {
                    double wx = e.values[0];
                    double wUp = e.values[0] * up[0] + e.values[1] * up[1] + e.values[2] * up[2];
                    if (Math.abs(wUp) > 0.01) {
                        dx -= wUp * dt;
                    }
                    if (Math.abs(wx) > 0.01) {
                        dy -= wx * dt;
                    }
                }
            }
            lastNs = e.timestamp;
        } else {
            float gx = e.values[0];
            float gy = e.values[1];
            float gz = e.values[2];
            float n = (float) Math.sqrt(gx * gx + gy * gy + gz * gz);
            if (n < 0.1f) {
                return;
            }
            gx /= n;
            gy /= n;
            gz /= n;
            if (tiltMode) {
                if (needRef) {
                    // ноль наклона = среднее первых отсчётов (около 0,1 с): единичный толчок от нажатия не сбивает его
                    refSum[0] += gx;
                    refSum[1] += gy;
                    refSum[2] += gz;
                    refCount++;
                }
                if (haveUp) {
                    float a = 0.35f;  // лёгкое сглаживание дрожания рук
                    gx = up[0] * (1 - a) + gx * a;
                    gy = up[1] * (1 - a) + gy * a;
                    gz = up[2] * (1 - a) + gz * a;
                    float m = (float) Math.sqrt(gx * gx + gy * gy + gz * gz);
                    if (m < 0.01f) {
                        return;
                    }
                    gx /= m;
                    gy /= m;
                    gz /= m;
                }
                up[0] = gx;
                up[1] = gy;
                up[2] = gz;
                haveUp = true;
                if (needRef && refCount >= 5) {
                    double rn = Math.sqrt(refSum[0] * refSum[0] + refSum[1] * refSum[1] + refSum[2] * refSum[2]);
                    if (rn > 0.01) {
                        ref[0] = (float) (refSum[0] / rn);
                        ref[1] = (float) (refSum[1] / rn);
                        ref[2] = (float) (refSum[2] / rn);
                        needRef = false;
                    } else {
                        refCount = 0;
                        refSum[0] = 0;
                        refSum[1] = 0;
                        refSum[2] = 0;
                    }
                }
                return;
            }
            if (gravityIsAccel) {
                gx = up[0] * 0.92f + gx * 0.08f;
                gy = up[1] * 0.92f + gy * 0.08f;
                gz = up[2] * 0.92f + gz * 0.08f;
                float m = (float) Math.sqrt(gx * gx + gy * gy + gz * gz);
                if (m < 0.01f) {
                    return;
                }
                gx /= m;
                gy /= m;
                gz /= m;
            }
            up[0] = gx;
            up[1] = gy;
            up[2] = gz;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        // не нужно
    }
}
