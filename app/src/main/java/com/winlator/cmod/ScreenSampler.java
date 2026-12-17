package com.winlator.cmod;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.SurfaceView;

/**
 * AutoTuner: сэмплер пикселей экрана X-сервера.
 *
 * Источник — SurfaceView рендерера, то есть именно то, что видит пользователь.
 * Полный кадр 3040x1904 в ARGB_8888 — это ~23 МБ, поэтому снимаем только
 * запрошенный прямоугольник (обычно это одна строка меню или кнопка).
 *
 * PixelCopy асинхронный: результат приходит в главный поток отдельным колбэком,
 * поэтому никакого ожидания внутри — просто продолжаем работу из колбэка.
 */
public final class ScreenSampler {

    /** Результат снятия региона. pixels == null — снять не удалось. */
    public interface PixelCallback {
        void onPixels(int[] pixels, int width, int height);
    }

    private ScreenSampler() {}

    /**
     * Снимает прямоугольник srcSurface в пикселях SurfaceView.
     * rect автоматически обрезается по границам вьюхи.
     */
    public static void sample(SurfaceView view, Rect srcSurface, PixelCallback cb) {
        if (cb == null) return;
        if (view == null || srcSurface == null) {
            cb.onPixels(null, 0, 0);
            return;
        }

        final int viewW = view.getWidth();
        final int viewH = view.getHeight();
        if (viewW <= 0 || viewH <= 0) {
            cb.onPixels(null, 0, 0);
            return;
        }

        final Rect r = new Rect(srcSurface);
        if (!r.intersect(0, 0, viewW, viewH)) {
            cb.onPixels(null, 0, 0);
            return;
        }
        final int w = r.width();
        final int h = r.height();
        if (w <= 0 || h <= 0) {
            cb.onPixels(null, 0, 0);
            return;
        }

        final Bitmap dest;
        try {
            dest = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            cb.onPixels(null, 0, 0);
            return;
        }

        try {
            PixelCopy.request(view, r, dest, result -> {
                int[] px = null;
                if (result == PixelCopy.SUCCESS) {
                    try {
                        px = new int[w * h];
                        dest.getPixels(px, 0, w, 0, 0, w, h);
                    } catch (Throwable t) {
                        px = null;
                    }
                }
                try {
                    dest.recycle();
                } catch (Throwable ignored) { }
                cb.onPixels(px, w, h);
            }, new Handler(Looper.getMainLooper()));
        } catch (Throwable t) {
            try {
                dest.recycle();
            } catch (Throwable ignored) { }
            cb.onPixels(null, 0, 0);
        }
    }

    /**
     * Сколько пикселей в массиве близки к color (по каждому каналу в пределах tol).
     * stride — шаг прореживания по обеим осям (1 = все пиксели, 3 = каждый третий).
     */
    public static int countNear(int[] pixels, int w, int h, int color, int tol, int stride) {
        if (pixels == null || w <= 0 || h <= 0) return 0;
        final int step = Math.max(1, stride);
        final int tr = (color >> 16) & 0xFF;
        final int tg = (color >> 8) & 0xFF;
        final int tb = color & 0xFF;
        int count = 0;
        for (int y = 0; y < h; y += step) {
            int row = y * w;
            for (int x = 0; x < w; x += step) {
                int p = pixels[row + x];
                int dr = Math.abs(((p >> 16) & 0xFF) - tr);
                int dg = Math.abs(((p >> 8) & 0xFF) - tg);
                int db = Math.abs((p & 0xFF) - tb);
                if (dr <= tol && dg <= tol && db <= tol) count++;
            }
        }
        return count;
    }

