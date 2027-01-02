package com.reandroid.wallpaper.musicvis;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.MotionEvent;

import com.reandroid.utils.Mat4;

import java.util.Random;

/**
 * Pure-logic waveform scene for vis2 (PCM) and vis3 (FFT).
 * Contains ALL data processing, idle/fade, buffer building, and MVP computation.
 * Has ZERO GL imports.
 */
public final class WaveScene extends AudioVisBase {
    public enum Mode {
        PCM,
        FFT
    }

    static final int LINE_COUNT = 1024;
    private static final int FADEOUT_LENGTH = 100;
    private static final float FADEOUT_FACTOR = 0.95f;
    private static final int FADEIN_LENGTH = 15;

    /** 原版按 30fps 写；所有按帧的速率都按这个参考帧归一。 */
    static final float REFERENCE_FPS = 30f;

    /** 原版每帧最多掉多少个分析值（30fps 一帧）。 */
    static final int FALL_STEP = 800;

    /**
     * 「更缓慢的下落」开关打开后，每个参考帧（30fps）保留的比例。
     * 默认关着，保持原版每帧 800 的回落。
     */
    static final float FALL_DECAY = 0.95f;

    private static final String PREF_SPECTRUM_BAR_HEIGHT = "musicvis_spectrum_bar_height";
    private static final int DEFAULT_BAR_HEIGHT = 100;
    private volatile float mSpectrumBarScale = 1f;

    private static final String PREF_SYMMETRY = "vis3_symmetry";
    private static final String LEGACY_PREF_KALEIDOSCOPE = "vis3_kaleidoscope";

    /** 多彩渐变（musicvis_recolor_mode = multicolor）：依赖着色开关，默认关闭。 */
    volatile boolean mMultiColorEnabled;

    float mMultiColorPhase = 0f;

    enum Symmetry {
        NONE(0),
        KALEIDOSCOPE(8),
        CROSS(4),
        X(2);

        final int copies;

        Symmetry(int copies) {
            this.copies = copies;
        }

        boolean usesAdditiveBlending() {
            return this == KALEIDOSCOPE || this == CROSS;
        }
    }

    volatile Symmetry mSymmetry = Symmetry.NONE;
    final float[][] mSymmetryMvps = new float[Symmetry.KALEIDOSCOPE.copies][16];
    private final float[] mSymmetryModel = new float[16];

    final Mode mMode;

    // Wave data — GL renderer reads these arrays after update
    final float[] mPointData = new float[LINE_COUNT * 8];
    final float[] mPositions = new float[LINE_COUNT * 2 * 2];
    final float[] mTexCoords = new float[LINE_COUNT * 2 * 2];
    final float[] mAdjustData = new float[LINE_COUNT * 2 * 3];

    // Matrices
    final float[] mProj = new float[16];
    final float[] mModel = new float[16];
    final float[] mMvp = new float[16];

    // Idle / fade state
    int mIdle = 0;
    int mWaveCounter = 0;
    private float mBeatAngle;
    private volatile float mPageOffset;
    /** 桌面每页的偏移步长；{@code <= 0} 表示还没收到，或桌面不随屏滚动。 */
    private volatile float mScrollStep = -1f;
    /** 翻页旋转模式；默认原版整圈，见 {@link PageRotation}。 */
    volatile String mRotationMode = PageRotation.MODE_LEGACY;

    /** 「更缓慢的下落」开关；默认关，保持原版每帧 800 的回落。 */
    boolean mSlowFall;

    private final BeatDetector mBeatDetector = new BeatDetector();
    private final BeatRotation mBeatRotation = new BeatRotation();
    /** 上一帧的低频 bin，用于算频谱通量。 */
    private final float[] mPreviousLowBins = new float[64];

    /** 通量需要上一帧做基准；切换进节拍模式后的第一帧只填基准，不判节拍。 */
    private boolean mFluxPrimed;

    /** 上一帧的时间戳；-1 表示还没跑过第一帧。 */
    private long mLastUpdateMs = -1L;

    int fadeoutcounter = 0;
    int fadeincounter = 0;
    int wave1pos = 0, wave1amp = 0;
    int wave2pos = 0, wave2amp = 0;
    int wave3pos = 0, wave3amp = 0;
    int wave4pos = 0, wave4amp = 0;
    final float[] idleWave = new float[8192];
    int lastWaveCounter = 0;

    // ---- idle mode ----
    private static final int IDLE_WAVE = 0;
    private static final int IDLE_SIMULATE = 1;
    private static final int IDLE_FLAT = 2;
    int mIdleMode = IDLE_WAVE;

    // ---- Single-bar touch pull & snap (Vis 3 / FFT when audio is idle) ----
    private volatile boolean mTouchActive = false;
    private volatile boolean mBarSnapped = false;
    private volatile int mTouchBarIndex = -1;
    private volatile float mTouchStartY = 0f;
    private volatile float mTouchBarHeight = 0f;
    private static final float TOUCH_SENSITIVITY = 3.2f;
    private static final float TOUCH_DECAY = 0.88f;

