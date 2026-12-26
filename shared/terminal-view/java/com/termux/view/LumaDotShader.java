package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.util.SparseArray;

import androidx.annotation.RequiresApi;

import com.termux.terminal.DotPixels;
import com.termux.terminal.TerminalImage;

import java.util.List;

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
final class LumaDotShader {

    static final int MAX_TEXTURE_SIZE = TerminalRenderer.MAX_DOT_TEXTURE_SIZE;
    private static final int GLOW_CELL = 4;
    private static final int MAX_POOL_SIZE = 10;
    private static final int DEFAULT_RADIUS_PCT = 34;
    private static final float REFERENCE_BG_SCALE = 26f;
    private static final long FRAME_LEAD_MS = 8L;
    private static final long MIN_INTERVAL_MS = 5L;
    private static final long MAX_INTERVAL_MS = 150L;
    private static final float FADE_SHARE = 0.6f;
    private static final float MIN_RADIUS_PX = 0.8f;
    private static final float MIN_HALFTONE_SCALE = 0.45f;

    private static final String SOURCE = """
        uniform shader now;
        uniform shader before;
        uniform shader glowNow;
        uniform shader glowBefore;
        uniform shader sizeNow;
        uniform shader sizeBefore;
        uniform float2 origin;
        uniform float2 pitch;
        uniform float2 invPitch;
        uniform float2 gridMax;
        uniform float unit;
        uniform float gapPx;
        uniform float dotLimit;
        uniform float circular;
        uniform float seamless;
        uniform float floorGain;
        uniform float glowGain;
        uniform float progress;
        uniform float merging;
        uniform float leastScale;
        uniform float2 hdrCurve;
        layout(color) uniform half4 srgbProbe;

        half3 srgbToLinear(half3 c) {
            half3 lo = c * half(1.0 / 12.92);
            half3 hi = ((((half(0.0785341) * c - half(0.2855580)) * c + half(0.6479435)) * c
                + half(0.5263413)) * c + half(0.0317843)) * c + half(0.0009548);
            return mix(lo, hi, step(half3(0.04045), c));
        }

        half3 linearToSrgb(half3 c) {
            float3 x = max(float3(c), float3(0.0));
            float3 lo = x * 12.92;
            float3 hi = 1.055 * pow(max(x, float3(0.0031308)), float3(1.0 / 2.4)) - 0.055;
            return half3(mix(lo, hi, step(float3(0.0031308), x)));
        }

        bool isSrgbSurface() {
            return all(lessThan(abs(srgbProbe.rgb - half3(64.0 / 255.0, 192.0 / 255.0, 32.0 / 255.0)), half3(0.004)));
        }

        float2 spanAndInv(half code) {
            return code < half(0.25) ? float2(1.0, 1.0)
                : (code < half(0.75) ? float2(2.0, 0.5) : float2(4.0, 0.25));
        }

        half3 sampleDot(float2 cell) {
            float2 t = clamp(cell, float2(0.0), gridMax) + 0.5;
            half3 c = now.eval(t).rgb;
            if (progress < 0.999) {
                c = mix(before.eval(t).rgb, c, half(progress));
            }
            return c;
        }

        float dotDist(float2 d) {
            float2 d2 = d * d;
            return circular > 0.5 ? sqrt(d2.x + d2.y) : sqrt(sqrt(dot(d2, d2)));
        }

        half halftoneScale(half3 light) {
            if (leastScale >= 1.0) return half(1.0);
            return clamp(sqrt(max(light.r, max(light.g, light.b)) * half(1.6667)), half(leastScale), half(1.0));
        }

        half coverage(float2 local, float2 si, float scale) {
            float2 d = abs((fract(local * si.y) - 0.5) * (si.x * pitch));
            float rPx = (0.5 * si.x * unit - gapPx) * scale;
            return half(clamp((rPx + 0.5) - dotDist(d), 0.0, 1.0));
        }

        half neighborCov(float2 nCell, float2 local, half scale,
                         float2 si0Now, float2 sup0Now, float2 si0Bef, float2 sup0Bef) {
            if (merging > 0.5) {
                float2 t = clamp(nCell, float2(0.0), gridMax) + 0.5;
                float2 siNow = spanAndInv(sizeNow.eval(t).r);
                float2 supNow = floor(nCell * siNow.y);
                half covNow = half(0.0);
                if (siNow.x != si0Now.x || supNow.x != sup0Now.x || supNow.y != sup0Now.y) {
                    float2 ctr = (supNow + 0.5) * siNow.x;
                    float rPx = (0.5 * siNow.x * unit - gapPx) * float(scale);
                    covNow = half(clamp((rPx + 0.5) - dotDist(abs((local - ctr) * pitch)), 0.0, 1.0));
                }
                if (progress < 0.999) {
                    float2 siBef = spanAndInv(sizeBefore.eval(t).r);
                    float2 supBef = floor(nCell * siBef.y);
                    half covBef = half(0.0);
                    if (siBef.x != si0Bef.x || supBef.x != sup0Bef.x || supBef.y != sup0Bef.y) {
                        float2 ctrB = (supBef + 0.5) * siBef.x;
                        float rPxB = (0.5 * siBef.x * unit - gapPx) * float(scale);
                        covBef = half(clamp((rPxB + 0.5) - dotDist(abs((local - ctrB) * pitch)), 0.0, 1.0));
                    }
                    return mix(covBef, covNow, half(progress));
                }
                return covNow;
            }
            float rPx = (dotLimit - 0.5) * float(scale);
            return half(clamp(rPx + 0.5 - dotDist(abs((local - (nCell + 0.5)) * pitch)), 0.0, 1.0));
        }

        half luminance(half3 color) {
            return dot(color, half3(0.2126, 0.7152, 0.0722));
        }

        half3 applyHdr(half3 lit, half3 tone) {
            half peak = max(tone.r, max(tone.g, tone.b));
            half level = clamp(mix(luminance(tone), peak, half(0.35)), half(0.0), half(1.0));
            half l3 = level * level * level;
            return lit * (half(1.0) + half(hdrCurve.x) * level) * (half(1.0) + half(hdrCurve.y) * l3);
        }

        half3 gapBacklight(float2 local, half3 baseSrgb, half3 baseLight) {
            half3 gap = srgbToLinear(baseSrgb * half(floorGain));
            float2 spot = local * 0.25;
            half3 glowSrgb = glowNow.eval(spot).rgb;
            if (progress < 0.999) {
                glowSrgb = mix(glowBefore.eval(spot).rgb, glowSrgb, half(progress));
            }
            half3 around = srgbToLinear(glowSrgb);
            half surrounding = luminance(around);
            half share = clamp(luminance(baseLight) / max(surrounding, half(0.001)), half(0.0), half(1.0));
            return gap + around * half(glowGain) * (half(0.24) + half(0.08) * smoothstep(half(0.2), half(0.8), surrounding))
                * mix(half(0.3), half(1.0), share);
        }

        half4 main(float2 position) {
            float2 local = (position - origin) * invPitch;
            float2 cell = clamp(floor(local), float2(0.0), gridMax);
            float2 rel = (local - (cell + 0.5)) * pitch;
            float2 sgn = float2(rel.x >= 0.0 ? 1.0 : -1.0, rel.y >= 0.0 ? 1.0 : -1.0);
            float2 edgeDist = 0.5 * pitch - abs(rel);

            if (seamless > 0.5) {
                float2 bleed = clamp(0.5 - edgeDist, float2(0.0), float2(0.5));
                if (bleed.x <= 0.0 && bleed.y <= 0.0) {
                    half3 color = sampleDot(cell);
                    if (hdrCurve.x <= 0.0) {
                        if (isSrgbSurface()) {
                            return half4(color, half(1.0));
                        }
                        return half4(fromLinearSrgb(srgbToLinear(color)), half(1.0));
                    }
                    half3 lit = srgbToLinear(color);
                    return half4(fromLinearSrgb(applyHdr(lit, lit)), half(1.0));
                }
                half3 l00 = srgbToLinear(sampleDot(cell));
                half3 lit;
                if (bleed.x > 0.0 && bleed.y > 0.0) {
                    half3 l10 = srgbToLinear(sampleDot(cell + float2(sgn.x, 0.0)));
                    half3 l01 = srgbToLinear(sampleDot(cell + float2(0.0, sgn.y)));
                    half3 l11 = srgbToLinear(sampleDot(cell + sgn));
                    half bx = half(bleed.x);
                    half by = half(bleed.y);
                    lit = mix(mix(l00, l10, bx), mix(l01, l11, bx), by);
                } else if (bleed.x > 0.0) {
                    half3 l10 = srgbToLinear(sampleDot(cell + float2(sgn.x, 0.0)));
                    lit = mix(l00, l10, half(bleed.x));
                } else {
                    half3 l01 = srgbToLinear(sampleDot(cell + float2(0.0, sgn.y)));
                    lit = mix(l00, l01, half(bleed.y));
                }
                if (hdrCurve.x > 0.0) lit = applyHdr(lit, lit);
                return half4(fromLinearSrgb(lit), half(1.0));
            }

            float2 crossReach = max(float2(0.0), float2(0.5) - (0.5 * pitch - (0.5 * unit - gapPx)));
            bool crossX = edgeDist.x < crossReach.x && (cell.x + sgn.x >= 0.0) && (cell.x + sgn.x <= gridMax.x);
            bool crossY = edgeDist.y < crossReach.y && (cell.y + sgn.y >= 0.0) && (cell.y + sgn.y <= gridMax.y);

            float2 texel = cell + 0.5;
            half3 c0 = sampleDot(cell);
            half scale0 = half(1.0);
            half3 l0 = half3(0.0);
            half3 ink0 = half3(0.0);
            bool needLinear = leastScale < 1.0 || crossX || crossY;
            if (needLinear) {
                l0 = srgbToLinear(c0);
                scale0 = halftoneScale(l0);
                ink0 = leastScale < 1.0 ? l0 / (scale0 * scale0) : l0;
            }

            float2 si0Now = float2(1.0, 1.0);
            float2 sup0Now = cell;
            float2 si0Bef = float2(1.0, 1.0);
            float2 sup0Bef = cell;
            half fill;
            if (merging > 0.5) {
                si0Now = spanAndInv(sizeNow.eval(texel).r);
                sup0Now = floor(cell * si0Now.y);
                fill = coverage(local, si0Now, float(scale0));
                if (progress < 0.999) {
                    si0Bef = spanAndInv(sizeBefore.eval(texel).r);
                    sup0Bef = floor(cell * si0Bef.y);
                    if (si0Bef.x != si0Now.x) {
                        fill = mix(coverage(local, si0Bef, float(scale0)), fill, half(progress));
                    }
                }
            } else {
                fill = half(clamp((dotLimit - 0.5) * float(scale0) + 0.5 - dotDist(abs(rel)), 0.0, 1.0));
            }

            if (!crossX && !crossY) {
                if (hdrCurve.x <= 0.0 && (floorGain <= 0.0 || fill >= half(1.0))) {
                    if (leastScale < 1.0) return half4(fromLinearSrgb(ink0) * fill, fill);
                    if (isSrgbSurface()) {
                        return half4(c0 * fill, fill);
                    }
                    return half4(fromLinearSrgb(srgbToLinear(c0)) * fill, fill);
                }
                if (!needLinear) {
                    l0 = srgbToLinear(c0);
                    ink0 = l0;
                }
                half3 lit = ink0;
                half3 tone = l0;
                half alpha = fill;
                if (floorGain > 0.0) {
                    if (fill < half(1.0)) {
                        half3 gap = gapBacklight(local, c0, l0);
                        lit = mix(gap, ink0, fill);
                        tone = mix(gap, l0, fill);
                    }
                    alpha = half(1.0);
                }
                if (hdrCurve.x > 0.0) lit = applyHdr(lit, tone);
                return half4(fromLinearSrgb(lit) * alpha, alpha);
            }

            float fillF = float(fill);
            float3 inkSum = float3(ink0) * fillF;
            float3 toneSum = float3(l0) * fillF;
            if (crossX) {
                float2 nX = cell + float2(sgn.x, 0.0);
                half3 lN = srgbToLinear(sampleDot(nX));
                half sN = halftoneScale(lN);
                float fN = float(neighborCov(nX, local, sN, si0Now, sup0Now, si0Bef, sup0Bef));
                if (fN > 0.0) {
                    float3 lNF = float3(lN);
                    float sNF = float(sN);
                    float3 inkN = leastScale < 1.0 ? lNF / (sNF * sNF) : lNF;
                    inkSum += inkN * fN;
                    toneSum += lNF * fN;
                    fillF += fN;
                }
            }
            if (crossY) {
                float2 nY = cell + float2(0.0, sgn.y);
                half3 lN = srgbToLinear(sampleDot(nY));
                half sN = halftoneScale(lN);
                float fN = float(neighborCov(nY, local, sN, si0Now, sup0Now, si0Bef, sup0Bef));
                if (fN > 0.0) {
                    float3 lNF = float3(lN);
                    float sNF = float(sN);
                    float3 inkN = leastScale < 1.0 ? lNF / (sNF * sNF) : lNF;
                    inkSum += inkN * fN;
                    toneSum += lNF * fN;
                    fillF += fN;
                }
            }
            if (crossX && crossY) {
                float2 nXY = cell + sgn;
                half3 lN = srgbToLinear(sampleDot(nXY));
                half sN = halftoneScale(lN);
                float fN = float(neighborCov(nXY, local, sN, si0Now, sup0Now, si0Bef, sup0Bef));
                if (fN > 0.0) {
                    float3 lNF = float3(lN);
                    float sNF = float(sN);
                    float3 inkN = leastScale < 1.0 ? lNF / (sNF * sNF) : lNF;
                    inkSum += inkN * fN;
                    toneSum += lNF * fN;
                    fillF += fN;
                }
            }

            if (fillF > 1.0) {
                float invF = 1.0 / fillF;
                inkSum *= invF;
                toneSum *= invF;
                fillF = 1.0;
            }

            float safeFill = max(fillF, 0.0001);
            half fillH = half(fillF);
            if (hdrCurve.x <= 0.0 && (floorGain <= 0.0 || fillF >= 1.0)) {
                if (fillF <= 0.0001) return half4(0.0);
                return half4(fromLinearSrgb(half3(inkSum / safeFill)) * fillH, fillH);
            }

            half3 lit = half3(inkSum);
            half3 tone = half3(toneSum);
            half alpha = fillH;
            if (floorGain > 0.0) {
                if (fillF < 1.0) {
                    half3 baseLight = fillF > 0.0001 ? half3(toneSum / safeFill) : l0;
                    half3 gap = gapBacklight(local, linearToSrgb(baseLight), baseLight);
                    float rem = 1.0 - fillF;
                    lit = half3(float3(gap) * rem + inkSum);
                    tone = half3(float3(gap) * rem + toneSum);
                }
                alpha = half(1.0);
            } else {
                float invF = fillF > 0.0001 ? 1.0 / safeFill : 0.0;
                lit = half3(inkSum * invF);
                tone = half3(toneSum * invF);
            }
            if (hdrCurve.x > 0.0) lit = applyHdr(lit, tone);
            return half4(fromLinearSrgb(lit) * alpha, alpha);
        }
        """;