    /**
     * Ищет в регионе горизонтальные полосы (строки), где есть цвет color.
     * Возвращает массив центров полос в пикселях региона (по возрастанию Y) —
     * используется для определения активного пункта текстового меню.
     *
     * Между полосами допускается разрыв не больше minGap пикселей (буквы в
     * строке имеют разрывы, а строки между собой разделены заметно сильнее).
     */
    public static int[] findColorBands(int[] pixels, int w, int h, int color, int tol,
                                       int minPerRow, int minGap, int stride) {
        if (pixels == null || w <= 0 || h <= 0) return new int[0];
        final int step = Math.max(1, stride);
        final int tr = (color >> 16) & 0xFF;
        final int tg = (color >> 8) & 0xFF;
        final int tb = color & 0xFF;

        final boolean[] rowHit = new boolean[h];
        for (int y = 0; y < h; y += step) {
            int cnt = 0;
            int row = y * w;
            for (int x = 0; x < w; x += step) {
                int p = pixels[row + x];
                int dr = Math.abs(((p >> 16) & 0xFF) - tr);
                int dg = Math.abs(((p >> 8) & 0xFF) - tg);
                int db = Math.abs((p & 0xFF) - tb);
                if (dr <= tol && dg <= tol && db <= tol) cnt++;
            }
            rowHit[y] = cnt >= minPerRow;
        }

        // Склеиваем соседние строки в полосы, терпя разрывы до minGap.
        java.util.ArrayList<Integer> centers = new java.util.ArrayList<>();
        int start = -1;
        int lastHit = -1;
        for (int y = 0; y < h; y++) {
            if (rowHit[y]) {
                if (start < 0) start = y;
                lastHit = y;
            } else if (start >= 0 && (y - lastHit) > minGap) {
                centers.add((start + lastHit) / 2);
                start = -1;
            }
        }
        if (start >= 0) centers.add((start + lastHit) / 2);

        int[] out = new int[centers.size()];
        for (int i = 0; i < out.length; i++) out[i] = centers.get(i);
        return out;
    }

    /**
     * Доля изменившихся пикселей между двумя снимками одного региона (0..1).
     *
     * Нужна для ответа на вопрос «картинка живая?»: на загрузочном экране /
     * в статичном меню кадр не меняется, в игре — меняется постоянно.
     * Порог «изменился» задаётся суммой модулей разниц каналов: так шум
     * кодека и лёгкое дрожание не считаются движением.
     */
    /**
     * Центроид пятна цвета color в регионе.
     * Возвращает {cx, cy} в пикселях региона или null, если пятна нет
     * (меньше minPixels). Нужно, чтобы тапнуть по НАЙДЕННОЙ кнопке, а не по
     * центру заранее заданной зоны: кнопка может быть в любом месте зоны,
     * а в разных играх — вообще в разных местах экрана.
     */
    public static float[] centroidOf(int[] pixels, int w, int h, int color, int tol,
                                     int minPixels, int stride) {
        if (pixels == null || w <= 0 || h <= 0) return null;
        final int step = Math.max(1, stride);
        final int tr = (color >> 16) & 0xFF;
        final int tg = (color >> 8) & 0xFF;
        final int tb = color & 0xFF;
        long sx = 0, sy = 0;
        int cnt = 0;
        for (int y = 0; y < h; y += step) {
            int row = y * w;
            for (int x = 0; x < w; x += step) {
                int p = pixels[row + x];
                if (Math.abs(((p >> 16) & 0xFF) - tr) > tol) continue;
                if (Math.abs(((p >> 8) & 0xFF) - tg) > tol) continue;
                if (Math.abs((p & 0xFF) - tb) > tol) continue;
                sx += x;
                sy += y;
                cnt++;
            }
        }
        if (cnt < minPixels) return null;
        return new float[]{sx / (float) cnt, sy / (float) cnt};
    }

    public static float motionRatio(int[] a, int[] b, int count, int threshold, int stride) {
        if (a == null || b == null || count <= 0) return 0f;
        final int n = Math.min(Math.min(a.length, b.length), count);
        final int step = Math.max(1, stride);
        int changed = 0;
        int total = 0;
        for (int i = 0; i < n; i += step) {
            int p = a[i];
            int q = b[i];
            int dr = Math.abs(((p >> 16) & 0xFF) - ((q >> 16) & 0xFF));
            int dg = Math.abs(((p >> 8) & 0xFF) - ((q >> 8) & 0xFF));
            int db = Math.abs((p & 0xFF) - (q & 0xFF));
            if (dr + dg + db >= threshold) changed++;
            total++;
        }
        return total > 0 ? (float) changed / total : 0f;
    }

    /** Средняя (и максимальная) яркость региона — грубая проверка «экран не чёрный». */
    public static int averageLuma(int[] pixels, int w, int h, int stride) {
        if (pixels == null || w <= 0 || h <= 0) return 0;
        final int step = Math.max(1, stride);
        long sum = 0;
        int n = 0;
        for (int y = 0; y < h; y += step) {
            int row = y * w;
            for (int x = 0; x < w; x += step) {
                int p = pixels[row + x];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                sum += (r * 77 + g * 150 + b * 29) >> 8;
                n++;
            }
        }
        return n > 0 ? (int) (sum / n) : 0;
    }
}
