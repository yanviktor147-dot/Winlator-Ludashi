package com.winlator.cmod;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.widget.Toast;

import androidx.preference.PreferenceManager;

import com.winlator.cmod.box64.Box64Preset;
import com.winlator.cmod.container.Container;
import com.winlator.cmod.container.Shortcut;
import com.winlator.cmod.contents.ContentProfile;
import com.winlator.cmod.contents.ContentsManager;
import com.winlator.cmod.core.ProtonPackageManager;
import com.winlator.cmod.core.WineInfo;
import com.winlator.cmod.fexcore.FEXCorePreset;
import com.winlator.cmod.widget.FrameRating;
import com.winlator.cmod.widget.TouchpadView;
import com.winlator.cmod.winhandler.OnGetProcessInfoListener;
import com.winlator.cmod.winhandler.ProcessInfo;
import com.winlator.cmod.winhandler.WinHandler;
import com.winlator.cmod.xserver.Atom;
import com.winlator.cmod.xserver.Property;
import com.winlator.cmod.xserver.Window;
import com.winlator.cmod.xserver.WindowManager;
import com.winlator.cmod.xserver.XServer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * AutoTuner — автоматический подбор настроек Winlator под конкретную игру.
 *
 * Отличия от предыдущей версии:
 *  1) Пространство поиска описано осями (fexcore/box64, screenSize, Proton, DXVK, env),
 *     а не тремя захардкоженными профилями.
 *  2) Всегда снимается baseline (текущие настройки пользователя) и он участвует в сравнении.
 *  3) Метрика: средний FPS + худшее окно (прокси 1% low) + разброс, а не только среднее.
 *  4) Есть таймауты на запуск и на появление рендера — больше нет вечного ожидания.
 *  5) Любой сбой дисквалифицирует кандидата и сессия продолжается, а не зависает.
 *  6) Результаты пишутся в JSON и накапливаются между запусками.
 *  7) Есть откат к baseline: если выигрыш меньше шума — настройки не меняются.
 *
 * Всё, что относится к интеграции (рестарт, клавиши, оверлей), осталось в
 * XServerDisplayActivity и FrameRating — этот класс только принимает решения.
 */
public class AutoTuner {
    private static final String TAG = "AutoTuner";

    /** Каталог состояния: макросы, сценарии, результаты. */
    public static final String STATE_DIR = "/sdcard/Download/autotuner";
    /** Старый общий макрос — используется, если для игры нет своего. */
    private static final String LEGACY_MACRO = "/sdcard/Download/autotuner_coordinates.txt";

    // --- бюджеты времени (значения по умолчанию, перекрываются сценарием) ---
    private static final long DEFAULT_WARMUP_MS      = 20000;
    private static final long DEFAULT_MACRO_TO_ESC   = 5000;
    private static final long DEFAULT_WORLD_LOAD_MS  = 30000;
    private static final long DEFAULT_WALK_MS        = 5000;
    private static final long DEFAULT_ROTATE_MS      = 20000;
    private static final int  DEFAULT_JUMP_COUNT     = 5;
    private static final long DEFAULT_JUMP_INTERVAL  = 3000;
    private static final long DEFAULT_MEASURE_MS     = 25000;
    private static final long SAMPLE_INTERVAL_MS     = 500;
    /** Как часто обновлять прогресс фазы в статус-строке. */
    private static final long PHASE_TICK_MS         = 500;

    // --- жёсткие предохранители: без них сессия может висеть вечно ---
    private static final long LAUNCH_TIMEOUT_MS  = 240000;  // от restart до появления окна игры
    private static final long RENDER_TIMEOUT_MS  = 150000;  // от окна до живого рендера (FPS > 10)
    /** Весь сеанс: ~10 прогонов по 3-4 мин плюс запас. 60 минут не хватало. */
    private static final long SESSION_TIMEOUT_MS = 5400000;
    /** Сколько Proton вообще пускать в перебор: иначе сессия не влезет в бюджет. */
    private static final int  MAX_PROTON_CANDIDATES = 3;

    /** Минимальный выигрыш по среднему FPS, чтобы признать улучшение настоящим. */
    private static final float MIN_GAIN_PCT = 6f;
    /** Допустимая просадка худшего окна при выигрыше по среднему. */
    private static final float MAX_WORST_DROP_PCT = 12f;

    private static final int LIVE_FPS_STREAK_REQUIRED = 3;
    private static final float LIVE_FPS_THRESHOLD = 10f;

    // --- детект срыва запуска (без машинного зрения) ---
    //  Отдельного опроса окон нет: детект событийный — подписка на свойства
    //  X11-окон плюс проверка внутри уже существующего тика pollForLiveRendering.
    /** Окно меньше этой доли экрана считается диалогом, а не игрой. */
    private static final float DIALOG_MAX_SCREEN_RATIO = 0.7f;
    /**
     * Признаки срыва в заголовке окна. Список намеренно узкий: ложный срыв
     * дороже пропущенного, потому что убивает валидный прогон.
     */
    private static final String[] FAILURE_TITLE_MARKERS = {
            "error", "not found", "cannot find", "can't find", "no such file",
            "failed to", "fatal", "crash", "exception",
            "ошибка", "не найден", "не удалось", "сбой"
    };
    /**
     * Страховка на случай, если окна-диалога нет, а кадров тоже нет: столько
     * миллисекунд ровного нуля в HUD считаем признаком зависшего/не стартовавшего
     * запуска. 60с вместо 150с — экономит полторы минуты на каждом провале.
     */
    private static final long EARLY_ZERO_FPS_MS = 60000;
    /**
     * Детект «игра не запустилась» по списку Windows-процессов.
     *
     * Заголовки X11-окон на этом форке пустые (WM_NAME не выставляется), поэтому
     * единственное прямое доказательство того, что игра реально стартовала, —
     * список процессов от winhandler.exe. Инфраструктура Wine (services.exe,
     * winedevice.exe, explorer.exe и т.п.) живёт всегда; появление любого процесса
     * вне этого списка означает, что запустился exe игры.
     */
    private static final long PROCESS_ABSENT_TIMEOUT_MS = 60000;
    /** Минимум успешных опросов, чтобы верить выводу «процесса игры нет». */
    private static final int PROCESS_MIN_POLLS = 3;
    /** Столько пустых ответов подряд = процесс игры завершился (падение при загрузке). */
    private static final int PROCESS_EMPTY_POLLS_FATAL = 3;
    /** Период опроса списка процессов. */
    private static final long PROCESS_POLL_INTERVAL_MS = 1500;
    /** Процессы инфраструктуры Wine: их наличие ничего не говорит о старте игры. */
    private static final String[] PROCESS_INFRA_NAMES = {
            "winhandler.exe", "wineserver", "wineboot.exe", "services.exe",
            "winedevice.exe", "plugplay.exe", "rpcss.exe", "explorer.exe",
            "start.exe", "svchost.exe", "tabtip.exe", "conhost.exe",
            "cmd.exe", "rundll32.exe", "regsvr32.exe", "wineconsole.exe"
    };

    // =====================================================================
    //  Состояние сессии
    // =====================================================================

    public enum Phase { IDLE, LAUNCHING, AWAIT_RENDER, WARMUP, SCENARIO, MEASURE, DONE }

    /** Результат одного прогона. */
    public static class RunResult {
        public final String candidateId;
        public final String label;
        public final Map<String, String> values;
        public float avgFps;
        public float worstFps;
        public float stdev;
        public int samples;
        public long loadMs;
        public boolean failed;
        public String failReason;
        public boolean baseline;
        /** Температура CPU на момент окончания замера (°C), 0 = нет данных. */
        public float tempC;

        RunResult(String candidateId, String label, Map<String, String> values) {
            this.candidateId = candidateId;
            this.label = label;
            this.values = values;
        }

        public boolean valid() { return !failed && samples > 0; }
    }

    /** Кандидат = конкретный набор значений осей. */
    static class Candidate {
        final String id;
        final String label;
        final Map<String, String> values;

        Candidate(String id, String label, Map<String, String> values) {
            this.id = id;
            this.label = label;
            this.values = values;
        }
    }

    static class SessionState {
        static boolean isRunning = false;
        static Phase phase = Phase.IDLE;
        static List<Candidate> plan = new ArrayList<>();
        static List<RunResult> results = new ArrayList<>();
        static int index = 0;
        /** Значения осей на момент старта — для отката. */
        static Map<String, String> baselineValues = new LinkedHashMap<>();
        static String baselineCandidateId = "baseline";
        static long sessionStartMs = 0;
        static String gameKey = "unknown";
        /**
         * Температура CPU в начале первого замера — эталон для пауз между
         * прогонами. 0 = ещё не снята.
         */
        static float refTempC = 0f;

        /** Экземпляр, который сейчас управляет сессией. Меняется после каждого recreate(). */
        static AutoTuner active = null;
    }

    public static boolean isRunning() { return SessionState.isRunning; }

    /**
     * Игрок тапнул по экрану в ручном режиме (Activity поймала тап).
     * Пробрасываем в текущий сценарий; координаты — доли экрана игры.
     */
    public static void onManualTap(float nx, float ny) {
        if (pixelScenario != null) pixelScenario.onManualTap(nx, ny);
    }

    /**
     * Прямоугольник игрового окна {x, y, w, h} в координатах X-сервера.
     * Публичный статический вариант — нужен Activity, чтобы перевести тап
     * игрока (в пикселях X) в доли ОКНА ИГРЫ, а не всего экрана.
     */
    public static int[] currentGameWindowRectPublic() {
        if (SessionState.active != null) {
            return SessionState.active.currentGameWindowRect();
        }
        return null;
    }

    // =====================================================================
    //  Зависимости
    // =====================================================================

    private final Context context;
    private final Context appContext;
    private final Container container;
    private final Shortcut shortcut;
    private final FrameRating frameRating;
    private final TouchpadView touchpadView;
    private final ContentsManager contentsManager;
    private final Handler handler = new Handler(Looper.getMainLooper());

    // текущий прогон (static — переживает recreate() Activity, см. комментарий ниже)
    private static float sumFps;
    private static int fpsCount;
    private static float worstFps;
    private static float sumSqFps;
    private static long measureStart;
    private static int liveStreak;
    private static long launchStartMs;
    private static long renderWaitStartMs;
    private static boolean runStarted;
    /**
     * Номер текущего прогона. Инкремент в resetRunCounters() «обесценивает» все
     * таймауты, поставленные для предыдущего прогона. Без этого запоздавший
     * onRenderTimeout от прошлого кандидата прилетал уже во время следующего и
     * записывал ему лишний failed-результат.
     */
    private static int runSeq;
    /** Прогон уже признан неудачным: второй таймаут не должен его «добивать». */
    private static boolean runFailed;
    /**
     * Заголовок окна, в котором найден признак срыва (WM_NAME). Пишется из
     * X-потока при изменении свойств окна, читается из main-потока в вотчдоге.
     * volatile — единственный писатель X-поток, читатель main.
     */
    private static volatile String startupFailureTitle;
    /** Диагностика: что реально приходит в событиях окон (для отладки детекта). */
    private static volatile String lastWindowDiag;
    /** Успешные опросы списка процессов в текущем прогоне (0 = канал не отвечает). */
    private static volatile int processPolls;
    /** Подряд идущие пустые ответы (count == 0). */
    private static volatile int processEmptyStreak;
    /** Видели процесс игры (не инфраструктурный) — значит игра реально стартовала. */
    private static volatile boolean processSawGame;
    /** Последний полученный список процессов — попадает в причину срыва. */
    private static volatile String lastProcessDiag;
    /** Момент, от которого отсчитывается PROCESS_ABSENT_TIMEOUT_MS. */
    private static volatile long processWatchStartMs;
    /** Однократная печать «процесс жив, ждём кадры». */
    private static volatile boolean processAliveLogged;
    private static volatile boolean processWatchActive;
    /** Накопитель имён в пределах одного ответа (пишет только поток WinHandler). */
    /** Пакеты партии приходят из потока приёма WinHandler — под своим монитором. */
    private static final List<String> processBatch = new ArrayList<>();
    private static final Object PROCESS_BATCH_LOCK = new Object();
    /** Слушатель списка процессов; ставится один раз и переиспользуется. */
    private static volatile OnGetProcessInfoListener processListener;
    /**
     * WindowManager'ы, к которым вотчдог уже подписан. Ключ слабый: когда XServer
     * пересоздаётся (новый прогон/новый контейнер), старый менеджер уходит из
     * карты сам, а накопления слушателей на одном менеджере не происходит.
     */
    private static final java.util.WeakHashMap<WindowManager, Boolean> WATCHED_MANAGERS =
            new java.util.WeakHashMap<>();

