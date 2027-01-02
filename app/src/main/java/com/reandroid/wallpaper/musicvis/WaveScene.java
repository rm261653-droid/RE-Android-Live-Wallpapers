    // ---- point data init ----

    void initPointData() {
        int outlen = mPointData.length / 8;
        int half = outlen / 2;
        for (int i = 0; i < outlen; i++) {
            mPointData[i * 8] = i - half;
            mPointData[i * 8 + 2] = 0f;
            mPointData[i * 8 + 3] = 0f;
            mPointData[i * 8 + 4] = i - half;
            mPointData[i * 8 + 6] = 1.0f;
            mPointData[i * 8 + 7] = 0f;
        }
    }

    // ---- wave data update ----

    private float advanceTime(long nowMs) {
        float scale = frameScale(mLastUpdateMs, nowMs);
        mLastUpdateMs = nowMs;
        return scale;
    }

    static float frameScale(long previousMs, long nowMs) {
        if (previousMs < 0L) {
            return 1f;
        }
        float dt = (nowMs - previousMs) / 1000f;
        if (dt < 0f) dt = 0f;
        if (dt > 0.1f) dt = 0.1f;
        return dt * REFERENCE_FPS;
    }

    static float fallFactor(float frameScale) {
        return (float) Math.pow(FALL_DECAY, frameScale);
    }

    static int fallStep(float frameScale) {
        return Math.round(FALL_STEP * frameScale);
    }

    static int releaseFloor(int oldval, float frameScale, boolean slowFall) {
        return slowFall ? (int) (oldval * fallFactor(frameScale)) : oldval - fallStep(frameScale);
    }

    void updateWaveData(long nowMs) {
        float frameScale = advanceTime(nowMs);
        if (mMultiColorEnabled) {
            mMultiColorPhase = (mMultiColorPhase + 0.004f * frameScale) % 1.0f;
        }
        int len = 0;
        if (mAudioCapture != null) {
            if (mMode == Mode.PCM) {
                mVizData = mAudioCapture.getFormattedData(1, 1);
                len = mVizData.length;
            } else {
                mVizData = mAudioCapture.getFormattedData(1, 1);
                len = mVizData.length / 2;
            }
        }

        if (len == 0) {
            if (mIdleMode != IDLE_WAVE) {
                mIdle = 0;
                len = synthesizeData();
                if (len == 0) {
                    applyTouchSingleBar();
                    updateBeatAngle(nowMs);
                    return;
                }
            } else {
                if (mIdle == 0) mIdle = 1;
                applyTouchSingleBar();
                updateBeatAngle(nowMs);
                return;
            }
        }

        if (mMode == Mode.PCM) {
            int outlen = mPointData.length / 8;
            if (len > outlen) len = outlen;
            if (mIdle != 0) mIdle = 0;
            float alpha = 0.3f;
            float gain = volumeGain();
            for (int i = 0; i < len; i++) {
                float smoothed = alpha * mVizData[i] + (1f - alpha) * mPcmSmoothed[i];
                mPcmSmoothed[i] = smoothed;
                mPointData[i * 8 + 1] = smoothed * gain;
                mPointData[i * 8 + 5] = -smoothed * gain;
            }
        } else {
            len = len / 2;
            if (len > mAnalyzer.length) len = mAnalyzer.length;
            if (mIdle != 0) mIdle = 0;
            float gain = volumeGain();

            for (int i = 1; i < len - 1; i++) {
                int val1 = mVizData[i * 2];
                int val2 = mVizData[i * 2 + 1];
                int val = val1 * val1 + val2 * val2;
                int newval = val * (i / 16 + 1);
                int oldval = mAnalyzer[i];
                int floor = releaseFloor(oldval, frameScale, mSlowFall);
                if (newval < floor) {
                    newval = floor;
                }
                mAnalyzer[i] = newval;
            }

            if (isBeatMode()) {
                float flux = lowFrequencyFlux(len);
                if (flux >= 0f) {
                    float strength = mBeatDetector.onEnergy(flux, nowMs);
                    if (strength >= 0f) mBeatRotation.onBeat(strength, nowMs);
                }
            }

            int outlen = mPointData.length / 8;
            int width = Math.min(mWidth, outlen);
            int skip = (outlen - width) / 2;

            for (int i = 0; i < width; i++) {
                double frac = (double) i / width;
                int binIdx = (int) (Math.pow(frac, 1.5) * (len - 1));
                if (binIdx < 0) binIdx = 0;
                if (binIdx >= len) binIdx = len - 1;
                float val = mAnalyzer[binIdx] / 8f;
                if (val < 1f && val > -1f) val = 1f;
                int idx = (i + skip) * 8;
                mPointData[idx + 1] = val * gain;
                mPointData[idx + 5] = -val * gain;
            }

            if (mAudioCapture == null || mAudioCapture.getFormattedData(1, 1).length == 0) {
                applyTouchSingleBar();
            }
        }
        mWaveCounter++;
        if (mRecolorDynamic && mRecolorEnabled && len > 0) {
            updateDynamicHue();
        }
        updateBeatAngle(nowMs);
    }

    private boolean isBeatMode() {
        return PageRotation.MODE_BEAT.equals(mRotationMode);
    }

    private void updateBeatAngle(long nowMs) {
        if (isBeatMode()) mBeatAngle = mBeatRotation.update(nowMs);
    }

    private float lowFrequencyFlux(int bins) {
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
            if (mMode == Mode.FFT) {
                int bins = expected / 2;
                mSynthPhase = new float[bins];
                mNoteBin = new int[NOTE_POOL];
                mNoteAmp = new float[NOTE_POOL];
                mNoteWidth = new float[NOTE_POOL];
                mNoteDecay = new float[NOTE_POOL];
                mFftFrame = 0f;
            }
        }
        mVizData = mSynthData;

        if (mIdleMode == IDLE_FLAT) {
            Arrays.fill(mSynthData, 0);
            return (mMode == Mode.PCM) ? expected : expected / 2;
        }
        return (mMode == Mode.PCM) ? synthesizePcm(expected) : synthesizeFft(expected);
    }
