package com.winlator.cmod;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Handler;
import android.util.Log;
import android.view.KeyEvent;
import android.view.SurfaceView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * AutoTuner: событийный (пиксельный) сценарий.
 *
 * Заменяет «макрос по времени»: каждый шаг ЖДЁТ наступления события на экране
 * (цвет в зоне, FPS, появление/исчезновение), и только потом выполняет действие.
 * Поэтому сценарий не зависит от того, сколько грузится игра и где именно
 * нарисована кнопка.
 *
 * Формат файла шагов (текст, по строке на шаг, '#' — комментарий):
 *
 *   wait    zone=0.05,0.27,0.45,0.33 color=FFD506 tol=45 min=40 timeout=60000
 *   waitnot zone=0.05,0.27,0.45,0.33 color=FFD506 tol=45 timeout=30000
 *   key     ENTER              (или: key DOWN 120 — с удержанием, мс)
 *   tap     0.5,0.5            (в долях экрана игры)
 *   sleep   2000
 *   menu    1 zone=0.05,0.27,0.45,0.70 color=FFD506 tol=45 rows=0.10
 *   waitfps 20                 (ждать FPS >= 20)
 *   log     сообщение в лог
 *
 * Зоны задаются в ДОЛЯХ экрана игры (0..1) — так сценарий не ломается при
 * смене разрешения контейнера: пересчёт в пиксели SurfaceView делается по
 * aspect-fit (та же формула, что в ViewTransformation).
 */
public final class PixelScenario {

    private static final String TAG = "AutoTunerPix";

    /** Что делать с состоянием пиксель-копии при неудаче. */
    public interface Listener {
        void onDone(boolean ok, String message);
    }

    // ------------------------------------------------------------------
    //  Разбор файла шагов
    // ------------------------------------------------------------------

    public static class Step {
        public String op = "";
        public String zone = null;      // nx0,ny0,nx1,ny1
        public int color = 0;
        public int tol = 40;
        public int min = 8;             // минимум пикселей цвета в зоне
        public long timeoutMs = 60000;
        public int keyCode = 0;
        public long holdMs = 80;
        public float tapX = -1f, tapY = -1f;
        public long sleepMs = 0;
        public int targetIndex = 0;     // для menu
        public float rowRatio = 0.10f;  // для menu: ожидаемый шаг строк (доля высоты)
        public float fpsMin = 15f;
        public String text = "";
        /** motion: доля изменившихся пикселей (0..1), при которой считаем «картинка живая». */
        public float motionMin = 0.05f;
        /** motion: ключ-проба (W) — нажать и проверить, что картинка отреагировала. */
        public int probeKey = 0;
        /** motion: сколько держать пробу, мс. */
        public long probeHoldMs = 600;
    }

    public static boolean available(File f) {
        return f != null && f.isFile() && f.length() > 0;
    }