    // сценарий
    private static Scenario scenario;

    // событийный (пиксельный) сценарий: шаги вида wait/key/tap/menu
    // static — переживает recreate() так же, как и SessionState: старый экземпляр
    // нужно уметь отменить, иначе после пересоздания Activity два сценария
    // одновременно жали бы клавиши.
    private static PixelScenario pixelScenario;
    /** Идёт пиксельный сценарий (статические фазы по таймерам в это время не нужны). */
    private static volatile boolean pixelScenarioActive;

    /** Комбинированный кандидат уже добавлен в план (защита от дублей). */
    private static boolean combinationAdded;

    /** Нагрузка во время замера: поворот + прыжки + шаги (см. startMeasureLoad). */
    private static volatile boolean measureLoadActive;
    private static int measureLoadStep;
    private static final long MEASURE_LOAD_INTERVAL_MS = 4000;

    public AutoTuner(Context context, Container container, Shortcut shortcut,
                     FrameRating frameRating, TouchpadView touchpadView) {
        this(context, container, shortcut, frameRating, touchpadView, null);
    }

    public AutoTuner(Context context, Container container, Shortcut shortcut,
                     FrameRating frameRating, TouchpadView touchpadView,
                     ContentsManager contentsManager) {
        this.context = context;
        this.appContext = context.getApplicationContext();
        this.container = container;
        this.shortcut = shortcut;
        this.frameRating = frameRating;
        this.touchpadView = touchpadView;
        this.contentsManager = contentsManager != null
                ? contentsManager
                : new ContentsManager(this.appContext);

        // Новый экземпляр становится владельцем сессии (после recreate() их два).
        SessionState.active = this;

        if (SessionState.isRunning) {
            // Мы очутились здесь после restartForAutoTuner() -> recreate().
            // Восстанавливаем то, что не переживает пересоздание Activity.
            if (scenario == null) scenario = Scenario.load(SessionState.gameKey);
            handler.postDelayed(this::resumeAfterRecreate, 3000);
        }
    }

    /**
     * Возврат в сессию после recreate(): окно игры могло появиться раньше, чем
     * Activity успела создать AutoTuner и вызвать onWinStarted(). Поэтому сами
     * проверяем, жив ли рендер, и если да — продолжаем с той же фазы.
     */
    private void resumeAfterRecreate() {
        if (!SessionState.isRunning || SessionState.active != this) return;
        if (scenario == null) scenario = Scenario.load(SessionState.gameKey);

        // Событийный сценарий после recreate() не восстанавливается: его шаги
        // привязаны к конкретному экземпляру, а состояние сценария (какой шаг)
        // не переносится. Поэтому просто перезапускаем его с начала — шаги
        // идемпотентны (ждут появление нужного экрана).
        if (pixelScenarioActive) {
            File steps = pixelStepsFile();
            if (steps != null) {
                Log.d(TAG, "Restarting pixel scenario after recreate");
                startPixelScenario(steps);
                return;
            }
            pixelScenarioActive = false;
        }

        if (runStarted && SessionState.phase != Phase.LAUNCHING) {
            // Прогон уже шёл: таймауты потеряны вместе со старым Handler — ставим заново
            // с поправкой на уже потраченное время.
            long now = System.currentTimeMillis();
            long spentRender = renderWaitStartMs > 0 ? now - renderWaitStartMs : 0;
            long leftRender = RENDER_TIMEOUT_MS - spentRender;
            final int seq = runSeq;
            if (leftRender > 0) handler.postDelayed(() -> onRenderTimeout(seq), leftRender);

            if (measureStart > 0) {
                // Мы были в замере — просто продолжаем тикать.
                SessionState.phase = Phase.MEASURE;
                tickMeasurement();
            } else {
                handler.postDelayed(this::pollForLiveRendering, 1000);
            }
            Log.d(TAG, "Resumed session at phase " + SessionState.phase);
            return;
        }

        // Прогон формально не начат: либо окно не успело появиться, либо onWinStarted потерялся.
        long spentLaunch = launchStartMs > 0 ? System.currentTimeMillis() - launchStartMs : 0;
        if (spentLaunch > LAUNCH_TIMEOUT_MS) {
            onLaunchTimeout(runSeq);
            return;
        }
        long leftLaunch = LAUNCH_TIMEOUT_MS - spentLaunch;
        if (leftLaunch > 0 && launchStartMs > 0) {
            final int lseq = runSeq;
            handler.postDelayed(() -> onLaunchTimeout(lseq), leftLaunch);
        }
        // Если HUD уже отдаёт живой FPS — считаем, что окно есть, и стартуем опрос сами.
        // Но не раньше, чем пройдёт пара секунд: сразу после recreate() в FrameRating
        // может лежать значение от предыдущего прогона.
        float fps = frameRating != null ? frameRating.getLastFps() : 0f;
        if (spentLaunch > 5000 && fps >= LIVE_FPS_THRESHOLD) {
            Log.d(TAG, "Window already rendering after recreate, resuming");
            onWinStarted();
        } else {
            handler.postDelayed(this::resumeAfterRecreate, 2000);
        }
    }

    // =====================================================================
    //  Запуск сессии
    // =====================================================================

    public void startAutoTuning() {
        if (SessionState.isRunning) {
            Log.w(TAG, "Session already running, ignoring start");
            return;
        }
        if (container == null) {
            Toast.makeText(appContext, "AutoTuner: нет контейнера", Toast.LENGTH_LONG).show();
            return;
        }

        ensureStateDir();
        combinationAdded = false;
        measureLoadActive = false;
        measureLoadStep = 0;
        SessionState.isRunning = true;
        SessionState.phase = Phase.LAUNCHING;
        SessionState.plan = new ArrayList<>();
        SessionState.results = new ArrayList<>();
        SessionState.index = 0;
        SessionState.sessionStartMs = System.currentTimeMillis();
        SessionState.gameKey = buildGameKey();
        // Эталон температуры снимается заново в начале первого замера этой сессии.
        SessionState.refTempC = 0f;
        cooldownWaitStartMs = 0;

        scenario = Scenario.load(SessionState.gameKey);

        // Снимок текущих настроек — он же baseline-кандидат и точка отката.
        SessionState.baselineValues = snapshotAxes();
        SessionState.baselineCandidateId = "baseline";

        buildPlan();

        Log.d(TAG, "=== SESSION START === game=" + SessionState.gameKey
                + " axes=" + SessionState.baselineValues.keySet()
                + " plan=" + SessionState.plan.size() + " runs");
        Toast.makeText(appContext, "Автонастройка: " + SessionState.plan.size()
                + " прогонов, ~" + estimateMinutes() + " мин", Toast.LENGTH_LONG).show();

        SessionState.index = 0;
        // Небольшая пауза: startAutoTuning() дёргается из тумблера в UI, и сразу
        // за ним идёт restartForAutoTuner() + recreate(). Даём обработчику событий
        // завершить текущий кадр, иначе рестарт приходит в середине раскладки.
        handler.postDelayed(this::applyCandidateAndLaunch, 1500);
    }

    private String buildGameKey() {
        String game = (shortcut != null && shortcut.name != null) ? shortcut.name : "container";
        // имя шортката может содержать пробелы и точки — чистим под имя файла
        String clean = game.replaceAll("[^A-Za-z0-9._-]", "_");
        if (clean.length() > 48) clean = clean.substring(0, 48);
        return clean + "-" + container.id;
    }

    private int estimateMinutes() {
        // один прогон ~= launch(60) + warmup + сценарий + measure, грубо 3.5 мин
        return Math.max(1, Math.round(SessionState.plan.size() * 3.5f));
    }

    // =====================================================================
    //  План: baseline + сканирование по осям + подтверждение
    // =====================================================================

    private void buildPlan() {
        List<Candidate> plan = new ArrayList<>();

        // 1. baseline первым: без него не с чем сравнивать
        plan.add(new Candidate("baseline", "Текущие настройки (baseline)",
                new LinkedHashMap<>(SessionState.baselineValues)));

        // 2. по одному изменению на ось
        for (String axis : activeAxes()) {
            String current = SessionState.baselineValues.get(axis);
            for (String option : axisOptions(axis)) {
                if (option.equals(current)) continue;
                Map<String, String> values = new LinkedHashMap<>(SessionState.baselineValues);
                values.put(axis, option);
                plan.add(new Candidate(axis + "=" + option,
                        axisTitle(axis) + ": " + axisLabel(axis, option), values));
            }
        }

        // 3. подтверждение победителя откладывается до первых результатов:
        //    комбинированный кандидат добавляется в planTail().
        SessionState.plan = plan;
    }

    /** Какие оси реально доступны на этом контейнере. */
    private List<String> activeAxes() {
        List<String> axes = new ArrayList<>();
        if (isArm64EC()) {
            axes.add("fexcore");
        } else {
            axes.add("box64");
        }
        // Разрешение по умолчанию НЕ перебираем: пользователь просил оставить
        // 1280x800. Флаг autotuner_axis_screen=true включает ось обратно.
        if (readFlag("autotuner_axis_screen", false)) axes.add("screen");
        if (protonOptions().size() > 1) axes.add("proton");
        if (dxvkOptions().size() > 1 && readFlag("autotuner_axis_dxvk", false)) axes.add("dxvk");
        if (!envPresets().isEmpty() && readFlag("autotuner_axis_env", false)) axes.add("env");
        return axes;
    }

    private boolean isArm64EC() {
        try {
            String id = container.getWineVersion();
            WineInfo info = WineInfo.fromIdentifier(appContext, contentsManager, id);
            return info != null && info.isArm64EC();
        } catch (Exception e) {
            Log.w(TAG, "isArm64EC failed, assuming arm64ec", e);
            return true;
        }
    }

    private List<String> axisOptions(String axis) {
        switch (axis) {
            case "fexcore":
                return new ArrayList<>(java.util.Arrays.asList(
                        FEXCorePreset.INTERMEDIATE,
                        FEXCorePreset.PERFORMANCE,
                        FEXCorePreset.EXTREME));
            case "box64":
                return new ArrayList<>(java.util.Arrays.asList(
                        Box64Preset.COMPATIBILITY,
                        Box64Preset.INTERMEDIATE,
                        Box64Preset.PERFORMANCE));
            case "screen":
                return new ArrayList<>(java.util.Arrays.asList(
                        "1280x800", "1280x720", "1152x720", "1024x640"));
            case "proton":
                return protonOptions();
            case "dxvk":
                return dxvkOptions();
            case "env":
                return new ArrayList<>(envPresets().keySet());
            default:
                return new ArrayList<>();
        }
    }

    private String axisTitle(String axis) {
        switch (axis) {
            case "fexcore": return "FEXCore";
            case "box64":   return "Box64";
            case "screen":  return "Разрешение";
            case "proton":  return "Proton";
            case "dxvk":    return "DXVK";
            case "env":     return "ENV";
            default:        return axis;
        }
    }

    private String axisLabel(String axis, String value) {
        if ("proton".equals(axis)) {
            try {
                WineInfo info = WineInfo.fromIdentifier(appContext, contentsManager, value);
                if (info != null) return "Proton " + info.fullVersion() + " " + info.getArch();
            } catch (Exception ignored) { }
        }
        if ("env".equals(axis)) {
            Map<String, String> presets = envPresets();
            String desc = presets.get(value);
            return desc != null ? desc : value;
        }
        return value;
    }