    private static final class Texture {
        final Bitmap dotPixels;
        Bitmap sizePixels;
        Bitmap glowPixels;
        BitmapShader dots;
        BitmapShader sizes;
        BitmapShader glow;
        float brightness;
        boolean hasBrightness;
        long lastDrawnPass;

        private Texture(Bitmap dotPixels) {
            this.dotPixels = dotPixels;
        }

        static Texture create(int width, int height) {
            Bitmap dots = bitmap(width, height);
            return dots != null ? new Texture(dots) : null;
        }

        boolean upload(TerminalImage image, int width, int height, boolean glowing, boolean needBrightness) {
            boolean merging = (image.effects & TerminalImage.EFFECT_MERGE_FLAT) != 0;
            if (merging && sizePixels == null) {
                sizePixels = bitmap(width, height);
                if (sizePixels == null) return false;
            }
            if (glowing && glowPixels == null) {
                glowPixels = bitmap((width + GLOW_CELL - 1) / GLOW_CELL, (height + GLOW_CELL - 1) / GLOW_CELL);
                if (glowPixels == null) return false;
            }
            Bitmap sizesTarget = merging ? sizePixels : null;
            Bitmap glowTarget = glowing ? glowPixels : null;
            boolean computeBrightness = glowing || needBrightness;
            float measured;
            if (image.dotData != null) {
                measured = DotPixels.upload(image.dotData, width, height, dotPixels, sizesTarget, glowTarget,
                    computeBrightness);
            } else if (image.nativeGeneration != 0L) {
                measured = DotPixels.uploadNative(image.nativeGeneration, width, height, dotPixels, sizesTarget,
                    glowTarget, computeBrightness);
            } else {
                return false;
            }
            if (measured < 0f) return false;
            brightness = measured;
            hasBrightness = computeBrightness;
            dots = sampler(dotPixels, BitmapShader.FILTER_MODE_NEAREST);
            sizes = merging ? sampler(sizePixels, BitmapShader.FILTER_MODE_NEAREST) : dots;
            glow = glowing ? sampler(glowPixels, BitmapShader.FILTER_MODE_LINEAR) : dots;
            return true;
        }