    public static List<Step> load(File f) {
        List<Step> out = new ArrayList<>();
        if (!available(f)) return out;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                Step s = parseLine(line);
                if (s != null) out.add(s);
            }
        } catch (Exception e) {
            Log.e(TAG, "steps parse failed", e);
        }
        Log.d(TAG, "loaded " + out.size() + " steps from " + f.getName());
        return out;
    }

    private static Step parseLine(String line) {
        String[] parts = line.split("\\s+");
        Step s = new Step();
        s.op = parts[0].toLowerCase(Locale.ROOT);
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i];
            int eq = p.indexOf('=');
            if (eq > 0) {
                String k = p.substring(0, eq).toLowerCase(Locale.ROOT);
                String v = p.substring(eq + 1);
                switch (k) {
                    case "zone": s.zone = v; break;
                    case "color": s.color = parseColor(v); break;
                    case "tol": s.tol = parseInt(v, s.tol); break;
                    case "min": s.min = parseInt(v, s.min); break;
                    case "timeout": s.timeoutMs = parseLong(v, s.timeoutMs); break;
                    case "rows": s.rowRatio = parseFloat(v, s.rowRatio); break;
                    case "hold": s.holdMs = parseLong(v, s.holdMs); break;
                    case "motion": s.motionMin = parseFloat(v, s.motionMin); break;
                    case "probe": s.probeKey = keyCodeOf(v); break;
                    case "probehold": s.probeHoldMs = parseLong(v, s.probeHoldMs); break;
                    default: break;
                }
                continue;
            }
            // Позиционные аргументы
            if (s.op.equals("key")) {
                if (s.keyCode == 0) s.keyCode = keyCodeOf(p);
                else s.holdMs = parseLong(p, s.holdMs);
            } else if (s.op.equals("tap")) {
                String[] xy = p.split(",");
                if (xy.length == 2) {
                    s.tapX = parseFloat(xy[0], -1f);
                    s.tapY = parseFloat(xy[1], -1f);
                }
            } else if (s.op.equals("sleep")) {
                s.sleepMs = parseLong(p, 0);
            } else if (s.op.equals("menu")) {
                s.targetIndex = parseInt(p, 0);
            } else if (s.op.equals("waitfps")) {
                s.fpsMin = parseFloat(p, s.fpsMin);
            } else if (s.op.equals("log")) {
                s.text = (s.text.isEmpty() ? p : s.text + " " + p);
            }
        }
        return s;
    }

    private static int parseColor(String v) {
        try {
            if (v.startsWith("#")) v = v.substring(1);
            if (v.startsWith("0x") || v.startsWith("0X")) v = v.substring(2);
            return (int) Long.parseLong(v, 16) & 0xFFFFFF;
        } catch (Exception e) {
            return 0;
        }
    }

    private static int parseInt(String v, int def) {
        try { return Integer.parseInt(v.trim()); } catch (Exception e) { return def; }
    }

    private static long parseLong(String v, long def) {
        try { return Long.parseLong(v.trim()); } catch (Exception e) { return def; }
    }

    private static float parseFloat(String v, float def) {
        try { return Float.parseFloat(v.trim()); } catch (Exception e) { return def; }
    }

    private static int keyCodeOf(String name) {
        switch (name.toUpperCase(Locale.ROOT)) {
            case "ENTER": return KeyEvent.KEYCODE_ENTER;
            case "ESC": case "ESCAPE": return KeyEvent.KEYCODE_ESCAPE;
            case "SPACE": return KeyEvent.KEYCODE_SPACE;
            case "UP": return KeyEvent.KEYCODE_DPAD_UP;
            case "DOWN": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "LEFT": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "RIGHT": return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "W": return KeyEvent.KEYCODE_W;
            case "A": return KeyEvent.KEYCODE_A;
            case "S": return KeyEvent.KEYCODE_S;
            case "D": return KeyEvent.KEYCODE_D;
            case "E": return KeyEvent.KEYCODE_E;
            case "TAB": return KeyEvent.KEYCODE_TAB;
            default: return 0;
        }
    }

    // ------------------------------------------------------------------
    //  Исполнитель
    // ------------------------------------------------------------------

    /** Доступ к Activity нужных действий (реализует XServerDisplayActivity). */
    public interface Host {
        int getScreenWidth();
        int getScreenHeight();
        SurfaceView getRenderSurface();
        void injectKey(int keyCode, long holdMs);
        void injectTapAt(float nx, float ny);
        float currentFps();
        boolean isSessionRunning();
    }

    private final Host host;
    private final List<Step> steps;
    private final Listener listener;
    private final Handler handler = new Handler(android.os.Looper.getMainLooper());

    private int index = 0;
    private long stepStartMs = 0;
    private int seq = 0;
    private boolean finished = false;
    /**
     * Текущая задача опроса. Вынесена в поле, потому что анонимный Runnable не
     * может ссылаться на свою же локальную переменную (javac: «might not have
     * been initialized») — а перепланировать себя ему нужно.
     */
    private Runnable pollTask = null;
    /** Шаги 'menu': сколько раз уже нажата стрелка для текущего пункта. */
    private int menuPresses = 0;
    private int menuLastTarget = -1;
    private int menuCurrentRow = -1;
    private int menuRowStep = -1;

    public PixelScenario(Host host, List<Step> steps, Listener listener) {
        this.host = host;
        this.steps = steps;
        this.listener = listener;
    }

    public void start() {
        Log.d(TAG, "pixel scenario start, steps=" + steps.size());
        nextStep();
    }

    public void cancel() {
        finished = true;
        handler.removeCallbacksAndMessages(null);
    }

    // ------------------------------------------------------------------
    //  Переходы
    // ------------------------------------------------------------------

    private void nextStep() {
        if (finished) return;
        if (!host.isSessionRunning()) {
            finish(false, "сессия остановлена");
            return;
        }
        if (index >= steps.size()) {
            finish(true, "шаги выполнены");
            return;
        }
        final Step s = steps.get(index);
        stepStartMs = System.currentTimeMillis();
        seq++;

        switch (s.op) {
            case "log":
                Log.d(TAG, "STEP " + index + " log: " + s.text);
                index++; nextStep(); return;

            case "sleep":
                Log.d(TAG, "STEP " + index + " sleep " + s.sleepMs);
                handler.postDelayed(() -> { index++; nextStep(); }, Math.max(0, s.sleepMs));
                return;

            case "key":
                Log.d(TAG, "STEP " + index + " key " + s.keyCode + " hold=" + s.holdMs);
                host.injectKey(s.keyCode, s.holdMs);
                handler.postDelayed(() -> { index++; nextStep(); }, Math.max(60, s.holdMs + 60));
                return;

            case "tap":
                Log.d(TAG, "STEP " + index + " tap " + s.tapX + "," + s.tapY);
                host.injectTapAt(s.tapX, s.tapY);
                handler.postDelayed(() -> { index++; nextStep(); }, 150);
                return;

            case "wait":
            case "waitnot":
                scheduleWait(s);
                return;

            case "waitfps":
                scheduleWaitFps(s);
                return;

            case "motion":
                scheduleMotion(s);
                return;

            case "menu":
                startMenuStep(s);
                return;

            default:
                Log.w(TAG, "unknown op: " + s.op);
                index++; nextStep();
        }
    }

    private void finish(boolean ok, String msg) {
        if (finished) return;
        finished = true;
        handler.removeCallbacksAndMessages(null);
        Log.d(TAG, "pixel scenario finished ok=" + ok + " " + msg);
        if (listener != null) listener.onDone(ok, msg);
    }

    // ------------------------------------------------------------------
    //  Ожидание цвета в зоне
    // ------------------------------------------------------------------

    private void scheduleWait(Step s) {
        final boolean want = s.op.equals("wait");
        final int mySeq = seq;
        if (s.zone == null || s.color == 0) {
            Log.w(TAG, "STEP " + index + " wait: zone/color не заданы — пропуск");
            index++; nextStep(); return;
        }
        final float[] z = parseZone(s.zone);
        if (z == null) {
            Log.w(TAG, "STEP " + index + " wait: плохая зона " + s.zone);
            index++; nextStep(); return;
        }

        pollTask = new Runnable() {
            @Override
            public void run() {
                if (finished || mySeq != seq) return;
                if (!host.isSessionRunning()) { finish(false, "сессия остановлена"); return; }

                if (System.currentTimeMillis() - stepStartMs > s.timeoutMs) {
                    Log.w(TAG, "STEP " + index + " " + s.op + " TIMEOUT (color="
                            + Integer.toHexString(s.color) + ")");
                    finish(false, "таймаут на шаге " + index + " (" + s.op + ")");
                    return;
                }

                SurfaceView sv = host.getRenderSurface();
                Rect rect = toSurfaceRect(sv, z[0], z[1], z[2], z[3]);
                if (rect == null) {
                    handler.postDelayed(this, 500);
                    return;
                }
                ScreenSampler.sample(sv, rect, (px, w, h) -> {
                    if (finished || mySeq != seq) return;
                    int found = ScreenSampler.countNear(px, w, h, s.color, s.tol, 2);
                    boolean hit = found >= s.min;
                    Log.d(TAG, "STEP " + index + " " + s.op + " found=" + found
                            + " need=" + s.min + " -> " + (hit ? "OK" : "wait"));
                    if (hit == want) {
                        index++; nextStep();
                    } else {
                        handler.postDelayed(pollTask, 700);
                    }
                });
            }
        };
        handler.post(pollTask);
    }

    private void scheduleWaitFps(Step s) {
        final int mySeq = seq;
        pollTask = new Runnable() {
            @Override
            public void run() {
                if (finished || mySeq != seq) return;
                if (!host.isSessionRunning()) { finish(false, "сессия остановлена"); return; }
                if (System.currentTimeMillis() - stepStartMs > s.timeoutMs) {
                    finish(false, "таймаут ожидания FPS на шаге " + index);
                    return;
                }
                float fps = host.currentFps();
                if (fps >= s.fpsMin) { index++; nextStep(); }
                else handler.postDelayed(this, 500);
            }
        };
        handler.post(pollTask);
    }

    // ------------------------------------------------------------------
    //  «Картинка живая» = игрок получил управление
    // ------------------------------------------------------------------

    /**
     * Ждёт, пока картинка начнёт МЕНЯТЬСЯ (признак того, что загрузка
     * закончилась и игрок реально получил управление).
     *
     * Если задан probe (например probe=W), то перед каждым сравнением
     * коротко нажимается клавиша: это прямая проверка «ввод работает».
     * Без пробы шаг просто ищет движение (камера, анимация, дым).
     *
     * zone по умолчанию — центр экрана 0.25..0.75: там игровой мир, и туда
     * не попадает HUD-счётчик FPS слева сверху (он меняется всегда и давал
     * бы ложное «движение»).
     */
    private void scheduleMotion(final Step s) {
        final int mySeq = seq;
        final float[] z = s.zone != null ? parseZone(s.zone)
                : new float[]{0.25f, 0.25f, 0.75f, 0.75f};

        pollTask = new Runnable() {
            private int[] prev = null;

            @Override
            public void run() {
                if (finished || mySeq != seq) return;
                if (!host.isSessionRunning()) { finish(false, "сессия остановлена"); return; }
                if (System.currentTimeMillis() - stepStartMs > s.timeoutMs) {
                    finish(false, "таймаут motion на шаге " + index
                            + " (картинка не меняется — управление так и не получено)");
                    return;
                }

                SurfaceView sv = host.getRenderSurface();
                Rect rect = toSurfaceRect(sv, z[0], z[1], z[2], z[3]);
                if (rect == null) { handler.postDelayed(this, 500); return; }

                // Проба вводом: короткое нажатие перед сравнением.
                if (s.probeKey != 0) {
                    host.injectKey(s.probeKey, s.probeHoldMs);
                }

                ScreenSampler.sample(sv, rect, (px, w, h) -> {
                    if (finished || mySeq != seq) return;
                    if (px == null) { handler.postDelayed(this, 400); return; }

                    if (prev == null) {
                        prev = px;
                        handler.postDelayed(this, s.probeKey != 0
                                ? s.probeHoldMs + 400 : 600);
                        return;
                    }

                    float ratio = ScreenSampler.motionRatio(prev, px, px.length, 40, 4);
                    Log.d(TAG, "STEP " + index + " motion=" + String.format(Locale.US, "%.3f", ratio)
                            + " need=" + s.motionMin + " -> "
                            + (ratio >= s.motionMin ? "OK" : "wait"));
                    if (ratio >= s.motionMin) {
                        index++; nextStep();
                    } else {
                        prev = px;
                        handler.postDelayed(this, 700);
                    }
                });
            }
        };
        handler.post(pollTask);
    }

    // ------------------------------------------------------------------
    //  Навигация по текстовому меню (стрелки)
    // ------------------------------------------------------------------

    /**
     * Находит активную (подсвеченную цветом) строку меню и жалует стрелки,
     * пока активной не станет строка с номером targetIndex. Положение строк
     * определяется по факту (сканированием), а не задаётся координатами.
     */
    private void startMenuStep(final Step s) {
        final int mySeq = seq;
        menuPresses = 0;
        menuLastTarget = s.targetIndex;
        menuCurrentRow = -1;
        menuRowStep = -1;

        pollTask = new Runnable() {
            @Override
            public void run() {
                if (finished || mySeq != seq) return;
                if (!host.isSessionRunning()) { finish(false, "сессия остановлена"); return; }
                if (System.currentTimeMillis() - stepStartMs > s.timeoutMs) {
                    finish(false, "таймаут меню на шаге " + index);
                    return;
                }
                SurfaceView sv = host.getRenderSurface();
                final float[] z = s.zone != null ? parseZone(s.zone) : null;
                if (z == null) { index++; nextStep(); return; }

                Rect rect = toSurfaceRect(sv, z[0], z[1], z[2], z[3]);
                if (rect == null) { handler.postDelayed(this, 500); return; }

                ScreenSampler.sample(sv, rect, (px, w, h) -> {
                    if (finished || mySeq != seq) return;

                    // 1. Где активная строка (жёлтая подсветка)?
                    int[] active = ScreenSampler.findColorBands(px, w, h, s.color, s.tol, 6, 8, 2);
                    // 2. Все строки меню (обычный цвет текста) — нужен шаг между строками.
                    int[] rows = ScreenSampler.findColorBands(px, w, h, 0x9AD5B7, 40, 6, 8, 2);

                    if (active.length == 0) {
                        Log.d(TAG, "menu: активная строка не найдена, ждём");
                        handler.postDelayed(pollTask, 700);
                        return;
                    }

                    int activeCenter = active[0];
                    int activeRowIdx = -1;
                    if (rows.length >= 2) {
                        // определяем индекс строки, ближайшей к активной
                        int best = Integer.MAX_VALUE;
                        for (int i = 0; i < rows.length; i++) {
                            int d = Math.abs(rows[i] - activeCenter);
                            if (d < best) { best = d; activeRowIdx = i; }
                        }
                        // средний шаг между строками
                        int sum = 0;
                        for (int i = 1; i < rows.length; i++) sum += (rows[i] - rows[i - 1]);
                        menuRowStep = Math.max(1, sum / (rows.length - 1));
                    }
                    if (activeRowIdx < 0) {
                        // строки не распознались — считаем, что активная это первая
                        activeRowIdx = 0;
                    }

                    int delta = s.targetIndex - activeRowIdx;
                    Log.d(TAG, "menu: activeRowIdx=" + activeRowIdx
                            + " rows=" + rows.length + " step=" + menuRowStep
                            + " target=" + s.targetIndex + " delta=" + delta);

                    if (delta == 0) {
                        // активная строка нужная — жмём Enter
                        host.injectKey(KeyEvent.KEYCODE_ENTER, 80);
                        handler.postDelayed(() -> { index++; nextStep(); }, 400);
                        return;
                    }

                    if (menuPresses > 12) {
                        finish(false, "меню: не удалось доехать до пункта " + s.targetIndex);
                        return;
                    }
                    menuPresses++;
                    int key = delta > 0 ? KeyEvent.KEYCODE_DPAD_DOWN : KeyEvent.KEYCODE_DPAD_UP;
                    host.injectKey(key, 80);
                    handler.postDelayed(pollTask, 350);
                });
            }
        };
        handler.post(pollTask);
    }

    // ------------------------------------------------------------------
    //  Геометрия: доли экрана игры -> пиксели SurfaceView (aspect-fit)
    // ------------------------------------------------------------------

    private float[] parseZone(String z) {
        String[] p = z.split(",");
        if (p.length != 4) return null;
        float[] out = new float[4];
        for (int i = 0; i < 4; i++) {
            out[i] = parseFloat(p[i], -1f);
            if (out[i] < 0f) return null;
        }
        return out;
    }

    /**
     * Пересчитывает зону из долей экрана игры в пиксели SurfaceView с учётом
     * aspect-fit (та же математика, что в ViewTransformation).
     */
    private Rect toSurfaceRect(SurfaceView sv, float nx0, float ny0, float nx1, float ny1) {
        if (sv == null) return null;
        int outerW = sv.getWidth();
        int outerH = sv.getHeight();
        int innerW = host.getScreenWidth();
        int innerH = host.getScreenHeight();
        if (outerW <= 0 || outerH <= 0 || innerW <= 0 || innerH <= 0) return null;

        float aspect = Math.min((float) outerW / innerW, (float) outerH / innerH);
        int viewW = (int) Math.ceil(innerW * aspect);
        int viewH = (int) Math.ceil(innerH * aspect);
        int offX = (int) ((outerW - innerW * aspect) * 0.5f);
        int offY = (int) ((outerH - innerH * aspect) * 0.5f);

        int x0 = offX + (int) (nx0 * viewW);
        int y0 = offY + (int) (ny0 * viewH);
        int x1 = offX + (int) (nx1 * viewW);
        int y1 = offY + (int) (ny1 * viewH);
        if (x1 <= x0) x1 = x0 + 1;
        if (y1 <= y0) y1 = y0 + 1;
        return new Rect(x0, y0, x1, y1);
    }
}