    // Synthetic-data state (idle modes simulate/flat)
    private static final int VOICE_COUNT = 14; // PCM voices
    private static final int NOTE_POOL =
            12; // FFT concurrent note bumps (wide bursts + narrow notes)
    private final Random mSynthRand = new Random();
    private int[] mSynthData; // scene-owned scratch; aliased by mVizData while idle-simulating
    private float mPcmFrame = 0f; // PCM: global frame counter
    private float mPcmEnergy = 0.9f; // PCM: global energy (slow random walk)
    private float mPcmEnergyTarget = 0.9f;
    private int mPcmEnergyTimer = 0;
    private float mPcmBeatEnv = 0f; // PCM: beat envelope 0..1
    private int mPcmBeatTimer = 0;
    private float[] mVoicePhase; // PCM: per-voice phase (radians)
    private float[] mVoiceAmp; // PCM: per-voice amplitude
    private float[] mVoiceAmpTarget; // PCM: per-voice random-walk target
    private float[] mVoiceFreq; // PCM: per-voice phase step per sample
    private float mFftFrame = 0f; // FFT: global frame counter
    private float mFftEnergy = 0.8f; // FFT: global energy (slow random walk)
    private float mFftEnergyTarget = 0.8f;
    private int mFftEnergyTimer = 0;
    private float mFftBeatEnv = 0f; // FFT: beat envelope 0..1
    private int mFftBeatTimer = 0;
    private float[] mBinDrift; // FFT: per-bin independent drift (-1..1)
    private int mPcmRetuneTimer = 0; // PCM: frames until next voice retune
    private int[] mNoteBin; // FFT: note pool — bin center
    private float[] mNoteAmp; // FFT: note pool — amplitude (0 = free)
    private float[] mNoteWidth; // FFT: note pool — half-width in bins
    private float[] mNoteDecay; // FFT: note pool — decay per frame
    private float[] mSynthPhase; // FFT: per-bin rotating phase (radians)

    // ---- constructors ----

    WaveScene(int width, int height, Mode mode, Context context) {
        super(width, height, context);
        mMode = mode;
        initPointData();
    }

    // ---- AudioVisBase ----

    @Override
    protected int getAudioType() {
        return (mMode == Mode.FFT) ? AudioCapture.TYPE_FFT : AudioCapture.TYPE_PCM;
    }

    @Override
    protected int getAudioCaptureSize() {
        return (mMode == Mode.FFT) ? mFftSize : 1024;
    }

    @Override
    public void start() {
        if (mPluginPrefs != null) {
            readPrefs(mPluginPrefs);
        }

        int type = getAudioType();
        int size = getAudioCaptureSize();
        if (mAudioCapture == null || mAudioCapture.getSize() != size) {
            if (mAudioCapture != null) mAudioCapture.release();
            mAudioCapture = createAudioCapture(type, size);
            int capSize = mAudioCapture.getSize();
            mVizData = new int[capSize];
            mAnalyzer = new int[capSize / 2];
            mPcmSmoothed = new float[capSize];
        }
        mAudioCapture.start();
    }

    @Override
    public void stop() {
        if (mAudioCapture != null) {
            mAudioCapture.stop();
        }
    }

    @Override
    public void setPluginPrefs(SharedPreferences prefs) {
        int oldFftSize = mFftSize;
        super.setPluginPrefs(prefs);
        if (mFftSize != oldFftSize) {
            mFftSizeChanged = true;
        }
    }

    @Override
    protected void readPrefs(SharedPreferences p) {
        super.readPrefs(p);
        String v = p.getString("musicvis_idle_mode", "wave");
        if ("simulate".equals(v)) mIdleMode = IDLE_SIMULATE;
        else if ("flat".equals(v)) mIdleMode = IDLE_FLAT;
        else mIdleMode = IDLE_WAVE;
        int sensitivity = safeParseInt(safeGetString(p, "musicvis_beat_sensitivity", "100"), 100);
        mBeatDetector.setSensitivity(sensitivity / 100f);
        int tweenMs = safeParseInt(safeGetString(p, "musicvis_beat_tween_ms", "200"), (int)
                BeatRotation.DEFAULT_TWEEN_MS);
        mBeatRotation.setTweenMs(tweenMs);
        String mode = p.getString("musicvis_page_rotation_mode", PageRotation.MODE_LEGACY);
        if (PageRotation.MODE_BEAT.equals(mode) && !PageRotation.MODE_BEAT.equals(mRotationMode)) {
            mFluxPrimed = false;
        }
        mRotationMode = mode;
        mSlowFall = p.getBoolean("musicvis_slow_fall", false);
        mMultiColorEnabled =
                isMultiColorMode(mRecolorEnabled, p.getString("musicvis_recolor_mode", "static"));
        if (mMode == Mode.FFT) {
            setSpectrumBarHeight(safeGetInt(p, PREF_SPECTRUM_BAR_HEIGHT, DEFAULT_BAR_HEIGHT));
            mSymmetry = readSymmetry(p);
        }
    }

    /** 多彩是着色模式列表里的一个取值；着色开关关闭时不能生效。 */
    static boolean isMultiColorMode(boolean recolorEnabled, String recolorMode) {
        return recolorEnabled && "multicolor".equals(recolorMode);
    }

    static Symmetry readSymmetry(SharedPreferences prefs) {
        String value = safeGetString(prefs, PREF_SYMMETRY, null);
        if (value == null) {
            return Boolean.TRUE.equals(prefs.getAll().get(LEGACY_PREF_KALEIDOSCOPE))
                    ? Symmetry.KALEIDOSCOPE
                    : Symmetry.NONE;
        }
        switch (value) {
            case "kaleidoscope":
                return Symmetry.KALEIDOSCOPE;
            case "cross":
                return Symmetry.CROSS;
            case "x":
                return Symmetry.X;
            default:
                return Symmetry.NONE;
        }
    }

    void setSpectrumBarHeight(int percent) {
        mSpectrumBarScale = Math.max(25, Math.min(200, percent)) / 100f;
    }

    /** 桌面每页的偏移步长，来自 {@code onOffsetsChanged} 的 xStep。 */
    void setScrollStep(float xStep) {
        mScrollStep = xStep;
    }

    @Override
    public void setOffset(float xOffset, float yOffset, int xPixels, int yPixels) {
        mPageOffset = xOffset;
    }

