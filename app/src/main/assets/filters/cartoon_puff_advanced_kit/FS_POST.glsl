#version 300 es
            precision mediump float;
            in vec2 vTexCoord;
            uniform sampler2D uSceneTex;
            uniform sampler2D uSkinMaskTex;
            uniform int uHasSkinMask;
            uniform sampler2D uLutTex;
            uniform int uHasLutTex;
            uniform vec4 uLutParams; // x=gridSize, y=tilesPerRow, z=texWidth, w=texHeight
            uniform sampler2D uDepthTex;
            uniform int uHasDepthTex;
            uniform float uDepthNear;
            uniform float uDepthFar;
            uniform vec2 uTexelSize;
            uniform vec2 uRawTexelSize;
            uniform int uEffectType; // 0=colorGrade, 1=blur, 2=skinSoften/bilateral, 3=softFocus, 4=warp, 5=colorMatrix, 6=vignette, 7=lut, 8=grain, 9=sharpen
            uniform float uWarmth;
            uniform float uContrast;
            uniform float uSaturation;
            uniform float uExposure;
            uniform float uRadius;
            uniform float uAmount;
            uniform float uEdgePreserve;
            uniform float uDetailPreserve;
            uniform float uThreshold;
            uniform float uIntensity;
            uniform float uHueDeg;
            uniform float uTint;
            uniform float uSepia;
            uniform float uBw;
            uniform float uVigSoftness;
            uniform float uSeed;
            uniform float uLumaWeight;
            uniform vec2 uFaceCenter;
            uniform vec2 uFaceHalfExtents;
            uniform vec2 uLeftJaw;
            uniform vec2 uRightJaw;
            uniform vec2 uLeftEye;
            uniform vec2 uRightEye;
            uniform vec2 uLeftAla;
            uniform vec2 uRightAla;
            uniform vec2 uNoseTip;
            uniform vec2 uChinTip;
            uniform vec4 uWarpWeights;
            uniform vec4 uCartoonFrame;
            uniform vec4 uCartoonAxes;
            uniform vec4 uCartoonOval;
            uniform vec4 uCartoonRegions[7];
            uniform vec2 uCartoonScales[7];
            uniform float uCartoonStrength;
            out vec4 fragColor;

            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            vec3 sampleLut3D(vec3 color) {
                vec3 c = clamp(color, 0.0, 1.0);
                float gridSize = max(4.0, uLutParams.x);
                float tilesPerRow = max(1.0, uLutParams.y);
                vec2 texSize = max(vec2(16.0), uLutParams.zw);
                float maxIdx = gridSize - 1.0;

                float blueColor = c.b * maxIdx;
                float b0 = floor(blueColor);
                float b1 = min(maxIdx, b0 + 1.0);
                float fb = blueColor - b0;

                vec2 quad0 = vec2(mod(b0, tilesPerRow), floor(b0 / tilesPerRow));
                vec2 quad1 = vec2(mod(b1, tilesPerRow), floor(b1 / tilesPerRow));

                // Clamp within [0.5, gridSize - 0.5] inside each slice tile so hardware bilinear filtering
                // never bleeds across adjacent blue slice boundaries.
                vec2 slicePos = clamp(vec2(0.5) + c.rg * maxIdx, vec2(0.5), vec2(gridSize - 0.5));
                vec2 uv0 = (quad0 * gridSize + slicePos) / texSize;
                vec2 uv1 = (quad1 * gridSize + slicePos) / texSize;

                vec3 s0 = texture(uLutTex, uv0).rgb;
                vec3 s1 = texture(uLutTex, uv1).rgb;
                return mix(s0, s1, fb);
            }

            float cartoonTaper(float t) {
                float q = clamp(t, 0.0, 1.0);
                return 1.0 - q*q*(3.0-2.0*q);
            }
            float cartoonAxis(float d, float radius, float scale) {
                float t=abs(d)/radius;
                if (t>=1.0) return d;
                return d*(1.0+(1.0/scale-1.0)*cartoonTaper(t));
            }
            vec2 cartoonSample(vec2 p) {
                if (uCartoonStrength<=0.0) return p;
                vec2 t=(p-uCartoonFrame.xy)*vec2(uCartoonFrame.z,1.0)/uCartoonFrame.w;
                vec2 q=vec2(dot(t,uCartoonAxes.xy),dot(t,uCartoonAxes.zw));
                float d=length((q-uCartoonOval.xy)/uCartoonOval.zw);
                if (d>=1.0) return p;
                float w=clamp(uCartoonStrength,0.0,1.0)*cartoonTaper((d-0.70)/0.30);
                for (int i=0;i<7;i++) {
                    vec4 r=uCartoonRegions[i];
                    vec2 delta=q-r.xy;
                    if (abs(delta.x)>=r.z || abs(delta.y)>=r.w) continue;
                    float sx=1.0+(uCartoonScales[i].x-1.0)*w*cartoonTaper(abs(delta.y)/r.w);
                    float ndx=cartoonAxis(delta.x,r.z,sx);
                    float sy=1.0+(uCartoonScales[i].y-1.0)*w*cartoonTaper(abs(ndx)/r.z);
                    q=r.xy+vec2(ndx,cartoonAxis(delta.y,r.w,sy));
                }
                vec2 outUv=uCartoonFrame.xy+(q.x*uCartoonAxes.xy+q.y*uCartoonAxes.zw)
                    *uCartoonFrame.w/vec2(uCartoonFrame.z,1.0);
                return clamp(outUv,vec2(0.0),vec2(1.0));
            }
            void main() {
                if (uEffectType==11) {
                    vec2 src=cartoonSample(vec2(vTexCoord.x,1.0-vTexCoord.y));
                    vec4 sampled=texture(uSceneTex,vec2(src.x,1.0-src.y));
                    fragColor=vec4(sampled.rgb,texture(uSceneTex,vTexCoord).a);
                    return;
                }
                vec4 baseSample = texture(uSceneTex, vTexCoord);
                vec3 orig = baseSample.rgb;
                vec3 res = orig;
                vec2 viewUv = vec2(vTexCoord.x, 1.0 - vTexCoord.y);
                float maskW = (uHasSkinMask == 1) ? texture(uSkinMaskTex, viewUv).r : 1.0;

                if (uEffectType == 0) {
                    vec3 c = orig * exp2(uExposure);
                    c.r += uWarmth * 0.08;
                    c.g += uTint * 0.08;
                    c.b -= uWarmth * 0.08;
                    c = (c - 0.5) * uContrast + 0.5;
                    float y = luma(c);
                    c = mix(vec3(y), c, uSaturation);
                    res = clamp(c, 0.0, 1.0);
                } else if (uEffectType == 1) {
                    vec2 stepUv = uTexelSize * max(uRadius, 0.0);
                    vec3 sum = vec3(0.0);
                    sum += texture(uSceneTex, vTexCoord + vec2(-stepUv.x, -stepUv.y)).rgb * 0.0625;
                    sum += texture(uSceneTex, vTexCoord + vec2( 0.0,      -stepUv.y)).rgb * 0.1250;
                    sum += texture(uSceneTex, vTexCoord + vec2( stepUv.x, -stepUv.y)).rgb * 0.0625;
                    sum += texture(uSceneTex, vTexCoord + vec2(-stepUv.x,  0.0     )).rgb * 0.1250;
                    sum += orig * 0.2500;
                    sum += texture(uSceneTex, vTexCoord + vec2( stepUv.x,  0.0     )).rgb * 0.1250;
                    sum += texture(uSceneTex, vTexCoord + vec2(-stepUv.x,  stepUv.y)).rgb * 0.0625;
                    sum += texture(uSceneTex, vTexCoord + vec2( 0.0,       stepUv.y)).rgb * 0.1250;
                    sum += texture(uSceneTex, vTexCoord + vec2( stepUv.x,  stepUv.y)).rgb * 0.0625;
                    res = mix(orig, sum, clamp(uAmount, 0.0, 1.0));
                } else if (uEffectType == 2) {
                    if (maskW > 0.001) {
                        vec2 stepUv = uTexelSize * max(uRadius, 1.0);
                        float centerY = luma(orig);
                        float sigmaRange = max(0.05, (1.0 - uEdgePreserve * 0.78) * 0.38);
                        vec3 accum = orig;
                        float wSum = 1.0;
                        vec3 tightSum = orig;
                        float tightWSum = 1.0;

                        vec2 offsets[12] = vec2[](
                            vec2(-stepUv.x, 0.0), vec2(stepUv.x, 0.0),
                            vec2(0.0, -stepUv.y), vec2(0.0, stepUv.y),
                            vec2(-stepUv.x, -stepUv.y), vec2(stepUv.x, -stepUv.y),
                            vec2(-stepUv.x, stepUv.y), vec2(stepUv.x, stepUv.y),
                            vec2(-stepUv.x * 2.0, 0.0), vec2(stepUv.x * 2.0, 0.0),
                            vec2(0.0, -stepUv.y * 2.0), vec2(0.0, stepUv.y * 2.0)
                        );
                        for (int i = 0; i < 12; i++) {
                            vec3 s = texture(uSceneTex, vTexCoord + offsets[i]).rgb;
                            float dy = abs(luma(s) - centerY);
                            float w = exp(-(dy * dy) / (2.0 * sigmaRange * sigmaRange));
                            accum += s * w;
                            wSum += w;
                            if (i < 8) {
                                vec3 st = texture(uSceneTex, vTexCoord + offsets[i] * 0.5).rgb;
                                tightSum += st;
                                tightWSum += 1.0;
                            }
                        }
                        vec3 smoothRgb = accum / wSum;
                        vec3 tightAvg = tightSum / tightWSum;
                        vec3 highFreqPores = orig - tightAvg;
                        vec3 detailedSmooth = clamp(smoothRgb + highFreqPores * (uDetailPreserve * 0.22), 0.0, 1.0);
                        float effAmount = clamp(uAmount * 1.45, 0.0, 1.0);
                        res = mix(orig, detailedSmooth, clamp(effAmount, 0.0, 1.0));
                    }
                } else if (uEffectType == 3) {
                    vec2 stepUv = uTexelSize * max(uRadius, 1.0);
                    vec3 bloom = vec3(0.0);
                    float wSum = 0.0;
                    vec2 kOff[8] = vec2[](
                        vec2(-stepUv.x, -stepUv.y), vec2(stepUv.x, -stepUv.y),
                        vec2(-stepUv.x,  stepUv.y), vec2(stepUv.x,  stepUv.y),
                        vec2(-stepUv.x * 2.0, 0.0), vec2(stepUv.x * 2.0, 0.0),
                        vec2(0.0, -stepUv.y * 2.0), vec2(0.0, stepUv.y * 2.0)
                    );
                    for (int i = 0; i < 8; i++) {
                        vec3 s = texture(uSceneTex, vTexCoord + kOff[i]).rgb;
                        float sy = luma(s);
                        float hw = smoothstep(uThreshold * 0.65, 1.0, sy);
                        bloom += s * (0.25 + 0.75 * hw);
                        wSum += 1.0;
                    }
                    bloom /= max(wSum, 1.0);
                    bloom.r += uWarmth * 0.06;
                    bloom.b -= uWarmth * 0.06;
                    bloom = clamp(bloom, 0.0, 1.0);
                    vec3 screened = 1.0 - (1.0 - orig) * (1.0 - bloom * 0.65);
                    float darkGuard = smoothstep(0.08, 0.35, luma(orig));
                    res = mix(orig, screened, clamp(uAmount, 0.0, 1.0) * (0.35 + 0.65 * darkGuard));
                } else if (uEffectType == 4) {
                    vec2 normOval = (viewUv - uFaceCenter) / max(uFaceHalfExtents * 1.05, vec2(0.05));
                    float ovalDistSq = dot(normOval, normOval);
                    if (ovalDistSq < 1.0) {
                        float env = 1.0 - smoothstep(0.72, 1.0, sqrt(ovalDistSq));
                        vec2 dUv = vec2(0.0);
                        float fw = uFaceHalfExtents.x * 2.0;

                        // 1. Jaw Slim (uWarpWeights.x)
                        if (abs(uWarpWeights.x) > 0.001) {
                            float jRad = max(0.03, fw * uRadius * 0.85);
                            float dL = distance(viewUv, uLeftJaw);
                            if (dL < jRad) {
                                float w = 1.0 - smoothstep(0.0, jRad, dL);
                                dUv.x += sign(uFaceCenter.x - uLeftJaw.x) * fw * 0.06 * uWarpWeights.x * w;
                                dUv.y -= fw * 0.06 * 0.18 * uWarpWeights.x * w;
                            }
                            float dR = distance(viewUv, uRightJaw);
                            if (dR < jRad) {
                                float w = 1.0 - smoothstep(0.0, jRad, dR);
                                dUv.x += sign(uFaceCenter.x - uRightJaw.x) * fw * 0.06 * uWarpWeights.x * w;
                                dUv.y -= fw * 0.06 * 0.18 * uWarpWeights.x * w;
                            }
                        }

                        // 2. Eye Enlarge (uWarpWeights.y)
                        if (abs(uWarpWeights.y) > 0.001) {
                            float eyeRad = max(0.025, fw * 0.22);
                            vec2 toLEye = viewUv - uLeftEye;
                            float dLEye = length(toLEye);
                            if (dLEye < eyeRad && dLEye > 0.0001) {
                                float t = dLEye / eyeRad;
                                float bulge = (1.0 - t * t) * uWarpWeights.y * 0.24;
                                dUv += toLEye * bulge;
                            }
                            vec2 toREye = viewUv - uRightEye;
                            float dREye = length(toREye);
                            if (dREye < eyeRad && dREye > 0.0001) {
                                float t = dREye / eyeRad;
                                float bulge = (1.0 - t * t) * uWarpWeights.y * 0.24;
                                dUv += toREye * bulge;
                            }
                        }

                        // 3. Nose Slim (uWarpWeights.z)
                        if (abs(uWarpWeights.z) > 0.001) {
                            float noseRad = max(0.02, fw * 0.20);
                            float dLAla = distance(viewUv, uLeftAla);
                            if (dLAla < noseRad) {
                                float w = 1.0 - smoothstep(0.0, noseRad, dLAla);
                                dUv.x += sign(uNoseTip.x - uLeftAla.x) * fw * 0.038 * uWarpWeights.z * w;
                            }
                            float dRAla = distance(viewUv, uRightAla);
                            if (dRAla < noseRad) {
                                float w = 1.0 - smoothstep(0.0, noseRad, dRAla);
                                dUv.x += sign(uNoseTip.x - uRightAla.x) * fw * 0.038 * uWarpWeights.z * w;
                            }
                        }

                        // 4. Chin V-Line (uWarpWeights.w)
                        if (abs(uWarpWeights.w) > 0.001) {
                            float chinRad = max(0.03, fw * 0.34);
                            float dChin = distance(viewUv, uChinTip);
                            if (dChin < chinRad) {
                                float w = 1.0 - smoothstep(0.0, chinRad, dChin);
                                dUv.y -= fw * 0.045 * uWarpWeights.w * w;
                                dUv.x += (uChinTip.x - viewUv.x) * 0.16 * uWarpWeights.w * w;
                            }
                        }

                        vec2 sampleUv = clamp(vTexCoord - vec2(dUv.x, -dUv.y) * env, vec2(0.0), vec2(1.0));
                        res = texture(uSceneTex, sampleUv).rgb;
                    }
                } else if (uEffectType == 5) {
                    vec3 c = orig + vec3(uExposure);
                    c = (c - 0.5) * uContrast + 0.5;
                    if (abs(uHueDeg) > 0.01) {
                        float rad = uHueDeg * 0.0174532925;
                        float cosH = cos(rad);
                        float sinH = sin(rad);
                        float yiqY = dot(c, vec3(0.299, 0.587, 0.114));
                        float yiqI = dot(c, vec3(0.596, -0.274, -0.322));
                        float yiqQ = dot(c, vec3(0.211, -0.523, 0.312));
                        float iRot = yiqI * cosH - yiqQ * sinH;
                        float qRot = yiqI * sinH + yiqQ * cosH;
                        c = vec3(
                            yiqY + 0.956 * iRot + 0.621 * qRot,
                            yiqY - 0.272 * iRot - 0.647 * qRot,
                            yiqY - 1.106 * iRot + 1.703 * qRot
                        );
                    }
                    c.r += uWarmth * 0.12;
                    c.b -= uWarmth * 0.12;
                    c.g += uTint * 0.10;
                    float y = luma(c);
                    c = mix(vec3(y), c, uSaturation);
                    vec3 sepiaRgb = vec3(y * 1.12, y * 0.95, y * 0.74);
                    c = mix(c, sepiaRgb, clamp(uSepia, 0.0, 1.0));
                    float bwLuma = luma(c);
                    c = mix(c, vec3(bwLuma), clamp(uBw, 0.0, 1.0));
                    res = clamp(c, 0.0, 1.0);
                } else if (uEffectType == 6) {
                    vec2 centered = (vTexCoord - vec2(0.5)) * 2.0;
                    float dist = length(centered);
                    float vig = 1.0 - smoothstep(uRadius, uRadius + max(uVigSoftness, 0.01), dist) * clamp(uAmount, 0.0, 1.0);
                    res = clamp(orig * vig, 0.0, 1.0);
                } else if (uEffectType == 7) {
                    vec3 lutColor;
                    if (uHasLutTex == 1) {
                        lutColor = sampleLut3D(orig);
                    } else {
                        vec3 sc = orig * orig * (3.0 - 2.0 * orig);
                        vec3 baseC = mix(orig, sc, 0.35);
                        float y = clamp(luma(baseC), 0.0, 1.0);
                        float shadowW = (1.0 - y) * (1.0 - y);
                        float highlightW = y * y;
                        float midtoneW = clamp(4.0 * y * (1.0 - y), 0.0, 1.0);
                        float warmExcess = clamp(baseC.r - baseC.b, 0.0, 1.0) * clamp(1.0 - abs(baseC.g - (baseC.r * 0.62 + baseC.b * 0.38)), 0.0, 1.0);
                        float skinW = clamp(warmExcess * 1.8, 0.0, 1.0) * midtoneW;
                        float shadowProtect = 1.0 - skinW * 0.65;
                        vec3 tealShadows = vec3(-0.028, 0.014, 0.036) * (shadowW * shadowProtect);
                        vec3 creamyHighlights = vec3(0.034, 0.022, -0.018) * highlightW;
                        vec3 rosyMidtones = vec3(0.026, 0.006, 0.010) * midtoneW + vec3(0.018, 0.004, 0.008) * skinW;
                        lutColor = clamp(baseC + tealShadows + creamyHighlights + rosyMidtones, 0.0, 1.0);
                    }
                    res = mix(orig, lutColor, clamp(uAmount, 0.0, 1.0));
                } else if (uEffectType == 8) {
                    vec2 rawStep = max(uRawTexelSize, vec2(1.0 / 4096.0));
                    vec2 grainCell = floor(viewUv / max(rawStep * max(uRadius, 0.25), vec2(0.0001)));
                    vec2 seedVec = grainCell + vec2(uSeed * 0.137, uSeed * 0.293);
                    float n = fract(sin(dot(seedVec, vec2(12.9898, 78.233))) * 43758.5453) - 0.5;
                    float y = luma(orig);
                    float lw = clamp(uLumaWeight, 0.0, 1.0);
                    float midtoneWeight = (1.0 - lw) + lw * (4.0 * y * (1.0 - y));
                    float delta = n * clamp(uAmount, 0.0, 1.0) * 0.32 * midtoneWeight;
                    res = clamp(orig + vec3(delta), 0.0, 1.0);
                } else if (uEffectType == 9) {
                    // Use true 1-pixel unscaled texel step so micro-contrast sharpening matches CPU stepPx without coarse halos
                    vec2 rawStep = max(uRawTexelSize, vec2(1.0 / 4096.0));
                    vec2 stepUv = rawStep * max(uRadius, 0.5);
                    vec3 nL = texture(uSceneTex, vTexCoord + vec2(-stepUv.x, 0.0)).rgb;
                    vec3 nR = texture(uSceneTex, vTexCoord + vec2( stepUv.x, 0.0)).rgb;
                    vec3 nU = texture(uSceneTex, vTexCoord + vec2(0.0, -stepUv.y)).rgb;
                    vec3 nD = texture(uSceneTex, vTexCoord + vec2(0.0,  stepUv.y)).rgb;
                    vec3 blurCross = 0.25 * (nL + nR + nU + nD);
                    vec3 highPass = orig - blurCross;
                    float hpMag = length(highPass);
                    float coring = smoothstep(uThreshold, uThreshold + 0.04, hpMag);
                    res = clamp(orig + highPass * (clamp(uAmount, 0.0, 1.0) * 1.6 * coring), 0.0, 1.0);
                } else if (uEffectType == 10) {
                    // R4b depth-consuming pass: darken fragments beyond uDepthFar.
                    if (uHasDepthTex == 1) {
                        float sceneDepth = texture(uDepthTex, vTexCoord).r;
                        float fade = smoothstep(uDepthNear, max(uDepthFar, uDepthNear + 0.0001), sceneDepth);
                        res = mix(orig, vec3(0.0), fade * clamp(uAmount, 0.0, 1.0));
                    }
                }

                float effMix = clamp(uIntensity * maskW, 0.0, 1.0);
                fragColor = vec4(mix(orig, res, effMix), baseSample.a);
            }
        