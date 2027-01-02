package com.reandroid.wallpaper.musicvis;

import android.content.Context;
import android.content.SharedPreferences;
import com.reandroid.utils.Mat4;
import java.util.Arrays;
import java.util.Random;

/**
 * Pure-logic vis3 (FFT) single-bar scene with legacy compatibility members so external callers and
 * checks do not fail compilation. Has ZERO GL imports.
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
    static final int MAX_FALL_STEP = 800;
    static final int FALL_STEP = MAX_FALL_STEP;
    static final float FALL_DECAY = 0.95f;

    private static final String PREF_SPECTRUM_BAR_HEIGHT = "musicvis_spectrum_bar_height";
    private static final int DEFAULT_BAR_HEIGHT = 100;

    private static final String PREF_SYMMETRY = "vis3_symmetry";
    private static final String LEGACY_PREF_KALEIDOSCOPE = "vis3_kaleidoscope";

    private static final float BASE_BAR_HALF_HEIGHT = 12f;
    private static final float MAX_EXTRA_BAR_HALF_HEIGHT = 240f;
    private static final float DRAG_ATTACK_SPEED = 18f;
    private static final float RELEASE_DECAY_RATE = 6.5f;

    volatile boolean mMultiColorEnabled = false;
    float mMultiColorPhase = 0f;

    private volatile float mSpectrumBarScale = 1f;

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

    // Output buffers read by the GL renderer
    final float[] mPointData = new float[LINE_COUNT * 8];
    final float[] mPositions = new float[LINE_COUNT * 2 * 2];
    final float[] mTexCoords = new float[LINE_COUNT * 2 * 2];
    final float[] mAdjustData = new float[LINE_COUNT * 2 * 3];

    // Matrices
    final float[] mProj = new float[16];
    final float[] mModel = new float[16];
    final float[] mMvp = new float[16];

    // Legacy compatibility state retained for callers/tests
    int mIdle = 0;
    int mWaveCounter = 0;
    private float mBeatAngle = 0f;
    private volatile float mPageOffset = 0f;
    private volatile float mScrollStep = -1f;
    volatile String mRotationMode = PageRotation.MODE_LEGACY;
    boolean mSlowFall = false;

    private final BeatDetector mBeatDetector = new BeatDetector();
    private final BeatRotation mBeatRotation = new BeatRotation();
    private final float[] mPreviousLowBins = new float[64];
    private boolean mFluxPrimed = false;
    private long mLastUpdateMs = -1L;

    int fadeoutcounter = 0;
    int fadeincounter = 0;
    int wave1pos = 0, wave1amp = 0;
    int wave2pos = 0, wave2amp = 0;
    int wave3pos = 0, wave3amp = 0;
    int wave4pos = 0, wave4amp = 0;
    final float[] idleWave = new float[8192];
    int lastWaveCounter = 0;

    private static final int IDLE_WAVE = 0;
    private static final int IDLE_SIMULATE = 1;
    private static final int IDLE_FLAT = 2;
    int mIdleMode = IDLE_WAVE;

    private final Random mSynthRand = new Random();
    private int[] mSynthData;

    // Interactive vis3 single-bar drag & decay state
    private volatile boolean mDragging = false;
    private volatile float mTargetLevel = 0f;
    private float mCurrentLevel = 0f;

    WaveScene(int width, int height, Mode mode, Context context) {
        super(width, height, context);
        mMode = (mode == null) ? Mode.FFT : mode;
        initPointData();
    }

    // ---- AudioVisBase ----

    @Override
    protected int getAudioType() {
        return AudioCapture.TYPE_FFT;
    }

    @Override
    protected int getAudioCaptureSize() {
        return mFftSize;
    }

    @Override
    public void start() {
        if (mPluginPrefs != null) {
            readPrefs(mPluginPrefs);
        }
        int size = getAudioCaptureSize();
        if (mAudioCapture == null || mAudioCapture.getSize() != size) {
            if (mAudioCapture != null) mAudioCapture.release();
            mAudioCapture = createAudioCapture(getAudioType(), size);
            int capSize = mAudioCapture.getSize();
            mVizData = new int[capSize];
            mAnalyzer = new int[Math.max(1, capSize / 2)];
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
        String idle = p.getString("musicvis_idle_mode", "wave");
        if ("simulate".equals(idle)) mIdleMode = IDLE_SIMULATE;
        else if ("flat".equals(idle)) mIdleMode = IDLE_FLAT;
        else mIdleMode = IDLE_WAVE;

        int sensitivity = safeParseInt(safeGetString(p, "musicvis_beat_sensitivity", "100"), 100);
        mBeatDetector.setSensitivity(sensitivity / 100f);
        int tweenMs =
                safeParseInt(
                        safeGetString(p, "musicvis_beat_tween_ms", "200"),
                        (int) BeatRotation.DEFAULT_TWEEN_MS);
        mBeatRotation.setTweenMs(tweenMs);

        String mode = p.getString("musicvis_page_rotation_mode", PageRotation.MODE_LEGACY);
        if (PageRotation.MODE_BEAT.equals(mode) && !PageRotation.MODE_BEAT.equals(mRotationMode)) {
            mFluxPrimed = false;
        }
        mRotationMode = mode;
        mSlowFall = p.getBoolean("musicvis_slow_fall", false);
        mMultiColorEnabled = false;

        setSpectrumBarHeight(safeGetInt(p, PREF_SPECTRUM_BAR_HEIGHT, DEFAULT_BAR_HEIGHT));
        mSymmetry = readSymmetry(p);
    }

    static boolean isMultiColorMode(boolean recolorEnabled, String recolorMode) {
        return false;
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

    // ---- Touch-drag API (no touch-point visual) ----

    public void onTouchDown(float y, float viewHeight) {
        mDragging = true;
        mTargetLevel = mapDragToLevel(y, viewHeight);
    }

    public void onTouchMove(float y, float viewHeight) {
        if (!mDragging) return;
        mTargetLevel = mapDragToLevel(y, viewHeight);
    }

    public void onTouchUp() {
        mDragging = false;
        mTargetLevel = 0f;
    }

    private static float mapDragToLevel(float y, float viewHeight) {
        if (viewHeight <= 0f) return 0f;
        return clamp01((viewHeight - y) / viewHeight);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    // ---- Point data init ----

    void initPointData() {
        int outlen = mPointData.length / 8;
        int half = outlen / 2;
        for (int i = 0; i < outlen; i++) {
            int idx = i * 8;
            mPointData[idx] = i - half;
            mPointData[idx + 1] = BASE_BAR_HALF_HEIGHT;
            mPointData[idx + 2] = 0f;
            mPointData[idx + 3] = 0f;
            mPointData[idx + 4] = i - half;
            mPointData[idx + 5] = -BASE_BAR_HALF_HEIGHT;
            mPointData[idx + 6] = 1f;
            mPointData[idx + 7] = 0f;
        }
    }

    // ---- Timing helpers ----

    static float frameScale(long previousMs, long nowMs) {
        if (previousMs < 0L) return 1f;
        float dt = (nowMs - previousMs) / 1000f;
        if (dt < 0f) dt = 0f;
        if (dt > 0.1f) dt = 0.1f;
        return dt * REFERENCE_FPS;
    }

    static float fallFactor(float frameScale) {
        return (float) Math.pow(FALL_DECAY, frameScale);
    }

    static int fallStep(float frameScale) {
        int step = Math.round(FALL_STEP * frameScale);
        return Math.max(0, Math.min(MAX_FALL_STEP, step));
    }

    static int releaseFloor(int oldval, float frameScale, boolean slowFall) {
        return slowFall ? (int) (oldval * fallFactor(frameScale)) : oldval - fallStep(frameScale);
    }

    private float advanceDtSeconds(long nowMs) {
        float scale = frameScale(mLastUpdateMs, nowMs);
        mLastUpdateMs = nowMs;
        return scale / REFERENCE_FPS;
    }

    // ---- vis3 update ----

    void updateWaveData(long nowMs) {
        float dt = advanceDtSeconds(nowMs);

        if (mDragging) {
            float k = Math.min(1f, DRAG_ATTACK_SPEED * dt);
            mCurrentLevel += (mTargetLevel - mCurrentLevel) * k;
        } else {
            float factor = 1f - (float) Math.exp(-RELEASE_DECAY_RATE * dt);
            mCurrentLevel += (0f - mCurrentLevel) * factor;
            if (mCurrentLevel < 0.0005f) {
                mCurrentLevel = 0f;
            }
        }

        if (mAudioCapture != null) {
            mVizData = mAudioCapture.getFormattedData(1, 1);
        }

        float halfHeight =
                (BASE_BAR_HALF_HEIGHT + mCurrentLevel * MAX_EXTRA_BAR_HALF_HEIGHT)
                        * mSpectrumBarScale
                        * volumeGain();

        int outlen = mPointData.length / 8;
        int half = outlen / 2;
        for (int i = 0; i < outlen; i++) {
            int idx = i * 8;
            mPointData[idx] = i - half;
            mPointData[idx + 1] = halfHeight;
            mPointData[idx + 4] = i - half;
            mPointData[idx + 5] = -halfHeight;
        }

        mIdle = 0;
        mWaveCounter++;

        if (PageRotation.MODE_BEAT.equals(mRotationMode)) {
            float flux = lowFrequencyFlux(mAnalyzer != null ? mAnalyzer.length : 0);
            if (flux >= 0f) {
                float strength = mBeatDetector.onEnergy(flux, nowMs);
                if (strength >= 0f) mBeatRotation.onBeat(strength, nowMs);
            }
            mBeatAngle = mBeatRotation.update(nowMs);
        }
    }

    private float lowFrequencyFlux(int bins) {
        if (mAnalyzer == null || bins <= 1) return -1f;
        int low = Math.min(Math.min(bins, mPreviousLowBins.length), Math.max(8, bins / 8));
        float flux = 0f;
        for (int i = 1; i < low; i++) {
            float value = mAnalyzer[i];
            float delta = value - mPreviousLowBins[i];
            if (delta > 0f) flux += delta;
            mPreviousLowBins[i] = value;
        }
        if (!mFluxPrimed) {
            mFluxPrimed = true;
            return -1f;
        }
        return flux / Math.max(1, low - 1);
    }

    int synthesizeData() {
        int expected = (mAudioCapture != null) ? mAudioCapture.getSize() : getAudioCaptureSize();
        if (expected <= 0) return 0;
        if (mSynthData == null || mSynthData.length != expected) {
            mSynthData = new int[expected];
        }
        mVizData = mSynthData;
        if (mIdleMode == IDLE_FLAT) {
            Arrays.fill(mSynthData, 0);
            return expected / 2;
        }
        for (int i = 0; i < expected; i++) {
            mSynthData[i] =
                    (int)
                            (Math.sin(i * 0.05 + mWaveCounter * 0.1)
                                    * 16
                                    * (0.5f + mSynthRand.nextFloat() * 0.5f));
        }
        return expected / 2;
    }

    void updateWaveDataFromArray(int[] data, int len) {
        updateWaveData(System.currentTimeMillis());
    }

    void applyIdleAndFade() {
        // Single smooth vis3 bar stays clean without idle jitter.
    }

    void makeIdleWave(float[] points) {
        // Retained for compatibility.
    }

    // ---- Buffers ----

    void updateBuffers() {
        for (int i = 0; i < LINE_COUNT; i++) {
            int base = i * 8;
            int out = i * 4;
            mPositions[out] = mPointData[base];
            mPositions[out + 1] = mPointData[base + 1];
            mPositions[out + 2] = mPointData[base + 4];
            mPositions[out + 3] = mPointData[base + 5];

            mTexCoords[out] = mPointData[base + 2];
            mTexCoords[out + 1] = mPointData[base + 3];
            mTexCoords[out + 2] = mPointData[base + 6];
            mTexCoords[out + 3] = mPointData[base + 7];
        }
    }

    void applySpectrumBarHeight(Symmetry symmetry) {
        // Already applied in updateWaveData().
    }

    void updateAdjustBuffer() {
        float h = mRecolorEnabled ? mHue : -1f;
        float s = mRecolorEnabled ? mSaturation : 1f;
        float v = mRecolorEnabled ? mBrightness : 1f;

        for (int i = 0; i < LINE_COUNT * 2; i++) {
            int b = i * 3;
            mAdjustData[b] = h;
            mAdjustData[b + 1] = s;
            mAdjustData[b + 2] = v;
        }
    }

    // ---- MVP (X symmetry enabled) ----

    void updateMvp(Symmetry symmetry) {
        float left, right, bottom, top;
        if (mWidth > mHeight) {
            float aspect = (float) mWidth / (float) mHeight;
            left = -aspect;
            right = aspect;
            bottom = -1f;
            top = 1f;
        } else {
            float aspect = (float) mHeight / (float) mWidth;
            left = -1f;
            right = 1f;
            bottom = -aspect;
            top = aspect;
        }
        Mat4.orthoM(mProj, left, right, bottom, top, -1f, 1f);

        float rotation =
                PageRotation.MODE_BEAT.equals(mRotationMode)
                        ? mBeatAngle
                        : PageRotation.degrees(mPageOffset, mScrollStep, 360f, mRotationMode);

        if (symmetry == Symmetry.X) {
            buildXMvps(rotation);
            return;
        }

        if (symmetry != Symmetry.NONE) {
            buildSymmetryMvps(symmetry, rotation);
            return;
        }

        float scale =
                baseScale() * (1.0f + 2f * Math.abs((float) Math.sin(Math.toRadians(rotation))));
        Mat4.setIdentityM(mModel);
        Mat4.rotateM(mModel, rotation, 0f, 0f, 1f);
        Mat4.scaleM(mModel, scale, scale, scale);
        Mat4.multiplyMM(mMvp, mProj, mModel);
    }

    private void buildXMvps(float rotation) {
        float sweep = 45f + rotation;
        float base = baseScale();
        int lastSampleX = Math.max(1, Math.min(mWidth, LINE_COUNT) / 2 - 1);
        for (int i = 0; i < Symmetry.X.copies; i++) {
            float[] model = mSymmetryModel;
            Mat4.setIdentityM(model);
            float angle = i == 0 ? sweep : -sweep;
            Mat4.rotateM(model, angle, 0f, 0f, 1f);
            float clipX = Math.abs(mProj[0] * model[0]);
            float clipY = Math.abs(mProj[5] * model[1]);
            float edgeScale = 1f / (Math.max(clipX, clipY) * lastSampleX);
            Mat4.scaleM(model, Math.max(base, edgeScale), base, 1f);
            Mat4.multiplyMM(mSymmetryMvps[i], mProj, model);
        }
    }

    private void buildSymmetryMvps(Symmetry symmetry, float rotation) {
        float aspect = (float) Math.max(mWidth, mHeight) / (float) Math.min(mWidth, mHeight);
        float diagonal = 2f * (float) Math.sqrt(1f + aspect * aspect);
        float geoScale = mFitScreen ? baseScale() : diagonal * 1.12f / LINE_COUNT;
        float angleStep = 360f / symmetry.copies;
        for (int i = 0; i < symmetry.copies; i++) {
            float[] model = mSymmetryModel;
            Mat4.setIdentityM(model);
            Mat4.rotateM(model, rotation + (i / 2) * angleStep, 0f, 0f, 1f);
            float scaleX = (i % 2 == 0) ? geoScale : -geoScale;
            Mat4.scaleM(model, scaleX, geoScale, 1f);
            Mat4.multiplyMM(mSymmetryMvps[i], mProj, model);
        }
    }
}
