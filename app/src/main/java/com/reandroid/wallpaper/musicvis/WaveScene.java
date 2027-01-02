package com.reandroid.wallpaper.musicvis;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.MotionEvent;

import com.reandroid.utils.Mat4;

import java.util.Arrays;
import java.util.Random;

/**
 * Pure-logic waveform scene for vis2 (PCM) and vis3 (FFT).
 * Preserves original AOSP behavior while adding single-bar touch pull & snap
 * in Vis 3 (FFT) when audio is idle.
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

    static final float REFERENCE_FPS = 30f;
    static final int FALL_STEP = 800;
    static final float FALL_DECAY = 0.95f;

    private static final String PREF_SPECTRUM_BAR_HEIGHT = "musicvis_spectrum_bar_height";
    private static final int DEFAULT_BAR_HEIGHT = 100;
    private volatile float mSpectrumBarScale = 1f;

    private static final String PREF_SYMMETRY = "vis3_symmetry";
    private static final String LEGACY_PREF_KALEIDOSCOPE = "vis3_kaleidoscope";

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
    private volatile float mScrollStep = -1f;
    volatile String mRotationMode = PageRotation.MODE_LEGACY;
    boolean mSlowFall;

    private final BeatDetector mBeatDetector = new BeatDetector();
    private final BeatRotation mBeatRotation = new BeatRotation();
    private final float[] mPreviousLowBins = new float[64];
    private boolean mFluxPrimed;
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

    // ---- Touch Single-Bar Pull & Snap (Only Vis 3 / FFT when idle) ----
    private volatile boolean mTouchActive = false;
    private volatile boolean mBarSnapped = false;
    private volatile int mTouchBarIndex = -1;
    private volatile float mTouchStartY = 0f;
    private volatile float mTouchBarHeight = 0f;
    private static final float TOUCH_SENSITIVITY = 3.2f;
    private static final float TOUCH_DECAY = 0.88f;

    // Synthetic-data state
    private static final int VOICE_COUNT = 14;
    private static final int NOTE_POOL = 12;
    private final Random mSynthRand = new Random();
    private int[] mSynthData;
    private float mPcmFrame = 0f;
    private float mPcmEnergy = 0.9f;
    private float mPcmEnergyTarget = 0.9f;
    private int mPcmEnergyTimer = 0;
    private float mPcmBeatEnv = 0f;
    private int mPcmBeatTimer = 0;
    private float[] mVoicePhase;
    private float[] mVoiceAmp;
    private float[] mVoiceAmpTarget;
    private float[] mVoiceFreq;
    private float mFftFrame = 0f;
    private float mFftEnergy = 0.8f;
    private float mFftEnergyTarget = 0.8f;
    private int mFftEnergyTimer = 0;
    private float mFftBeatEnv = 0f;
    private int mFftBeatTimer = 0;
    private float[] mBinDrift;
    private int mPcmRetuneTimer = 0;
    private int[] mNoteBin;
    private float[] mNoteAmp;
    private float[] mNoteWidth;
    private float[] mNoteDecay;
    private float[] mSynthPhase;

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
        int tweenMs = safeParseInt(
                safeGetString(p, "musicvis_beat_tween_ms", "200"),
                (int) BeatRotation.DEFAULT_TWEEN_MS);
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

    void setScrollStep(float xStep) {
        mScrollStep = xStep;
    }

    @Override
    public void setOffset(float xOffset, float yOffset, int xPixels, int yPixels) {
        mPageOffset = xOffset;
    }

    // ---- Touch Single-Bar Drag & Snap ----

    public void onTouch(int action, float x, float y) {
        if (mMode != Mode.FFT || mWidth <= 0 || mHeight <= 0) return;

        int outlen = mPointData.length / 8;
        int visibleWidth = Math.min(mWidth, outlen);
        int skip = (outlen - visibleWidth) / 2;

        float ratioX = Math.max(0f, Math.min(1f, x / (float) mWidth));
        int barIdx = skip + Math.round(ratioX * (visibleWidth - 1));
        if (barIdx < 0) barIdx = 0;
        if (barIdx >= outlen) barIdx = outlen - 1;

        if (action == MotionEvent.ACTION_DOWN) {
            mTouchActive = true;
            mBarSnapped = false;
            mTouchBarIndex = barIdx;
            mTouchStartY = y;
            mTouchBarHeight = 35f;
        } else if (action == MotionEvent.ACTION_MOVE && mTouchActive && !mBarSnapped) {
            mTouchBarIndex = barIdx;
            float dragUpDistance = mTouchStartY - y;
            float maxStretch = mHeight * 0.65f;

            if (dragUpDistance > maxStretch) {
                mBarSnapped = true;
                mTouchActive = false;
                mTouchBarHeight = 0f;
            } else if (dragUpDistance > 0f) {
                mTouchBarHeight = 35f + (dragUpDistance * TOUCH_SENSITIVITY);
            } else {
                mTouchBarHeight = 15f;
