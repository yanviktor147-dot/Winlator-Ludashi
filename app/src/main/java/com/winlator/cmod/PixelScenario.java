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
        /** ask: ключ, под которым хранится выученная координата тапа. */
        public String key = "";
        /** ask: подсказка игроку, что именно нажать. */
        public String prompt = "";
        /** ask: считать тап подтверждением (по умолчанию — да). */
        public boolean manual = true;
        /** wait: при таймауте не падать, а спросить игрока (ручной режим). */
        public boolean askOnFail = false;
        /** keyuntil: пауза между попытками нажатия, мс. */
        public long intervalMs = 1500;
        /** motion: сколько подряд замеров должны показать движение. */
        public int streak = 1;
        /** не падать, если условие не выполнилось — идти дальше. */
        public boolean optional = false;
        /**
         * Сколько ОПРОСОВ ПОДРЯД маркер должен держаться (по умолчанию 1).
         *
         * Зачем: на переходах экран бывает полностью белым (заставка, вспышка,
         * смена сцены). Одиночный белый кадр удовлетворяет условию «белых
         * пикселей >= min» — и сценарий «узнаёт» экран, которого нет.
         * По логу Crysis 2: STEP 7 wait found=17940 (вся зона белая) -> OK,
         * хотя на самом деле шёл переход, и вылез ложный ручной режим.
         * stable=2..3 отсекает такие кадры.
         */
        public int stable = 1;
        /** waitloop: альтернативный маркер (например, титульный экран). */
        public String altZone = null;
        public int altColor = 0;
        public int altTol = 45;
        public int altMin = 30;
        /** waitloop: что жать, если видим альтернативный экран. */
        public int altKey = 0;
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
        // prompt="текст с пробелами" вынимаем ДО разбиения по пробелам,
        // иначе подсказка игроку обрежется по первому слову.
        String quotedPrompt = null;
        int pIdx = line.indexOf("prompt=\"");
        if (pIdx >= 0) {
            int start = pIdx + "prompt=\"".length();
            int end = line.indexOf('"', start);
            if (end > start) quotedPrompt = line.substring(start, end);
        }
        String[] parts = line.split("\\s+");
        Step s = new Step();
        s.op = parts[0].toLowerCase(Locale.ROOT);
        if (quotedPrompt != null) s.prompt = quotedPrompt;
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
                    case "key": s.key = v; break;
                    case "prompt":
                        // Значение в кавычках уже вынуто целиком (см. quotedPrompt):
                        // здесь может быть только обрезок вроде '"Нажмите' —
                        // его игнорируем, иначе подсказка теряет остаток текста.
                        if (quotedPrompt == null) s.prompt = v;
                        break;
                    case "manual": s.manual = !(v.equals("0") || v.equalsIgnoreCase("false")); break;
                    case "askonfail": s.askOnFail = !(v.equals("0") || v.equalsIgnoreCase("false")); break;
                    case "interval": s.intervalMs = parseLong(v, s.intervalMs); break;
                    case "streak": s.streak = parseInt(v, s.streak); break;
                    case "optional": s.optional = !(v.equals("0") || v.equalsIgnoreCase("false")); break;
                    case "stable": s.stable = parseInt(v, s.stable); break;
                    case "altzone": s.altZone = v; break;
                    case "altcolor": s.altColor = parseColor(v); break;
                    case "alttol": s.altTol = parseInt(v, s.altTol); break;
                    case "altmin": s.altMin = parseInt(v, s.altMin); break;
                    case "altkey": s.altKey = keyCodeOf(v); break;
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
        /**
         * Ручной режим: показать надпись «нажмите на кнопку» и слушать тап
         * игрока. Когда игрок тапнет — Activity вызывает
         * PixelScenario.onManualTap(nx, ny).
         *
         * Нужен для игр, где автонастройка не может найти кнопку по цвету:
         * диалоги «видеокарта не соответствует», «продолжить?», выбор
         * прохождения, лицензионные окна и т.п.
         */
        void requestManualTap(String prompt);
        /** Снять ручной режим (сессия остановлена либо тап уже получен). */
        void cancelManualTap();
        /**
         * Запомненная игроком координата для шага (null = ещё не обучали).
         * Возвращает {nx, ny} в долях экрана игры.
         */
        float[] loadLearnedTap(String key);
        /** Сохранить координату, указанную игроком. */
        void saveLearnedTap(String key, float nx, float ny);
        /**
         * Прямоугольник ИГРОВОГО окна в координатах экрана X-сервера:
         * {x, y, w, h}. null — окно ещё не найдено.
         *
         * Зачем: игра может открыться не на весь экран (Crysis 2 при первом
         * запуске — 1024x768 внутри 1280x800). Тогда доли «от всего экрана»
         * указывают не туда. Зоны в сценарии считаются от ОКНА ИГРЫ, а не от
         * всего X-экрана — и переживают как letterbox, так и изменение
         * разрешения контейнера.
         */
        int[] gameWindowRect();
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
            case "ask":
                startAskStep(s);
                return;
            case "waitorask":
                scheduleWaitOrAsk(s);
                return;
            case "keyuntil":
                scheduleKeyUntil(s);
                return;
            case "waitloop":
                scheduleWaitLoop(s);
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
            /** Сколько опросов подряд маркер держится (для stable). */
            private int hits = 0;
            @Override
            public void run() {
                if (finished || mySeq != seq) return;
                if (!host.isSessionRunning()) { finish(false, "сессия остановлена"); return; }

                if (System.currentTimeMillis() - stepStartMs > s.timeoutMs) {
                    Log.w(TAG, "STEP " + index + " " + s.op + " TIMEOUT (color="
                            + Integer.toHexString(s.color) + ")");
                    if (s.askOnFail) {
                        // Это тот самый «запасной вариант»: экран незнакомый,
                        // сами кнопку не нашли — просим игрока показать её.
                        // Координата запомнится, и в следующий раз всё пройдёт
                        // само.
                        Log.d(TAG, "STEP " + index + ": переходим в ручной режим (askOnFail)");
                        startAskStep(s);
                        return;
                    }
                    if (s.optional) {
                        // Шаг необязательный: этого экрана может вообще не быть
                        // (например, экран яркости показывается не всегда).
                        // Тогда просто идём дальше, а не рушим весь прогон.
                        Log.d(TAG, "STEP " + index + ": экрана нет — шаг необязательный, идём дальше");
                        index++;
                        nextStep();
                        return;
                    }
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
                    if (hit == want) {
                        if (want) {
                            // Для wait требуем стабильности: одиночный белый кадр
                            // перехода не должен считаться «нужным экраном».
                            hits++;
                            if (hits >= Math.max(1, s.stable)) {
                                Log.d(TAG, "STEP " + index + " " + s.op + " found=" + found
                                        + " need=" + s.min + " -> OK (держался " + hits + ")");
                                index++;
                                nextStep();
                                return;
                            }
                            Log.d(TAG, "STEP " + index + " " + s.op + " found=" + found
                                    + " need=" + s.min + " -> OK, ждём подтверждения ("
                                    + hits + "/" + s.stable + ")");
                        } else {
                            Log.d(TAG, "STEP " + index + " " + s.op + " found=" + found
                                    + " need=" + s.min + " -> OK");
                            index++;
                            nextStep();
                            return;
                        }
                    } else {
                        hits = 0;
                        Log.d(TAG, "STEP " + index + " " + s.op + " found=" + found
                                + " need=" + s.min + " -> wait");
                    }
                    handler.postDelayed(pollTask, 700);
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
    //  waitloop: ждём нужный экран, но если видим «откат» — жмём клавишу
    // ------------------------------------------------------------------
    /**
     * Шаг для «упрямых» экранов, куда игра возвращается сама.
     *
     * По опыту Crysis 2: после экрана яркости игра может вернуться на
     * титульный экран («НАЖМИТЕ ENTER, ЧТОБЫ НАЧАТЬ»). Если сценарий в этот
     * момент ждёт экран входа (wait), он ждёт вечно — маркера нет.
     *
     * Здесь: видим альтернативный маркер (altzone/altcolor) — жмём altkey
     * (обычно ENTER) и продолжаем ждать основной маркер. Это делает проход
     * устойчивым к возвратам на титул — в том числе после сворачивания игры.
     */
    private void scheduleWaitLoop(final Step s) {
        final int mySeq = seq;
        final float[] z = s.zone != null ? parseZone(s.zone) : null;
        final float[] az = s.altZone != null ? parseZone(s.altZone) : null;
        if (z == null || s.color == 0) { index++; nextStep(); return; }
        final long deadline = System.currentTimeMillis() + Math.max(10000L, s.timeoutMs);
        pollTask = new Runnable() {
            /** Сколько раз подряд увидели основной маркер (stable). */
            private int hits = 0;
            @Override
            public void run() {
                if (finished || mySeq != seq) return;
                if (!host.isSessionRunning()) { finish(false, "сессия остановлена"); return; }
                if (System.currentTimeMillis() > deadline) {
                    Log.w(TAG, "STEP " + index + " waitloop: не дождались нужного экрана");
                    if (s.optional) { index++; nextStep(); return; }
                    finish(false, "waitloop: не дождались экрана на шаге " + index);
                    return;
                }
                final SurfaceView sv = host.getRenderSurface();
                // Сначала проверяем альтернативный (откат на титул).
                if (az != null && s.altColor != 0) {
                    Rect alt = toSurfaceRect(sv, az[0], az[1], az[2], az[3]);
                    if (alt != null) {
                        ScreenSampler.sample(sv, alt, (apx, aw, ah) -> {
                            if (finished || mySeq != seq) return;
                            int aFound = ScreenSampler.countNear(apx, aw, ah, s.altColor, s.altTol, 2);
                            if (aFound >= s.altMin) {
                                // Вернулись на титул — жмём клавишу и остаёмся ждать.
                                Log.d(TAG, "STEP " + index + " waitloop: откат на титул ("
                                        + aFound + "), жмём клавишу " + s.altKey);
                                hits = 0;
                                if (s.altKey != 0) host.injectKey(s.altKey, s.holdMs);
                                handler.postDelayed(pollTask, 1800);
                                return;
                            }
                            pollMain(sv, z);
                        });
                        return;
                    }
                }
                pollMain(sv, z);
            }
            private void pollMain(SurfaceView sv, float[] zz) {
                Rect rect = toSurfaceRect(sv, zz[0], zz[1], zz[2], zz[3]);
                if (rect == null) { handler.postDelayed(pollTask, 500); return; }
                ScreenSampler.sample(sv, rect, (px, w, h) -> {
                    if (finished || mySeq != seq) return;
                    int found = ScreenSampler.countNear(px, w, h, s.color, s.tol, 2);
                    if (found >= s.min) {
                        hits++;
                        if (hits >= Math.max(1, s.stable)) {
                            Log.d(TAG, "STEP " + index + " waitloop: нужный экран (" + found + ")");
                            index++;
                            nextStep();
                            return;
                        }
                        Log.d(TAG, "STEP " + index + " waitloop: подтверждение (" + hits + "/" + s.stable + ")");
                    } else {
                        hits = 0;
                    }
                    handler.postDelayed(pollTask, 700);
                });
            }
        };
        handler.post(pollTask);
    }

    // ------------------------------------------------------------------
    //  keyuntil: жать клавишу, пока экран не сменится
    // ------------------------------------------------------------------
    /**
     * Шаг «нажать и убедиться, что экран отреагировал».
     *
     * Зачем: первое нажатие часто ТЕРЯЕТСЯ — экран ещё догружается, окно
     * не получило фокус, игра гасит ввод во время заставки. Сценарий же
     * жал клавишу ровно один раз и шёл дальше, хотя экран не изменился
     * (по логу Crysis 2: ENTER отправлен, а «НАЖМИТЕ ENTER» осталось).
     *
     * Здесь жмём повторно, пока маркер (zone / color) не исчезнет либо
     * не выйдет таймаут. Это делает проход устойчивым к «съеденному» вводу.
     *
     * Параметры: key=ENTER hold=100 interval=1500
     *             zone/color/tol/min — маркер экрана, который должен уйти
     *             timeout — общий лимит ожидания
     */
    private void scheduleKeyUntil(final Step s) {
        final int mySeq = seq;
        final float[] z = s.zone != null ? parseZone(s.zone) : null;
        final boolean hasMarker = (z != null && s.color != 0);
        final long deadline = System.currentTimeMillis() + Math.max(10000L, s.timeoutMs);
        final long interval = Math.max(300L, s.intervalMs);
        pollTask = new Runnable() {
            @Override
            public void run() {
                if (finished || mySeq != seq) return;
                if (!host.isSessionRunning()) { finish(false, "сессия остановлена"); return; }
                if (!hasMarker) {
                    // Маркера нет — просто нажать и выйти.
                    host.injectKey(s.keyCode, s.holdMs);
                    handler.postDelayed(() -> { index++; nextStep(); }, Math.max(60, s.holdMs + 200));
                    return;
                }
                SurfaceView sv = host.getRenderSurface();
                Rect rect = toSurfaceRect(sv, z[0], z[1], z[2], z[3]);
                if (rect == null) { handler.postDelayed(this, 400); return; }
                ScreenSampler.sample(sv, rect, (px, w, h) -> {
                    if (finished || mySeq != seq) return;
                    int found = ScreenSampler.countNear(px, w, h, s.color, s.tol, 2);
                    boolean stillThere = found >= s.min;
                    Log.d(TAG, "STEP " + index + " keyuntil found=" + found
                            + " need=" + s.min + " -> " + (stillThere ? "жать ещё" : "экран сменился"));
                    if (!stillThere) {
                        index++;
                        nextStep();
                        return;
                    }
                    if (System.currentTimeMillis() > deadline) {
                        Log.w(TAG, "STEP " + index + " keyuntil: экран не сменился за отведённое время");
                        finish(false, "экран не реагирует на клавишу (шаг " + index + ")");
                        return;
                    }
                    host.injectKey(s.keyCode, s.holdMs);
                    handler.postDelayed(pollTask, interval);
                });
            }
        };
        handler.post(pollTask);
    }

    // ------------------------------------------------------------------
    //  waitorask: ждём маркер, не дождались — спросим игрока
    // ------------------------------------------------------------------
    /**
     * Гибридный шаг: сначала пытается найти кнопку ВТОРОГО шанса — вдруг
     * экран незнакомый (новая игра, обновление, другой язык), но структура
     * похожа: ищем цвет в зоне и, если нашли, тапаем по центру найденного
     * пятна. Если не нашли — переходим в ручной режим (ask).
     *
     * Это и есть «полная автономность с запасным вариантом»: на знакомых
     * экранах человек не нужен, на незнакомых — один тап, и дальше снова
     * автоматически.
     *
     * Параметры: zone / color / tol / min — как у wait.
     *             key — под каким именем запомнить координату.
     *             prompt — что сказать игроку.
     *             timeout — сколько ждать авто-поиск перед тем как спросить.
     */
    private void scheduleWaitOrAsk(final Step s) {
        final int mySeq = seq;
        final String tapKey = (s.key != null && !s.key.isEmpty())
                ? s.key : ("waitorask" + index);
        // 1. Уже обучали этот экран? — тапаем по выученной координате.
        float[] learned = host.loadLearnedTap(tapKey);
        if (learned != null && learned[0] >= 0f && learned[0] <= 1f
                && learned[1] >= 0f && learned[1] <= 1f) {
            Log.d(TAG, "STEP " + index + " waitorask key=" + tapKey
                    + " — выучено, тап " + learned[0] + "," + learned[1]);
            host.injectTapAt(learned[0], learned[1]);
            handler.postDelayed(() -> { index++; nextStep(); }, 600);
            return;
        }
        if (s.zone == null || s.color == 0) {
            // Нечего искать — сразу спрашиваем.
            startAskStep(s);
            return;
        }
        final float[] z = parseZone(s.zone);
        if (z == null) { startAskStep(s); return; }
        final long searchDeadline = System.currentTimeMillis() + Math.max(5000L, s.timeoutMs);
        pollTask = new Runnable() {
            @Override
            public void run() {
                if (finished || mySeq != seq) return;
                if (!host.isSessionRunning()) { finish(false, "сессия остановлена"); return; }
                final SurfaceView sv = host.getRenderSurface();
                final Rect rect = toSurfaceRect(sv, z[0], z[1], z[2], z[3]);
                if (rect == null) { handler.postDelayed(this, 500); return; }
                ScreenSampler.sample(sv, rect, (px, w, h) -> {
                    if (finished || mySeq != seq) return;
                    // Куда именно жать: не в центр зоны (кнопка может стоять где
                    // угодно), а в центроид найденного пятна.
                    float[] cen = ScreenSampler.centroidOf(px, w, h, s.color, s.tol,
                            Math.max(4, s.min / 2), 2);
                    if (cen != null) {
                        // Пиксели снимка -> пиксели вьюхи -> доли экрана игры.
                        float[] mapped = surfaceToGameFractions(sv,
                                rect.left + cen[0], rect.top + cen[1]);
                        if (mapped != null) {
                            float nx = Math.max(0f, Math.min(1f, mapped[0]));
                            float ny = Math.max(0f, Math.min(1f, mapped[1]));
                            Log.d(TAG, "STEP " + index + " waitorask: нашли пятно,"
                                    + " центр " + nx + "," + ny + " — тап по кнопке");
                            // Запоминаем: в следующий раз этот экран пройдём
                            // без поиска и без человека.
                            host.saveLearnedTap(tapKey, nx, ny);
                            host.injectTapAt(nx, ny);
                            handler.postDelayed(() -> { index++; nextStep(); }, 600);
                            return;
                        }
                    }
                    if (System.currentTimeMillis() > searchDeadline) {
                        Log.d(TAG, "STEP " + index
                                + " waitorask: авто-поиск не дал результата —"
                                + " переходим в ручной режим");
                        startAskStep(s);
                        return;
                    }
                    handler.postDelayed(pollTask, 700);
                });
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
            /** Сколько замеров подряд показали движение (для streak). */
            private int hits = 0;

            @Override
            public void run() {
                if (finished || mySeq != seq) return;
                if (!host.isSessionRunning()) { finish(false, "сессия остановлена"); return; }
                if (System.currentTimeMillis() - stepStartMs > s.timeoutMs) {
                    if (s.optional) {
                        Log.w(TAG, "STEP " + index
                                + " motion: таймаут, но шаг необязательный — идём дальше");
                        index++;
                        nextStep();
                        return;
                    }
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
                    // Одного совпадения мало: короткий всплеск движения бывает и
                    // на загрузочных экранах (анимация, курсор, дым). Требуем
                    // несколько подряд — тогда это точно живой геймплей.
                    if (ratio >= s.motionMin) {
                        hits++;
                        if (hits >= Math.max(1, s.streak)) {
                            Log.d(TAG, "STEP " + index + " motion: подтверждено "
                                    + hits + " раз(а) подряд");
                            index++;
                            nextStep();
                            return;
                        }
                    } else {
                        hits = 0;
                    }
                    prev = px;
                    handler.postDelayed(this, 700);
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
    //  Ручное обучение: «спросить игрока, куда нажать»
    // ------------------------------------------------------------------
    /**
     * Шаг ask — единственный, который РАЗРЕШЕНО делать человеку.
     *
     * Зачем: в играх полно окон, которые невозможно предсказать по цвету —
     * «ваша видеокарта не соответствует требованиям, всё равно продолжить?»,
     * выбор прохождения (обучение/кампания), лицензионные соглашения,
     * лаунчеры, окна с несколькими кнопками «Да»/«Нет». Полная автоматика
     * здесь невозможна в принципе.
     *
     * Как работает:
     *  1. Если игрок УЖЕ показывал координату для этого ключа (файл
     *     выученных тапов) — просто тапаем туда. Вмешательства нет.
     *  2. Иначе показываем крупную надпись и слушаем тап по экрану.
     *  3. Тап игрока записывается в файл и сразу же используется как
     *     обычный `tap`, после чего сценарий идёт дальше сам.
     *
     * То есть человек участвует ровно один раз на каждый незнакомый экран,
     * а на следующих прогонах (и на следующих запусках этой игры) всё
     * происходит автоматически.
     */
    private void startAskStep(final Step s) {
        final String tapKey = (s.key != null && !s.key.isEmpty())
                ? s.key
                : ("ask" + index);
        // ПРОВЕРКА: если задан маркер экрана (zone+color), спрашиваем игрока
        // ТОЛЬКО когда этот экран реально на экране. Без этого ask срабатывал
        // на любом кадре (логотип NVIDIA, титульный экран, белый переход) —
        // игрок видел «нажмите ПРОПУСТИТЬ» там, где этой кнопки нет.
        if (s.zone != null && s.color != 0) {
            final float[] mz = parseZone(s.zone);
            final int mSeq = seq;
            if (mz == null) { proceedWithAsk(s, tapKey); return; }
            final long markDeadline = System.currentTimeMillis() + Math.max(3000L, s.timeoutMs / 2);
            pollTask = new Runnable() {
                @Override
                public void run() {
                    if (finished || mSeq != seq) return;
                    if (!host.isSessionRunning()) { finish(false, "сессия остановлена"); return; }
                    SurfaceView sv = host.getRenderSurface();
                    Rect rect = toSurfaceRect(sv, mz[0], mz[1], mz[2], mz[3]);
                    if (rect == null) { handler.postDelayed(this, 400); return; }
                    ScreenSampler.sample(sv, rect, (px, w, h) -> {
                        if (finished || mSeq != seq) return;
                        int found = ScreenSampler.countNear(px, w, h, s.color, s.tol, 2);
                        if (found >= s.min) {
                            Log.d(TAG, "STEP " + index + " ask: маркер на месте (found="
                                    + found + ") — спрашиваем игрока");
                            proceedWithAsk(s, tapKey);
                            return;
                        }
                        if (System.currentTimeMillis() > markDeadline) {
                            // Экрана нет — нечего спрашивать, идём дальше.
                            Log.d(TAG, "STEP " + index + " ask: экрана нет (found=" + found
                                    + ") — ручной режим НЕ нужен, идём дальше");
                            index++;
                            nextStep();
                            return;
                        }
                        handler.postDelayed(pollTask, 600);
                    });
                }
            };
            handler.post(pollTask);
            return;
        }
        proceedWithAsk(s, tapKey);
    }

    /** Непосредственно ручной режим (после проверки маркера). */
    private void proceedWithAsk(final Step s, final String tapKey) {
        // 1. Есть выученная координата — использовать её, не спрашивая.
        float[] learned = host.loadLearnedTap(tapKey);
        if (learned != null) {
            Log.d(TAG, "STEP " + index + " ask key=" + tapKey
                    + " — выучено ранее, тап " + learned[0] + "," + learned[1]);
            // Защита: координата из старого файла могла быть для другого
            // разрешения — но она в долях экрана, поэтому валидна.
            if (learned[0] >= 0f && learned[0] <= 1f && learned[1] >= 0f && learned[1] <= 1f) {
                host.injectTapAt(learned[0], learned[1]);
                handler.postDelayed(() -> { index++; nextStep(); }, 600);
                return;
            }
        }
        // 2. Спрашиваем игрока.
        String prompt = (s.prompt != null && !s.prompt.isEmpty())
                ? s.prompt
                : "Нажмите на кнопку, которая ведёт дальше";
        Log.d(TAG, "STEP " + index + " ask key=" + tapKey + " — ручной режим: " + prompt);
        awaitingManualTap = true;
        manualTapConsumed = false;
        manualTapKey = tapKey;
        host.requestManualTap(prompt);
        // 3. Ожидание тапа (Activity позовёт onManualTap).
        final long deadline = System.currentTimeMillis() + Math.max(30000L, s.timeoutMs);
        pollTask = new Runnable() {
            @Override
            public void run() {
                if (finished) return;
                if (!host.isSessionRunning()) { finish(false, "сессия остановлена"); return; }
                if (manualTapConsumed && manualTapNx >= 0f) {
                    awaitingManualTap = false;
                    host.cancelManualTap();
                    Log.d(TAG, "STEP " + index + " ask — получен тап "
                            + manualTapNx + "," + manualTapNy + ", сохраняю как " + tapKey);
                    host.saveLearnedTap(tapKey, manualTapNx, manualTapNy);
                    manualTapNx = -1f;
                    manualTapNy = -1f;
                    index++;
                    nextStep();
                    return;
                }
                if (System.currentTimeMillis() > deadline) {
                    awaitingManualTap = false;
                    host.cancelManualTap();
                    finish(false, "не дождались тапа игрока на шаге " + index);
                    return;
                }
                handler.postDelayed(this, 250);
            }
        };
        handler.post(pollTask);
    }
    /** Разделяемое с Activity состояние ручного режима. */
    private boolean awaitingManualTap = false;
    private boolean manualTapConsumed = false;
    private String manualTapKey = null;
    private float manualTapNx = -1f;
    private float manualTapNy = -1f;
    /**
     * Activity вызывает это, когда игрок тапнул по экрану в ручном режиме.
     * Координаты — доли экрана игры (0..1).
     */
    public void onManualTap(float nx, float ny) {
        if (!awaitingManualTap) return;
        Log.d(TAG, "onManualTap " + nx + "," + ny + " (key=" + manualTapKey + ")");
        manualTapNx = nx;
        manualTapNy = ny;
        manualTapConsumed = true;
    }
    public boolean isAwaitingManualTap() { return awaitingManualTap; }

    // ------------------------------------------------------------------
    //  Геометрия: доли экрана игры -> пиксели SurfaceView (aspect-fit)
    // ------------------------------------------------------------------
    /**
     * Обратный пересчёт: пиксель SurfaceView -> доли экрана игры (0..1).
     * Нужен, чтобы тапнуть в найденный на экране объект: сначала находим его
     * центроид в пикселях снимка, потом переводим в доли — и уже они уходят
     * в injectTapAt (он принимает доли, а не пиксели).
     */
    private float[] surfaceToGameFractions(SurfaceView sv, float pxX, float pxY) {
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
        if (viewW <= 0 || viewH <= 0) return null;
        return new float[]{(pxX - offX) / viewW, (pxY - offY) / viewH};
    }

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
     * Геометрия пересчёта «доли игрового окна -> пиксели SurfaceView».
     *
     * Раньше доли считались от ВСЕГО экрана X-сервера. Это ломалось, когда
     * игра открывается окном (Crysis 2 при первом запуске — 1024x768 внутри
     * 1280x800): координаты уезжали. Теперь базой служит прямоугольник
     * игрового окна, взятый у X-сервера В РАНТАЙМЕ, а если его нет — экран
     * целиком (прежнее поведение).
     *
     * Возвращает {viewW, viewH, offX, offY} в пикселях SurfaceView либо null.
     */
    private int[] geometry(SurfaceView sv) {
        if (sv == null) return null;
        int outerW = sv.getWidth();
        int outerH = sv.getHeight();
        if (outerW <= 0 || outerH <= 0) return null;
        int innerW = host.getScreenWidth();
        int innerH = host.getScreenHeight();
        if (innerW <= 0 || innerH <= 0) return null;
        float aspect = Math.min((float) outerW / innerW, (float) outerH / innerH);
        int viewW = (int) Math.ceil(innerW * aspect);
        int viewH = (int) Math.ceil(innerH * aspect);
        int offX = (int) ((outerW - innerW * aspect) * 0.5f);
        int offY = (int) ((outerH - innerH * aspect) * 0.5f);
        int[] g = new int[]{viewW, viewH, offX, offY};
        // Если известно окно игры — переводим его прямо в пиксели вьюхи.
        int[] wr = host.gameWindowRect();
        if (wr != null && wr[2] > 0 && wr[3] > 0) {
            g[0] = (int) Math.ceil(wr[2] * aspect);
            g[1] = (int) Math.ceil(wr[3] * aspect);
            g[2] = offX + (int) (wr[0] * aspect);
            g[3] = offY + (int) (wr[1] * aspect);
        }
        return g;
    }

    /**
     * Пересчитывает зону из долей ИГРОВОГО ОКНА в пиксели SurfaceView
     * с учётом aspect-fit (та же математика, что в ViewTransformation).
     */
    private Rect toSurfaceRect(SurfaceView sv, float nx0, float ny0, float nx1, float ny1) {
        int[] g = geometry(sv);
        if (g == null) return null;
        int viewW = g[0], viewH = g[1], offX = g[2], offY = g[3];
        if (viewW <= 0 || viewH <= 0) return null;
        int x0 = offX + (int) (nx0 * viewW);
        int y0 = offY + (int) (ny0 * viewH);
        int x1 = offX + (int) (nx1 * viewW);
        int y1 = offY + (int) (ny1 * viewH);
        int maxW = sv.getWidth(), maxH = sv.getHeight();
        x0 = Math.max(0, Math.min(maxW - 1, x0));
        y0 = Math.max(0, Math.min(maxH - 1, y0));
        x1 = Math.max(0, Math.min(maxW, x1));
        y1 = Math.max(0, Math.min(maxH, y1));
        if (x1 <= x0) x1 = x0 + 1;
        if (y1 <= y0) y1 = y0 + 1;
        return new Rect(x0, y0, x1, y1);
    }
}