package org.vlauncher.phone;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Оптический поток по картинке с камеры, как у оптической мыши: на сколько сдвинулась картинка.
 * Класс не зависит от Android.
 *
 * Что изменилось по сравнению с первой версией (сдвиг одним блоком между соседними кадрами):
 *  1. Много опорных точек. На опорном кадре ставится сетка блоков (5 x 4 = 20). Сдвиг каждого блока ищется
 *     отдельно, затем берётся ответ большинства (медиана + отбрасывание выбросов). Блок без рисунка,
 *     блик, палец или край чехла в кадре и просто неудачный блок больше не ломают слежение.
 *  2. Сравнение идёт не с прошлым кадром, а с опорным: движение считается от него и опорный кадр меняется редко
 *     (когда картинка уехала далеко или половина блоков вышла из кадра). Раньше медленное движение терялось: сдвиг за кадр был меньше порога
 *     «дрожания», его выбрасывали и тут же заменяли прошлый кадр. Теперь он копится и не теряется.
 *  3. Кадр сначала высокочастотно фильтруется: пропадают плавные перепады яркости (автоэкспозиция, тень руки),
 *     остаётся только рисунок поверхности.
 *  4. Доли пикселя считаются по сумме квадратов разностей (там минимум действительно параболический),
 *     а не по сумме модулей, которая даёт смещение к целому пикселю.
 *  5. Вместо мёртвой зоны на каждый кадр стоит «мёртвая зона слежения»: курсор не дрожит на месте, но
 *     любое реальное движение, даже самое медленное, доходит до него целиком.
 *  6. Поиск идёт вокруг предсказанного положения, поэтому он быстрее и при этом может ловить более быстрые движения.
 */
public final class FlowCore {
    private FlowCore() {
    }

    /** Меньшая сторона рабочего кадра в точках. */
    static final int SHORT_SIDE = 90;
    /** Единица результата: 80 точек по длинной стороне кадра (как в первой версии, чтобы не менять чувствительность). */
    static final double UNIT_LONG = 80.0;

    static final int BLOCK = 18;           // размер блока-опоры, точек
    static final int GRID_LONG = 5;        // блоков вдоль длинной стороны кадра
    static final int GRID_SHORT = 4;       // блоков вдоль короткой
    static final int MARGIN = 6;           // отступ сетки от края кадра
    static final int HP_RADIUS = 4;        // радиус размытия для высокочастотного фильтра
    static final int REFINE = 3;           // радиус точного поиска блока вокруг общего сдвига, точек
    static final int COARSE_OK = 5;        // радиус грубого поиска (на уменьшенной картинке), когда слежение хорошее
    static final int COARSE_LOST = 12;     // радиус грубого поиска, когда слежение потеряно
    static final double TEX_MIN = 1.0;     // меньше этого блок считаем гладким: опоры из него не будет
    static final double Q_MIN = 0.10;      // минимальная «острота» минимума совпадения блока
    static final double FIT_MAX = 0.65;    // максимальная ошибка совпадения относительно рисунка блока
    static final double INLIER = 0.8;      // блок согласен с большинством, если отличается не больше чем на столько точек
    static final int MIN_BLOCKS = 4;       // сколько блоков минимум должно быть годными
    static final int MIN_INLIERS = 3;      // сколько из них должно согласиться
    static final double KEY_SHIFT = 9.0;   // сдвиг от опорного кадра, после которого опорный кадр меняется
    static final int LOST_RESET = 8;       // столько плохих кадров подряд: берём текущий кадр опорным
    static final double DEAD = 0.08;       // мёртвая зона слежения в покое, точек кадра
    static final double DEAD_MOVING = 0.01; // и пока курсор едет: движение не должно идти «ступеньками»
    static final int HOLD_FRAMES = 6;      // сколько кадров после движения мёртвая зона остаётся малой

    /** Размер кадра для сопоставления: меньшая сторона 90 точек, обе чётные. */
    public static int[] frameSize(int srcW, int srcH) {
        return frameSize(srcW, srcH, SHORT_SIDE);
    }

