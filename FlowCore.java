package org.vlauncher.phone;

import java.nio.ByteBuffer;

/**
 * Оптический поток по картинке с камеры, как у оптической мыши: на сколько сдвинулась картинка относительно
 * прошлого кадра. Алгоритм перенесён из phone_mouse.py (поиск совпадения блоков по сумме модулей разностей:
 * грубо на уменьшенной картинке, точно на полной, с уточнением до долей пикселя). Класс не зависит от Android.
 */
public final class FlowCore {
    private FlowCore() {
    }

    private static final int RC = 6;                // радиус грубого поиска на уменьшенной картинке
    private static final double MIN_QUALITY = 0.12;  // хуже этого кадр считается «мало деталей или слишком быстро»
    private static final double MIN_MOVE = 0.12;     // сдвиг меньше этого (в пикселях кадра) считаем дрожанием

    public static final class Result {
        public double u;  // сдвиг картинки по x: картинка поехала вправо = плюс
        public double v;  // сдвиг картинки по y: картинка поехала вниз = плюс
        public double q;  // качество совпадения, 0..1
    }

    /** Размер кадра для сопоставления: меньшая сторона 60 точек, обе чётные. */
    public static int[] frameSize(int srcW, int srcH) {
        int w;
        int h;
        if (srcW >= srcH) {
            h = 60;
            w = (int) Math.round(60.0 * srcW / srcH);
        } else {
            w = 60;
            h = (int) Math.round(60.0 * srcH / srcW);
        }
        return new int[]{w - (w % 2), h - (h % 2)};
    }

    /**
     * Яркость (плоскость Y кадра YUV) в маленькую картинку dw x dh усреднением блоков, минус средняя яркость.
     * rowStride и pixelStride берутся из плоскости Image.
     */
    public static void downscaleY(ByteBuffer y, int rowStride, int pixelStride, int sw, int sh, int dw, int dh, float[] out) {
        double mean = 0;
        for (int dy = 0; dy < dh; dy++) {
            int y0 = dy * sh / dh;
            int y1 = Math.max(y0 + 1, (dy + 1) * sh / dh);
            for (int dx = 0; dx < dw; dx++) {
                int x0 = dx * sw / dw;
                int x1 = Math.max(x0 + 1, (dx + 1) * sw / dw);
                int sum = 0;
                for (int yy = y0; yy < y1; yy++) {
                    int row = yy * rowStride;
                    for (int xx = x0; xx < x1; xx++) {
                        sum += y.get(row + xx * pixelStride) & 0xff;
                    }
                }
                float val = (float) sum / ((y1 - y0) * (x1 - x0));
                out[dy * dw + dx] = val;
                mean += val;
            }
        }
        mean /= dw * dh;
        for (int i = 0; i < dw * dh; i++) {
            out[i] -= (float) mean;
        }
    }

    private static float[] half(float[] g, int w, int h) {
        int w2 = w >> 1;
        int h2 = h >> 1;
        float[] o = new float[w2 * h2];
        for (int y = 0; y < h2; y++) {
            for (int x = 0; x < w2; x++) {
                int i = 2 * y * w + 2 * x;
                o[y * w2 + x] = (g[i] + g[i + 1] + g[i + w] + g[i + w + 1]) / 4f;
            }
        }
        return o;
    }

    private static double sad(float[] p, float[] c, int w, int x0, int x1, int y0, int y1, int u, int v) {
        double s = 0;
        for (int y = y0; y < y1; y++) {
            int po = y * w;
            int co = (y + v) * w + u;
            for (int x = x0; x < x1; x++) {
                float t = p[po + x] - c[co + x];
                s += t < 0 ? -t : t;
            }
        }
        return s;
    }