        boolean blend(Texture from, Texture to, float progress, boolean merging, boolean glowing) {
            int weight = Math.max(0, Math.min(256, Math.round(progress * 256f)));
            if (!DotPixels.blend(from.dotPixels, to.dotPixels, dotPixels, weight)) return false;
            dots = sampler(dotPixels, BitmapShader.FILTER_MODE_NEAREST);
            if (merging && from.sizePixels != null && to.sizePixels != null) {
                if (sizePixels == null) {
                    sizePixels = bitmap(dotPixels.getWidth(), dotPixels.getHeight());
                    if (sizePixels == null) return false;
                }
                if (!DotPixels.blend(from.sizePixels, to.sizePixels, sizePixels, progress >= 0.5f ? 256 : 0)) {
                    return false;
                }
                sizes = sampler(sizePixels, BitmapShader.FILTER_MODE_NEAREST);
            } else {
                sizes = dots;
            }
            if (glowing && from.glowPixels != null && to.glowPixels != null) {
                if (glowPixels == null) {
                    glowPixels = bitmap(to.glowPixels.getWidth(), to.glowPixels.getHeight());
                    if (glowPixels == null) return false;
                }
                if (!DotPixels.blend(from.glowPixels, to.glowPixels, glowPixels, weight)) return false;
                glow = sampler(glowPixels, BitmapShader.FILTER_MODE_LINEAR);
            } else {
                glow = dots;
            }
            float fromBrightness = from.hasBrightness ? from.brightness : to.brightness;
            brightness = fromBrightness + (to.brightness - fromBrightness) * progress;
            hasBrightness = to.hasBrightness;
            return true;
        }

