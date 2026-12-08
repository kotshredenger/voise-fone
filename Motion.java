package org.vlauncher.phone;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

/**
 * Гироскоп телефона для управления мышью. Накапливает повороты в радианах:
 * dx: поворот вокруг вертикали (вправо = плюс), dy: наклон носом вверх/вниз (вниз = плюс).
 * Вертикаль определяется по гравитации, поэтому работает, как бы ни держали телефон.
 * Python вызывает start(), потом часто take() и в конце stop().
 */
public class Motion implements SensorEventListener {
    private SensorManager manager;
    private boolean gravityIsAccel = false;
    private final float[] up = {0f, 0f, 1f};
    private long lastNs = 0;
    private double dx = 0;
    private double dy = 0;

    public synchronized boolean start(Context context) {
        stop();
        try {
            manager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
            if (manager == null) {
                return false;
            }
            Sensor gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            Sensor grav = manager.getDefaultSensor(Sensor.TYPE_GRAVITY);
            gravityIsAccel = false;
            if (grav == null) {
                grav = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                gravityIsAccel = true;
            }
            if (gyro == null || grav == null) {
                manager = null;
                return false;
            }
            lastNs = 0;
            dx = 0;
            dy = 0;
            up[0] = 0f;
            up[1] = 0f;
            up[2] = 1f;
            boolean ok = manager.registerListener(this, gyro, 10000);
            manager.registerListener(this, grav, 20000);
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

    /** Возвращает накопленные повороты {dx, dy} в радианах и обнуляет их. */
    public synchronized double[] take() {
        double[] r = new double[]{dx, dy};
        dx = 0;
        dy = 0;
        return r;
    }

    @Override
    public synchronized void onSensorChanged(SensorEvent e) {
        int type = e.sensor.getType();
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
