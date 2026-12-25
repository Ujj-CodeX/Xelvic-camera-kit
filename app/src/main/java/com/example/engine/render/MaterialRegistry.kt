package com.example.engine.render

import android.opengl.GLES30
import android.util.Log

/**
 * MaterialRegistry: Owns compiled GL shader programs for engine material templates:
 * unlit@1, lambert@1, faceTexture@1.
 */
class MaterialRegistry {

    companion object {
        private const val TAG = "MaterialRegistry"

        /**
         * Category 10 W4.6: opt-in contour-driven deformable 2D transfer geometry shared by the
         * unlit, lambert and PBR fragment shaders. Destination contour triangles are mapped to
         * live source landmark contour triangles (piecewise-linear warp); the mask follows the
         * destination contour distance instead of an ellipse, with subtle boundary colour
         * matching against the authored colour. Compiled uniform arrays are static per draw.
         */
        internal const val TRANSFER_CONTOUR_GLSL = """
            uniform int uTransferMode;
            uniform int uTransferContourCount;
            uniform int uTransferInnerCount;
            uniform vec2 uTransferDestContour[20];
            uniform vec2 uTransferSrcContour[20];
            uniform vec2 uTransferDestInner[20];
            uniform vec2 uTransferSrcInner[20];
            uniform vec2 uTransferDestCenter;
            uniform vec2 uTransferSrcCenter;
            uniform vec2 uTransferDestInnerCenter;
            uniform vec2 uTransferSrcInnerCenter;
            uniform float uTransferDestScale;
            uniform float uTransferColorMatch;
            float transferCross2(vec2 a, vec2 b) { return a.x * b.y - a.y * b.x; }
            bool transferBary(vec2 p, vec2 a, vec2 b, vec2 c, out vec3 w) {
                float area = transferCross2(b - a, c - a);
                if (abs(area) < 1e-8) { w = vec3(0.0); return false; }
                float wb = transferCross2(p - a, c - a) / area;
                float wc = transferCross2(b - a, p - a) / area;
                float wa = 1.0 - wb - wc;
                w = vec3(wa, wb, wc);
                return wa >= -0.0002 && wb >= -0.0002 && wc >= -0.0002;
            }
            float transferSegDist(vec2 p, vec2 a, vec2 b) {
                vec2 ab = b - a;
                float t = clamp(dot(p - a, ab) / max(dot(ab, ab), 1e-9), 0.0, 1.0);
                return length(p - (a + ab * t));
            }
            bool transferContourSample(vec2 p, out vec2 srcUV, out float edgeDist) {
                srcUV = vec2(0.0);
                edgeDist = 0.0;
                int n = uTransferContourCount;
                if (n <= 0) return false;
                bool inside = false;
                if (uTransferInnerCount > 0) {
                    int m = uTransferInnerCount;
                    for (int i = 0; i < 20; i++) {
                        if (i >= m) break;
                        int j = i + 1;
                        if (j >= m) j = 0;
                        vec3 w;
                        if (transferBary(p, uTransferDestInnerCenter, uTransferDestInner[i], uTransferDestInner[j], w)) {
                            srcUV = w.x * uTransferSrcInnerCenter + w.y * uTransferSrcInner[i] + w.z * uTransferSrcInner[j];
                            inside = true;
                            break;
                        }
                    }
                    if (!inside) {
                        for (int i = 0; i < 20; i++) {
                            if (i >= n) break;
                            int j = i + 1;
                            if (j >= n) j = 0;
                            vec3 w;
                            if (transferBary(p, uTransferDestContour[i], uTransferDestContour[j], uTransferDestInner[j], w)) {
                                srcUV = w.x * uTransferSrcContour[i] + w.y * uTransferSrcContour[j] + w.z * uTransferSrcInner[j];
                                inside = true;
                                break;
                            }
                            if (transferBary(p, uTransferDestContour[i], uTransferDestInner[j], uTransferDestInner[i], w)) {
                                srcUV = w.x * uTransferSrcContour[i] + w.y * uTransferSrcInner[j] + w.z * uTransferSrcInner[i];
                                inside = true;
                                break;
                            }
                        }
                    }
                }
                if (!inside) {
                    for (int i = 0; i < 20; i++) {
                        if (i >= n) break;
                        int j = i + 1;
                        if (j >= n) j = 0;
                        vec3 w;
                        if (transferBary(p, uTransferDestCenter, uTransferDestContour[i], uTransferDestContour[j], w)) {
                            srcUV = w.x * uTransferSrcCenter + w.y * uTransferSrcContour[i] + w.z * uTransferSrcContour[j];
                            inside = true;
                            break;
                        }
                    }
                }
                if (!inside) return false;
                float md = 1.0e9;
                for (int i = 0; i < 20; i++) {
                    if (i >= n) break;
                    int j = i + 1;
                    if (j >= n) j = 0;
                    md = min(md, transferSegDist(p, uTransferDestContour[i], uTransferDestContour[j]));
                }
                edgeDist = md;
                return true;
            }
        """

        // Unlit Shaders (with optional uUvRect flipbook window: (u0, v0, uScale, vScale))
        internal const val VS_UNLIT = """#version 300 es
            layout(location = 0) in vec3 aPosition;
            layout(location = 2) in vec2 aTexCoord;
            uniform mat4 uMVP;
            uniform vec4 uUvRect;
            out vec2 vTexCoord;
            out vec2 vLocalUv;
            void main() {
                vec2 uvScale = (abs(uUvRect.z) > 0.0001 && abs(uUvRect.w) > 0.0001) ? uUvRect.zw : vec2(1.0, 1.0);
                vTexCoord = uUvRect.xy + aTexCoord * uvScale;
                vLocalUv = aTexCoord;
                gl_Position = uMVP * vec4(aPosition, 1.0);
            }
        """

        internal const val FS_UNLIT = """#version 300 es
            precision mediump float;
            in vec2 vTexCoord;
            in vec2 vLocalUv;
            uniform sampler2D uTexture;
            uniform vec4 uColor;
            uniform int uHasTexture;
            uniform sampler2D uCameraTexture;
            uniform int uHasCameraTexture;
            uniform int uHasTransfer;
            uniform float uTransferStrength;
            uniform float uTransferFeather;
            uniform vec4 uTransferFrame;
            """ + TRANSFER_CONTOUR_GLSL + """
            out vec4 fragColor;
            void main() {
                vec4 tex = (uHasTexture == 1) ? texture(uTexture, vTexCoord) : vec4(1.0);
                // Premultiplied alpha
                vec4 col = tex * uColor;
                vec3 outRgb = col.rgb * col.a;
                // Category 10 W4 (P-W4.2/P-W4.6): landmark-driven transfer over the authored region.
                if (uHasTransfer == 1 && uHasCameraTexture == 1 && uTransferStrength > 0.0001) {
                    if (uTransferMode == 1) {
                        vec2 cSrc;
                        float cDist;
                        if (transferContourSample(vLocalUv, cSrc, cDist)) {
                            float cw = max(0.0005, clamp(uTransferFeather, 0.0, 1.0) * max(uTransferDestScale, 0.0005));
                            float cm = smoothstep(0.0, cw, cDist) * clamp(uTransferStrength, 0.0, 1.0);
                            vec3 cam = texture(uCameraTexture, clamp(cSrc, 0.0, 1.0)).rgb;
                            float edgeF = 1.0 - smoothstep(0.0, cw, cDist);
                            cam = mix(cam, clamp(col.rgb, 0.0, 1.0), clamp(uTransferColorMatch, 0.0, 1.0) * edgeF);
                            outRgb = mix(outRgb, cam * col.a, cm);
                        }
                    } else {
                        vec2 d = (vLocalUv - 0.5) * 2.0;
                        float r = length(d);
                        float f = clamp(uTransferFeather, 0.0, 0.95);
                        float m = (1.0 - smoothstep(1.0 - f, 1.0, r)) * clamp(uTransferStrength, 0.0, 1.0);
                        vec2 srcUV = clamp(uTransferFrame.xy + d * uTransferFrame.zw, 0.0, 1.0);
                        vec3 cam = texture(uCameraTexture, srcUV).rgb;
                        outRgb = mix(outRgb, cam * col.a, m);
                    }
                }
                fragColor = vec4(outRgb, col.a);
            }
        """

        // Lambert Shaders (with view-space vViewPos, normal matrix, and optional Blinn-Phong specular + Fresnel rim sheen)
        internal const val VS_LAMBERT = """#version 300 es
            layout(location = 0) in vec3 aPosition;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec2 aTexCoord;
            layout(location = 3) in vec4 aJoints;
            layout(location = 4) in vec4 aWeights;
            uniform mat4 uMVP;
            uniform mat4 uModelView;
            uniform int uHasSkin;
            uniform mat4 uJoints[32];
            out vec3 vNormal;
            out vec3 vViewPos;
            out vec2 vTexCoord;
            void main() {
                vec3 position = aPosition;
                vec3 normal = aNormal;
                if (uHasSkin == 1) {
                    mat4 skin = aWeights.x * uJoints[int(aJoints.x)]
                              + aWeights.y * uJoints[int(aJoints.y)]
                              + aWeights.z * uJoints[int(aJoints.z)]
                              + aWeights.w * uJoints[int(aJoints.w)];
                    position = (skin * vec4(aPosition, 1.0)).xyz;
                    normal = mat3(skin) * aNormal;
                }
                vec4 viewPos4 = uModelView * vec4(position, 1.0);
                vViewPos = viewPos4.xyz;
                mat3 normalMat = transpose(inverse(mat3(uModelView)));
                vNormal = normalMat * normal;
                vTexCoord = aTexCoord;
                gl_Position = uMVP * vec4(position, 1.0);
            }
        """

        internal const val FS_LAMBERT = """#version 300 es
            precision mediump float;
            in vec3 vNormal;
            in vec3 vViewPos;
            in vec2 vTexCoord;
            uniform sampler2D uTexture;
            uniform vec4 uColor;
            uniform int uHasTexture;
            uniform vec3 uAmbient;
            uniform int uLightCount;
            uniform vec3 uLightDir[2];
            uniform vec3 uLightColor[2];
            uniform float uLightIntensity[2];
            uniform int uDoubleSided;
            uniform float uFresnelSheen;
            uniform int uAlphaMode;
            uniform float uAlphaCutoff;
            uniform sampler2D uCameraTexture;
            uniform int uHasCameraTexture;
            uniform int uHasTransfer;
            uniform float uTransferStrength;
            uniform float uTransferFeather;
            uniform vec4 uTransferFrame;
            """ + TRANSFER_CONTOUR_GLSL + """
            out vec4 fragColor;
            void main() {
                vec4 tex = (uHasTexture == 1) ? texture(uTexture, vTexCoord) : vec4(1.0);
                vec4 col = tex * uColor;
                if (uAlphaMode == 1 && col.a < uAlphaCutoff) {
                    discard;
                }
                float nLen = length(vNormal);
                vec3 N = (nLen > 0.0001) ? (vNormal / nLen) : vec3(0.0, 0.0, 1.0);
                if (uDoubleSided == 1 && !gl_FrontFacing) {
                    N = -N;
                }
                float vLen = length(vViewPos);
                vec3 V = (vLen > 0.0001) ? (-vViewPos / vLen) : vec3(0.0, 0.0, 1.0);
                float NdotV = max(dot(N, V), 0.0);

                vec3 diffuse = vec3(0.0);
                vec3 specular = vec3(0.0);
                if (uLightCount >= 1) {
                    float lLen0 = length(uLightDir[0]);
                    vec3 L0 = (lLen0 > 0.0001) ? (uLightDir[0] / lLen0) : vec3(0.0, 0.6, 0.8);
                    float NdotL0 = max(dot(N, L0), 0.0);
                    diffuse = uLightColor[0] * (NdotL0 * uLightIntensity[0]);
                    if (NdotL0 > 0.0) {
                        vec3 H0 = normalize(L0 + V);
                        float spec0 = pow(max(dot(N, H0), 0.0), 28.0) * 0.14;
                        specular += uLightColor[0] * (spec0 * uLightIntensity[0]);
                    }
                }
                if (uLightCount >= 2) {
                    float lLen1 = length(uLightDir[1]);
                    vec3 L1 = (lLen1 > 0.0001) ? (uLightDir[1] / lLen1) : vec3(0.0, 0.6, 0.8);
                    float NdotL1 = max(dot(N, L1), 0.0);
                    diffuse += uLightColor[1] * (NdotL1 * uLightIntensity[1]);
                    if (NdotL1 > 0.0) {
                        vec3 H1 = normalize(L1 + V);
                        float spec1 = pow(max(dot(N, H1), 0.0), 28.0) * 0.10;
                        specular += uLightColor[1] * (spec1 * uLightIntensity[1]);
                    }
                }
                float fresnel = pow(1.0 - NdotV, 3.0) * clamp(uFresnelSheen, 0.0, 0.5);
                vec3 lighting = clamp(uAmbient + diffuse, 0.0, 1.0);
                vec3 specAndRim = specular + vec3(fresnel * 0.25);
                float baseA = (uAlphaMode == 1) ? 1.0 : clamp(col.a, 0.0, 1.0);
                float specPeak = max(specAndRim.r, max(specAndRim.g, specAndRim.b));
                float outAlpha = clamp(baseA + specPeak * (1.0 - baseA) * 0.85, 0.0, 1.0);
                vec3 premulRgb = clamp(col.rgb * lighting * baseA + specAndRim * mix(baseA, 1.0, 0.85), 0.0, 1.0);
                // Category 10 W4 (P-W4.2/P-W4.6): landmark-driven transfer over the authored region.
                if (uHasTransfer == 1 && uHasCameraTexture == 1 && uTransferStrength > 0.0001) {
                    if (uTransferMode == 1) {
                        vec2 cSrc;
                        float cDist;
                        if (transferContourSample(vTexCoord, cSrc, cDist)) {
                            float cw = max(0.0005, clamp(uTransferFeather, 0.0, 1.0) * max(uTransferDestScale, 0.0005));
                            float cm = smoothstep(0.0, cw, cDist) * clamp(uTransferStrength, 0.0, 1.0);
                            vec3 cam = texture(uCameraTexture, clamp(cSrc, 0.0, 1.0)).rgb;
                            float edgeF = 1.0 - smoothstep(0.0, cw, cDist);
                            cam = mix(cam, clamp(col.rgb, 0.0, 1.0), clamp(uTransferColorMatch, 0.0, 1.0) * edgeF);
                            premulRgb = mix(premulRgb, cam * baseA, cm);
                        }
                    } else {
                        vec2 d = (vTexCoord - 0.5) * 2.0;
                        float r = length(d);
                        float f = clamp(uTransferFeather, 0.0, 0.95);
                        float m = (1.0 - smoothstep(1.0 - f, 1.0, r)) * clamp(uTransferStrength, 0.0, 1.0);
                        vec2 srcUV = clamp(uTransferFrame.xy + d * uTransferFrame.zw, 0.0, 1.0);
                        vec3 cam = texture(uCameraTexture, srcUV).rgb;
                        premulRgb = mix(premulRgb, cam * baseA, m);
                    }
                }
                fragColor = vec4(premulRgb, outAlpha);
            }
        """

        // PBR Shaders (material.pbr@1 — Linear sRGB workflow, Cook-Torrance GGX, Smith-Schlick G, Roughness-Aware Schlick Fresnel, Split-Sum Studio IBL)
        internal const val VS_PBR = """#version 300 es
            layout(location = 0) in vec3 aPosition;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec2 aTexCoord;
            layout(location = 3) in vec4 aJoints;
            layout(location = 4) in vec4 aWeights;
            uniform mat4 uMVP;
            uniform mat4 uModelView;
            uniform int uHasSkin;
            uniform mat4 uJoints[32];
            out vec3 vNormal;
            out vec3 vViewPos;
            out vec2 vTexCoord;
            void main() {
                vec3 position = aPosition;
                vec3 normal = aNormal;
                if (uHasSkin == 1) {
                    mat4 skin = aWeights.x * uJoints[int(aJoints.x)]
                              + aWeights.y * uJoints[int(aJoints.y)]
                              + aWeights.z * uJoints[int(aJoints.z)]
                              + aWeights.w * uJoints[int(aJoints.w)];
                    position = (skin * vec4(aPosition, 1.0)).xyz;
                    normal = mat3(skin) * aNormal;
                }
                vec4 viewPos4 = uModelView * vec4(position, 1.0);
                vViewPos = viewPos4.xyz;
                mat3 normalMat = transpose(inverse(mat3(uModelView)));
                vNormal = normalMat * normal;
                vTexCoord = aTexCoord;
                gl_Position = uMVP * vec4(position, 1.0);
            }
        """

        internal const val FS_PBR = """#version 300 es
            precision highp float;
            in vec3 vNormal;
            in vec3 vViewPos;
            in vec2 vTexCoord;
            uniform sampler2D uTexture;
            uniform sampler2D uMetallicRoughnessMap;
            uniform sampler2D uNormalMap;
            uniform sampler2D uOcclusionMap;
            uniform sampler2D uEmissiveMap;
            uniform vec4 uColor;
            uniform int uHasTexture;
            uniform int uHasMetallicRoughnessMap;
            uniform int uHasNormalMap;
            uniform int uHasOcclusionMap;
            uniform int uHasEmissiveMap;
            uniform float uMetallic;
            uniform float uRoughness;
            uniform float uNormalScale;
            uniform float uOcclusionStrength;
            uniform float uFresnelSheen;
            uniform vec3 uEmissive;
            uniform vec3 uAmbient;
            uniform int uLightCount;
            uniform vec3 uLightDir[2];
            uniform vec3 uLightColor[2];
            uniform float uLightIntensity[2];
            uniform int uDoubleSided;
            uniform int uAlphaMode;
            uniform float uAlphaCutoff;
            uniform sampler2D uCameraTexture;
            uniform int uHasCameraTexture;
            uniform int uHasTransfer;
            uniform float uTransferStrength;
            uniform float uTransferFeather;
            uniform vec4 uTransferFrame;
            """ + TRANSFER_CONTOUR_GLSL + """
            out vec4 fragColor;

            const float PI = 3.14159265359;

            float distributionGGX(float NdotH, float rough) {
                float a = rough * rough;
                float a2 = a * a;
                float NdotH2 = NdotH * NdotH;
                float denom = (NdotH2 * (a2 - 1.0) + 1.0);
                return a2 / max(PI * denom * denom, 0.0001);
            }

            float geometrySchlickGGX(float NdotV, float rough) {
                float r = (rough + 1.0);
                float k = (r * r) / 8.0;
                return NdotV / max(NdotV * (1.0 - k) + k, 0.0001);
            }

            float geometrySmith(float NdotV, float NdotL, float rough) {
                return geometrySchlickGGX(NdotV, rough) * geometrySchlickGGX(NdotL, rough);
            }

            vec3 fresnelSchlick(float cosTheta, vec3 F0) {
                return F0 + (1.0 - F0) * pow(clamp(1.0 - cosTheta, 0.0, 1.0), 5.0);
            }

            vec3 fresnelSchlickRoughness(float cosTheta, vec3 F0, float rough) {
                return F0 + (max(vec3(1.0 - rough), F0) - F0) * pow(clamp(1.0 - cosTheta, 0.0, 1.0), 5.0);
            }

            vec2 envBRDFApprox(float rough, float NdotV) {
                const vec4 c0 = vec4(-1.0, -0.0275, -0.572, 0.022);
                const vec4 c1 = vec4(1.0, 0.0425, 1.04, -0.04);
                vec4 r = rough * c0 + c1;
                float a004 = min(r.x * r.x, exp2(-9.28 * NdotV)) * r.x + r.y;
                return clamp(vec2(-1.04, 1.04) * a004 + r.zw, 0.0, 1.0);
            }

            vec3 perturbNormalCotangent(vec3 N, vec3 p, vec2 uv, vec3 mapN) {
                vec3 dp1 = dFdx(p);
                vec3 dp2 = dFdy(p);
                vec2 duv1 = dFdx(uv);
                vec2 duv2 = dFdy(uv);
                vec3 dp2perp = cross(dp2, N);
                vec3 dp1perp = cross(N, dp1);
                vec3 T = dp2perp * duv1.x + dp1perp * duv2.x;
                vec3 B = dp2perp * duv1.y + dp1perp * duv2.y;
                float invmax = inversesqrt(max(dot(T, T), dot(B, B)) + 1e-6);
                mat3 TBN = mat3(T * invmax, B * invmax, N);
                return normalize(TBN * mapN);
            }

            void main() {
                vec4 tex = (uHasTexture == 1) ? texture(uTexture, vTexCoord) : vec4(1.0);
                vec4 baseCol = tex * uColor;
                if (uAlphaMode == 1 && baseCol.a < uAlphaCutoff) {
                    discard;
                }
                vec3 srgbAlbedo = clamp(baseCol.rgb, 0.0, 1.0);
                // Decode sRGB baseColor into linear light space
                vec3 albedo = pow(srgbAlbedo, vec3(2.2));

                float metallic = clamp(uMetallic, 0.0, 1.0);
                float roughness = clamp(uRoughness, 0.04, 1.0);
                float ao = 1.0;
                float occStrength = (uOcclusionStrength > 0.0001) ? clamp(uOcclusionStrength, 0.0, 1.0) : 1.0;
                if (uHasMetallicRoughnessMap == 1) {
                    vec4 mrSample = texture(uMetallicRoughnessMap, vTexCoord);
                    roughness = clamp(roughness * mrSample.g, 0.04, 1.0);
                    metallic = clamp(metallic * mrSample.b, 0.0, 1.0);
                }
                if (uHasOcclusionMap == 1) {
                    float occSample = texture(uOcclusionMap, vTexCoord).r;
                    ao *= mix(1.0, occSample, occStrength);
                }

                float nLen = length(vNormal);
                vec3 N = (nLen > 0.0001) ? (vNormal / nLen) : vec3(0.0, 0.0, 1.0);
                if (uDoubleSided == 1 && !gl_FrontFacing) {
                    N = -N;
                }
                float vLen = length(vViewPos);
                vec3 V = (vLen > 0.0001) ? (-vViewPos / vLen) : vec3(0.0, 0.0, 1.0);

                if (uHasNormalMap == 1) {
                    vec3 tangentNormal = texture(uNormalMap, vTexCoord).xyz * 2.0 - 1.0;
                    float nScale = (uNormalScale > 0.0001) ? uNormalScale : 1.0;
                    tangentNormal.xy *= nScale;
                    N = perturbNormalCotangent(N, vViewPos, vTexCoord, normalize(tangentNormal));
                }

                float NdotV = max(dot(N, V), 0.001);
                vec3 F0 = mix(vec3(0.04), albedo, metallic);
                float wrapAmount = (1.0 - metallic) * 0.14;

                vec3 LoDiff = vec3(0.0);
                vec3 LoSpec = vec3(0.0);
                for (int i = 0; i < 2; i++) {
                    if (i >= uLightCount) break;
                    vec3 lDir = (i == 0) ? uLightDir[0] : uLightDir[1];
                    vec3 lCol = (i == 0) ? uLightColor[0] : uLightColor[1];
                    float lInt = (i == 0) ? uLightIntensity[0] : uLightIntensity[1];
                    float lLen = length(lDir);
                    vec3 L = (lLen > 0.0001) ? (lDir / lLen) : vec3(0.0, 0.6, 0.8);
                    vec3 H = normalize(V + L);
                    float rawDotNL = dot(N, L);
                    float NdotL = max(rawDotNL, 0.0);
                    float wrapNdotL = max((rawDotNL + wrapAmount) / (1.0 + wrapAmount), 0.0);
                    if (wrapNdotL > 0.0) {
                        float NdotH = max(dot(N, H), 0.0);
                        float HdotV = max(dot(H, V), 0.0);
                        vec3 F = fresnelSchlick(HdotV, F0);
                        vec3 spec = vec3(0.0);
                        if (NdotL > 0.0) {
                            float NDF = distributionGGX(NdotH, roughness);
                            float G = geometrySmith(NdotV, NdotL, roughness);
                            vec3 numerator = NDF * G * F;
                            float denominator = 4.0 * NdotV * NdotL + 0.0001;
                            spec = (numerator / denominator) * NdotL;
                        }

                        vec3 kS = F;
                        vec3 kD = (vec3(1.0) - kS) * (1.0 - metallic);
                        // Punctual lights authored in normalized unit scale (0.7..0.82) correspond to PI-scaled physical irradiance for diffuse
                        LoDiff += (kD * albedo * wrapNdotL) * (lCol * lInt);
                        LoSpec += spec * (lCol * (lInt * 2.2));
                    }
                }

                // Analytical multi-lobe studio hemisphere IBL with roughness-aware Fresnel and split-sum BRDF
                vec3 R = reflect(-V, N);
                float skyWeight = clamp(N.y * 0.5 + 0.5, 0.0, 1.0);
                vec3 ambLinear = pow(clamp(uAmbient, 0.0, 1.0), vec3(1.6));
                vec3 envDiffuse = mix(ambLinear * 0.65, ambLinear * 1.35 + vec3(0.05, 0.06, 0.08), skyWeight);
                float reflSky = clamp(R.y * 0.5 + 0.5, 0.0, 1.0);
                float studioKeyLobe = pow(max(dot(R, normalize(vec3(-0.25, 0.65, 0.72))), 0.0), mix(48.0, 3.0, roughness));
                float studioRimLobe = pow(max(dot(R, normalize(vec3(0.55, 0.35, -0.75))), 0.0), mix(24.0, 2.5, roughness)) * 0.35;
                vec3 envSpecRadiance = mix(vec3(0.12, 0.11, 0.10), vec3(0.90, 0.93, 0.98), reflSky)
                    + vec3((studioKeyLobe + studioRimLobe) * (1.0 - roughness * 0.72));
                vec3 F_ibl = fresnelSchlickRoughness(NdotV, F0, roughness);
                vec2 envBrdf = envBRDFApprox(roughness, NdotV);
                vec3 specIbl = envSpecRadiance * (F_ibl * envBrdf.x + envBrdf.y);
                vec3 kD_ibl = (1.0 - F_ibl) * (1.0 - metallic);
                float velvetSheen = pow(1.0 - NdotV, 3.5) * clamp(uFresnelSheen, 0.0, 0.5) * (1.0 - metallic) * roughness * 0.18;
                vec3 ambientDiffIbl = (kD_ibl * albedo * envDiffuse + albedo * velvetSheen) * ao;
                vec3 ambientSpecIbl = (specIbl * 0.55) * ao;

                vec3 emissiveTerm = uEmissive;
                if (uHasEmissiveMap == 1) {
                    vec3 emSample = pow(clamp(texture(uEmissiveMap, vTexCoord).rgb, 0.0, 1.0), vec3(2.2));
                    vec3 emFactor = (dot(uEmissive, uEmissive) > 0.00001) ? uEmissive : vec3(1.0);
                    emissiveTerm = emSample * emFactor;
                }

                float baseA = (uAlphaMode == 1) ? 1.0 : clamp(baseCol.a, 0.0, 1.0);
                vec3 linearColor = ambientDiffIbl + ambientSpecIbl + LoDiff + LoSpec + emissiveTerm;
                // ACES filmic tone-mapping curve in linear space followed by sRGB gamma encoding
                vec3 mapped = (linearColor * (2.51 * linearColor + 0.03)) / (linearColor * (2.43 * linearColor + 0.59) + 0.14);
                vec3 srgbOut = pow(clamp(mapped, 0.0, 1.0), vec3(1.0 / 2.2));
                // Category 10 W4 (P-W4.2/P-W4.6): landmark-driven transfer over the authored region.
                float tfM = 0.0;
                vec3 tfRgb = vec3(0.0);
                if (uHasTransfer == 1 && uHasCameraTexture == 1 && uTransferStrength > 0.0001) {
                    if (uTransferMode == 1) {
                        vec2 cSrc;
                        float cDist;
                        if (transferContourSample(vTexCoord, cSrc, cDist)) {
                            float cw = max(0.0005, clamp(uTransferFeather, 0.0, 1.0) * max(uTransferDestScale, 0.0005));
                            tfM = smoothstep(0.0, cw, cDist) * clamp(uTransferStrength, 0.0, 1.0);
                            float edgeF = 1.0 - smoothstep(0.0, cw, cDist);
                            tfRgb = texture(uCameraTexture, clamp(cSrc, 0.0, 1.0)).rgb;
                            tfRgb = mix(tfRgb, clamp(srgbOut, 0.0, 1.0), clamp(uTransferColorMatch, 0.0, 1.0) * edgeF);
                        }
                    } else {
                        vec2 td = (vTexCoord - 0.5) * 2.0;
                        float tr = length(td);
                        float tf = clamp(uTransferFeather, 0.0, 0.95);
                        tfM = (1.0 - smoothstep(1.0 - tf, 1.0, tr)) * clamp(uTransferStrength, 0.0, 1.0);
                        vec2 tSrc = clamp(uTransferFrame.xy + td * uTransferFrame.zw, 0.0, 1.0);
                        tfRgb = texture(uCameraTexture, tSrc).rgb;
                    }
                }
                if (baseA < 0.999) {
                    vec3 specOnlyLin = ambientSpecIbl + LoSpec;
                    vec3 specMapped = (specOnlyLin * (2.51 * specOnlyLin + 0.03)) / (specOnlyLin * (2.43 * specOnlyLin + 0.59) + 0.14);
                    vec3 specSrgb = pow(clamp(specMapped, 0.0, 1.0), vec3(1.0 / 2.2));
                    float specPeak = max(specSrgb.r, max(specSrgb.g, specSrgb.b));
                    float outAlpha = clamp(baseA + specPeak * (1.0 - baseA) * 0.85, 0.0, 1.0);
                    vec3 premulRgb = clamp(srgbOut * baseA + specSrgb * (1.0 - baseA) * 0.85, 0.0, 1.0);
                    premulRgb = mix(premulRgb, tfRgb * baseA, tfM);
                    fragColor = vec4(premulRgb, outAlpha);
                } else {
                    fragColor = vec4(mix(srgbOut, tfRgb, tfM), 1.0);
                }
            }
        """

        // Face Texture Shaders (faceTexture@1 — README Section 5.8, 11.4 & 21 Step 8)
        internal const val VS_FACE_TEXTURE = """#version 300 es
            layout(location = 0) in vec3 aPosition;
            layout(location = 1) in vec2 aTexCoord;
            layout(location = 2) in float aRegionMask;
            uniform mat4 uMVP;
            out vec2 vTexCoord;
            out float vRegionMask;
            out vec2 vScreenUv;
            void main() {
                vTexCoord = aTexCoord;
                vRegionMask = aRegionMask;
                vec4 clipPos = uMVP * vec4(aPosition, 1.0);
                gl_Position = clipPos;
                vec2 ndc = clipPos.xy / max(abs(clipPos.w), 0.0001);
                vScreenUv = ndc * 0.5 + 0.5;
            }
        """

        internal const val FS_FACE_TEXTURE = """#version 300 es
            precision mediump float;
            in vec2 vTexCoord;
            in float vRegionMask;
            in vec2 vScreenUv;
            uniform sampler2D uTexture;
            uniform sampler2D uMask;
            uniform sampler2D uCameraTexture;
            uniform int uHasMask;
            uniform int uHasCameraTexture;
            uniform int uBlendMode; // 0=alpha, 1=multiply, 2=softLight, 3=screen, 4=add
            uniform float uOpacity;
            uniform vec4 uTintColor;
            uniform int uProtectEyes;
            uniform int uProtectLips;
            uniform int uProtectMouthInterior;
            uniform int uTexturePremultiplied;
            uniform float uMouthOpen;
            uniform float uEyeBlink;
            out vec4 fragColor;

            float ellipseMask(vec2 uv, vec2 center, vec2 radii, float feather) {
                vec2 d = (uv - center) / radii;
                float dist = length(d);
                return smoothstep(1.0 - feather, 1.0 + feather, dist);
            }

            vec3 applyBlendMode(vec3 base, vec3 src, int mode) {
                if (mode == 1) {
                    // Multiply
                    return base * src;
                } else if (mode == 2) {
                    // SoftLight (Pegtop / W3C)
                    return (1.0 - 2.0 * src) * base * base + 2.0 * src * base;
                } else if (mode == 3) {
                    // Screen
                    return 1.0 - (1.0 - base) * (1.0 - src);
                } else if (mode == 4) {
                    // Additive
                    return clamp(base + src, 0.0, 1.0);
                }
                return src;
            }

            void main() {
                vec4 tex = texture(uTexture, vTexCoord);
                float maskVal = 1.0;
                if (uHasMask == 1) {
                    vec4 m = texture(uMask, vTexCoord);
                    maskVal = max(m.r, m.a);
                }

                float regionMask = clamp(vRegionMask, 0.0, 1.0);
                if (uProtectEyes == 1) {
                    float rEye = ellipseMask(vTexCoord, vec2(0.3496, 0.3780), vec2(0.076, 0.032), 0.15);
                    float lEye = ellipseMask(vTexCoord, vec2(0.6504, 0.3780), vec2(0.076, 0.032), 0.15);
                    float eyeCut = min(rEye, lEye);
                    if (uEyeBlink > 0.02 && eyeCut < 0.85) {
                        eyeCut *= clamp(1.0 - uEyeBlink, 0.0, 1.0);
                    }
                    regionMask = min(regionMask, eyeCut);
                }
                if (uProtectMouthInterior == 1) {
                    float mouthRadiiY = 0.025 + clamp(uMouthOpen, 0.0, 1.0) * 0.045;
                    float mouthIn = ellipseMask(vTexCoord, vec2(0.5000, 0.6939), vec2(0.098, mouthRadiiY), 0.15);
                    regionMask = min(regionMask, mouthIn);
                }
                if (uProtectLips == 1) {
                    float lipsOut = ellipseMask(vTexCoord, vec2(0.5000, 0.6937), vec2(0.130, 0.048), 0.15);
                    regionMask = min(regionMask, lipsOut);
                }

                float effectiveMask = maskVal * regionMask * clamp(uOpacity, 0.0, 1.0) * uTintColor.a;
                float outAlpha = clamp(tex.a * effectiveMask, 0.0, 1.0);
                float safeTexA = max(tex.a, 0.0001);
                vec3 unpremulRgb = (uTexturePremultiplied == 1) ? clamp(tex.rgb / safeTexA, 0.0, 1.0) : clamp(tex.rgb, 0.0, 1.0);
                vec3 srcRgb = clamp(unpremulRgb * uTintColor.rgb, 0.0, 1.0);

                if (uBlendMode >= 1 && uBlendMode <= 3 && uHasCameraTexture == 1) {
                    vec3 camRgb = texture(uCameraTexture, clamp(vScreenUv, 0.0, 1.0)).rgb;
                    vec3 blendedRgb = applyBlendMode(camRgb, srcRgb, uBlendMode);
                    vec3 mixedRgb = mix(camRgb, blendedRgb, outAlpha);
                    fragColor = vec4(mixedRgb * outAlpha, outAlpha);
                } else {
                    vec3 baseRgb = (uTexturePremultiplied == 1) ? tex.rgb : (tex.rgb * tex.a);
                    vec3 outRgb = baseRgb * uTintColor.rgb * effectiveMask;
                    fragColor = vec4(outRgb, outAlpha);
                }
            }
        """

        /**
         * Category 10 W4 (P-W4.1): `faceTransfer@1` variant of [FS_FACE_TEXTURE]. The source UV is
         * the fragment's live screen position (`vScreenUv`), so the sampled camera pixels follow
         * the tracked face dynamically. The transfer region is a feathered landmark mask
         * (`uTransferMask`, complete eye/mouth region); blending is
         * `camera * mask * strength + authored * (1 - mask * strength)`.
         */
        internal const val FS_FACE_TRANSFER = """#version 300 es
            precision mediump float;
            in vec2 vTexCoord;
            in float vRegionMask;
            in vec2 vScreenUv;
            uniform sampler2D uTexture;
            uniform sampler2D uMask;
            uniform sampler2D uCameraTexture;
            uniform sampler2D uTransferMask;
            uniform int uHasMask;
            uniform int uHasCameraTexture;
            uniform int uHasTransferMask;
            uniform float uTransferStrength;
            uniform float uTransferFeather;
            uniform int uBlendMode;
            uniform float uOpacity;
            uniform vec4 uTintColor;
            uniform int uProtectEyes;
            uniform int uProtectLips;
            uniform int uProtectMouthInterior;
            uniform int uTexturePremultiplied;
            uniform float uMouthOpen;
            uniform float uEyeBlink;
            out vec4 fragColor;

            float ellipseMask(vec2 uv, vec2 center, vec2 radii, float feather) {
                vec2 d = (uv - center) / radii;
                float dist = length(d);
                return smoothstep(1.0 - feather, 1.0 + feather, dist);
            }

            vec3 applyBlendMode(vec3 base, vec3 src, int mode) {
                if (mode == 1) return base * src;
                if (mode == 2) return (1.0 - 2.0 * src) * base * base + 2.0 * src * base;
                if (mode == 3) return 1.0 - (1.0 - base) * (1.0 - src);
                if (mode == 4) return clamp(base + src, 0.0, 1.0);
                return src;
            }

            void main() {
                vec4 tex = texture(uTexture, vTexCoord);
                float maskVal = 1.0;
                if (uHasMask == 1) {
                    vec4 m = texture(uMask, vTexCoord);
                    maskVal = max(m.r, m.a);
                }

                float regionMask = clamp(vRegionMask, 0.0, 1.0);
                if (uProtectEyes == 1) {
                    float rEye = ellipseMask(vTexCoord, vec2(0.3496, 0.3780), vec2(0.076, 0.032), 0.15);
                    float lEye = ellipseMask(vTexCoord, vec2(0.6504, 0.3780), vec2(0.076, 0.032), 0.15);
                    float eyeCut = min(rEye, lEye);
                    if (uEyeBlink > 0.02 && eyeCut < 0.85) {
                        eyeCut *= clamp(1.0 - uEyeBlink, 0.0, 1.0);
                    }
                    regionMask = min(regionMask, eyeCut);
                }
                if (uProtectMouthInterior == 1) {
                    float mouthRadiiY = 0.025 + clamp(uMouthOpen, 0.0, 1.0) * 0.045;
                    float mouthIn = ellipseMask(vTexCoord, vec2(0.5000, 0.6939), vec2(0.098, mouthRadiiY), 0.15);
                    regionMask = min(regionMask, mouthIn);
                }
                if (uProtectLips == 1) {
                    float lipsOut = ellipseMask(vTexCoord, vec2(0.5000, 0.6937), vec2(0.130, 0.048), 0.15);
                    regionMask = min(regionMask, lipsOut);
                }

                float effectiveMask = maskVal * regionMask * clamp(uOpacity, 0.0, 1.0) * uTintColor.a;
                float outAlpha = clamp(tex.a * effectiveMask, 0.0, 1.0);
                float safeTexA = max(tex.a, 0.0001);
                vec3 unpremulRgb = (uTexturePremultiplied == 1) ? clamp(tex.rgb / safeTexA, 0.0, 1.0) : clamp(tex.rgb, 0.0, 1.0);
                vec3 srcRgb = clamp(unpremulRgb * uTintColor.rgb, 0.0, 1.0);

                // Live landmark-driven transfer: the source UV is the fragment's actual screen
                // position, so the sampled camera pixels track the face as it moves. The mask is
                // the complete eye/mouth region (top-down viewUv convention) with a soft feather.
                float transfer = 0.0;
                vec3 transferRgb = vec3(0.0);
                if (uHasTransferMask == 1 && uHasCameraTexture == 1 && uTransferStrength > 0.0001) {
                    float rawMask = clamp(texture(uTransferMask, vec2(vScreenUv.x, 1.0 - vScreenUv.y)).r, 0.0, 1.0);
                    float f = clamp(uTransferFeather, 0.0, 1.0);
                    float lo = 0.5 - 0.5 * f;
                    float hi = max(0.5 + 0.5 * f, lo + 0.001);
                    float feathered = smoothstep(lo, hi, rawMask);
                    transfer = clamp(uTransferStrength, 0.0, 1.0) * feathered;
                    transferRgb = texture(uCameraTexture, clamp(vScreenUv, 0.0, 1.0)).rgb;
                }

                vec3 baseRgb;
                if (uBlendMode >= 1 && uBlendMode <= 3 && uHasCameraTexture == 1) {
                    vec3 camRgb = texture(uCameraTexture, clamp(vScreenUv, 0.0, 1.0)).rgb;
                    vec3 blendedRgb = applyBlendMode(camRgb, srcRgb, uBlendMode);
                    vec3 mixedRgb = mix(camRgb, blendedRgb, outAlpha);
                    baseRgb = mixedRgb * outAlpha;
                } else {
                    baseRgb = ((uTexturePremultiplied == 1) ? tex.rgb : (tex.rgb * tex.a)) * uTintColor.rgb * effectiveMask;
                }
                vec3 finalRgb = mix(baseRgb, transferRgb * outAlpha, transfer);
                fragColor = vec4(finalRgb, outAlpha);
            }
        """

        // Occluder (Depth-only) Shaders
        internal const val VS_OCCLUDER = """#version 300 es
            layout(location = 0) in vec3 aPosition;
            uniform mat4 uMVP;
            void main() {
                gl_Position = uMVP * vec4(aPosition, 1.0);
            }
        """

        internal const val FS_OCCLUDER = """#version 300 es
            precision lowp float;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(0.0);
            }
        """

        fun isTemplateSupported(template: String): Boolean {
            return template == "unlit@1" ||
                template == "lambert@1" ||
                template == "pbr@1" ||
                template == "faceTexture@1" ||
                template == "faceTransfer@1" ||
                template == "occluder@1" ||
                template == "recolor@1" ||
                template == "pixel.recolor@1"
        }

        // -----------------------------------------------------------------------------------------
        // R4c — logarithmic depth shader variants
        //
        // Every depth-writing shader (unlit/lambert/pbr/faceTexture/occluder) gets an opt-in log
        // variant generated from its linear source. The linear constants above stay byte-identical,
        // so preview/video/photo output is unchanged when `depthMode` is `regular`.
        //
        // The variant:
        //  - forwards `gl_Position.w` (perspective view distance) as a highp varying,
        //  - writes `gl_FragDepth = log2(1 + viewDistance) / log2(1 + far)`.
        //
        // Writing gl_FragDepth disables Early-Z; that is the documented trade-off and only the log
        // program is affected. `uLogDepthFC` is the precomputed `1 / log2(1 + far)`.
        // -----------------------------------------------------------------------------------------

        /** Precomputed shader scale `1 / log2(1 + far)` for `gl_FragDepth`. */
        fun logDepthFarScale(far: Float): Float {
            val safeFar = far.coerceAtLeast(1.0001f)
            return (1.0 / (kotlin.math.ln(1.0 + safeFar) / kotlin.math.ln(2.0))).toFloat()
        }

        /** CPU mirror of the shader formula, clamped to the [0,1] depth range. */
        fun logDepthValue(viewDistance: Float, far: Float): Float {
            val d = viewDistance.coerceAtLeast(0f)
            val log2Distance = (kotlin.math.ln(1.0 + d) / kotlin.math.ln(2.0)).toFloat()
            return (log2Distance * logDepthFarScale(far)).coerceIn(0f, 1f)
        }

        /** Injects the log-depth varying/assignment into a vertex shader source. */
        fun buildLogDepthVertexShader(source: String): String {
            val withDecl = source.replaceFirst(
                "#version 300 es",
                "#version 300 es\nout highp float vLogViewDepth;"
            )
            val mainClose = withDecl.lastIndexOf('}')
            if (mainClose < 0) return withDecl
            return buildString {
                append(withDecl, 0, mainClose)
                append("    vLogViewDepth = gl_Position.w;\n")
                append(withDecl, mainClose, withDecl.length)
            }
        }

        /** Injects the log-depth uniforms/varying and `gl_FragDepth` write into a fragment shader. */
        fun buildLogDepthFragmentShader(source: String): String {
            val withDecl = source.replaceFirst(
                "#version 300 es",
                "#version 300 es\n" +
                    "in highp float vLogViewDepth;\n" +
                    "uniform mediump int uLogDepthEnabled;\n" +
                    "uniform highp float uLogDepthFC;"
            )
            val mainClose = withDecl.lastIndexOf('}')
            if (mainClose < 0) return withDecl
            return buildString {
                append(withDecl, 0, mainClose)
                append("    if (uLogDepthEnabled == 1) {\n")
                append("        highp float logDepth = log2(1.0 + max(vLogViewDepth, 0.0)) * uLogDepthFC;\n")
                append("        gl_FragDepth = clamp(logDepth, 0.0, 1.0);\n")
                append("    }\n")
                append(withDecl, mainClose, withDecl.length)
            }
        }

        // -----------------------------------------------------------------------------------------
        // R7 — four-layer OIT shader variants
        //
        // Fragment-only injection: each peel pass keeps fragments nearer than the previous layer's
        // depth (pass 0 vs the opaque scene depth) and discards the rest. The layer depth buffer
        // (GL_LESS, depth writes on) then stores the peeled depth for the next pass.
        // -----------------------------------------------------------------------------------------

        /**
         * Injects the OIT peel-discard block into a fragment shader source.
         *
         * Every injected declaration that needs a default precision is explicitly qualified. The
         * injection point is immediately after `#version 300 es`, i.e. **before** the shader's own
         * `precision` statement, and GLSL ES 3.00 fragment shaders have no default float precision —
         * an unqualified `vec2` there fails to compile ("no default precision defined for variable
         * 'uOitInvViewport'"). `int` and `sampler2D` have defaults in the fragment language, `float`
         * does not, which is why only the vec2 needs `highp` (the same pattern as R4c's log-depth
         * injection).
         */
        fun buildOitFragmentShader(source: String): String {
            val withDecl = source.replaceFirst(
                "#version 300 es",
                "#version 300 es\n" +
                    "uniform int uOitEnabled;\n" +
                    "uniform int uOitPass;\n" +
                    "uniform sampler2D uOitPrevDepth;\n" +
                    "uniform highp vec2 uOitInvViewport;"
            )
            val mainOpen = withDecl.indexOf("void main() {")
            if (mainOpen < 0) return withDecl
            val insertAt = mainOpen + "void main() {".length
            return buildString {
                append(withDecl, 0, insertAt)
                append(
                    "\n    if (uOitEnabled == 1) {\n" +
                        "        float oitPrev = texture(uOitPrevDepth, gl_FragCoord.xy * uOitInvViewport).r;\n" +
                        "        if (uOitPass == 0) {\n" +
                        "            if (gl_FragCoord.z >= oitPrev - 1e-5) discard;\n" +
                        "        } else {\n" +
                        "            if (gl_FragCoord.z <= oitPrev + 1e-5) discard;\n" +
                        "        }\n" +
                        "    }\n"
                )
                append(withDecl, insertAt, withDecl.length)
            }
        }

        /**
         * Binds the OIT peel uniforms and the previous-layer depth texture (unit 7). No-op for
         * linear programs; callers may invoke it unconditionally with `enabled = false`.
         */
        fun applyOitUniforms(
            program: Int,
            enabled: Boolean,
            pass: Int,
            previousDepthTexId: Int,
            invViewportX: Float,
            invViewportY: Float
        ) {
            if (program == 0) return
            try {
                val enabledLoc = GLES30.glGetUniformLocation(program, "uOitEnabled")
                if (enabledLoc == -1) return
                GLES30.glUniform1i(enabledLoc, if (enabled) 1 else 0)
                if (!enabled) return
                val passLoc = GLES30.glGetUniformLocation(program, "uOitPass")
                if (passLoc != -1) GLES30.glUniform1i(passLoc, pass)
                val invLoc = GLES30.glGetUniformLocation(program, "uOitInvViewport")
                if (invLoc != -1) GLES30.glUniform2f(invLoc, invViewportX, invViewportY)
                val depthLoc = GLES30.glGetUniformLocation(program, "uOitPrevDepth")
                if (depthLoc != -1) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE7)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, previousDepthTexId)
                    GLES30.glUniform1i(depthLoc, 7)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                }
            } catch (_: Throwable) {
                // Headless JVM test environment
            }
        }

        /**
         * Binds the log-depth uniforms. A no-op for linear programs (the parameters do not exist),
         * so callers may invoke this unconditionally with `enabled = false`.
         */
        fun applyLogDepthUniforms(program: Int, enabled: Boolean, farScale: Float) {
            if (program == 0) return
            try {
                val enabledLoc = GLES30.glGetUniformLocation(program, "uLogDepthEnabled")
                if (enabledLoc != -1) GLES30.glUniform1i(enabledLoc, if (enabled) 1 else 0)
                val fcLoc = GLES30.glGetUniformLocation(program, "uLogDepthFC")
                if (fcLoc != -1) GLES30.glUniform1f(fcLoc, if (enabled) farScale else 0f)
            } catch (_: Throwable) {
                // Headless JVM test environment
            }
        }

        /**
         * Evaluates the Cook-Torrance GGX PBR shader formula (`FS_PBR`) on CPU for deterministic
         * unit testing and photo fallback parity.
         */
        @JvmOverloads
        fun evaluatePbrColor(
            albedoRgb: FloatArray,
            normal: FloatArray,
            viewDir: FloatArray = floatArrayOf(0f, 0f, 1f),
            metallic: Float = 0.0f,
            roughness: Float = 0.45f,
            emissiveRgb: FloatArray = floatArrayOf(0f, 0f, 0f),
            lighting: com.example.engine.scene.CompiledLighting = com.example.engine.scene.CompiledLighting(),
            outRgb: FloatArray = FloatArray(3),
            occlusion: Float = 1.0f,
            fresnelSheen: Float = 0.15f,
            emissiveMapRgb: FloatArray? = null
        ): FloatArray {
            val pi = Math.PI.toFloat()
            val srgbR = albedoRgb[0].coerceIn(0f, 1f)
            val srgbG = albedoRgb[1].coerceIn(0f, 1f)
            val srgbB = albedoRgb[2].coerceIn(0f, 1f)
            // Decode sRGB baseColor into linear light space
            val albR = Math.pow(srgbR.toDouble(), 2.2).toFloat()
            val albG = Math.pow(srgbG.toDouble(), 2.2).toFloat()
            val albB = Math.pow(srgbB.toDouble(), 2.2).toFloat()
            val met = metallic.coerceIn(0f, 1f)
            val rough = roughness.coerceIn(0.04f, 1f)
            val ao = occlusion.coerceIn(0f, 1f)

            val nLen = kotlin.math.sqrt(normal[0] * normal[0] + normal[1] * normal[1] + normal[2] * normal[2])
            val nx = if (nLen > 1e-4f) normal[0] / nLen else 0f
            val ny = if (nLen > 1e-4f) normal[1] / nLen else 0f
            val nz = if (nLen > 1e-4f) normal[2] / nLen else 1f

            val vLen = kotlin.math.sqrt(viewDir[0] * viewDir[0] + viewDir[1] * viewDir[1] + viewDir[2] * viewDir[2])
            val vx = if (vLen > 1e-4f) viewDir[0] / vLen else 0f
            val vy = if (vLen > 1e-4f) viewDir[1] / vLen else 0f
            val vz = if (vLen > 1e-4f) viewDir[2] / vLen else 1f

            val ndotv = maxOf(nx * vx + ny * vy + nz * vz, 0.001f)
            val f0R = 0.04f + (albR - 0.04f) * met
            val f0G = 0.04f + (albG - 0.04f) * met
            val f0B = 0.04f + (albB - 0.04f) * met
            val wrapAmount = (1f - met) * 0.14f

            var loR = 0f
            var loG = 0f
            var loB = 0f
            val count = lighting.lightCount.coerceIn(0, com.example.engine.scene.CompiledLighting.MAX_LIGHTS)

            for (i in 0 until count) {
                val base3 = i * 3
                val ldx = lighting.lightDirs[base3]
                val ldy = lighting.lightDirs[base3 + 1]
                val ldz = lighting.lightDirs[base3 + 2]
                val lLen = kotlin.math.sqrt(ldx * ldx + ldy * ldy + ldz * ldz)
                val lx = if (lLen > 1e-4f) ldx / lLen else 0f
                val ly = if (lLen > 1e-4f) ldy / lLen else 0.6f
                val lz = if (lLen > 1e-4f) ldz / lLen else 0.8f

                val rawDotNL = nx * lx + ny * ly + nz * lz
                val ndotl = maxOf(rawDotNL, 0f)
                val wrapNdotL = maxOf((rawDotNL + wrapAmount) / (1f + wrapAmount), 0f)
                if (wrapNdotL > 0f) {
                    var hx = vx + lx
                    var hy = vy + ly
                    var hz = vz + lz
                    val hLen = kotlin.math.sqrt(hx * hx + hy * hy + hz * hz)
                    if (hLen > 1e-4f) {
                        hx /= hLen; hy /= hLen; hz /= hLen
                    }
                    val ndoth = maxOf(nx * hx + ny * hy + nz * hz, 0f)
                    val hdotv = maxOf(hx * vx + hy * vy + hz * vz, 0f)

                    val fPow = Math.pow((1f - hdotv).coerceIn(0f, 1f).toDouble(), 5.0).toFloat()
                    val fR = f0R + (1f - f0R) * fPow
                    val fG = f0G + (1f - f0G) * fPow
                    val fB = f0B + (1f - f0B) * fPow

                    var specR = 0f
                    var specG = 0f
                    var specB = 0f
                    if (ndotl > 0f) {
                        val a = rough * rough
                        val a2 = a * a
                        val denomNdf = ndoth * ndoth * (a2 - 1f) + 1f
                        val ndf = a2 / maxOf(pi * denomNdf * denomNdf, 0.0001f)

                        val r = rough + 1f
                        val k = (r * r) / 8f
                        val gV = ndotv / maxOf(ndotv * (1f - k) + k, 0.0001f)
                        val gL = ndotl / maxOf(ndotl * (1f - k) + k, 0.0001f)
                        val g = gV * gL

                        val denomSpec = 4f * ndotv * ndotl + 0.0001f
                        specR = ((ndf * g * fR) / denomSpec) * ndotl
                        specG = ((ndf * g * fG) / denomSpec) * ndotl
                        specB = ((ndf * g * fB) / denomSpec) * ndotl
                    }

                    val kdR = (1f - fR) * (1f - met)
                    val kdG = (1f - fG) * (1f - met)
                    val kdB = (1f - fB) * (1f - met)

                    val rawInt = lighting.lightIntensities[i]
                    val diffRadR = lighting.lightColors[base3] * rawInt
                    val diffRadG = lighting.lightColors[base3 + 1] * rawInt
                    val diffRadB = lighting.lightColors[base3 + 2] * rawInt
                    val specRadR = diffRadR * 2.2f
                    val specRadG = diffRadG * 2.2f
                    val specRadB = diffRadB * 2.2f

                    loR += (kdR * albR * wrapNdotL) * diffRadR + specR * specRadR
                    loG += (kdG * albG * wrapNdotL) * diffRadG + specG * specRadG
                    loB += (kdB * albB * wrapNdotL) * diffRadB + specB * specRadB
                }
            }

            // Analytical multi-lobe studio hemisphere IBL with roughness-aware Fresnel and split-sum BRDF
            val dotNV = nx * vx + ny * vy + nz * vz
            val rx = 2f * dotNV * nx - vx
            val ry = 2f * dotNV * ny - vy
            val rz = 2f * dotNV * nz - vz
            val skyW = (ny * 0.5f + 0.5f).coerceIn(0f, 1f)
            val amb0 = Math.pow(lighting.ambient[0].coerceIn(0f, 1f).toDouble(), 1.6).toFloat()
            val amb1 = Math.pow(lighting.ambient[1].coerceIn(0f, 1f).toDouble(), 1.6).toFloat()
            val amb2 = Math.pow(lighting.ambient[2].coerceIn(0f, 1f).toDouble(), 1.6).toFloat()
            val envDiffR = (amb0 * 0.65f) * (1f - skyW) + (amb0 * 1.35f + 0.05f) * skyW
            val envDiffG = (amb1 * 0.65f) * (1f - skyW) + (amb1 * 1.35f + 0.06f) * skyW
            val envDiffB = (amb2 * 0.65f) * (1f - skyW) + (amb2 * 1.35f + 0.08f) * skyW

            val reflSky = (ry * 0.5f + 0.5f).coerceIn(0f, 1f)
            val keyLen = kotlin.math.sqrt(0.25f * 0.25f + 0.65f * 0.65f + 0.72f * 0.72f)
            val keyDot = maxOf((rx * -0.25f + ry * 0.65f + rz * 0.72f) / keyLen, 0f)
            val specExp = 48f * (1f - rough) + 3f * rough
            val studioKeyLobe = Math.pow(keyDot.toDouble(), specExp.toDouble()).toFloat()

            val rimLen = kotlin.math.sqrt(0.55f * 0.55f + 0.35f * 0.35f + 0.75f * 0.75f)
            val rimDot = maxOf((rx * 0.55f + ry * 0.35f + rz * -0.75f) / rimLen, 0f)
            val rimExp = 24f * (1f - rough) + 2.5f * rough
            val studioRimLobe = Math.pow(rimDot.toDouble(), rimExp.toDouble()).toFloat() * 0.35f

            val lobeGain = (studioKeyLobe + studioRimLobe) * (1f - rough * 0.72f)
            val envSpecR = 0.12f + (0.90f - 0.12f) * reflSky + lobeGain
            val envSpecG = 0.11f + (0.93f - 0.11f) * reflSky + lobeGain
            val envSpecB = 0.10f + (0.98f - 0.10f) * reflSky + lobeGain

            // fresnelSchlickRoughness
            val iblFPow = Math.pow((1f - ndotv).coerceIn(0f, 1f).toDouble(), 5.0).toFloat()
            val maxRoughCompl = 1f - rough
            val fIblR = f0R + (maxOf(maxRoughCompl, f0R) - f0R) * iblFPow
            val fIblG = f0G + (maxOf(maxRoughCompl, f0G) - f0G) * iblFPow
            val fIblB = f0B + (maxOf(maxRoughCompl, f0B) - f0B) * iblFPow

            // envBRDFApprox
            val r0 = rough * -1.0f + 1.0f
            val r1 = rough * -0.0275f + 0.0425f
            val r2 = rough * -0.572f + 1.04f
            val r3 = rough * 0.022f - 0.04f
            val expTerm = Math.pow(2.0, (-9.28f * ndotv).toDouble()).toFloat()
            val a004 = minOf(r0 * r0, expTerm) * r0 + r1
            val brdfScale = (-1.04f * a004 + r2).coerceIn(0f, 1f)
            val brdfBias = (1.04f * a004 + r3).coerceIn(0f, 1f)

            val specIblR = envSpecR * (fIblR * brdfScale + brdfBias)
            val specIblG = envSpecG * (fIblG * brdfScale + brdfBias)
            val specIblB = envSpecB * (fIblB * brdfScale + brdfBias)

            val kdIblR = (1f - fIblR) * (1f - met)
            val kdIblG = (1f - fIblG) * (1f - met)
            val kdIblB = (1f - fIblB) * (1f - met)
            val velvetSheen = Math.pow((1f - ndotv).toDouble(), 3.5).toFloat() *
                fresnelSheen.coerceIn(0f, 0.5f) * (1f - met) * rough * 0.18f

            val ambIblR = (kdIblR * albR * envDiffR + specIblR * 0.55f + albR * velvetSheen) * ao
            val ambIblG = (kdIblG * albG * envDiffG + specIblG * 0.55f + albG * velvetSheen) * ao
            val ambIblB = (kdIblB * albB * envDiffB + specIblB * 0.55f + albB * velvetSheen) * ao

            val em0 = emissiveRgb.getOrElse(0) { 0f }
            val em1 = emissiveRgb.getOrElse(1) { 0f }
            val em2 = emissiveRgb.getOrElse(2) { 0f }
            val hasEmFactor = (em0 * em0 + em1 * em1 + em2 * em2) > 1e-5f
            val finalEmR: Float
            val finalEmG: Float
            val finalEmB: Float
            if (emissiveMapRgb != null && emissiveMapRgb.size >= 3) {
                val emMapR = Math.pow(emissiveMapRgb[0].coerceIn(0f, 1f).toDouble(), 2.2).toFloat()
                val emMapG = Math.pow(emissiveMapRgb[1].coerceIn(0f, 1f).toDouble(), 2.2).toFloat()
                val emMapB = Math.pow(emissiveMapRgb[2].coerceIn(0f, 1f).toDouble(), 2.2).toFloat()
                finalEmR = emMapR * (if (hasEmFactor) em0 else 1f)
                finalEmG = emMapG * (if (hasEmFactor) em1 else 1f)
                finalEmB = emMapB * (if (hasEmFactor) em2 else 1f)
            } else {
                finalEmR = em0
                finalEmG = em1
                finalEmB = em2
            }

            val linR = ambIblR + loR + finalEmR
            val linG = ambIblG + loG + finalEmG
            val linB = ambIblB + loB + finalEmB

            fun acesAndSrgb(x: Float): Float {
                val c = maxOf(x, 0f)
                val mapped = ((c * (2.51f * c + 0.03f)) / (c * (2.43f * c + 0.59f) + 0.14f)).coerceIn(0f, 1f)
                return Math.pow(mapped.toDouble(), 1.0 / 2.2).toFloat().coerceIn(0f, 1f)
            }

            outRgb[0] = acesAndSrgb(linR)
            outRgb[1] = acesAndSrgb(linG)
            outRgb[2] = acesAndSrgb(linB)
            return outRgb
        }

        /**
         * Evaluates the multi-light Lambert shader formula (`FS_LAMBERT`) for 0, 1, or 2 directional lights:
         * `C = tex_linear * clamp(ambient + sum_k(intensity_k * color_k * max(dot(N, L_k), 0)), 0, 1), L_k = normalize(dirToLight)`
         * When `includeSpecular = true` or `fresnelSheen > 0f`, also includes the Phase 1 Blinn-Phong specular
         * and Fresnel rim sheen terms matching `FS_LAMBERT`.
         */
        @JvmOverloads
        fun evaluateLambertColor(
            texRgb: FloatArray,
            normal: FloatArray,
            lighting: com.example.engine.scene.CompiledLighting,
            outRgb: FloatArray = FloatArray(3),
            viewDir: FloatArray = floatArrayOf(0f, 0f, 1f),
            fresnelSheen: Float = 0.0f,
            includeSpecular: Boolean = false
        ): FloatArray {
            val nLen = kotlin.math.sqrt(
                normal[0] * normal[0] + normal[1] * normal[1] + normal[2] * normal[2]
            )
            val nx: Float
            val ny: Float
            val nz: Float
            if (nLen > 0.0001f) {
                nx = normal[0] / nLen
                ny = normal[1] / nLen
                nz = normal[2] / nLen
            } else {
                nx = 0f
                ny = 0f
                nz = 1f
            }

            val vLen = kotlin.math.sqrt(viewDir[0] * viewDir[0] + viewDir[1] * viewDir[1] + viewDir[2] * viewDir[2])
            val vx = if (vLen > 0.0001f) viewDir[0] / vLen else 0f
            val vy = if (vLen > 0.0001f) viewDir[1] / vLen else 0f
            val vz = if (vLen > 0.0001f) viewDir[2] / vLen else 1f
            val ndotv = maxOf(nx * vx + ny * vy + nz * vz, 0f)

            var diffR = 0f
            var diffG = 0f
            var diffB = 0f
            var specR = 0f
            var specG = 0f
            var specB = 0f
            val count = lighting.lightCount.coerceIn(0, com.example.engine.scene.CompiledLighting.MAX_LIGHTS)

            if (count >= 1) {
                val dx0 = lighting.lightDirs[0]
                val dy0 = lighting.lightDirs[1]
                val dz0 = lighting.lightDirs[2]
                val lLen0 = kotlin.math.sqrt(dx0 * dx0 + dy0 * dy0 + dz0 * dz0)
                val lx0 = if (lLen0 > 0.0001f) dx0 / lLen0 else 0f
                val ly0 = if (lLen0 > 0.0001f) dy0 / lLen0 else 0.6f
                val lz0 = if (lLen0 > 0.0001f) dz0 / lLen0 else 0.8f
                val ndotl0 = maxOf(nx * lx0 + ny * ly0 + nz * lz0, 0f)
                val scale0 = ndotl0 * lighting.lightIntensities[0]
                diffR = lighting.lightColors[0] * scale0
                diffG = lighting.lightColors[1] * scale0
                diffB = lighting.lightColors[2] * scale0
                if (includeSpecular && ndotl0 > 0f) {
                    var hx0 = lx0 + vx; var hy0 = ly0 + vy; var hz0 = lz0 + vz
                    val hLen0 = kotlin.math.sqrt(hx0 * hx0 + hy0 * hy0 + hz0 * hz0)
                    if (hLen0 > 0.0001f) { hx0 /= hLen0; hy0 /= hLen0; hz0 /= hLen0 }
                    val ndoth0 = maxOf(nx * hx0 + ny * hy0 + nz * hz0, 0f)
                    val s0 = Math.pow(ndoth0.toDouble(), 28.0).toFloat() * 0.14f * lighting.lightIntensities[0]
                    specR += lighting.lightColors[0] * s0
                    specG += lighting.lightColors[1] * s0
                    specB += lighting.lightColors[2] * s0
                }
            }
            if (count >= 2) {
                val dx1 = lighting.lightDirs[3]
                val dy1 = lighting.lightDirs[4]
                val dz1 = lighting.lightDirs[5]
                val lLen1 = kotlin.math.sqrt(dx1 * dx1 + dy1 * dy1 + dz1 * dz1)
                val lx1 = if (lLen1 > 0.0001f) dx1 / lLen1 else 0f
                val ly1 = if (lLen1 > 0.0001f) dy1 / lLen1 else 0.6f
                val lz1 = if (lLen1 > 0.0001f) dz1 / lLen1 else 0.8f
                val ndotl1 = maxOf(nx * lx1 + ny * ly1 + nz * lz1, 0f)
                val scale1 = ndotl1 * lighting.lightIntensities[1]
                diffR += lighting.lightColors[3] * scale1
                diffG += lighting.lightColors[4] * scale1
                diffB += lighting.lightColors[5] * scale1
                if (includeSpecular && ndotl1 > 0f) {
                    var hx1 = lx1 + vx; var hy1 = ly1 + vy; var hz1 = lz1 + vz
                    val hLen1 = kotlin.math.sqrt(hx1 * hx1 + hy1 * hy1 + hz1 * hz1)
                    if (hLen1 > 0.0001f) { hx1 /= hLen1; hy1 /= hLen1; hz1 /= hLen1 }
                    val ndoth1 = maxOf(nx * hx1 + ny * hy1 + nz * hz1, 0f)
                    val s1 = Math.pow(ndoth1.toDouble(), 28.0).toFloat() * 0.10f * lighting.lightIntensities[1]
                    specR += lighting.lightColors[3] * s1
                    specG += lighting.lightColors[4] * s1
                    specB += lighting.lightColors[5] * s1
                }
            }

            val litR = (lighting.ambient[0] + diffR).coerceIn(0f, 1f)
            val litG = (lighting.ambient[1] + diffG).coerceIn(0f, 1f)
            val litB = (lighting.ambient[2] + diffB).coerceIn(0f, 1f)

            if (!includeSpecular && fresnelSheen <= 0f) {
                outRgb[0] = texRgb[0] * litR
                outRgb[1] = texRgb[1] * litG
                outRgb[2] = texRgb[2] * litB
            } else {
                val rim = Math.pow((1f - ndotv).toDouble(), 3.0).toFloat() * fresnelSheen.coerceIn(0f, 0.5f) * 0.25f
                outRgb[0] = (texRgb[0] * litR + specR + rim).coerceIn(0f, 1f)
                outRgb[1] = (texRgb[1] * litG + specG + rim).coerceIn(0f, 1f)
                outRgb[2] = (texRgb[2] * litB + specB + rim).coerceIn(0f, 1f)
            }
            return outRgb
        }

        /**
         * Legacy 1-light Lambert formula prior to Chunk E1, used by golden unit tests to verify
         * bit-for-bit identical results for 1-light packages.
         */
        fun evaluateLegacySingleLightLambertColor(
            texRgb: FloatArray,
            normal: FloatArray,
            ambient: FloatArray,
            dirToLight: FloatArray,
            lightColor: FloatArray,
            lightIntensity: Float,
            outRgb: FloatArray = FloatArray(3)
        ): FloatArray {
            val nLen = kotlin.math.sqrt(
                normal[0] * normal[0] + normal[1] * normal[1] + normal[2] * normal[2]
            )
            val nx = if (nLen > 0.0001f) normal[0] / nLen else 0f
            val ny = if (nLen > 0.0001f) normal[1] / nLen else 0f
            val nz = if (nLen > 0.0001f) normal[2] / nLen else 1f

            val lLen = kotlin.math.sqrt(
                dirToLight[0] * dirToLight[0] + dirToLight[1] * dirToLight[1] + dirToLight[2] * dirToLight[2]
            )
            val lx = if (lLen > 0.0001f) dirToLight[0] / lLen else 0f
            val ly = if (lLen > 0.0001f) dirToLight[1] / lLen else 0.6f
            val lz = if (lLen > 0.0001f) dirToLight[2] / lLen else 0.8f

            val ndotl = maxOf(nx * lx + ny * ly + nz * lz, 0f)
            val scale = ndotl * lightIntensity
            val diffR = lightColor[0] * scale
            val diffG = lightColor[1] * scale
            val diffB = lightColor[2] * scale

            val litR = (ambient[0] + diffR).coerceIn(0f, 1f)
            val litG = (ambient[1] + diffG).coerceIn(0f, 1f)
            val litB = (ambient[2] + diffB).coerceIn(0f, 1f)

            outRgb[0] = texRgb[0] * litR
            outRgb[1] = texRgb[1] * litG
            outRgb[2] = texRgb[2] * litB
            return outRgb
        }
    }

    var programUnlit = 0; private set
    var programLambert = 0; private set
    var programPbr = 0; private set
    var programFaceTexture = 0; private set
    var programFaceTextureTransfer = 0; private set
    var programOccluder = 0; private set

    // R4c: logarithmic-depth program variants. Zero when log depth is unavailable/unsupported.
    var programUnlitLog = 0; private set
    var programLambertLog = 0; private set
    var programPbrLog = 0; private set
    var programFaceTextureLog = 0; private set
    var programFaceTextureTransferLog = 0; private set
    var programOccluderLog = 0; private set

    // R7: OIT peel variants (fragment-only injection). Zero when unavailable.
    var programUnlitOit = 0; private set
    var programLambertOit = 0; private set
    var programPbrOit = 0; private set

    /**
     * R7: true when the peel variant a node will actually bind exists.
     *
     * A node whose variant failed to compile must not be rendered into a peel layer: the peel pass
     * disables blending and writes depth, and a linear program (no `uOitEnabled`) performs no
     * discard, so the node would be written undisrupted into every layer and then dropped from the
     * sorted pass. Callers keep such a node in the sorted pass instead.
     *
     * A `model` with no material resolves to `pbr@1` at draw time when its GLB is PBR
     * (`ModelRenderer.hasActiveGlbPbr`), which is not known at partition time, so both variants must
     * exist for the unlit case.
     */
    fun oitProgramAvailableFor(type: String, templateId: String?): Boolean = OitPolicy.isProgramAvailable(
        type = type,
        templateId = templateId,
        unlitOit = programUnlitOit,
        lambertOit = programLambertOit,
        pbrOit = programPbrOit
    )

    /** True when at least one peel variant compiled, i.e. OIT can run at all. */
    val hasAnyOitProgram: Boolean
        get() = programUnlitOit != 0 || programLambertOit != 0 || programPbrOit != 0

    fun init() {
        programUnlit = 0
        programLambert = 0
        programPbr = 0
        programFaceTexture = 0
        programFaceTextureTransfer = 0
        programOccluder = 0
        programUnlitLog = 0
        programLambertLog = 0
        programPbrLog = 0
        programFaceTextureLog = 0
        programFaceTextureTransferLog = 0
        programOccluderLog = 0
        programUnlitOit = 0
        programLambertOit = 0
        programPbrOit = 0
        try {
            programUnlit = createProgram(VS_UNLIT, FS_UNLIT)
            programLambert = createProgram(VS_LAMBERT, FS_LAMBERT)
            programPbr = createProgram(VS_PBR, FS_PBR)
            programFaceTexture = createProgram(VS_FACE_TEXTURE, FS_FACE_TEXTURE)
            programFaceTextureTransfer = createProgram(VS_FACE_TEXTURE, FS_FACE_TRANSFER)
            programOccluder = createProgram(VS_OCCLUDER, FS_OCCLUDER)
            programUnlitLog = createProgram(
                buildLogDepthVertexShader(VS_UNLIT),
                buildLogDepthFragmentShader(FS_UNLIT)
            )
            programLambertLog = createProgram(
                buildLogDepthVertexShader(VS_LAMBERT),
                buildLogDepthFragmentShader(FS_LAMBERT)
            )
            programPbrLog = createProgram(
                buildLogDepthVertexShader(VS_PBR),
                buildLogDepthFragmentShader(FS_PBR)
            )
            programFaceTextureLog = createProgram(
                buildLogDepthVertexShader(VS_FACE_TEXTURE),
                buildLogDepthFragmentShader(FS_FACE_TEXTURE)
            )
            programFaceTextureTransferLog = createProgram(
                buildLogDepthVertexShader(VS_FACE_TEXTURE),
                buildLogDepthFragmentShader(FS_FACE_TRANSFER)
            )
            programOccluderLog = createProgram(
                buildLogDepthVertexShader(VS_OCCLUDER),
                buildLogDepthFragmentShader(FS_OCCLUDER)
            )
            programUnlitOit = createProgram(VS_UNLIT, buildOitFragmentShader(FS_UNLIT))
            programLambertOit = createProgram(VS_LAMBERT, buildOitFragmentShader(FS_LAMBERT))
            programPbrOit = createProgram(VS_PBR, buildOitFragmentShader(FS_PBR))
        } catch (_: Throwable) {
            // Headless JVM test environment
        }
    }

    /**
     * Deletes every registered program.
     *
     * GL thread ownership does not imply a current EGL context: this runs on the release path, which
     * can execute after `GLSurfaceView` destroyed the context on pause. Without a current context the
     * programs are already gone, so the ids are dropped without issuing `glDeleteProgram` and the
     * skip is counted in [GlContextGuard] (see that type for why a silent skip would be wrong).
     */
    fun release() {
        val canDeleteDirectly = GlContextGuard.isCurrent()
        if (!canDeleteDirectly) {
            GlContextGuard.recordMissingContextSkip()
        } else {
            try {
                val progs = intArrayOf(
                    programUnlit, programLambert, programPbr, programFaceTexture, programOccluder,
                    programFaceTextureTransfer,
                    programUnlitLog, programLambertLog, programPbrLog, programFaceTextureLog,
                    programFaceTextureTransferLog,
                    programOccluderLog, programUnlitOit, programLambertOit, programPbrOit
                )
                for (p in progs) {
                    if (p != 0) GLES30.glDeleteProgram(p)
                }
            } catch (_: Throwable) {
            }
        }
        programUnlit = 0
        programLambert = 0
        programPbr = 0
        programFaceTexture = 0
        programFaceTextureTransfer = 0
        programOccluder = 0
        programUnlitLog = 0
        programLambertLog = 0
        programPbrLog = 0
        programFaceTextureLog = 0
        programFaceTextureTransferLog = 0
        programOccluderLog = 0
        programUnlitOit = 0
        programLambertOit = 0
        programPbrOit = 0
    }

    private fun createProgram(vsCode: String, fsCode: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsCode)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsCode)
        if (vs == 0 || fs == 0) return 0

        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)

        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(program)
            Log.e(TAG, "Shader link error: $log")
            GLES30.glDeleteProgram(program)
            return 0
        }

        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return program
    }

    private fun compileShader(type: Int, code: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, code)
        GLES30.glCompileShader(shader)

        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            Log.e(TAG, "Shader compile error ($type): $log")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }
}