        private static Bitmap bitmap(int width, int height) {
            try {
                return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            } catch (OutOfMemoryError ignored) {
                return null;
            }
        }

        private static BitmapShader sampler(Bitmap bitmap, int filter) {
            BitmapShader shader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            shader.setFilterMode(filter);
            return shader;
        }
    }

    private static final class Playback {
        final int width;
        final int height;
        final Texture[] pool = new Texture[MAX_POOL_SIZE];
        int poolCount;
        int allocCount;
        long generation;
        int effects;
        boolean glowing;
        Texture now;
        Texture before;
        long arrivedAt;
        float interval;
        float fadeMs;

        Playback(int width, int height) {
            this.width = width;
            this.height = height;
        }

        Texture acquire(long committedPass, Texture avoid) {
            for (int i = 0; i < poolCount; i++) {
                Texture candidate = pool[i];
                if (candidate != now && candidate != before && candidate != avoid
                        && candidate.lastDrawnPass <= committedPass) {
                    return candidate;
                }
            }
            if (poolCount >= MAX_POOL_SIZE) return null;
            Texture fresh = Texture.create(width, height);
            if (fresh == null) return null;
            pool[poolCount++] = fresh;
            allocCount++;
            return fresh;
        }

        float progress(long time) {
            if (before == now || fadeMs <= 0f) return 1f;
            float linear = Math.max(0f, Math.min(1f, (time - arrivedAt + FRAME_LEAD_MS) / fadeMs));
            return 1f - (1f - linear) * (1f - linear);
        }
    }