    /** То же с заданной меньшей стороной (первая версия слежения брала 60). */
    public static int[] frameSize(int srcW, int srcH, int shortSide) {
        int w;
        int h;
        if (srcW >= srcH) {
            h = shortSide;
            w = (int) Math.round((double) shortSide * srcW / srcH);
        } else {
            w = shortSide;
            h = (int) Math.round((double) shortSide * srcH / srcW);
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

    /**
     * Высокочастотный фильтр: из картинки вычитается её размытая копия (скользящее среднее по окну
     * 2*HP_RADIUS+1 по обеим осям). Работает на месте. tmp: массив той же длины.
     */
    static void highPass(float[] g, int w, int h, float[] tmp) {
        int r = HP_RADIUS;
        float inv = 1f / (2 * r + 1);
        // по строкам: g -> tmp
        for (int y = 0; y < h; y++) {
            int o = y * w;
            float s = 0;
            for (int k = -r; k <= r; k++) {
                s += g[o + clamp(k, w - 1)];
            }
            for (int x = 0; x < w; x++) {
                tmp[o + x] = s * inv;
                s += g[o + clamp(x + r + 1, w - 1)] - g[o + clamp(x - r, w - 1)];
            }
        }
        // по столбцам: размытое по строкам усредняем по столбцам и вычитаем
        float[] col = new float[h];
        for (int x = 0; x < w; x++) {
            float s = 0;
            for (int k = -r; k <= r; k++) {
                s += tmp[clamp(k, h - 1) * w + x];
            }
            for (int y = 0; y < h; y++) {
                col[y] = s * inv;
                s += tmp[clamp(y + r + 1, h - 1) * w + x] - tmp[clamp(y - r, h - 1) * w + x];
            }
            for (int y = 0; y < h; y++) {
                g[y * w + x] -= col[y];
            }
        }
    }

    private static int clamp(int v, int max) {
        return v < 0 ? 0 : (v > max ? max : v);
    }

    static float[] half(float[] g, int w, int h) {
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

    /**
     * Средний модуль разности двух картинок при сдвиге (u, v): точка (x, y) прошлой против (x+u, y+v) текущей,
     * по области пересечения. Если пересечение меньше половины картинки, возвращает -1.
     */
    static double overlapSad(float[] p, float[] c, int w, int h, int u, int v) {
        int x0 = Math.max(0, -u);
        int x1 = Math.min(w, w - u);
        int y0 = Math.max(0, -v);
        int y1 = Math.min(h, h - v);
        int n = (x1 - x0) * (y1 - y0);
        if (x1 <= x0 || y1 <= y0 || n * 2 < w * h) {
            return -1;
        }
        double s = 0;
        for (int y = y0; y < y1; y++) {
            int po = y * w;
            int co = (y + v) * w + u;
            for (int x = x0; x < x1; x++) {
                float t = p[po + x] - c[co + x];
                s += t < 0 ? -t : t;
            }
        }
        return s / n;
    }

    /** Сумма модулей разности блока опорного кадра и окна текущего со сдвигом (u, v). Вне кадра: -1. */
    static double blockSad(float[] p, float[] c, int w, int h, int bx, int by, int u, int v) {
        int cx = bx + u;
        int cy = by + v;
        if (cx < 0 || cy < 0 || cx + BLOCK > w || cy + BLOCK > h) {
            return -1;
        }
        double s = 0;
        for (int y = 0; y < BLOCK; y++) {
            int po = (by + y) * w + bx;
            int co = (cy + y) * w + cx;
            for (int x = 0; x < BLOCK; x++) {
                float t = p[po + x] - c[co + x];
                s += t < 0 ? -t : t;
            }
        }
        return s;
    }

    /** То же, но сумма квадратов разностей (для уточнения до долей точки). Вне кадра: -1. */
    static double blockSsd(float[] p, float[] c, int w, int h, int bx, int by, int u, int v) {
        int cx = bx + u;
        int cy = by + v;
        if (cx < 0 || cy < 0 || cx + BLOCK > w || cy + BLOCK > h) {
            return -1;
        }
        double s = 0;
        for (int y = 0; y < BLOCK; y++) {
            int po = (by + y) * w + bx;
            int co = (cy + y) * w + cx;
            for (int x = 0; x < BLOCK; x++) {
                float t = p[po + x] - c[co + x];
                s += t * t;
            }
        }
        return s;
    }

    /** Вершина параболы через три точки (значения слева, в центре и справа), поправка в долях точки, -0,5..0,5. */
    private static double parabola(double l, double c, double r) {
        double d = l - 2 * c + r;
        if (d <= 1e-9) {
            return 0;
        }
        double o = 0.5 * (l - r) / d;
        return o < -0.5 ? -0.5 : (o > 0.5 ? 0.5 : o);
    }

    /** Результат сопоставления текущего кадра с опорным. */
    static final class Fit {
        boolean ok;
        double u;        // сдвиг картинки по x относительно опорного кадра (вправо = плюс)
        double v;        // сдвиг картинки по y (вниз = плюс)
        double q;        // качество 0..1
        int valid;       // годных блоков
        int inliers;     // блоков, согласных с большинством
    }

    /** Общий вид слежения: оба трекера отдают накопленное движение курсора в ax, ay. */
    public abstract static class Track {
        public double ax = 0;
        public double ay = 0;
        public double quality = 0;
        public int state = 0;  // 0 кадров не было, 1 слежу хорошо, 2 мало деталей или слишком быстро

        public abstract void reset();

        public abstract void feed(float[] gray, int w, int h, int orientation);
    }

    /** Следит за кадрами и копит движение курсора: телефон поехал вправо = плюс по x, вперёд (вверх по экрану) = минус по y. */
    public static final class Tracker extends Track {
        private float[] ref = null;      // опорный кадр (после фильтра)
        private float[] refHalf = null;
        private int w = 0;
        private int h = 0;
        private int[] bxs;
        private int[] bys;
        private double[] tex;            // «рисунок» каждого блока опорного кадра
        private int texCount = 0;        // сколько блоков опорного кадра с рисунком
        private float[] tmp;
        private double baseU = 0;        // накопленный сдвиг до опорного кадра
        private double baseV = 0;
        private double du = 0;           // сдвиг текущего кадра от опорного
        private double dv = 0;
        private double repU = 0;         // сколько уже отдано наружу (с мёртвой зоной)
        private double repV = 0;
        private double velU = 0;         // сдвиг за последний кадр: по нему предсказывается следующий
        private double velV = 0;
        private int hold = 0;
        private int lost = 0;
        private final Fit fit = new Fit();

        @Override
        public void reset() {
            ref = null;
            refHalf = null;
            baseU = 0;
            baseV = 0;
            du = 0;
            dv = 0;
            repU = 0;
            repV = 0;
            velU = 0;
            velV = 0;
            hold = 0;
            lost = 0;
            ax = 0;
            ay = 0;
        }

        private void setup(int fw, int fh) {
            w = fw;
            h = fh;
            tmp = new float[w * h];
            int cols = w >= h ? GRID_LONG : GRID_SHORT;
            int rows = w >= h ? GRID_SHORT : GRID_LONG;
            bxs = new int[cols * rows];
            bys = new int[cols * rows];
            tex = new double[cols * rows];
            for (int j = 0; j < rows; j++) {
                for (int i = 0; i < cols; i++) {
                    bxs[j * cols + i] = MARGIN + (int) Math.round(i * (double) (w - 2 * MARGIN - BLOCK) / (cols - 1));
                    bys[j * cols + i] = MARGIN + (int) Math.round(j * (double) (h - 2 * MARGIN - BLOCK) / (rows - 1));
                }
            }
        }

        private void setRef(float[] g) {
            ref = g;
            refHalf = half(g, w, h);
            texCount = 0;
            for (int k = 0; k < bxs.length; k++) {
                double s = 0;
                for (int y = 0; y < BLOCK; y++) {
                    int o = (bys[k] + y) * w + bxs[k];
                    for (int x = 0; x < BLOCK; x++) {
                        s += Math.abs(g[o + x]);
                    }
                }
                tex[k] = s / (BLOCK * BLOCK);
                if (tex[k] >= TEX_MIN) {
                    texCount++;
                }
            }
        }

        /** Кадр (среднее вычтено) размером fw x fh. Массив после вызова принадлежит трекеру. */
        @Override
        public void feed(float[] gray, int fw, int fh, int orientation) {
            if (ref == null || fw != w || fh != h) {
                if (fw != w || fh != h) {
                    setup(fw, fh);
                }
                highPass(gray, w, h, tmp);
                setRef(gray);
                du = 0;
                dv = 0;
                lost = 0;
                return;
            }
            highPass(gray, w, h, tmp);
            fit(gray, fit);
            if (fit.ok) {
                state = 1;
                lost = 0;
                quality = fit.q;
                velU = fit.u - du;
                velV = fit.v - dv;
                du = fit.u;
                dv = fit.v;
                emit(orientation);
                if (Math.max(Math.abs(du), Math.abs(dv)) > KEY_SHIFT || fit.valid * 2 < texCount) {
                    rekey(gray);
                }
            } else {
                state = 2;
                quality = fit.q;
                lost++;
                if (lost >= LOST_RESET) {
                    rekey(gray);
                    lost = 0;
                }
            }
        }

        /** Текущий кадр становится опорным; накопленное положение сохраняется. */
        private void rekey(float[] gray) {
            baseU += du;
            baseV += dv;
            du = 0;
            dv = 0;
            setRef(gray);
        }

        /** Отдаёт наружу движение с мёртвой зоной слежения. */
        private void emit(int orientation) {
            double px = baseU + du;
            double py = baseV + dv;
            double ex = px - repU;
            double ey = py - repV;
            double dist = Math.hypot(ex, ey);
            double dead = hold > 0 ? DEAD_MOVING : DEAD;
            if (dist <= dead) {
                if (hold > 0) {
                    hold--;
                }
                return;
            }
            if (dist > DEAD) {
                hold = HOLD_FRAMES;
            }
            double f = 1.0 - dead / dist;
            double sx = ex * f;
            double sy = ey * f;
            repU += sx;
            repV += sy;
            double unit = UNIT_LONG / Math.max(w, h);
            double[] up = toUpright(sx * unit, sy * unit, orientation);
            ax -= up[0];  // картинка поехала влево = телефон поехал вправо = курсор вправо
            ay -= up[1];
        }

        /** Сопоставляет кадр cur с опорным по сетке блоков. */
        private void fit(float[] cur, Fit out) {
            out.ok = false;
            out.q = 0;
            out.valid = 0;
            out.inliers = 0;
            // 1. грубый общий сдвиг на уменьшенной картинке вокруг предсказанного
            int w2 = w >> 1;
            int h2 = h >> 1;
            float[] curHalf = half(cur, w, h);
            int rc = state == 1 ? COARSE_OK : COARSE_LOST;
            double pu = state == 1 ? du + velU : du;
            double pv = state == 1 ? dv + velV : dv;
            int cu = (int) Math.round(pu / 2);
            int cv = (int) Math.round(pv / 2);
            double best = 1e30;
            int bu = cu;
            int bv = cv;
            for (int v = cv - rc; v <= cv + rc; v++) {
                for (int u = cu - rc; u <= cu + rc; u++) {
                    double s = overlapSad(refHalf, curHalf, w2, h2, u, v);
                    if (s >= 0 && s < best) {
                        best = s;
                        bu = u;
                        bv = v;
                    }
                }
            }
            if (best > 1e29) {
                return;
            }
            // центры точного поиска блока: общий грубый сдвиг и предсказание по скорости (блоки на неподвижной
            // детали в кадре тянут общий сдвиг к нулю, а настоящие опоры должны остаться в игре)
            int[] cxs = {2 * bu, (int) Math.round(pu)};
            int[] cys = {2 * bv, (int) Math.round(pv)};
            int nc = (Math.abs(cxs[0] - cxs[1]) > REFINE || Math.abs(cys[0] - cys[1]) > REFINE) ? 2 : 1;
            // 2. каждый блок ищет свой сдвиг около этих центров и уточняет его до долей точки
            int n = bxs.length;
            double[] us = new double[n];
            double[] vs = new double[n];
            double[] ws = new double[n];
            double[] qs = new double[n];
            int valid = 0;
            for (int k = 0; k < n; k++) {
                if (tex[k] < TEX_MIN) {
                    continue;
                }
                double bestS = 1e30;
                double sum = 0;
                int cnt = 0;
                int ku = 0;
                int kv = 0;
                for (int ci = 0; ci < nc; ci++) {
                    for (int v = cys[ci] - REFINE; v <= cys[ci] + REFINE; v++) {
                        for (int u = cxs[ci] - REFINE; u <= cxs[ci] + REFINE; u++) {
                            double s = blockSad(ref, cur, w, h, bxs[k], bys[k], u, v);
                            if (s < 0) {
                                continue;
                            }
                            sum += s;
                            cnt++;
                            if (s < bestS) {
                                bestS = s;
                                ku = u;
                                kv = v;
                            }
                        }
                    }
                }
                if (cnt < 9) {
                    continue;
                }
                double avg = sum / cnt;
                double q = avg > 0 ? (avg - bestS) / avg : 0;
                double fitErr = bestS / (BLOCK * BLOCK) / tex[k];
                if (q < Q_MIN || fitErr > FIT_MAX) {
                    continue;
                }
                double fu = ku;
                double fv = kv;
                double c0 = blockSsd(ref, cur, w, h, bxs[k], bys[k], ku, kv);
                double l = blockSsd(ref, cur, w, h, bxs[k], bys[k], ku - 1, kv);
                double r = blockSsd(ref, cur, w, h, bxs[k], bys[k], ku + 1, kv);
                double t = blockSsd(ref, cur, w, h, bxs[k], bys[k], ku, kv - 1);
                double d = blockSsd(ref, cur, w, h, bxs[k], bys[k], ku, kv + 1);
                if (c0 >= 0 && l >= 0 && r >= 0) {
                    fu += parabola(l, c0, r);
                }
                if (c0 >= 0 && t >= 0 && d >= 0) {
                    fv += parabola(t, c0, d);
                }
                us[valid] = fu;
                vs[valid] = fv;
                qs[valid] = q;
                ws[valid] = q * tex[k];
                valid++;
            }
            out.valid = valid;
            if (valid < MIN_BLOCKS) {
                return;
            }
            // 3. ответ большинства: медиана, затем среднее по согласным блокам
            double mu = median(us, valid);
            double mv = median(vs, valid);
            double su = 0;
            double sv = 0;
            double sw = 0;
            double sq = 0;
            int inl = 0;
            for (int k = 0; k < valid; k++) {
                if (Math.abs(us[k] - mu) <= INLIER && Math.abs(vs[k] - mv) <= INLIER) {
                    su += us[k] * ws[k];
                    sv += vs[k] * ws[k];
                    sw += ws[k];
                    sq += qs[k];
                    inl++;
                }
            }
            out.inliers = inl;
            if (inl < Math.max(MIN_INLIERS, (texCount * 3 + 9) / 10) || inl * 5 < valid * 2 || sw <= 0) {
                return;
            }
            out.u = su / sw;
            out.v = sv / sw;
            out.q = sq / inl;
            out.ok = true;
        }

        private static double median(double[] a, int n) {
            double[] c = Arrays.copyOf(a, n);
            Arrays.sort(c);
            return (n & 1) == 1 ? c[n / 2] : 0.5 * (c[n / 2 - 1] + c[n / 2]);
        }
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

    /** Первая версия слежения (один блок, сравнение с прошлым кадром, кадр 60 точек). Оставлена для сравнения. */
    public static final class LegacyTracker extends Track {
        private static final int RC = 6;                // радиус грубого поиска на уменьшенной картинке
        private static final double MIN_QUALITY = 0.12;  // хуже этого кадр считается «мало деталей или слишком быстро»
        private static final double MIN_MOVE = 0.12;     // сдвиг меньше этого (в пикселях кадра) считаем дрожанием

        public static final class Result {
        public double u;  // сдвиг картинки по x: картинка поехала вправо = плюс
        public double v;  // сдвиг картинки по y: картинка поехала вниз = плюс
        public double q;  // качество совпадения, 0..1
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

        private float[] prev = null;
        private int lowCount = 0;
        @Override
        public void reset() {
            prev = null;
            lowCount = 0;
            ax = 0;
            ay = 0;
        }

        /** Кадр (среднее вычтено) размером w x h. Массив после вызова принадлежит трекеру. */
        @Override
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