    private List<String> protonOptions() {
        List<String> out = new ArrayList<>();
        try { out.add(WineInfo.MAIN_WINE_VERSION.identifier()); } catch (Exception ignored) { }

        try {
            for (ProtonPackageManager.PackageInfo pkg : ProtonPackageManager.getPackages()) {
                if (pkg == null || pkg.identifier == null) continue;
                if (ProtonPackageManager.isInstalled(appContext, pkg.identifier)
                        && !out.contains(pkg.identifier)) {
                    out.add(pkg.identifier);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "proton packages scan failed", e);
        }

        try {
            List<ContentProfile> profiles = contentsManager.getInstalledProfiles(
                    ContentProfile.ContentType.CONTENT_TYPE_PROTON);
            if (profiles != null) {
                for (ContentProfile p : profiles) {
                    String entry = ContentsManager.getEntryName(p);
                    if (entry != null && !out.contains(entry)) out.add(entry);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "proton profiles scan failed", e);
        }

        String current = container.getWineVersion();
        if (current != null && !current.isEmpty() && !out.contains(current)) out.add(0, current);

        // Текущий протон всегда первым, но список ограничиваем: каждый прогон это
        // рестарт + прогрев + сценарий + замер, 4-5 протонов не влезают в бюджет сессии.
        if (out.size() > MAX_PROTON_CANDIDATES) {
            List<String> limited = new ArrayList<>(out.subList(0, MAX_PROTON_CANDIDATES));
            Log.d(TAG, "proton candidates limited: " + out.size() + " -> " + limited);
            return limited;
        }
        return out;
    }

    private List<String> dxvkOptions() {
        List<String> out = new ArrayList<>();
        try {
            List<ContentProfile> profiles = contentsManager.getInstalledProfiles(
                    ContentProfile.ContentType.CONTENT_TYPE_DXVK);
            if (profiles != null) {
                for (ContentProfile p : profiles) {
                    // dxwrapperConfig ожидает короткое имя версии
                    if (p.verName != null && !p.verName.isEmpty() && !out.contains(p.verName)) {
                        out.add(p.verName);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "dxvk profiles scan failed", e);
        }
        return out;
    }

    /** Дополнительные ENV-наборы. Ключ = имя профиля, значение = человекочитаемое описание. */
    private Map<String, String> envPresets() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("none", "Без изменений");
        map.put("cache_off", "Кэш шейдеров выключен");
        map.put("cache_big", "Кэш шейдеров 2 ГБ");
        map.put("zink_relaxed", "Zink без строгих проверок");
        return map;
    }

    private Map<String, String> envPairs(String preset) {
        Map<String, String> pairs = new LinkedHashMap<>();
        if (preset == null) return pairs;
        switch (preset) {
            case "cache_off":
                pairs.put("MESA_SHADER_CACHE_DISABLE", "true");
                break;
            case "cache_big":
                pairs.put("MESA_SHADER_CACHE_DISABLE", "false");
                pairs.put("MESA_SHADER_CACHE_MAX_SIZE", "2GB");
                break;
            case "zink_relaxed":
                pairs.put("ZINK_DEBUG", "compact,noreorder");
                pairs.put("MESA_NO_ERROR", "1");
                break;
            default:
                break;
        }
        return pairs;
    }

    // =====================================================================
    //  Чтение / запись осей
    // =====================================================================

    private Map<String, String> snapshotAxes() {
        Map<String, String> snap = new LinkedHashMap<>();
        for (String axis : activeAxes()) {
            snap.put(axis, axisRead(axis));
        }
        return snap;
    }

    private String axisRead(String axis) {
        switch (axis) {
            case "fexcore":
                return shortcut != null
                        ? shortcut.getExtra("fexcorePreset", container.getFEXCorePreset())
                        : container.getFEXCorePreset();
            case "box64":
                return shortcut != null
                        ? shortcut.getExtra("box64Preset", container.getBox64Preset())
                        : container.getBox64Preset();
            case "screen":
                return shortcut != null
                        ? shortcut.getExtra("screenSize", container.getScreenSize())
                        : container.getScreenSize();
            case "proton":
                return container.getWineVersion();
            case "dxvk":
                return readDxvkVersion();
            case "env":
                return "none";
            default:
                return "";
        }
    }

    private void axisWrite(String axis, String value) {
        switch (axis) {
            case "fexcore":
                if (shortcut != null) shortcut.putExtra("fexcorePreset", value);
                break;
            case "box64":
                if (shortcut != null) shortcut.putExtra("box64Preset", value);
                break;
            case "screen":
                if (shortcut != null) shortcut.putExtra("screenSize", value);
                break;
            case "proton":
                container.setWineVersion(value);
                break;
            case "dxvk":
                writeDxvkVersion(value);
                break;
            case "env":
                applyEnvPreset(value);
                break;
            default:
                break;
        }
    }

    /** Достаёт version=... из строки dxwrapperConfig. */
    private String readDxvkVersion() {
        return parseDxvkVersion(currentDxvkConfig());
    }

    /**
     * Актуальный конфиг DXVK. Activity берёт его из shortcut, если тот есть
     * (XSDA: shortcut.getExtra("dxwrapperConfig", container.getDXWrapperConfig())),
     * поэтому читать из контейнера напрямую — значит видеть устаревшее значение.
     */
    private String currentDxvkConfig() {
        if (shortcut != null) {
            String fromShortcut = shortcut.getExtra("dxwrapperConfig", null);
            if (fromShortcut != null && !fromShortcut.isEmpty()) return fromShortcut;
        }
        return container.getDXWrapperConfig();
    }

    private static String parseDxvkVersion(String cfg) {
        if (cfg == null) return "";
        for (String part : cfg.split(",")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            if ("version".equals(part.substring(0, eq).trim())) {
                return part.substring(eq + 1).trim();
            }
        }
        return "";
    }

    /** Подменяет version=... в dxwrapperConfig, не ломая остальные ключи. */
    private void writeDxvkVersion(String version) {
        String cfg = currentDxvkConfig();
        StringBuilder sb = new StringBuilder();
        boolean replaced = false;
        if (cfg != null && !cfg.isEmpty()) {
            for (String part : cfg.split(",")) {
                if (part.trim().isEmpty()) continue;
                String piece = part;
                int eq = part.indexOf('=');
                if (eq > 0 && "version".equals(part.substring(0, eq).trim())) {
                    piece = "version=" + version;
                    replaced = true;
                }
                if (sb.length() > 0) sb.append(',');
                sb.append(piece);
            }
        }
        if (!replaced) {
            if (sb.length() > 0) sb.insert(0, "version=" + version + ",");
            else sb.append("version=").append(version);
        }

        String result = sb.toString();
        // Повторяем приоритет Activity: shortcut перекрывает контейнер, значит
        // писать надо именно туда, иначе следующая версия DXVK не применится.
        if (shortcut != null) {
            shortcut.putExtra("dxwrapperConfig", result);
        } else {
            container.setDXWrapperConfig(result);
        }
    }

    /**
     * ENV пишется в shortcut, потому что overrideEnvVars живёт в Activity
     * и не переживает recreate().
     */
    private void applyEnvPreset(String preset) {
        if (shortcut == null) return;
        String base = shortcut.getExtra("envVars", "");
        // убираем прошлые добавки тюнера
        base = base.replaceAll("\\s*MESA_SHADER_CACHE_DISABLE=\\S*", "")
                   .replaceAll("\\s*MESA_SHADER_CACHE_MAX_SIZE=\\S*", "")
                   .replaceAll("\\s*ZINK_DEBUG=\\S*", "")
                   .replaceAll("\\s*MESA_NO_ERROR=\\S*", "")
                   .trim();
        StringBuilder sb = new StringBuilder(base);
        for (Map.Entry<String, String> e : envPairs(preset).entrySet()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        if (sb.length() == 0) shortcut.putExtra("envVars", null);
        else shortcut.putExtra("envVars", sb.toString());
    }

    private void saveAll() {
        try {
            if (shortcut != null) shortcut.saveData();
        } catch (Exception e) {
            Log.e(TAG, "shortcut.saveData failed", e);
        }
        try {
            container.saveData();
        } catch (Exception e) {
            Log.e(TAG, "container.saveData failed", e);
        }
    }

    // =====================================================================
    //  Применение кандидата и перезапуск
    // =====================================================================

    private void applyCandidateAndLaunch() {
        if (!SessionState.isRunning) return;

        if (System.currentTimeMillis() - SessionState.sessionStartMs > SESSION_TIMEOUT_MS) {
            Log.e(TAG, "Session timeout — aborting");
            abortSession("превышено время сеанса");
            return;
        }

        if (SessionState.index >= SessionState.plan.size()) {
            finishTuning();
            return;
        }

        Candidate c = SessionState.plan.get(SessionState.index);
        Log.d(TAG, "Apply " + (SessionState.index + 1) + "/" + SessionState.plan.size() + ": " + c.id);

        for (Map.Entry<String, String> e : c.values.entrySet()) {
            axisWrite(e.getKey(), e.getValue());
        }
        saveAll();

        resetRunCounters();
        SessionState.phase = Phase.LAUNCHING;
        launchStartMs = System.currentTimeMillis();

        Toast.makeText(appContext, "Тест " + (SessionState.index + 1) + "/"
                + SessionState.plan.size() + ": " + c.label, Toast.LENGTH_SHORT).show();
        updateStatus("запуск…", -1f);

        // предохранитель на случай, если игра вообще не стартанёт
        final int lseq = runSeq;
        handler.postDelayed(() -> onLaunchTimeout(lseq), LAUNCH_TIMEOUT_MS);

        XServerDisplayActivity act = asActivity();
        if (act != null) {
            act.restartForAutoTuner();
        } else {
            Log.e(TAG, "context is not XServerDisplayActivity");
            failCurrentRun("нет доступа к Activity");
            startCooldownThenLaunch();
        }
    }

    private void resetRunCounters() {
        sumFps = 0;
        fpsCount = 0;
        worstFps = Float.MAX_VALUE;
        sumSqFps = 0;
        liveStreak = 0;
        runStarted = false;
        runFailed = false;
        runSeq++;
        renderWaitStartMs = 0;
        measureStart = 0;
        startupFailureTitle = null;
        lastWindowDiag = null;
        processPolls = 0;
        processEmptyStreak = 0;
        processSawGame = false;
        lastProcessDiag = null;
        processWatchStartMs = 0;
        processAliveLogged = false;
        processWatchActive = false;
        synchronized (PROCESS_BATCH_LOCK) { processBatch.clear(); }
    }

    // =====================================================================
    //  Фазы прогона
    // =====================================================================

    /** Вызывается из XServerDisplayActivity, когда появилось окно игры. */
    public void onWinStarted() {
        if (!SessionState.isRunning) return;
        if (runStarted) return; // повторный вызов игнорируем
        runStarted = true;
        renderWaitStartMs = System.currentTimeMillis();
        SessionState.phase = Phase.AWAIT_RENDER;
        Log.d(TAG, "Game window detected, waiting for live rendering");
        updateStatus("Жду живого рендера…", -1f);
        liveStreak = 0;
        final int seq = runSeq;
        handler.postDelayed(() -> onRenderTimeout(seq), RENDER_TIMEOUT_MS);
        startStartupWatchdog(seq);
        startProcessWatch(seq);
        pollForLiveRendering();
    }

    // =====================================================================
    //  Детект «игра не запустилась»
    //
    //  Машинное зрение не нужно: Wine рисует диалоги ошибок как обычные окна
    //  внутри X11-сервера форка, а WindowManager умеет отдавать их заголовки
    //  (WM_NAME). Поэтому срыв запуска виден как окно с текстом «Error»,
    //  «File not found» и т.п. — либо как маленькое окно вместо полноэкранного.
    //
    //  Что проверяется:
    //   1) заголовок фокусного окна содержит признак срыва, И окно меньше
    //      DIALOG_MAX_SCREEN_RATIO экрана (защита от игры, у которой слово
    //      "error" в названии миссии попало в заголовок);
    //   2) подстраховка — HUD отдаёт ровно 0 кадров дольше EARLY_ZERO_FPS_MS.
    // =====================================================================

    /**
     * Слушает изменения свойств X11-окон и запоминает заголовок с признаком
     * срыва.
     *
     * Подписка живёт в WindowManager, а он принадлежит XServer'у. Поэтому:
     *  - слушатель регистрируется один раз на конкретный менеджер (иначе один и
     *    тот же заголовок печатался бы столько раз, сколько раз взвели вотчдог);
     *  - внутри слушатель НЕ захватывает seq: XServer может жить дольше одного
     *    прогона, и тогда захваченный номер обесценил бы детект на всех
     *    последующих прогонах. Поколение проверяется по текущим runSeq/runFailed.
     */
    private void startStartupWatchdog(int seq) {
        XServer xServer = obtainXServer();
        if (xServer == null) {
            Log.w(TAG, "No XServer — window title watchdog disabled");
            return;
        }
        WindowManager wm = xServer.windowManager;
        if (wm == null) return;
        final int screenW = xServer.screenInfo.width;
        final int screenH = xServer.screenInfo.height;
        boolean subscribed;
        synchronized (WATCHED_MANAGERS) {
            subscribed = WATCHED_MANAGERS.containsKey(wm);
            if (!subscribed) WATCHED_MANAGERS.put(wm, Boolean.TRUE);
        }
        if (!subscribed) {
            WindowManager.OnWindowModificationListener listener =
                    new WindowManager.OnWindowModificationListener() {
                // WM_NAME у диалога может прийти до маппинга окна, поэтому слушаем
                // оба события: изменение свойства и появление/показ окна.
                @Override
                public void onModifyWindowProperty(Window window, Property property) {
                    // Поколение берём текущее, а не захваченное при подписке.
                    if (runFailed) return;
                    // property.name — это int-идентификатор атома, не строка.
                    // Сравниваем по id, чтобы не дёргать тяжёлые проверки на
                    // каждом изменении геометрии/прав окна.
                    if (property != null
                            && property.name != Atom.getId("WM_NAME")
                            && property.name != Atom.getId("WM_CLASS")) {
                        return;
                    }
                    diagWindow(window, "prop");
                    inspectWindowTitle(window, screenW, screenH);
                }

                @Override
                public void onMapWindow(Window window) {
                    if (runFailed) return;
                    diagWindow(window, "map");
                    inspectWindowTitle(window, screenW, screenH);
                }
            };
            wm.addOnWindowModificationListener(listener);
        }
        // Окно-диалог могло появиться до подписки — проверяем то, что уже есть.
        checkExistingWindows(wm, screenW, screenH);
        dumpWindowTree(wm.rootWindow, 0, screenW, screenH);
        // Разовый дамп при старте видит только предзагрузочные окна (рабочий стол
        // Wine, панель задач). Диалог ошибки появляется позже, поэтому снимаем
        // дерево ещё несколько раз по таймеру — иначе в логе не будет самого
        // интересного. Три точки: сразу после старта игры, на середине загрузки
        // и перед срабатыванием страховки «нет кадров».
        for (final int delay : new int[]{15000, 45000}) {
            handler.postDelayed(() -> {
                if (seq != runSeq || runFailed) return;
                dumpWindowTree(wm.rootWindow, 0, screenW, screenH);
            }, delay);
        }
    }

    /**
     * Разовый дамп дерева окон при старте вотчдога: печатает ВСЕ окна, включая
     * без заголовка. Нужен только для отладки детекта — по нему видно, какое
     * окно рисует Wine для ошибки запуска и попадает ли оно под фильтр размера.
     */
    private static void dumpWindowTree(Window window, int depth, int screenW, int screenH) {
        if (window == null || depth > 4) return;
        String title;
        try {
            title = window.getName();
        } catch (Exception e) {
            title = "?";
        }
        int w = window.getWidth();
        int h = window.getHeight();
        boolean big = screenW > 0 && screenH > 0
                && (long) w * h > (long) screenW * screenH * DIALOG_MAX_SCREEN_RATIO;
        Log.d(TAG, "TREE " + depth + " " + w + "x" + h
                + " app=" + window.isApplicationWindow()
                + " big=" + big
                + " title=\"" + (title == null ? "" : title) + "\"");
        for (Window child : snapshotChildren(window)) {
            dumpWindowTree(child, depth + 1, screenW, screenH);
        }
    }

    /**
     * Снимок списка детей окна. X-сервер живёт в своём потоке, а обход идёт из
     * потока вызывающего, поэтому итерация по живому ArrayList дала бы
     * ConcurrentModificationException ровно в момент, когда Wine создаёт
     * или удаляет окно — то есть именно в интересный нам момент срыва запуска.
     */
    private static List<Window> snapshotChildren(Window window) {
        if (window == null) return Collections.emptyList();
        try {
            List<Window> children = window.getChildren();
            if (children == null || children.isEmpty()) return Collections.emptyList();
            return new ArrayList<>(children);
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    // =====================================================================
    //  Геометрия игрового окна (для зон сценария)
    //
    //  Игра может открыться НЕ на весь экран: Crysis 2 при первом запуске
    //  рисует 1024x768 внутри X-экрана 1280x800. Если зоны считать от
    //  всего экрана, координаты уезжают — и тап попадает мимо кнопки.
    //  Поэтому берём прямоугольник самого крупного прикладного окна
    //  из X-сервера В РАНТАЙМЕ: когда игра растянется на весь экран,
    //  зоны автоматически пересчитаются.
    // =====================================================================
    /**
     * Прямоугольник игрового окна в координатах X-сервера: {x, y, w, h}.
     * null — окно ещё не найдено (тогда сценарий считает доли от экрана).
     */
    private int[] currentGameWindowRect() {
        // Кэш на 1 с: обход дерева окон из потока сценария (он дёргает этот
        // метод каждые 700 мс) — лишняя нагрузка на X-сервер, а геометрия
        // окна так часто не меняется.
        long now = System.currentTimeMillis();
        if (gameWindowCache != null && now - gameWindowCacheAt < 1000L) {
            return gameWindowCache;
        }
        XServer xs = obtainXServer();
        if (xs == null) return null;
        WindowManager wm = xs.windowManager;
        if (wm == null || wm.rootWindow == null) return null;
        int screenW = xs.screenInfo.width;
        int screenH = xs.screenInfo.height;
        int[] best = null;
        try {
            best = findLargestAppWindow(wm.rootWindow, screenW, screenH, 0);
        } catch (Throwable t) {
            return null;
        }
        if (best != null) {
            if (gameWindowCache == null || gameWindowCache[2] != best[2]
                    || gameWindowCache[3] != best[3] || gameWindowCache[0] != best[0]
                    || gameWindowCache[1] != best[1]) {
                Log.d(TAG, "Game window rect: " + best[0] + "," + best[1]
                        + " " + best[2] + "x" + best[3]
                        + " (screen " + screenW + "x" + screenH + ")");
            }
            gameWindowCache = best;
            gameWindowCacheAt = now;
        }
        return best;
    }
    private static int[] gameWindowCache;
    private static long gameWindowCacheAt;
    private int[] findLargestAppWindow(Window window, int screenW, int screenH, int depth) {
        if (window == null || depth > 4) return null;
        int[] best = null;
        long bestArea = 0;
        for (Window child : snapshotChildren(window)) {
            if (child == null) continue;
            int w = child.getWidth();
            int h = child.getHeight();
            boolean app = false;
            try {
                app = child.isApplicationWindow();
            } catch (Throwable ignored) { }
            // Прикладное окно, достаточно большое (мелкие — панели/диалоги).
            if (app && w > 0 && h > 0
                    && (long) w * h >= (long) screenW * screenH * 0.05f
                    && (long) w * h > bestArea) {
                int rx = 0, ry = 0;
                try {
                    rx = child.getRootX();
                    ry = child.getRootY();
                } catch (Throwable ignored) { }
                best = new int[]{rx, ry, w, h};
                bestArea = (long) w * h;
            }
            int[] deeper = findLargestAppWindow(child, screenW, screenH, depth + 1);
            if (deeper != null) {
                long area = (long) deeper[2] * deeper[3];
                if (area > bestArea) {
                    best = deeper;
                    bestArea = area;
                }
            }
        }
        return best;
    }

    private void checkExistingWindows(WindowManager wm, int screenW, int screenH) {
        Window root = wm.rootWindow;
        if (root == null) return;
        inspectWindowTitle(root, screenW, screenH);
        inspectChildren(root, screenW, screenH, 0);
    }

    /**
     * Диагностика детекта: показывает, какие заголовки реально приходят.
     * Нужна, чтобы не гадать, как Wine называет окно ошибки — при отладке
     * видно точный текст WM_NAME и размеры. В штатном прогоне пишет только
     * непустые заголовки, чтобы не засорять лог.
     */
    private static void diagWindow(Window window, String source) {
        if (window == null) return;
        String title;
        try {
            title = window.getName();
        } catch (Exception e) {
            return;
        }
        if (title == null || title.isEmpty()) return;
        String line = source + " " + window.getWidth() + "x" + window.getHeight()
                + " app=" + window.isApplicationWindow() + " \""
                + (title.length() > 60 ? title.substring(0, 60) : title) + "\"";
        if (line.equals(lastWindowDiag)) return; // не спамим одинаковыми событиями
        lastWindowDiag = line;
        Log.d(TAG, "WIN " + line);
    }

    private void inspectChildren(Window parent, int screenW, int screenH, int depth) {
        if (depth > 4) return; // глубже Wine не строит, а обход должен быть дешёвым
        for (Window child : snapshotChildren(parent)) {
            if (child == null) continue;
            inspectWindowTitle(child, screenW, screenH);
            inspectChildren(child, screenW, screenH, depth + 1);
        }
    }

    /**
     * Помечает прогон сорванным, если окно похоже на диалог ошибки.
     * Основной критерий — заголовок, размер — только фильтр от ложных
     * срабатываний на полноэкранных игровых окнах.
     */
    private void inspectWindowTitle(Window window, int screenW, int screenH) {
        if (window == null || startupFailureTitle != null) return;
        String title;
        try {
            title = window.getName();
        } catch (Exception e) {
            return; // окно уничтожили между вызовами
        }
        if (title == null || title.isEmpty()) return;
        if (!looksLikeFailure(title)) return;
        // Полноэкранное окно с «error» в заголовке — почти наверняка игра, не диалог.
        int w = window.getWidth();
        int h = window.getHeight();
        if (screenW > 0 && screenH > 0
                && (long) w * h > (long) screenW * screenH * DIALOG_MAX_SCREEN_RATIO) {
            return;
        }
        startupFailureTitle = title;
        Log.e(TAG, "Startup failure window detected: \"" + title + "\" (" + w + "x" + h + ")");
    }

    private static boolean looksLikeFailure(String title) {
        String low = title.toLowerCase(Locale.ROOT);
        for (String marker : FAILURE_TITLE_MARKERS) {
            if (low.contains(marker)) return true;
        }
        return false;
    }

    /** Достаёт XServer из Activity: нужен для доступа к списку X11-окон. */
    private XServer obtainXServer() {
        XServerDisplayActivity act = asActivity();
        if (act == null) return null;
        try {
            return act.getXServer();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Прогон срывается без ожидания RENDER_TIMEOUT_MS. Причина попадает в JSON,
     * чтобы потом было видно, почему кандидат отброшен.
     */
    // -----------------------------------------------------------------
    //  Детект срыва по списку Windows-процессов
    // -----------------------------------------------------------------
    private WinHandler obtainWinHandler() {
        XServerDisplayActivity act = asActivity();
        if (act == null) return null;
        try {
            return act.getWinHandler();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Подписывается на список процессов и запускает его опрос на время AWAIT_RENDER.
     * Опрос прекращается сам: цикл проверяет номер прогона и фазу.
     */
    private void startProcessWatch(int seq) {
        processWatchStartMs = System.currentTimeMillis();
        processPolls = 0;
        processEmptyStreak = 0;
        processSawGame = false;
        lastProcessDiag = null;

        WinHandler wh = obtainWinHandler();
        if (wh == null) {
            Log.w(TAG, "No WinHandler — process watchdog disabled");
            return;
        }
        // Переподписка безопасна: setOnGetProcessInfoListener только перезаписывает
        // ссылку, а новый прогон обычно приходит с новым XServer/WinHandler.
        if (processListener == null) {
            processListener = this::onProcessInfo;
        }
        wh.setOnGetProcessInfoListener(processListener);
        processWatchActive = true;
        Log.d(TAG, "Process watchdog armed");
        scheduleProcessPoll(seq);
    }

    private void scheduleProcessPoll(int seq) {
        handler.postDelayed(() -> {
            if (seq != runSeq || runFailed || !SessionState.isRunning) return;
            if (SessionState.phase != Phase.AWAIT_RENDER) return;
            if (processWatchStartMs <= 0) return;
            // Дольше двух таймаутов опрашивать незачем: решение уже принято
            // либо живым рендером, либо страховками.
            if (System.currentTimeMillis() - processWatchStartMs > PROCESS_ABSENT_TIMEOUT_MS * 2) return;
            WinHandler wh = obtainWinHandler();
            if (wh == null) {
                Log.w(TAG, "WinHandler lost — process watchdog stopped");
                return;
            }
            wh.listProcesses();
            scheduleProcessPoll(seq);
        }, PROCESS_POLL_INTERVAL_MS);
    }

    /**
     * Колбэк WinHandler: приходит по одному процессу за вызов, count — сколько
     * процессов в этом ответе, index — номер текущего (с нуля).
     * Выполняется в потоке приёма WinHandler, поэтому здесь только сбор данных;
     * все решения принимает main-поток в abortIfStartupFailed.
     */
    /**
     * Снимает слушатель и гасит приём. Без этого запоздавший ответ прошлого
     * прогона мог бы поднять processSawGame уже в следующем кандидате.
     */
    private void stopProcessWatch() {
        processWatchActive = false;
        processWatchStartMs = 0;
        WinHandler wh = obtainWinHandler();
        if (wh == null || processListener == null) return;
        try {
            if (wh.getOnGetProcessInfoListener() == processListener) {
                wh.setOnGetProcessInfoListener(null);
                Log.d(TAG, "Process watchdog disarmed");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Cannot detach process listener: " + t);
        }
    }

    private void onProcessInfo(int index, int count, ProcessInfo info) {
        // Запоздавший пакет прошлого прогона не должен влиять на текущий.
        if (!processWatchActive || processWatchStartMs <= 0) return;
        if (info == null) {
            // Так WinHandler сообщает, что пакет не удалось отправить.
            Log.w(TAG, "Process list request not delivered");
            return;
        }
        if (count == 0) {
            processPolls++;
            processEmptyStreak++;
            lastProcessDiag = "пусто";
            return;
        }
        if (index == 0) {
            // Начало новой партии. Считаем партию полученной здесь, а не на
            // index == count - 1: порядок пакетов от winhandler не гарантирован,
            // а один полученный ответ — уже доказательство, что канал работает.
            synchronized (PROCESS_BATCH_LOCK) { processBatch.clear(); }
            processPolls++;
            processEmptyStreak = 0;
        }
        String diag;
        synchronized (PROCESS_BATCH_LOCK) {
            processBatch.add(info.wow64Process ? info.name + "*32" : info.name);
            diag = String.join(", ", processBatch);
        }
        if (!isInfraProcess(info.name)) processSawGame = true;
        lastProcessDiag = diag;
    }

    private static boolean isInfraProcess(String name) {
        if (name == null || name.isEmpty()) return true;
        String n = name.trim().toLowerCase(Locale.ROOT);
        for (String infra : PROCESS_INFRA_NAMES) {
            if (n.equals(infra)) return true;
        }
        return false;
    }

    private void abortIfStartupFailed(int seq) {
        if (seq != runSeq || runFailed || !SessionState.isRunning) return;
        if (SessionState.phase != Phase.AWAIT_RENDER) return;

        // 1. окно-диалог с признаком срыва
        String title = startupFailureTitle;
        if (title != null) {
            Log.e(TAG, "Launch aborted by window title: " + title);
            failCurrentRun("игра не запустилась: \"" + title + "\"");
            startCooldownThenLaunch();
            return;
        }

        // 2. процессы: канал опроса работает, а процесса игры так и нет
        if (!processSawGame && processPolls >= PROCESS_MIN_POLLS
                && processWatchStartMs > 0
                && System.currentTimeMillis() - processWatchStartMs > PROCESS_ABSENT_TIMEOUT_MS) {
            String seen = lastProcessDiag != null ? lastProcessDiag : "?";
            Log.e(TAG, "No game process for " + PROCESS_ABSENT_TIMEOUT_MS + "ms — only: " + seen);
            failCurrentRun("игра не запустилась: Wine не создал процесс игры (видит только: " + seen + ")");
            startCooldownThenLaunch();
            return;
        }
        // 2б. игра стартовала, но процесс исчез — падение при загрузке
        if (processSawGame && processEmptyStreak >= PROCESS_EMPTY_POLLS_FATAL) {
            Log.e(TAG, "Game process disappeared — aborting run");
            failCurrentRun("процесс игры завершился во время загрузки");
            startCooldownThenLaunch();
            return;
        }
        // 3. страховка: живой рендер так и не подтвердился, кадров нет.
        //    Если процесс игры точно жив, не убиваем прогон на 60с: тяжёлые
        //    движки (компиляция шейдеров) грузятся дольше. Верхнюю границу
        //    даёт onRenderTimeout (RENDER_TIMEOUT_MS), он же и завершит прогон.
        if (processSawGame) {
            if (renderWaitStartMs > 0 && !processAliveLogged) {
                processAliveLogged = true;
                Log.d(TAG, "Game process alive, waiting for frames up to RENDER_TIMEOUT_MS");
            }
            return;
        }
        if (renderWaitStartMs > 0
                && liveStreak < LIVE_FPS_STREAK_REQUIRED
                && System.currentTimeMillis() - renderWaitStartMs > EARLY_ZERO_FPS_MS) {
            Log.e(TAG, "No frames for " + EARLY_ZERO_FPS_MS + "ms — aborting run");
            failCurrentRun("нет кадров " + (EARLY_ZERO_FPS_MS / 1000) + "с (игра не запустилась?)");
            startCooldownThenLaunch();
        }
    }
    /**
     * Таймауты ниже «поколенческие»: они запоминают номер прогона, для которого
     * были поставлены, и молча выходят, если прогон уже сменился (runSeq) или уже
     * признан неудачным (runFailed). Это надёжнее, чем removeCallbacks(method ref):
     * захватывающий method reference создаёт новый объект при каждом вычислении,
     * поэтому removeCallbacks(this::onRenderTimeout) физически не может снять
     * ранее поставленный колбэк.
     */
    private void onLaunchTimeout(int seq) {
        if (seq != runSeq || runFailed) return;
        if (!SessionState.isRunning || runStarted) return;
        Log.e(TAG, "Launch timeout — game window never appeared");
        failCurrentRun("игра не запустилась");
        startCooldownThenLaunch();
    }
    private void onRenderTimeout(int seq) {
        if (seq != runSeq || runFailed) return;
        if (!SessionState.isRunning || SessionState.phase != Phase.AWAIT_RENDER) return;
        Log.e(TAG, "Render timeout — no live FPS detected");
        failCurrentRun("нет живого рендера (HUD?)");
        startCooldownThenLaunch();
    }
    private void pollForLiveRendering() {
        handler.postDelayed(() -> {
            if (!SessionState.isRunning || SessionState.phase != Phase.AWAIT_RENDER) return;
            if (runFailed) return;
            // Сначала дешёвая проверка срыва: если Wine показал диалог ошибки,
            // незачем ждать RENDER_TIMEOUT_MS.
            abortIfStartupFailed(runSeq);
            if (runFailed) return;
            float fps = frameRating != null ? frameRating.getLastFps() : 0f;
            if (fps >= LIVE_FPS_THRESHOLD) {
                liveStreak++;
                if (liveStreak >= LIVE_FPS_STREAK_REQUIRED) {
                    // Снимать onRenderTimeout через removeCallbacks бессмысленно (см. комментарий
                    // выше): он сам выйдет, потому что фаза уже не AWAIT_RENDER.
                    long loadMs = System.currentTimeMillis() - launchStartMs;
                    Log.d(TAG, "Live rendering confirmed after " + loadMs + "ms");
                    startWarmup();
                    return;
                }
            } else {
                liveStreak = 0;
            }
            pollForLiveRendering();
        }, 1000);
    }

    private void startWarmup() {
        // Если для игры есть файл событийных шагов — он заменяет весь конвейер
        // «прогрев -> макрос -> Esc -> загрузка мира -> прыжки -> ходьба -> поворот».
        // Таймерные фазы при этом не запускаются вовсе.
        File pixelsSteps = pixelStepsFile();
        if (PixelScenario.available(pixelsSteps)) {
            startPixelScenario(pixelsSteps);
            return;
        }

        SessionState.phase = Phase.WARMUP;
        runPhaseProgress("Прогрев " + (scenario.warmupMs / 1000) + "с…",
                scenario.warmupMs, this::executeMacro);
    }

    // =====================================================================
    //  Событийный (пиксельный) сценарий
    // =====================================================================

    /**
     * Файл шагов для текущей игры. Порядок поиска:
     *   1) pixels-<gameKey>.txt          (например pixels-Crysis3-2.txt)
     *   2) pixels-<имя ярлыка>.txt       (например pixels-Crysis3.txt)
     *   3) pixels-default.txt            (общий — применять осознанно!)
     *
     * Сценарии конкретной игры проверяются раньше общего: иначе один и тот же
     * набор маркеров применялся бы ко всем играм и ломал их запуск.
     */
    private File pixelStepsFile() {
        File dir = new File(STATE_DIR);
        File perGame = new File(dir, "pixels-" + SessionState.gameKey + ".txt");
        if (perGame.isFile() && perGame.length() > 0) return perGame;

        if (shortcut != null && shortcut.name != null && !shortcut.name.isEmpty()) {
            File byName = new File(dir, "pixels-" + shortcut.name + ".txt");
            if (byName.isFile() && byName.length() > 0) return byName;
            File byNameLower = new File(dir, "pixels-"
                    + shortcut.name.toLowerCase(Locale.ROOT) + ".txt");
            if (byNameLower.isFile() && byNameLower.length() > 0) return byNameLower;
        }

        File generic = new File(dir, "pixels-default.txt");
        if (generic.isFile() && generic.length() > 0) return generic;
        return null;
    }

    private void startPixelScenario(File stepsFile) {
        // Предыдущий экземпляр (если остался от старой Activity) гасим: два
        // сценария одновременно жали бы клавиши. Шаги идемпотентны, поэтому
        // перезапуск с начала безопасен.
        if (pixelScenario != null) {
            Log.d(TAG, "Cancelling previous pixel scenario instance");
            pixelScenario.cancel();
            pixelScenario = null;
        }
        SessionState.phase = Phase.SCENARIO;
        pixelScenarioActive = true;
        updateStatus("Сценарий по событиям экрана…", -1f);
        Log.d(TAG, "Pixel scenario from " + stepsFile.getAbsolutePath());

        PixelScenario.Host host = new PixelScenario.Host() {
            @Override public int getScreenWidth() {
                XServer xs = obtainXServer();
                return xs != null ? xs.screenInfo.width : 0;
            }
            @Override public int getScreenHeight() {
                XServer xs = obtainXServer();
                return xs != null ? xs.screenInfo.height : 0;
            }
            @Override public android.view.SurfaceView getRenderSurface() {
                XServerDisplayActivity act = asActivity();
                return act != null ? act.getXServerView() : null;
            }
            @Override public void injectKey(int keyCode, long holdMs) {
                XServerDisplayActivity act = asActivity();
                if (act != null) act.tunerKeyHold(keyCode, holdMs);
            }
            @Override public void injectTapAt(float nx, float ny) {
                XServer xs = obtainXServer();
                if (xs == null || touchpadView == null) return;
                // Доли считаются от ИГРОВОГО ОКНА, а не от всего X-экрана:
                // иначе на окне 1024x768 в 1280x800 тап уедет.
                int[] wr = currentGameWindowRect();
                int baseX = 0, baseY = 0, baseW = xs.screenInfo.width, baseH = xs.screenInfo.height;
                if (wr != null && wr[2] > 0 && wr[3] > 0) {
                    baseX = wr[0]; baseY = wr[1]; baseW = wr[2]; baseH = wr[3];
                }
                int x = baseX + (int) (nx * baseW);
                int y = baseY + (int) (ny * baseH);
                touchpadView.injectTapAtXServer(x, y, 80);
            }
            @Override public float currentFps() {
                return frameRating != null ? frameRating.getLastFps() : 0f;
            }
            @Override public boolean isSessionRunning() {
                // Только «свой» экземпляр AutoTuner: после recreate() старый
                // сценарий должен сам прекратиться, иначе он продолжил бы жать
                // клавиши через уже уничтоженную Activity.
                return SessionState.isRunning && SessionState.active == AutoTuner.this;
            }
            @Override public void requestManualTap(String prompt) {
                XServerDisplayActivity act = asActivity();
                if (act == null) return;
                // Крупная надпись + явный режим ожидания тапа. Игрок должен
                // понимать, что от него хотят: «нажмите на кнопку Да».
                act.showTunerBanner("👆 " + prompt, 30000);
                act.setManualTapPrompt(prompt);
            }
            @Override public void cancelManualTap() {
                XServerDisplayActivity act = asActivity();
                if (act != null) act.clearManualTapPrompt();
            }
            @Override public float[] loadLearnedTap(String key) {
                return readLearnedTap(key);
            }
            @Override public void saveLearnedTap(String key, float nx, float ny) {
                writeLearnedTap(key, nx, ny);
            }
            @Override public int[] gameWindowRect() {
                return currentGameWindowRect();
            }
        };
        pixelScenario = new PixelScenario(host, PixelScenario.load(stepsFile),
                (ok, message) -> onPixelScenarioDone(ok, message));
        pixelScenario.start();
    }

    // =====================================================================
    //  Выученные тапы (ручной режим обучения кнопкам)
    //
    //  Файл learned-<gameKey>.txt, строки вида:  key=nx,ny
    //  Координаты — в ДОЛЯХ экрана игры, поэтому переживают смену
    //  разрешения контейнера и переносятся на следующие прогоны.
    // =====================================================================
    private File learnedTapsFile() {
        ensureStateDir();
        return new File(STATE_DIR, "learned-" + SessionState.gameKey + ".txt");
    }
    /** Прочитать выученную координату. null — ещё не обучали. */
    private float[] readLearnedTap(String key) {
        if (key == null || key.isEmpty()) return null;
        File f = learnedTapsFile();
        if (!f.isFile()) return null;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                if (!line.substring(0, eq).trim().equals(key)) continue;
                String[] xy = line.substring(eq + 1).split(",");
                if (xy.length != 2) continue;
                float nx = Float.parseFloat(xy[0].trim());
                float ny = Float.parseFloat(xy[1].trim());
                Log.d(TAG, "Learned tap " + key + " = " + nx + "," + ny);
                return new float[]{nx, ny};
            }
        } catch (Throwable t) {
            Log.w(TAG, "readLearnedTap failed: " + t);
        }
        return null;
    }
    /** Записать (или обновить) выученную координату. */
    private void writeLearnedTap(String key, float nx, float ny) {
        if (key == null || key.isEmpty()) return;
        File f = learnedTapsFile();
        // перечитываем и перезаписываем целиком — так проще обновлять
        StringBuilder sb = new StringBuilder();
        sb.append("# AutoTuner: выученные кнопки для ").append(SessionState.gameKey).append('\n');
        sb.append("# формат: key=nx,ny   (доли экрана игры 0..1)\n");
        boolean replaced = false;
        if (f.isFile()) {
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = r.readLine()) != null) {
                    String t = line.trim();
                    if (t.isEmpty() || t.startsWith("#")) continue;
                    int eq = t.indexOf('=');
                    if (eq > 0 && t.substring(0, eq).trim().equals(key)) {
                        sb.append(key).append('=').append(nx).append(',').append(ny).append('\n');
                        replaced = true;
                    } else {
                        sb.append(t).append('\n');
                    }
                }
            } catch (Throwable ignored) { }
        }
        if (!replaced) sb.append(key).append('=').append(nx).append(',').append(ny).append('\n');
        try (FileWriter w = new FileWriter(f, false)) {
            w.write(sb.toString());
            Log.d(TAG, "Learned tap saved: " + key + "=" + nx + "," + ny + " -> " + f.getName());
        } catch (Throwable t) {
            Log.e(TAG, "writeLearnedTap failed", t);
        }
    }
    private void onPixelScenarioDone(boolean ok, String message) {
        pixelScenarioActive = false;
        pixelScenario = null;
        if (!SessionState.isRunning) return;
        if (!ok) {
            Log.w(TAG, "Pixel scenario failed: " + message);
            failCurrentRun("сценарий: " + message);
            startCooldownThenLaunch();
            return;
        }
        // Сценарий довёл до игры, но замерять сразу нельзя: картинка статична
        // (стоим в начале уровня), FPS в покое ничего не говорит о нагрузке.
        // Поэтому дальше — как в прежнем конвейере: пауза на стабилизацию и
        // создание нагрузки (прыжки -> ходьба -> поворот), и только потом замер.
        Log.d(TAG, "Pixel scenario done — stabilization then load phases");
        XServerDisplayActivity actOk = asActivity();
        if (actOk != null) actOk.showTunerBanner("✔ Управление получено", 2500);
        startPostScenarioLoad();
    }

    /** Пауза после входа в игру: дать шейдерам/потокам устаканиться. */
    private static final long SETTLE_AFTER_ENTRY_MS = 5000;

    private void startPostScenarioLoad() {
        SessionState.phase = Phase.SCENARIO;
        runPhaseProgress("Стабилизация " + (SETTLE_AFTER_ENTRY_MS / 1000) + "с…",
                SETTLE_AFTER_ENTRY_MS, this::doJumps);
    }

    /**
     * Выполняет фазу длительностью durationMs: сразу дёргает следующий шаг через
     * durationMs и всё это время тикает в статус-строке, чтобы было видно, что
     * сессия жива. Шаг запускается ровно один раз (guard), даже если recreate()
     * случится посреди фазы.
     */
    private void runPhaseProgress(String text, long durationMs, Runnable next) {
        if (durationMs < 0) durationMs = 0;
        final long total = durationMs;
        final long phaseStart = System.currentTimeMillis();
        final Runnable step = next;

        // Один запуск следующего шага: и по таймеру, и по факту «время уже вышло».
        final boolean[] fired = new boolean[]{false};
        final Runnable fireOnce = () -> {
            if (fired[0]) return;
            fired[0] = true;
            if (!SessionState.isRunning) return;
            try {
                step.run();
            } catch (Throwable t) {
                Log.e(TAG, "Phase continuation failed", t);
                failCurrentRun("сбой фазы: " + t);
                startCooldownThenLaunch();
            }
        };

        updateStatus(text, 0f);
        handler.postDelayed(fireOnce, total);

        final Runnable[] ticker = new Runnable[1];
        ticker[0] = () -> {
            if (fired[0] || !SessionState.isRunning) return;
            long elapsed = System.currentTimeMillis() - phaseStart;
            if (elapsed >= total) {
                fireOnce.run();
                return;
            }
            updateStatus(text, total > 0 ? (float) elapsed / (float) total : 1f);
            handler.postDelayed(ticker[0], PHASE_TICK_MS);
        };
        handler.postDelayed(ticker[0], PHASE_TICK_MS);
    }

    // --------------------------- макрос ---------------------------

    private void executeMacro() {
        SessionState.phase = Phase.SCENARIO;
        updateStatus("Выполняю макрос…", -1f);

        File file = scenario.macroFile();
        if (file == null || !file.exists() || file.length() == 0) {
            Log.w(TAG, "Macro missing: " + (file != null ? file.getAbsolutePath() : "null"));
            skipIntro();
            return;
        }

        long totalDelay = 0;
        int stepCount = 0;
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                String[] parts = line.split(",");
                if (parts.length < 3) continue;
                final int x;
                final int y;
                final long delay;
                try {
                    x = Integer.parseInt(parts[0].trim());
                    y = Integer.parseInt(parts[1].trim());
                    delay = Long.parseLong(parts[2].trim());
                } catch (NumberFormatException e) {
                    Log.e(TAG, "Parse error: " + line, e);
                    continue;
                }
                final int step = ++stepCount;
                handler.postDelayed(() -> {
                    Log.d(TAG, "Tap " + step + ": " + x + "," + y);
                    if (touchpadView != null) touchpadView.injectTapAtXServer(x, y, 80);
                }, totalDelay);
                totalDelay += delay;
            }
        } catch (Exception e) {
            Log.e(TAG, "Macro error", e);
        }

        if (stepCount == 0) {
            skipIntro();
            return;
        }
        handler.postDelayed(this::skipIntro, totalDelay + scenario.macroToEscMs);
    }

    // --------------------------- сценарий ---------------------------

    private void skipIntro() {
        Log.d(TAG, "Skipping intro: Esc x2");
        XServerDisplayActivity act = asActivity();
        if (act != null) {
            act.tunerInjectEsc();
            handler.postDelayed(act::tunerInjectEsc, 1000);
        }
        runPhaseProgress("Пропускаю заставку, жду загрузку мира…",
                scenario.worldLoadMs, this::doJumps);
    }

    private void doJumps() {
        XServerDisplayActivity act = asActivity();
        if (act == null) { startMeasurement(); return; }

        for (int j = 0; j < scenario.jumpCount; j++) {
            final long delay = j * scenario.jumpIntervalMs;
            handler.postDelayed(() -> act.tunerKeyHold(KeyEvent.KEYCODE_SPACE, 150), delay);
        }
        runPhaseProgress("Прыжки на месте…",
                scenario.jumpCount * scenario.jumpIntervalMs, this::doWalk);
    }

    private void doWalk() {
        XServerDisplayActivity act = asActivity();
        if (act == null) { startMeasurement(); return; }

        act.tunerKeyHold(KeyEvent.KEYCODE_W, scenario.walkMs);
        // E закрывает обучающие всплывашки
        for (long t : new long[]{3000, 5000}) {
            handler.postDelayed(() -> act.tunerKeyHold(KeyEvent.KEYCODE_E, 100), t);
        }
        runPhaseProgress("Иду вперёд…", scenario.walkMs, this::doRotate);
    }

    private void doRotate() {
        XServerDisplayActivity act = asActivity();
        if (act == null) { startMeasurement(); return; }

        act.tunerRotate(scenario.rotateMs);
        runPhaseProgress("Поворот обзора…", scenario.rotateMs, this::startMeasurement);
    }

    // --------------------------- замер ---------------------------

    private void startMeasurement() {
        SessionState.phase = Phase.MEASURE;
        Log.d(TAG, "Measuring FPS (" + (scenario.measureMs / 1000) + "s)…");

        sumFps = 0;
        fpsCount = 0;
        worstFps = Float.MAX_VALUE;
        sumSqFps = 0;
        measureStart = System.currentTimeMillis();

        // Эталон температуры: снимаем в начале ПЕРВОГО замера и потом
        // требуем, чтобы перед каждым следующим прогоном CPU остыл обратно
        // к этому уровню. Фиксированный порог (80 °C) неточен: если сессия
        // началась на уже тёплом устройстве, она и должна идти на тёплом —
        // сравнивать прогоны с разной температурой нельзя.
        if (SessionState.index == 0 && SessionState.refTempC <= 0f) {
            float t0 = readMaxCpuTempC();
            if (t0 > 0f) {
                SessionState.refTempC = t0;
                Log.d(TAG, String.format(Locale.US,
                        "Эталон температуры CPU: %.1f°C (начало первого замера)", t0));
            }
        }

        if (frameRating != null) frameRating.startTunerDisplay();

        // Крупный баннер по центру: видно глазами, что замер начался ИМЕННО сейчас.
        // Если баннер появился на статичном экране загрузки — значит управление
        // ещё не передано и цифры недействительны.
        XServerDisplayActivity act0 = asActivity();
        if (act0 != null) {
            act0.showTunerBanner("▶ ЗАМЕР " + (scenario.measureMs / 1000) + "с", 4000);
        }

        // Замер без движения бессмыслен: статичная картинка даёт «покойный» FPS,
        // одинаковый для всех кандидатов. Поэтому во время замера держим нагрузку:
        // постоянный поворот обзора + периодические прыжки + короткие шаги вперёд.
        startMeasureLoad();

        handler.post(this::tickMeasurement);
    }

    // =====================================================================
    //  Нагрузка во время замера
    // =====================================================================

    /** Поворот обзора идёт всё время замера: tunerRotate сам себя останавливает. */
    private void startMeasureLoad() {
        XServerDisplayActivity act = asActivity();
        if (act == null) return;
        measureLoadActive = true;
        act.tunerRotate(scenario.measureMs);
        handler.postDelayed(this::measureLoadTick, MEASURE_LOAD_INTERVAL_MS);
    }

    /** Периодические прыжки и шаги: картинка всё время меняется. */
    private void measureLoadTick() {
        if (!measureLoadActive) return;
        if (!SessionState.isRunning || SessionState.phase != Phase.MEASURE) return;
        XServerDisplayActivity act = asActivity();
        if (act == null) return;

        measureLoadStep++;
        // Каждые 4 с — прыжок, каждый второй — короткий шаг вперёд.
        act.tunerKeyHold(KeyEvent.KEYCODE_SPACE, 150);
        if (measureLoadStep % 2 == 0) {
            act.tunerKeyHold(KeyEvent.KEYCODE_W, 1200);
        }
        handler.postDelayed(this::measureLoadTick, MEASURE_LOAD_INTERVAL_MS);
    }

    private void stopMeasureLoad() {
        measureLoadActive = false;
    }

    /**
     * Один тик замера. Вынесен отдельно, потому что после recreate() нужно
     * продолжить уже начатый замер, а локальный Runnable из startMeasurement()
     * к тому моменту потерян вместе со старым Handler.
     */
    private void tickMeasurement() {
        if (!SessionState.isRunning || SessionState.phase != Phase.MEASURE) return;

        long elapsed = System.currentTimeMillis() - measureStart;
        float fps = frameRating != null ? frameRating.getLastFps() : 0f;

        // первые 2 секунды — стабилизация после смены сцены, в статистику не берём
        boolean settling = elapsed < 2000;
        if (fps > 0 && !settling) {
            if (frameRating != null) frameRating.pushTunerSample(fps);
            sumFps += fps;
            sumSqFps += fps * fps;
            if (fps < worstFps) worstFps = fps;
            fpsCount++;
        }

        float avg = fpsCount > 0 ? sumFps / fpsCount : 0f;
        updateStatus(String.format(Locale.US, "Замер: %.1f FPS (%dс, n=%d)",
                        avg, elapsed / 1000, fpsCount),
                Math.min(1f, elapsed / (float) scenario.measureMs));

        if (elapsed >= scenario.measureMs) {
            finishMeasurement();
        } else {
            handler.postDelayed(this::tickMeasurement, SAMPLE_INTERVAL_MS);
        }
    }

    private void finishMeasurement() {
        stopMeasureLoad();
        Candidate c = SessionState.plan.get(SessionState.index);
        RunResult r = new RunResult(c.id, c.label, new LinkedHashMap<>(c.values));

        if (fpsCount < 5) {
            r.failed = true;
            r.failReason = "мало сэмплов (" + fpsCount + ")";
            r.samples = fpsCount;
            Log.w(TAG, "Too few samples: " + fpsCount);
        } else {
            r.avgFps = sumFps / fpsCount;
            r.worstFps = worstFps == Float.MAX_VALUE ? 0f : worstFps;
            float mean = r.avgFps;
            float variance = Math.max(0f, (sumSqFps / fpsCount) - mean * mean);
            r.stdev = (float) Math.sqrt(variance);
            r.samples = fpsCount;
            r.loadMs = renderWaitStartMs > 0 ? (renderWaitStartMs - launchStartMs) : -1;
        }
        r.baseline = SessionState.index == 0;
        // Температура в конце замера — чтобы потом проверить, что все прогоны
        // действительно шли при сопоставимом нагреве.
        r.tempC = readMaxCpuTempC();
        if (frameRating != null) frameRating.finishTunerDisplay(r.avgFps);
        SessionState.results.add(r);
        Log.d(TAG, String.format(Locale.US,
                "RESULT %s: avg=%.1f worst=%.1f sd=%.1f n=%d temp=%.1f failed=%s %s",
                r.label, r.avgFps, r.worstFps, r.stdev, r.samples, r.tempC, r.failed,
                r.failReason != null ? r.failReason : ""));

        SessionState.index++;

        // после первичного сканирования добавляем комбинированного кандидата
        maybeAddConfirmationCandidates();

        saveResults();
        updateStatus("готово", -1f);
        SessionState.phase = Phase.LAUNCHING;
        // Пауза на остывание. Устройство греется: на Crysis3 после двух прогонов
        // CPU был 99.6 °C, и все последующие результаты падали на ~35 % —
        // сравнивать их с первыми нельзя. Ждём, пока температура вернётся к той,
        // что была в начале первого замера (эталон SessionState.refTempC).
        startCooldownThenLaunch();
    }

    // =====================================================================
    //  Остывание устройства между прогонами
    //
    //  Эталон — температура CPU в начале ПЕРВОГО замера (SessionState.refTempC).
    //  Перед каждым следующим прогоном ждём, пока температура не вернётся к
    //  эталону (допуск COOLDOWN_TOLERANCE_C). Так прогоны сравниваются при
    //  одинаковом тепловом состоянии, а не «кто раньше успел».
    // =====================================================================
    /** Допуск к эталону: в пределах этого считаем, что остыли. */
    private static final float COOLDOWN_TOLERANCE_C = 2f;
    /** Максимальное ожидание остывания, чтобы сессия не зависла. */
    private static final long COOLDOWN_MAX_MS = 300000;
    /** Шаг опроса температуры. */
    private static final long COOLDOWN_POLL_MS = 5000;

    /**
     * Ждём остывания до эталона, потом запускаем следующий кандидат.
     * Температура опрашивается периодически — ждать «слепым» таймером
     * бессмысленно: скорость остывания зависит от нагрузки и корпуса.
     */
    private void startCooldownThenLaunch() {
        if (!SessionState.isRunning) return;
        if (SessionState.index >= SessionState.plan.size()) {
            applyCandidateAndLaunch();
            return;
        }
        float ref = SessionState.refTempC;
        float now = readMaxCpuTempC();
        if (ref <= 0f || now <= 0f || now <= ref + COOLDOWN_TOLERANCE_C) {
            // Эталона нет (термометр недоступен) либо уже остыли.
            handler.postDelayed(this::applyCandidateAndLaunch, 3000);
            return;
        }
        Log.d(TAG, String.format(Locale.US,
                "Cooldown: CPU %.1f°C, эталон %.1f°C — ждём остывания", now, ref));
        updateStatus(String.format(Locale.US, "остывание %.1f→%.1f°C", now, ref), -1f);
        XServerDisplayActivity act = asActivity();
        if (act != null) {
            act.showTunerBanner(String.format(Locale.US,
                    "⏸ Остывание: %.0f°C → %.0f°C", now, ref), 6000);
        }
        cooldownWaitStartMs = System.currentTimeMillis();
        handler.postDelayed(this::cooldownTick, COOLDOWN_POLL_MS);
    }

    private static long cooldownWaitStartMs;

    /** Периодическая проверка: остыло — запускаем, нет — ждём дальше. */
    private void cooldownTick() {
        if (!SessionState.isRunning) return;
        float ref = SessionState.refTempC;
        float now = readMaxCpuTempC();
        long waited = cooldownWaitStartMs > 0
                ? System.currentTimeMillis() - cooldownWaitStartMs : 0;
        boolean cooled = ref <= 0f || now <= 0f || now <= ref + COOLDOWN_TOLERANCE_C;
        if (cooled || waited >= COOLDOWN_MAX_MS) {
            if (!cooled) {
                Log.w(TAG, String.format(Locale.US,
                        "Cooldown: не дождались (%.1f°C > эталона %.1f°C), продолжаем по таймауту",
                        now, ref));
            } else {
                Log.d(TAG, String.format(Locale.US,
                        "Cooldown: остыло до %.1f°C (эталон %.1f°C) за %dс",
                        now, ref, waited / 1000));
            }
            cooldownWaitStartMs = 0;
            XServerDisplayActivity act = asActivity();
            if (act != null) act.showTunerBanner("▶ Старт следующего теста", 2500);
            handler.postDelayed(this::applyCandidateAndLaunch, 1500);
            return;
        }
        Log.d(TAG, String.format(Locale.US,
                "Cooldown: %.1f°C (эталон %.1f°C), ждём %dс", now, ref, waited / 1000));
        updateStatus(String.format(Locale.US, "остывание %.1f→%.1f°C", now, ref), -1f);
        handler.postDelayed(this::cooldownTick, COOLDOWN_POLL_MS);
    }

    /** Максимальная температура CPU в °C из thermal_zone (0 = не прочиталось). */
    private float readMaxCpuTempC() {
        try {
            File dir = new File("/sys/class/thermal");
            File[] zones = dir.listFiles();
            if (zones == null) return 0f;
            float max = 0f;
            for (File z : zones) {
                if (!z.getName().startsWith("thermal_zone")) continue;
                File type = new File(z, "type");
                File temp = new File(z, "temp");
                if (!type.isFile() || !temp.isFile()) continue;
                String t = readShortFile(type);
                // интересуют только CPU-зоны: cpu / soc / cluster / tsens
                if (t == null) continue;
                String low = t.toLowerCase(Locale.ROOT);
                if (!(low.contains("cpu") || low.contains("soc") || low.contains("cluster")
                        || low.contains("tsens") || low.contains("apc"))) continue;
                String v = readShortFile(temp);
                if (v == null) continue;
                float c = Float.parseFloat(v.trim()) / 1000f;
                if (c > max) max = c;
            }
            return max;
        } catch (Throwable t) {
            return 0f;
        }
    }
    private static String readShortFile(File f) {
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line = r.readLine();
            return line != null ? line.trim() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private void failCurrentRun(String reason) {
        if (runFailed) return; // второй таймаут по тому же прогону игнорируем
        if (SessionState.index >= SessionState.plan.size()) return;
        stopMeasureLoad();
        runFailed = true;
        Candidate c = SessionState.plan.get(SessionState.index);
        RunResult r = new RunResult(c.id, c.label, new LinkedHashMap<>(c.values));
        r.failed = true;
        r.failReason = reason;
        r.baseline = SessionState.index == 0;
        SessionState.results.add(r);
        Log.e(TAG, "RUN FAILED " + r.label + ": " + reason);
        SessionState.index++;
        maybeAddConfirmationCandidates();
        saveResults();
    }

    /**
     * Умный отбор: вместо полного перебора всех сочетаний
     * берём лучшее значение по каждой оси и проверяем одну сборку из них.
     */
    private void maybeAddConfirmationCandidates() {
        // Комбинация добавляется РОВНО ОДИН РАЗ. Раньше здесь была эвристика по
        // размеру плана (>= activeAxes()*4+3), но план растёт медленнее порога,
        // и combined/combined_confirm дописывались после каждого прогона —
        // отсюда 4 дубля и 10-12 «тестов» вместо 7.
        if (combinationAdded) return;
        // добавляем только один раз, когда пройдены все изолированные прогоны
        if (SessionState.results.size() < SessionState.plan.size()) return;

        RunResult baseline = baselineResult();
        if (baseline == null || !baseline.valid()) {
            Log.w(TAG, "No valid baseline — skipping combination stage");
            return;
        }

        Map<String, String> best = new LinkedHashMap<>(SessionState.baselineValues);

        for (String axis : activeAxes()) {
            RunResult bestForAxis = null;
            for (RunResult r : SessionState.results) {
                if (r.failed || r.baseline) continue;
                if (!r.candidateId.startsWith(axis + "=")) continue;
                if (bestForAxis == null || r.avgFps > bestForAxis.avgFps) bestForAxis = r;
            }
            if (bestForAxis == null) continue;
            // берём ось, только если она реально дала прирост над baseline
            if (bestForAxis.avgFps > baseline.avgFps * (1f + MIN_GAIN_PCT / 100f)) {
                for (Map.Entry<String, String> e : bestForAxis.values.entrySet()) {
                    if (!e.getKey().equals(axis)) continue;
                    if (!e.getValue().equals(SessionState.baselineValues.get(axis))) {
                        best.put(axis, e.getValue());
                    }
                }
            }
        }

        boolean changed = false;
        for (Map.Entry<String, String> e : best.entrySet()) {
            if (!e.getValue().equals(SessionState.baselineValues.get(e.getKey()))) {
                changed = true;
                break;
            }
        }
        if (!changed) {
            Log.d(TAG, "No axis beat baseline — combination stage skipped");
            return;
        }

        // Если изменилась ровно одна ось, «комбинация» — это тот же самый кандидат,
        // который уже прогонялся. Гнать его ещё два раза бессмысленно, а главное —
        // он попадал в ту же группу медианы и портил лучший результат
        // (Crysis3: 63.6 → медиана [63.6, 41.0, 42.4] = 42.4).
        int changedAxes = 0;
        for (Map.Entry<String, String> e : best.entrySet()) {
            if (!e.getValue().equals(SessionState.baselineValues.get(e.getKey()))) changedAxes++;
        }
        if (changedAxes <= 1) {
            Log.d(TAG, "Combination equals single-axis candidate — skipped (axes=" + changedAxes + ")");
            combinationAdded = true;
            return;
        }

        combinationAdded = true;
        Candidate combined = new Candidate("combined", "Комбинация лидеров", best);
        SessionState.plan.add(combined);
        // и один повтор для проверки стабильности
        SessionState.plan.add(new Candidate("combined_confirm", "Комбинация (повтор)", 
                new LinkedHashMap<>(best)));
        Log.d(TAG, "Added combination candidate: " + best);
    }

    private RunResult baselineResult() {
        for (RunResult r : SessionState.results) if (r.baseline) return r;
        return null;
    }

    // =====================================================================
    //  Финал
    // =====================================================================

    private void finishTuning() {
        SessionState.phase = Phase.DONE;
        SessionState.isRunning = false;

        RunResult baseline = baselineResult();

        // медиана по повторным прогонам одинаковой конфигурации
        Map<String, List<RunResult>> groups = new LinkedHashMap<>();
        for (RunResult r : SessionState.results) {
            if (!r.valid()) continue;
            String key = valuesKey(r.values);
            List<RunResult> list = groups.get(key);
            if (list == null) { list = new ArrayList<>(); groups.put(key, list); }
            list.add(r);
        }

        RunResult best = null;
        for (List<RunResult> group : groups.values()) {
            if (group.isEmpty()) continue;
            RunResult rep = medianOf(group);
            if (best == null || rep.avgFps > best.avgFps) best = rep;
        }

        String verdict;
        if (best == null) {
            verdict = "Нет валидных прогонов — настройки не изменены";
            Log.e(TAG, verdict);
        } else if (baseline == null || !baseline.valid()) {
            verdict = "Нет baseline — оставляю текущие настройки";
            Log.e(TAG, verdict);
        } else if (valuesKey(best.values).equals(valuesKey(baseline.values))) {
            verdict = String.format(Locale.US,
                    "Текущие настройки уже лучшие (%.1f FPS)", baseline.avgFps);
            // ОБЯЗАТЕЛЬНЫЙ откат: последним в план применялся другой кандидат,
            // и без этого вызова его значения оставались в ярлыке навсегда
            // (проверено на Crysis3: fexcore=PERFORMANCE затёр INTERMEDIATE).
            applyValues(baseline.values);
        } else {
            float gain = (best.avgFps - baseline.avgFps) / Math.max(1f, baseline.avgFps) * 100f;
            boolean worstOk = best.worstFps >= baseline.worstFps * (1f - MAX_WORST_DROP_PCT / 100f);
            if (gain >= MIN_GAIN_PCT && worstOk) {
                verdict = String.format(Locale.US,
                        "Принято: +%.1f%% (%.1f → %.1f FPS)",
                        gain, baseline.avgFps, best.avgFps);
                applyValues(best.values);
            } else if (gain >= MIN_GAIN_PCT) {
                verdict = String.format(Locale.US,
                        "Отклонено: средний выше на %.1f%%, но худшее окно хуже на >%.0f%%",
                        gain, MAX_WORST_DROP_PCT);
                applyValues(baseline.values);
            } else {
                verdict = String.format(Locale.US,
                        "Прирост %.1f%% ниже порога %.0f%% — оставляю как было", gain, MIN_GAIN_PCT);
                applyValues(baseline.values);
            }
        }

        Log.d(TAG, "=== SESSION DONE === " + verdict);
        Toast.makeText(appContext, verdict, Toast.LENGTH_LONG).show();
        updateStatus(verdict, -1f);

        saveResults();

        XServerDisplayActivity act = asActivity();
        if (act != null) handler.postDelayed(act::closeAfterTuner, 4000);
    }

    private void applyValues(Map<String, String> values) {
        for (Map.Entry<String, String> e : values.entrySet()) {
            axisWrite(e.getKey(), e.getValue());
        }
        saveAll();
        Log.d(TAG, "Applied: " + values);
    }

    private void abortSession(String reason) {
        Log.e(TAG, "ABORT: " + reason);
        SessionState.isRunning = false;
        SessionState.phase = Phase.IDLE;
        handler.removeCallbacksAndMessages(null);
        cancelPixelScenario();
        stopProcessWatch();
        applyValues(SessionState.baselineValues);
        Toast.makeText(appContext, "Автонастройка прервана: " + reason, Toast.LENGTH_LONG).show();
        XServerDisplayActivity act = asActivity();
        if (act != null) act.closeAfterTuner();
    }

    private static String valuesKey(Map<String, String> values) {
        StringBuilder sb = new StringBuilder();
        List<String> keys = new ArrayList<>(values.keySet());
        Collections.sort(keys);
        for (String k : keys) sb.append(k).append('=').append(values.get(k)).append(';');
        return sb.toString();
    }

    private static RunResult medianOf(List<RunResult> group) {
        if (group.size() == 1) return group.get(0);
        List<RunResult> sorted = new ArrayList<>(group);
        Collections.sort(sorted, (a, b) -> Float.compare(a.avgFps, b.avgFps));
        return sorted.get(sorted.size() / 2);
    }

    // =====================================================================
    //  Персист результатов
    // =====================================================================

    private void ensureStateDir() {
        File dir = new File(STATE_DIR);
        if (!dir.exists() && !dir.mkdirs()) Log.w(TAG, "Cannot create " + STATE_DIR);
    }

    private void saveResults() {
        try {
            ensureStateDir();
            JSONObject root = new JSONObject();
            root.put("game", SessionState.gameKey);
            root.put("containerId", container.id);
            root.put("timestamp", System.currentTimeMillis());
            root.put("arm64ec", isArm64EC());
            root.put("phase", SessionState.phase.name());

            JSONArray arr = new JSONArray();
            for (RunResult r : SessionState.results) {
                JSONObject o = new JSONObject();
                o.put("candidate", r.candidateId);
                o.put("label", r.label);
                o.put("avgFps", r.avgFps);
                o.put("worstFps", r.worstFps);
                o.put("stdev", r.stdev);
                o.put("samples", r.samples);
                o.put("loadMs", r.loadMs);
                o.put("failed", r.failed);
                o.put("baseline", r.baseline);
                o.put("tempC", r.tempC);
                if (r.failReason != null) o.put("reason", r.failReason);
                JSONObject v = new JSONObject();
                for (Map.Entry<String, String> e : r.values.entrySet()) v.put(e.getKey(), e.getValue());
                o.put("values", v);
                arr.put(o);
            }
            root.put("runs", arr);

            File out = new File(STATE_DIR, "results-" + SessionState.gameKey + ".json");
            try (FileWriter w = new FileWriter(out, false)) {
                w.write(root.toString(2));
            }
            Log.d(TAG, "Saved " + out.getAbsolutePath());
        } catch (Exception e) {
            Log.e(TAG, "saveResults failed", e);
        }
    }

    // =====================================================================
    //  Интерфейс с Activity
    // =====================================================================

    private void updateStatus(String text, float progress) {
        XServerDisplayActivity act = asActivity();
        if (act != null) act.showTunerStatus(rebuildPanel(text), progress);
    }

    private String rebuildPanel(String stageText) {
        StringBuilder sb = new StringBuilder();
        int total = SessionState.plan.size();

        if (SessionState.isRunning && SessionState.index < total) {
            sb.append("Тест ").append(SessionState.index + 1).append('/').append(total)
              .append(": ").append(SessionState.plan.get(SessionState.index).label).append('\n');
        }

        RunResult baseline = baselineResult();
        if (baseline != null && baseline.valid()) {
            sb.append("□ baseline: ")
              .append(String.format(Locale.US, "%.1f FPS", baseline.avgFps)).append('\n');
        }

        int shown = 0;
        for (RunResult r : SessionState.results) {
            if (r.baseline) continue;
            if (shown >= 5) break;
            shown++;
            if (r.failed) {
                sb.append("✗ ").append(r.label).append(" — ").append(r.failReason).append('\n');
            } else {
                float gain = baseline != null && baseline.valid() && baseline.avgFps > 0
                        ? (r.avgFps - baseline.avgFps) / baseline.avgFps * 100f : 0f;
                sb.append(gain >= 0 ? "✓ " : "· ").append(r.label).append(" — ")
                  .append(String.format(Locale.US, "%.1f (%+.1f%%)", r.avgFps, gain)).append('\n');
            }
        }

        if (!SessionState.isRunning) sb.append(stageText);
        else sb.append(stageText);
        return sb.toString();
    }

    private XServerDisplayActivity asActivity() {
        // Вторая ветка раньше возвращала Context — это не компилировалось.
        // Все вызывающие места уже проверяют результат на null.
        return (context instanceof XServerDisplayActivity) ? (XServerDisplayActivity) context : null;
    }

    private boolean readFlag(String key, boolean fallback) {
        try {
            // ВАЖНО: Activity читает свои флаги из default SharedPreferences
            // (PreferenceManager.getDefaultSharedPreferences), поэтому отдельный
            // файл "autotuner_prefs" давал всегда fallback — оси DXVK/ENV молча выпадали.
            return PreferenceManager.getDefaultSharedPreferences(appContext)
                    .getBoolean(key, fallback);
        } catch (Exception e) {
            return fallback;
        }
    }

    // =====================================================================
    //  Сценарий (тайминги + макрос), с фолбэком на дефолты
    // =====================================================================

    static class Scenario {
        long warmupMs = DEFAULT_WARMUP_MS;
        long macroToEscMs = DEFAULT_MACRO_TO_ESC;
        long worldLoadMs = DEFAULT_WORLD_LOAD_MS;
        long walkMs = DEFAULT_WALK_MS;
        long rotateMs = DEFAULT_ROTATE_MS;
        int jumpCount = DEFAULT_JUMP_COUNT;
        long jumpIntervalMs = DEFAULT_JUMP_INTERVAL;
        long measureMs = DEFAULT_MEASURE_MS;
        String macroPath;

        File macroFile() {
            if (macroPath != null) {
                File f = new File(macroPath);
                if (f.exists()) return f;
            }
            return new File(LEGACY_MACRO);
        }

        static Scenario load(String gameKey) {
            Scenario s = new Scenario();
            File dir = new File(STATE_DIR);
            File perGame = new File(dir, "scenario-" + gameKey + ".json");
            File generic = new File(dir, "scenario-default.json");
            File src = perGame.exists() ? perGame : (generic.exists() ? generic : null);

            if (src != null) {
                try {
                    String json = readAll(src);
                    JSONObject o = new JSONObject(json);
                    s.warmupMs = o.optLong("warmupMs", s.warmupMs);
                    s.macroToEscMs = o.optLong("macroToEscMs", s.macroToEscMs);
                    s.worldLoadMs = o.optLong("worldLoadMs", s.worldLoadMs);
                    s.walkMs = o.optLong("walkMs", s.walkMs);
                    s.rotateMs = o.optLong("rotateMs", s.rotateMs);
                    s.jumpCount = o.optInt("jumpCount", s.jumpCount);
                    s.jumpIntervalMs = o.optLong("jumpIntervalMs", s.jumpIntervalMs);
                    s.measureMs = o.optLong("measureMs", s.measureMs);
                    s.macroPath = o.optString("macroPath", null);
                    if (s.macroPath != null && s.macroPath.isEmpty()) s.macroPath = null;
                    Log.d(TAG, "Scenario loaded from " + src.getName());
                } catch (Exception e) {
                    Log.e(TAG, "scenario parse failed, using defaults", e);
                }
            }

            if (s.macroPath == null) {
                File perGameMacro = new File(dir, "macro-" + gameKey + ".txt");
                if (perGameMacro.exists()) s.macroPath = perGameMacro.getAbsolutePath();
            }
            return s;
        }

        private static String readAll(File f) throws Exception {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            }
            return sb.toString();
        }
    }

    // =====================================================================
    //  Управление
    // =====================================================================

    public void clearTimers() {
        // Только этот Handler. Пиксельный сценарий живёт на своём и НЕ гасится
        // здесь: clearTimers() вызывается и при пересоздании Activity (onDestroy),
        // а тогда сценарий должен быть перезапущен, а не потерян. Явная отмена —
        // в cancelPixelScenario() (stop/abort).
        handler.removeCallbacksAndMessages(null);
    }

    /** Полная отмена событийного сценария (пользовательская остановка, авария). */
    private void cancelPixelScenario() {
        if (pixelScenario != null) {
            pixelScenario.cancel();
            pixelScenario = null;
        }
        pixelScenarioActive = false;
    }

    /** Ручная остановка пользователем: настройки не откатываем, но сессию закрываем. */
    public void stop() {
        clearTimers();
        cancelPixelScenario();
        stopProcessWatch();
        SessionState.isRunning = false;
        SessionState.phase = Phase.IDLE;
    }

    /** Полный сброс статического состояния — на случай залипшей сессии. */
    public static void resetSession() {
        SessionState.isRunning = false;
        SessionState.phase = Phase.IDLE;
        SessionState.plan = new ArrayList<>();
        SessionState.results = new ArrayList<>();
        SessionState.index = 0;
        if (pixelScenario != null) {
            pixelScenario.cancel();
            pixelScenario = null;
        }
        pixelScenarioActive = false;
    }
}