    private final RuntimeShader mShader = new RuntimeShader(SOURCE);
    private final Paint mPaint = new Paint();
    private final SparseArray<Playback> mPlaybacks = new SparseArray<>();
    private boolean mFading;
    private boolean mFadeEnabled;
    private float mDisplayHeadroom = 1f;
    private long mPassSeq;
    private long mCommittedPass;
    private boolean mInPass;
    private boolean mDrewInPass;

    LumaDotShader() {
        mShader.setColorUniform("srgbProbe", 0xFF40C020);
        mPaint.setShader(mShader);
    }

    void beginPass() {
        beginPass(mPassSeq + 1L);
    }

    void beginPass(long passSeq) {
        mInPass = true;
        mPassSeq = Math.max(mPassSeq + 1L, passSeq);
        mFading = false;
        mDrewInPass = false;
    }

    void endPass() {
        mInPass = false;
    }

    long lastPassSeq() {
        return mPassSeq;
    }

    boolean drewInLastPass() {
        return mDrewInPass;
    }

    long touchActivePass() {
        long next = mPassSeq + 1L;
        return touchActivePass(next) ? mPassSeq : 0L;
    }

    boolean touchActivePass(long passSeq) {
        int size = mPlaybacks.size();
        if (size == 0) return false;
        mPassSeq = Math.max(mPassSeq + 1L, passSeq);
        for (int i = 0; i < size; i++) {
            Playback playback = mPlaybacks.valueAt(i);
            if (playback.now != null) playback.now.lastDrawnPass = mPassSeq;
            if (playback.before != null) playback.before.lastDrawnPass = mPassSeq;
        }
        return true;
    }

