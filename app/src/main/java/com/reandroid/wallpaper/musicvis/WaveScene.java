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
    private int synthesizePcm(int expected) {
        mPcmFrame += 1f;
        if (mVoicePhase == null) {
            mVoicePhase = new float[VOICE_COUNT];
            mVoiceAmp = new float[VOICE_COUNT];
            mVoiceAmpTarget = new float[VOICE_COUNT];
            mVoiceFreq = new float[VOICE_COUNT];
            for (int k = 0; k < VOICE_COUNT; k++) {
                mVoiceFreq[k] = 0.002f + mSynthRand.nextFloat() * mSynthRand.nextFloat() * 0.15f;
                mVoiceAmp[k] = mVoiceAmpTarget[k] = 10f + mSynthRand.nextFloat() * 20f;
            }
        }
        if (--mPcmRetuneTimer <= 0) {
            mPcmRetuneTimer = 300 + mSynthRand.nextInt(300);
            for (int k = 0; k < VOICE_COUNT; k++) {
                if (mSynthRand.nextFloat() < 0.6f) {
                    mVoiceFreq[k] =
                            0.002f + mSynthRand.nextFloat() * mSynthRand.nextFloat() * 0.15f;
                }
            }
        }
        if (--mPcmEnergyTimer <= 0) {
            mPcmEnergyTimer = 80 + mSynthRand.nextInt(120);
            mPcmEnergyTarget = 0.6f + mSynthRand.nextFloat() * 0.9f;
        }
        mPcmEnergy += (mPcmEnergyTarget - mPcmEnergy) * 0.05f;
        if (--mPcmBeatTimer <= 0) {
            mPcmBeatTimer = 55 + mSynthRand.nextInt(130);
            mPcmBeatEnv = 1f;
        }
        mPcmBeatEnv *= 0.9f;
        for (int k = 0; k < VOICE_COUNT; k++) {
            if (mSynthRand.nextFloat() < 0.08f) {
                mVoiceAmpTarget[k] = 8f + mSynthRand.nextFloat() * 26f;
            }
            mVoiceAmp[k] += (mVoiceAmpTarget[k] - mVoiceAmp[k]) * 0.03f;
        }

        float env = (0.4f + 0.6f * mPcmEnergy) * (1f + 0.7f * mPcmBeatEnv);
        float frame = mPcmFrame;
        for (int i = 0; i < expected; i++) {
            float n = (float) Math.sin(i * 12.9898 + frame * 1.31) * 43758.5453f;
            n = n - (float) Math.floor(n);
            float v = (n * 2f - 1f) * 24f * env;
            float vsum = 0f;
            for (int k = 0; k < VOICE_COUNT; k++) {
                mVoicePhase[k] += mVoiceFreq[k];
                vsum += mVoiceAmp[k] * (float) Math.sin(mVoicePhase[k]);
            }
            v += vsum * env;
            v += mPcmBeatEnv * 70f * (float) Math.sin(i * 0.024f + frame * 0.7f);
            float spat = 0.62f
                    + 0.38f
                            * (0.6f * (float) Math.sin(i * 0.0031f + frame * 0.033f)
                                    + 0.4f * (float) Math.sin(i * 0.0077f - frame * 0.021f));
            v *= spat;
            int s = (int) v;
            if (s > 127) s = 127;
            if (s < -127) s = -127;
            mSynthData[i] = s;
        }
        return expected;
    }

    private int synthesizeFft(int expected) {
        int bins = expected / 2;
        mFftFrame += 1f;
        if (mBinDrift == null || mBinDrift.length != bins) {
            mBinDrift = new float[bins];
            for (int i = 0; i < bins; i++) mBinDrift[i] = mSynthRand.nextFloat() * 2f - 1f;
        }
        if (--mFftEnergyTimer <= 0) {
            mFftEnergyTimer = 120 + mSynthRand.nextInt(160);
            mFftEnergyTarget = 0.8f + mSynthRand.nextFloat() * 0.5f;
        }
        mFftEnergy += (mFftEnergyTarget - mFftEnergy) * 0.02f;
        if (--mFftBeatTimer <= 0) {
            mFftBeatTimer = 55 + mSynthRand.nextInt(160);
            mFftBeatEnv = 1f;
        }
        mFftBeatEnv *= 0.935f;

        if (mFftBeatEnv > 0.92f) {
            int bursts = 2 + (mSynthRand.nextFloat() < 0.5f ? 1 : 0);
            for (int s = 0; s < bursts; s++) {
                int slot = freeNoteSlot();
                if (slot < 0) break;
                int bin = 1 + (int) (Math.pow(mSynthRand.nextFloat(), 1.4f) * bins * 0.6f);
                if (bin >= bins) bin = bins - 1;
                mNoteBin[slot] = bin;
                mNoteAmp[slot] = 40f + mSynthRand.nextFloat() * 70f;
                mNoteWidth[slot] = bins * (0.12f + mSynthRand.nextFloat() * 0.2f);
                mNoteDecay[slot] = 0.93f + mSynthRand.nextFloat() * 0.03f;
            }
        }
        if (mSynthRand.nextFloat() < 0.8f) spawnNarrowNote(bins);
        if (mSynthRand.nextFloat() < 0.3f) spawnNarrowNote(bins);

        for (int k = 0; k < NOTE_POOL; k++) {
            if (mNoteAmp[k] >= 1f) {
                mNoteAmp[k] *= mNoteDecay[k];
                if (mNoteAmp[k] < 1f) mNoteAmp[k] = 0f;
            }
        }
        for (int i = 1; i < bins; i++) {
            mBinDrift[i] += (mSynthRand.nextFloat() * 2f - 1f) * 0.14f - mBinDrift[i] * 0.03f;
            float f = (float) i / bins;
            float mag =
                    (4.2f * (1f - f) * (1f - f) + 0.8f) * (1f + 0.25f * mBinDrift[i]) * mFftEnergy;
            if (f < 0.3f) {
                mag += mFftBeatEnv * 20f * (1f - f / 0.3f);
            }
            for (int k = 0; k < NOTE_POOL; k++) {
                if (mNoteAmp[k] < 1f) continue;
                float d = Math.abs(i - mNoteBin[k]);
                if (d < mNoteWidth[k]) {
                    mag += mNoteAmp[k] * (1f - d / mNoteWidth[k]);
                }
            }
            if (mag > 127f) mag = 127f;
            mSynthPhase[i] += 0.02f + 0.05f * f + 0.03f * (float) Math.sin(mFftFrame * 0.001f + i);
            int re = (int) (mag * Math.cos(mSynthPhase[i]));
            int im = (int) (mag * Math.sin(mSynthPhase[i]));
            if (re > 127) re = 127;
            else if (re < -127) re = -127;
            if (im > 127) im = 127;
            else if (im < -127) im = -127;
            mSynthData[i * 2] = re;
            mSynthData[i * 2 + 1] = im;
        }
        return expected / 2;
    }

    private int freeNoteSlot() {
        for (int k = 0; k < NOTE_POOL; k++) {
            if (mNoteAmp[k] < 1f) return k;
        }
        return -1;
    }

    private void spawnNarrowNote(int bins) {
        int slot = freeNoteSlot();
        if (slot < 0) return;
        int bin;
        if (mSynthRand.nextFloat() < 0.5f) {
            bin = 1 + (int) (Math.pow(mSynthRand.nextFloat(), 1.6f) * bins * 0.5f);
        } else {
            bin = 1 + mSynthRand.nextInt(Math.max(1, bins - 2));
        }
        if (bin >= bins) bin = bins - 1;
        mNoteBin[slot] = bin;
        mNoteAmp[slot] = 25f + mSynthRand.nextFloat() * 55f;
        mNoteWidth[slot] = 2f + mSynthRand.nextFloat() * 4f;
        mNoteDecay[slot] = 0.90f + mSynthRand.nextFloat() * 0.05f;
    }

    void updateWaveDataFromArray(int[] data, int len) {
        if (len == 0) {
            if (mIdle == 0) mIdle = 1;
            return;
        }
        if (mIdle != 0) mIdle = 0;

        int outlen = mPointData.length / 8;
        if (len > outlen) len = outlen;
        for (int i = 0; i < len; i++) {
            float val = data[i];
            mPointData[i * 8 + 1] = val;
            mPointData[i * 8 + 5] = -val;
        }
        mWaveCounter++;
        if (mRecolorDynamic && mRecolorEnabled && len > 0) {
            updateDynamicHue();
        }
    }

    private void updateDynamicHue() {
        float sum = 0f;
        int count = 0;
        int outlen = mPointData.length / 8;
        int width = Math.min(mWidth, outlen);
        if (width <= 0) width = outlen;
        int skip = (outlen - width) / 2;
        int end = outlen - skip;
        if (skip < 0) skip = 0;
        if (end > outlen) end = outlen;
        for (int i = skip; i < end; i++) {
            sum += Math.abs(mPointData[i * 8 + 1]);
            count++;
        }
        if (count > 0) {
            float avg = sum / count;
            float norm = Math.min(1f, avg / 250f);
            mHue = (mHue + 0.002f + norm * 0.015f) % 1f;
        }
    }

    void makeIdleWave(float[] points) {
        float amp1 = (float) Math.sin(0.007f * wave1amp) * 120f;
        float amp2 = (float) Math.sin(0.023f * wave2amp) * 80f;
        float amp3 = (float) Math.sin(0.011f * wave3amp) * 40f;
        float amp4 = (float) Math.sin(0.031f * wave4amp) * 20f;
        int skip = (1024 - mWidth) / 2;
        if (skip < 0) skip = 0;
        int end = 1024 - skip;
        for (int i = skip; i < end; i++) {
            float val = (float) (Math.sin(0.013f * (wave1pos + i)) * amp1
                    + Math.sin(0.029f * (wave2pos + i)) * amp2);
            float off = (float) (Math.sin(0.005f * (wave3pos + i)) * amp3
                    + Math.sin(0.017f * (wave4pos + i)) * amp4);
            if (val < 2f && val > -2f) val = 2f;
            points[i * 8 + 1] = val + off;
            points[i * 8 + 5] = -val + off;
        }
        wave1pos++;
        wave1amp++;
        wave2pos--;
        wave2amp++;
        wave3pos++;
        wave3amp++;
        wave4pos++;
        wave4amp++;
        if (points == mPointData) {
            applyTouchSingleBar();
        }
    }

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
        float scale = mSpectrumBarScale;
        if (mMode != Mode.FFT || scale == 1f) return;

        float clipUnitsPerBarUnit = 0f;
        if (symmetry == Symmetry.NONE) {
            clipUnitsPerBarUnit = barClipScale(mMvp);
        } else {
            for (int i = 0; i < symmetry.copies; i++) {
                clipUnitsPerBarUnit = Math.max(clipUnitsPerBarUnit, barClipScale(mSymmetryMvps[i]));
            }
        }
        float maxHalfHeight = scale < 1f && clipUnitsPerBarUnit > 0f