    /** Сдвиг содержимого между прошлым кадром p и текущим c (оба w x h, среднее вычтено). */
    public static Result match(float[] p, float[] c, int w, int h) {
        int nc = 2 * RC + 1;
        int w2 = w >> 1;
        int h2 = h >> 1;
        float[] pc = half(p, w, h);
        float[] cc = half(c, w, h);
        double best = 1e30;
        int bu = 0;
        int bv = 0;
        double sum = 0;
        for (int v = -RC; v <= RC; v++) {
            for (int u = -RC; u <= RC; u++) {
                double s = sad(pc, cc, w2, RC, w2 - RC, RC, h2 - RC, u, v);
                sum += s;
                if (s < best) {
                    best = s;
                    bu = u;
                    bv = v;
                }
            }
        }
        double avg = sum / (nc * nc);
        double q = avg > 0 ? (avg - best) / avg : 0;
        int m = 2 * RC + 2;
        int fu0 = 2 * bu;
        int fv0 = 2 * bv;
        double[] s25 = new double[25];
        double fb = 1e30;
        int fi = 0;
        for (int dv = -2; dv <= 2; dv++) {
            for (int du = -2; du <= 2; du++) {
                double s = sad(p, c, w, m, w - m, m, h - m, fu0 + du, fv0 + dv);
                int k = (dv + 2) * 5 + (du + 2);
                s25[k] = s;
                if (s < fb) {
                    fb = s;
                    fi = k;
                }
            }
        }
        int iu = fi % 5;
        int iv = fi / 5;
        double fu = fu0 + iu - 2;
        double fv = fv0 + iv - 2;
        if (iu > 0 && iu < 4) {
            double l = s25[fi - 1];
            double r = s25[fi + 1];
            double d = l - 2 * fb + r;
            if (d > 0) {
                fu += 0.5 * (l - r) / d;
            }
        }
        if (iv > 0 && iv < 4) {
            double l = s25[fi - 5];
            double r = s25[fi + 5];
            double d = l - 2 * fb + r;
            if (d > 0) {
                fv += 0.5 * (l - r) / d;
            }
        }
        Result res = new Result();
        res.u = fu;
        res.v = fv;
        res.q = q;
        return res;
    }

    /**
     * Переводит сдвиг картинки из системы датчика камеры в систему экрана телефона (в портретном положении).
     * orientation = SENSOR_ORIENTATION камеры: на сколько градусов по часовой стрелке надо повернуть кадр,
     * чтобы он стоял ровно на экране.
     */
    public static double[] toUpright(double u, double v, int orientation) {
        switch (((orientation % 360) + 360) % 360) {
            case 90:
                return new double[]{-v, u};
            case 180:
                return new double[]{-u, -v};
            case 270:
                return new double[]{v, -u};
            default:
                return new double[]{u, v};
        }
    }

    /** Следит за кадрами и копит движение курсора: телефон поехал вправо = плюс по x, вперёд (вверх по экрану) = минус по y. */
    public static final class Tracker {
        private float[] prev = null;
        private int lowCount = 0;
        public double ax = 0;
        public double ay = 0;
        public double quality = 0;
        public int state = 0;  // 0 кадров не было, 1 слежу хорошо, 2 мало деталей или слишком быстро

        public void reset() {
            prev = null;
            lowCount = 0;
            ax = 0;
            ay = 0;
        }

        /** Кадр (среднее вычтено) размером w x h. Массив после вызова принадлежит трекеру. */
        public void feed(float[] gray, int w, int h, int orientation) {
            if (prev == null) {
                prev = gray;
                return;
            }
            Result r = match(prev, gray, w, h);
            quality = r.q;
            if (r.q > MIN_QUALITY) {
                state = 1;
                lowCount = 0;
                if (Math.hypot(r.u, r.v) > MIN_MOVE) {
                    double[] up = toUpright(r.u, r.v, orientation);
                    ax -= up[0];  // картинка поехала влево = телефон поехал вправо = курсор вправо
                    ay -= up[1];
                }
                prev = gray;
            } else {
                state = 2;
                lowCount++;
                if (lowCount > 6) {
                    prev = gray;
                    lowCount = 0;
                }
            }
        }
    }
}