    void onFrameCommitted(long passSeq) {
        if (passSeq > mCommittedPass) mCommittedPass = passSeq;
    }

    void onFrameCommitted() {
        if (mPassSeq > mCommittedPass) mCommittedPass = mPassSeq;
    }

    boolean isFading() {
        return mFading;
    }

    void setFadeEnabled(boolean enabled) {
        mFadeEnabled = enabled;
    }

    void setDisplayHeadroom(float headroom) {
        mDisplayHeadroom = Float.isFinite(headroom) ? Math.max(1f, headroom) : 1f;
    }

    void clear() {
        mPlaybacks.clear();
        mFading = false;
        mDrewInPass = false;
        mInPass = false;
    }

    void retain(List<TerminalImage> images) {
        int count = mPlaybacks.size();
        if (count == 0) return;
        int imageCount = images.size();
        for (int i = count - 1; i >= 0; i--) {
            int id = mPlaybacks.keyAt(i);
            boolean alive = false;
            for (int j = 0; j < imageCount; j++) {
                TerminalImage image = images.get(j);
                if (image.imageId == id && image.layout == TerminalImage.LAYOUT_DOTS_2X4) {
                    alive = true;
                    break;
                }
            }
            if (!alive) mPlaybacks.removeAt(i);
        }
    }

    int playbackCount() {
        return mPlaybacks.size();
    }

    int totalTextureAllocations() {
        int total = 0;
        for (int i = 0, n = mPlaybacks.size(); i < n; i++) {
            total += mPlaybacks.valueAt(i).allocCount;
        }
        return total;
    }

    boolean draw(Canvas canvas, TerminalImage image, float cellWidth, int cellHeight, float topInset, long time) {
        if (!Float.isFinite(cellWidth) || cellWidth <= 0f || cellHeight <= 0
                || !TerminalRenderer.isDotShaderEligible(image)) return false;
        if (!mInPass) {
            mPassSeq++;
            mFading = false;
        }
        int bgScale = Math.max(0, Math.min(64, image.bgScale));
        boolean glowing = bgScale > 0;
        boolean needBrightness = image.hdrPeak > 0;
        Playback playback = update(image, glowing, needBrightness, time);
        if (playback == null) return false;
        float progress = playback.progress(time);
        if (progress >= 1f) {
            playback.before = playback.now;
        } else {
            mFading = true;
        }

        boolean styled = image.dotRadiusPct >= 20 && image.dotRadiusPct <= 50;
        boolean roundShape = !styled || (image.effects & TerminalImage.EFFECT_ROUND) != 0;
        boolean merging = (image.effects & TerminalImage.EFFECT_MERGE_FLAT) != 0;
        boolean halftone = (image.effects & TerminalImage.EFFECT_HALFTONE) != 0;
        boolean seamlessMode = image.dotRadiusPct == 50 && !roundShape && !merging && !halftone;
        float originX = image.cells.left * cellWidth;
        float originY = topInset + image.cells.top * cellHeight;
        float pitchX = cellWidth * 0.5f;
        float pitchY = cellHeight * 0.25f;
        float unit = Math.min(pitchX, pitchY);
        float halfSize = Math.max(MIN_RADIUS_PX / unit,
            (styled ? image.dotRadiusPct : DEFAULT_RADIUS_PCT) * 0.01f);
        float gapPx = Math.max(0f, (0.5f - halfSize) * unit);
        float dotLimit = halfSize * unit + 0.5f;
        Texture now = playback.now;
        Texture before = playback.before;
        float beforeBrightness = before.hasBrightness ? before.brightness : now.brightness;
        float activeHeadroom = headroom(image.hdrPeak,
            beforeBrightness + (now.brightness - beforeBrightness) * progress);
        float bodyGain = 0f;
        float sparkGain = 0f;
        if (activeHeadroom > 1f) {
            float body = Math.min(activeHeadroom, 1.35f);
            bodyGain = body - 1f;
            sparkGain = activeHeadroom / body - 1f;
        }

        mShader.setInputBuffer("now", now.dots);
        mShader.setInputBuffer("before", before.dots);
        mShader.setInputBuffer("glowNow", now.glow);
        mShader.setInputBuffer("glowBefore", before.glow);
        mShader.setInputBuffer("sizeNow", now.sizes);
        mShader.setInputBuffer("sizeBefore", before.sizes);
        mShader.setFloatUniform("origin", originX, originY);
        mShader.setFloatUniform("pitch", pitchX, pitchY);
        mShader.setFloatUniform("invPitch", 1f / pitchX, 1f / pitchY);
        mShader.setFloatUniform("gridMax", playback.width - 1f, playback.height - 1f);
        mShader.setFloatUniform("unit", unit);
        mShader.setFloatUniform("gapPx", gapPx);
        mShader.setFloatUniform("dotLimit", dotLimit);
        mShader.setFloatUniform("circular", roundShape ? 1f : 0f);
        mShader.setFloatUniform("seamless", seamlessMode ? 1f : 0f);
        mShader.setFloatUniform("floorGain", bgScale / 256f);
        mShader.setFloatUniform("glowGain", bgScale / REFERENCE_BG_SCALE);
        mShader.setFloatUniform("progress", progress);
        mShader.setFloatUniform("merging", merging ? 1f : 0f);
        mShader.setFloatUniform("leastScale", halftone
            ? Math.min(1f, Math.max(MIN_HALFTONE_SCALE, MIN_RADIUS_PX / (halfSize * unit))) : 1f);
        mShader.setFloatUniform("hdrCurve", bodyGain, sparkGain);
        canvas.drawRect(originX, originY,
            originX + image.gridCols * cellWidth, originY + image.gridRows * cellHeight, mPaint);
        now.lastDrawnPass = mPassSeq;
        before.lastDrawnPass = mPassSeq;
        mDrewInPass = true;
        return true;
    }

    private float headroom(int hdrPeak, float brightness) {
        if (hdrPeak <= 0 || mDisplayHeadroom <= 1f) return 1f;
        float limit = Math.min(mDisplayHeadroom, hdrPeak * 0.1f);
        if (limit <= 1f) return 1f;
        float bright = Math.max(0f, Math.min(1f, (brightness - 0.25f) / 0.45f));
        return 1f + (limit - 1f) * (1f - 0.75f * bright);
    }

    private Playback update(TerminalImage image, boolean glowing, boolean needBrightness, long time) {
        int width = image.gridCols * 2;
        int height = image.gridRows * 4;
        Playback playback = mPlaybacks.get(image.imageId);
        if (playback == null || playback.width != width || playback.height != height) {
            playback = new Playback(width, height);
            mPlaybacks.put(image.imageId, playback);
        } else if (playback.now != null && playback.generation == image.generation && playback.effects == image.effects
                && playback.glowing == glowing && (!needBrightness || playback.now.hasBrightness)) {
            return playback;
        }

        long elapsed = time - playback.arrivedAt;
        boolean steady = playback.now != null && elapsed >= MIN_INTERVAL_MS && elapsed <= MAX_INTERVAL_MS;
        float nextInterval;
        if (!steady) {
            nextInterval = 0f;
        } else if (playback.interval <= 0f) {
            nextInterval = elapsed;
        } else {
            nextInterval = playback.interval + (elapsed - playback.interval) * 0.25f;
        }
        boolean fades = steady && mFadeEnabled && (image.effects & TerminalImage.EFFECT_NO_FADE) == 0
            && playback.effects == image.effects && playback.glowing == glowing;

        boolean merging = (image.effects & TerminalImage.EFFECT_MERGE_FLAT) != 0;
        Texture shown = playback.now;
        Texture blended = null;
        float progress = playback.progress(time);
        if (fades && progress < 1f) {
            blended = playback.acquire(mCommittedPass, null);
            if (blended != null && blended.blend(playback.before, playback.now, progress, merging, glowing)) {
                shown = blended;
            } else {
                blended = null;
            }
        }
        Texture fresh = playback.acquire(mCommittedPass, blended);
        if (fresh == null) {
            if (playback.poolCount == 0) mPlaybacks.remove(image.imageId);
            return null;
        }
        if (!fresh.upload(image, width, height, glowing, needBrightness)) {
            if (playback.now != null && image.dotData == null && image.nativeGeneration != 0L
                    && playback.effects == image.effects && playback.glowing == glowing) {
                return playback;
            }
            mPlaybacks.remove(image.imageId);
            return null;
        }
        playback.interval = nextInterval;
        playback.fadeMs = nextInterval * FADE_SHARE;
        playback.arrivedAt = time;
        playback.generation = image.generation;
        playback.effects = image.effects;
        playback.glowing = glowing;
        playback.now = fresh;
        playback.before = fades ? shown : fresh;
        return playback;
    }
}
