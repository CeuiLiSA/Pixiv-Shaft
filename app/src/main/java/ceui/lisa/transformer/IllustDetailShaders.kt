package ceui.lisa.transformer

/**
 * 插画一级详情页左右翻页全套 AGSL（Android 13+ / API 33+）片元着色器源码。
 *
 * 共同的性能与正确性约束：
 * 1. 所有采样坐标经 `clamp(coord, float2(0.5), maxCoord)` 钳制，并按 `uBackdrop` 预合透明边缘；
 * 2. 顶层页（`uRole > 0.5`）在遮罩 `m <= 0.0005` 时立即 early-out，省掉全部纹素采样与扭曲计算；
 * 3. 所有着色器单像素采样均控制在 1 tap（静区 / 卷页）或最多 3 taps（仅窄色散带内），无大循环模糊；
 * 4. 所有 `smoothstep(edge0, edge1, x)` 严格满足 `edge0 < edge1`（符合 SkSL 规范）；
 * 5. `uProgress = 0` 与 `uProgress = 1` 时零位移、零色散、零高光，与静止态卸载 `RenderEffect` 无缝衔接。
 */
internal object IllustDetailShaders {

    /** 全部非 MELT 新着色器共用的最小精简 uniform 集合。 */
    internal val COMMON_UNIFORMS: List<String> = listOf(
        "uniform shader content;",
        "uniform float2 uResolution;",
        "uniform float uProgress;",
        "uniform float uRole;",
        "uniform float uPhase;",
        "uniform float uDark;",
        "uniform float3 uBackdrop;",
    )

    internal val MELT_UNIFORMS: List<String> = listOf(
        "uniform shader content;",
        "uniform float2 uResolution;",
        "uniform float uProgress;",
        "uniform float uRole;",
        "uniform float uPhase;",
        "uniform float uIntensity;",
        "uniform float uScale;",
        "uniform float uAberration;",
        "uniform float uVignette;",
        "uniform float3 uOverlay;",
        "uniform float3 uBackdrop;",
    )

    fun sourceFor(style: IllustDetailTransitionStyle): String? = when (style) {
        IllustDetailTransitionStyle.MELT -> MELT_AGSL
        IllustDetailTransitionStyle.PRISM -> PRISM_AGSL
        IllustDetailTransitionStyle.RIPPLE -> RIPPLE_AGSL
        IllustDetailTransitionStyle.PAGE_CURL -> PAGE_CURL_AGSL
        IllustDetailTransitionStyle.LUMA_BLOOM -> LUMA_BLOOM_AGSL
        IllustDetailTransitionStyle.NONE -> null
    }

    fun requiredUniformsFor(style: IllustDetailTransitionStyle): List<String> = when (style) {
        IllustDetailTransitionStyle.MELT -> MELT_UNIFORMS
        IllustDetailTransitionStyle.NONE -> emptyList()
        else -> COMMON_UNIFORMS
    }

    /** 1. 液态溶变（保留原 React Bits MorphSlider melt 模式及许可声明）。 */
    internal const val MELT_AGSL: String = """
/* MIT + Commons Clause License Condition v1.0

Copyright (c) 2026 David Haz

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, and distribute the Software **as part of an application, website, or product**, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

## Commons Clause Restriction

You may use this Software, including for any commercial purpose, **so long as you do not sell, sublicense, or redistribute the components themselves-whether alone, in a bundle, or as a ported version.**

## No Warranty

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
 */
// React Bits MorphSlider (melt transition), tuned for 120Hz Android AGSL ViewPager compositing.
uniform shader content;
uniform float2 uResolution;
uniform float uProgress;
uniform float uRole;
uniform float uPhase;
uniform float uIntensity;
uniform float uScale;
uniform float uAberration;
uniform float uVignette;
uniform float3 uOverlay;
uniform float3 uBackdrop;

const float PI = 3.14159265359;
const float MELT_EDGE = 0.15;
const float SWEEP_BIAS = 0.15;

float hash21(float2 p) {
  float3 p3 = fract(float3(p.xyx) * 0.1031);
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.x + p3.y) * p3.z);
}

float noise(float2 p) {
  float2 i = floor(p);
  float2 f = fract(p);
  float2 u = f * f * (3.0 - 2.0 * f);
  float a = hash21(i);
  float b = hash21(i + float2(1.0, 0.0));
  float c = hash21(i + float2(0.0, 1.0));
  float d = hash21(i + float2(1.0, 1.0));
  return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbm(float2 p) {
  float v = 0.0;
  float a = 0.5;
  for (int i = 0; i < 4; i++) {
    v += a * noise(p);
    p *= 2.0;
    a *= 0.5;
  }
  return v * (1.0 / 0.9375);
}

half3 sampleRgb(float2 coord, float2 maxCoord) {
  float2 c = clamp(coord, float2(0.5), maxCoord);
  half4 s = content.eval(c);
  return s.rgb + half3(uBackdrop) * (half(1.0) - s.a);
}

half4 main(float2 fragCoord) {
  float p = clamp(uProgress, 0.0, 1.0);
  float env = sin(p * PI);
  float2 safeRes = max(uResolution, float2(1.0));
  float2 maxCoord = max(safeRes - float2(0.5), float2(0.5));
  float2 uv = fragCoord / safeRes;
  float minDim = min(safeRes.x, safeRes.y);
  float2 isoUv = fragCoord / max(minDim, 1.0);

  float nn = fbm(isoUv * uScale + uPhase);
  float field = mix(nn, 1.0 - uv.x, SWEEP_BIAS);
  float pMapped = mix(-MELT_EDGE, 1.0 + MELT_EDGE, p);
  float m = smoothstep(field - MELT_EDGE, field + MELT_EDGE, pMapped);

  if (uRole > 0.5 && m <= 0.0005) {
    return half4(0.0);
  }
  if (uRole <= 0.5 && m >= 0.9999) {
    return half4(uBackdrop, half(1.0));
  }

  float warp = fbm(isoUv * (uScale * 1.7) - uPhase * 0.67);
  float2 g = float2(nn, warp) - 0.5;
  float dispFactor = uRole > 0.5 ? -(1.0 - p) : p;
  float2 samplePos = fragCoord + g * (minDim * uIntensity * 0.5 * dispFactor);

  float caPx = uAberration * env * 0.03 * minDim;
  half3 col;
  if (caPx > 0.25) {
    col = half3(
      sampleRgb(samplePos + float2(caPx, 0.0), maxCoord).r,
      sampleRgb(samplePos, maxCoord).g,
      sampleRgb(samplePos - float2(caPx, 0.0), maxCoord).b
    );
  } else {
    col = sampleRgb(samplePos, maxCoord);
  }

  if (uVignette > 0.001 && env > 0.001) {
    float vig = 1.0 - smoothstep(0.25, 1.25, length(uv - 0.5));
    col = mix(col, half3(uOverlay), half((1.0 - vig) * uVignette * env));
  }

  if (uRole > 0.5) {
    half hm = half(m);
    return half4(col * hm, hm);
  }
  return half4(col, half(1.0));
}
"""

    /**
     * 2. 棱镜折光（Prism Refraction）：
     * 斜向柱面光学玻璃百叶随手势错峰扫过，仅在活跃棱柱带内执行柱面透镜折射、光谱 RGB 色散与玻璃镜面高光；
     * 零噪声函数调用，静区 1 tap、顶层未进入区直接 early-out。
     */
    internal const val PRISM_AGSL: String = """
uniform shader content;
uniform float2 uResolution;
uniform float uProgress;
uniform float uRole;
uniform float uPhase;
uniform float uDark;
uniform float3 uBackdrop;

const float PI = 3.14159265359;
const float FLUTES = 11.0;
const float TILT = 0.12;
const float SPAN = 0.52;

half3 sampleRgb(float2 coord, float2 maxCoord) {
  float2 c = clamp(coord, float2(0.5), maxCoord);
  half4 s = content.eval(c);
  return s.rgb + half3(uBackdrop) * (half(1.0) - s.a);
}

half4 main(float2 fragCoord) {
  float p = clamp(uProgress, 0.0, 1.0);
  float2 safeRes = max(uResolution, float2(1.0));
  float2 maxCoord = max(safeRes - float2(0.5), float2(0.5));
  float2 uv = fragCoord / safeRes;
  float minDim = min(safeRes.x, safeRes.y);

  float xTilt = uv.x + (uv.y - 0.5) * TILT;
  float fluteCoord = xTilt * FLUTES;
  float fluteIdx = floor(fluteCoord);
  float fluteU = fract(fluteCoord);
  float fluteCenter = (fluteIdx + 0.5) / FLUTES;

  float order = clamp((1.06 - fluteCenter) * (1.0 / 1.12), 0.0, 1.0);
  float start = order * (1.0 - SPAN);
  float localP = clamp((p - start) * (1.0 / SPAN), 0.0, 1.0);

  float m = smoothstep(0.30, 0.70, localP);
  if (uRole > 0.5 && m <= 0.0005) {
    return half4(0.0);
  }
  if (uRole <= 0.5 && m >= 0.9999) {
    return half4(uBackdrop, half(1.0));
  }

  float fluteEnv = sin(localP * PI);
  if (fluteEnv <= 0.001) {
    half3 plain = sampleRgb(fragCoord, maxCoord);
    if (uRole > 0.5) {
      half hm = half(m);
      return half4(plain * hm, hm);
    }
    return half4(plain, half(1.0));
  }

  float signedU = fluteU * 2.0 - 1.0;
  float lensCurve = sin(signedU * (PI * 0.85));
  float slideSign = uRole > 0.5 ? -(1.0 - localP) : localP;
  float dispPx = (lensCurve * 0.055 * fluteEnv + slideSign * 0.036 * fluteEnv) * minDim;
  float2 prismDir = float2(1.0, TILT * 0.35);
  float2 samplePos = fragCoord + prismDir * dispPx;

  float caPx = fluteEnv * fluteEnv * 0.024 * minDim * (0.45 + 0.55 * abs(signedU));
  half3 col;
  if (caPx > 0.65) {
    float2 caStep = prismDir * caPx;
    col = half3(
      sampleRgb(samplePos + caStep, maxCoord).r,
      sampleRgb(samplePos, maxCoord).g,
      sampleRgb(samplePos - caStep, maxCoord).b
    );
  } else {
    col = sampleRgb(samplePos, maxCoord);
  }

  float glintShift = 0.04 * sin(uPhase + fluteIdx * 0.7);
  float glintPos = mix(0.28, 0.72, localP) + glintShift;
  float dGlint = (fluteU - glintPos) * 5.0;
  float spec = exp(-(dGlint * dGlint)) * fluteEnv;
  float edgeLine = smoothstep(0.82, 1.0, abs(signedU)) * fluteEnv;

  half specWeight = uDark > 0.5 ? half(0.22) : half(0.26);
  half edgeShade = uDark > 0.5 ? half(edgeLine * 0.28) : half(edgeLine * 0.13);
  half3 glintColor = uDark > 0.5 ? half3(0.88, 0.94, 1.0) : half3(1.0, 1.0, 1.0);
  col = clamp(col * (half(1.0) - edgeShade) + glintColor * half(spec) * specWeight, half3(0.0), half3(1.0));

  if (uRole > 0.5) {
    half hm = half(m);
    return half4(col * hm, hm);
  }
  return half4(col, half(1.0));
}
"""

    /**
     * 3. 水波涟漪（Liquid Ripple）：
     * 从入场侧扩散的圆形液面波阵（各向同性坐标保证任意屏比下为正圆），携带阻尼同心涟漪、
     * 波峰焦散高光与径向色散；仅在波峰环带内做 3 tap 色散采样，其余区域 1 tap。
     */
    internal const val RIPPLE_AGSL: String = """
uniform shader content;
uniform float2 uResolution;
uniform float uProgress;
uniform float uRole;
uniform float uPhase;
uniform float uDark;
uniform float3 uBackdrop;

const float PI = 3.14159265359;
const float WAVE_SOFT = 0.10;

half3 sampleRgb(float2 coord, float2 maxCoord) {
  float2 c = clamp(coord, float2(0.5), maxCoord);
  half4 s = content.eval(c);
  return s.rgb + half3(uBackdrop) * (half(1.0) - s.a);
}

half4 main(float2 fragCoord) {
  float p = clamp(uProgress, 0.0, 1.0);
  float2 safeRes = max(uResolution, float2(1.0));
  float2 maxCoord = max(safeRes - float2(0.5), float2(0.5));
  float minDim = max(min(safeRes.x, safeRes.y), 1.0);
  float2 iso = fragCoord / minDim;
  float2 isoRes = safeRes / minDim;

  float originY = 0.5 + 0.16 * sin(uPhase * 1.37);
  float2 origin = float2(isoRes.x * 1.04, isoRes.y * originY);
  float maxR = max(length(origin), length(origin - float2(0.0, isoRes.y)));
  float waveR = mix(-WAVE_SOFT, maxR + WAVE_SOFT, p);

  float2 delta = iso - origin;
  float dist = length(delta);
  float d = dist - waveR;

  float m = 1.0 - smoothstep(-WAVE_SOFT, WAVE_SOFT, d);
  if (uRole > 0.5 && m <= 0.0005) {
    return half4(0.0);
  }
  if (uRole <= 0.5 && m >= 0.9999) {
    return half4(uBackdrop, half(1.0));
  }

  float env = sin(p * PI);
  float ring = exp(-abs(d) * 7.5) * env;
  if (ring <= 0.004) {
    half3 plain = sampleRgb(fragCoord, maxCoord);
    if (uRole > 0.5) {
      half hm = half(m);
      return half4(plain * hm, hm);
    }
    return half4(plain, half(1.0));
  }

  float2 dir = delta / max(dist, 1e-4);
  float wave = sin(d * 28.0 + p * 6.0) * ring + 0.35 * sin(d * 52.0 + p * 10.0) * ring * ring;
  float rolePush = uRole > 0.5 ? -0.022 * (1.0 - p) : 0.022 * p;
  float dispPx = (wave * 0.052 + rolePush * ring) * minDim;
  float2 samplePos = fragCoord + dir * dispPx;

  float caPx = ring * ring * 0.030 * minDim;
  half3 col;
  if (caPx > 0.65) {
    float2 caStep = dir * caPx;
    col = half3(
      sampleRgb(samplePos + caStep, maxCoord).r,
      sampleRgb(samplePos, maxCoord).g,
      sampleRgb(samplePos - caStep, maxCoord).b
    );
  } else {
    col = sampleRgb(samplePos, maxCoord);
  }

  float crest = exp(-(d * d) * 320.0) * env;
  float troughOffset = d + 0.045;
  float trough = exp(-(troughOffset * troughOffset) * 180.0) * env;
  half crestWeight = uDark > 0.5 ? half(0.24) : half(0.20);
  half troughShade = uDark > 0.5 ? half(trough * 0.20) : half(trough * 0.11);
  col = clamp(
    col * (half(1.0) - troughShade) + half3(0.92, 0.97, 1.0) * half(crest) * crestWeight,
    half3(0.0),
    half3(1.0)
  );

  if (uRole > 0.5) {
    half hm = half(m);
    return half4(col * hm, hm);
  }
  return half4(col, half(1.0));
}
"""

    /**
     * 4. 仿真卷页（3D Cylindrical Artbook Page Curl）：
     * 左页（`uRole > 0.5`）居顶模拟真实画册书页沿微斜柱面卷起，右页（`uRole < 0.5`）居底接收弧形投射阴影。
     * 采用宽归一化的各向同性欧氏坐标系做严格刚体反射，在手机与平板上均无斜切变形，且：
     * - 平展正面（`dx < 0`）与柱面下弧（`dx >= 0`）共用同一连续的翻折投影函数 `overhangShadow`，彻底消除 `dx = 0` 切线断层；
     * - 翻折纸背与柱面上弧在 `dx = 0` 处保持光照与纸边描边 C1 连续，浅色模式下纸背与页面底色层次分明。
     */
    internal const val PAGE_CURL_AGSL: String = """
uniform shader content;
uniform float2 uResolution;
uniform float uProgress;
uniform float uRole;
uniform float uPhase;
uniform float uDark;
uniform float3 uBackdrop;

const float PI = 3.14159265359;
const float R_MAX = 0.135;
const float R_MIN = R_MAX * 0.25;

half3 sampleRgb(float2 coord, float2 maxCoord) {
  float2 c = clamp(coord, float2(0.5), maxCoord);
  half4 s = content.eval(c);
  return s.rgb + half3(uBackdrop) * (half(1.0) - s.a);
}

float edgeAlpha(float2 q, float aspectH, float aa) {
  float bx = smoothstep(0.0, aa, q.x) * (1.0 - smoothstep(1.0 - aa, 1.0, q.x));
  float by = smoothstep(0.0, aa, q.y) * (1.0 - smoothstep(aspectH - aa, aspectH, q.y));
  return bx * by;
}

float overhangShadow(float2 pOver, float aspectH, float shadowEnv) {
  float outX = max(max(-pOver.x, pOver.x - 1.0), 0.0);
  float outY = max(max(-pOver.y, pOver.y - aspectH), 0.0);
  // 反射映射距离是屏幕位移的 2 倍，乘 0.5 还原为真实屏幕宽比例，并用欧氏范数保证圆润影角
  float distScreen = length(float2(outX, outY)) * 0.5;
  float strength = uDark > 0.5 ? 0.42 : 0.30;
  return exp(-distScreen * 14.0) * shadowEnv * strength;
}

half3 stylePaperBack(half3 rawBack, float2 pOver, float aspectH, float invW) {
  half3 paper = mix(half3(0.89, 0.89, 0.91), half3(0.17, 0.18, 0.23), half(uDark));
  half3 base = mix(paper, rawBack, half(0.42));
  // 物理纸张裁切边缘细微折边暗线，避免白底白纸融成一体
  float edgeInset = min(min(pOver.x, 1.0 - pOver.x), min(pOver.y, aspectH - pOver.y));
  float rimWidth = max(invW * 3.5, 1e-4);
  float rimShade = (1.0 - smoothstep(0.0, rimWidth, edgeInset)) * (uDark > 0.5 ? 0.22 : 0.14);
  return base * half(1.0 - rimShade);
}

half4 main(float2 fragCoord) {
  float p = clamp(uProgress, 0.0, 1.0);
  float2 safeRes = max(uResolution, float2(1.0));
  float2 maxCoord = max(safeRes - float2(0.5), float2(0.5));
  float invW = 1.0 / safeRes.x;
  float aspectH = safeRes.y * invW;
  float2 pos = fragCoord * invW;

  // 微斜卷曲轴（约 3.7°），自然模拟拇指自右下轻掀画册，同时避免长屏底部过度摊宽
  float2 axisN = normalize(float2(1.0, 0.065));
  float sMax = axisN.x + axisN.y * aspectH;
  float env = sin(p * PI);
  float radius = R_MIN + (R_MAX - R_MIN) * env;
  float cStart = sMax + 0.015;
  float cEnd = -R_MIN - 0.015;
  float c = mix(cStart, cEnd, p);

  float s = dot(pos, axisN);
  float dx = s - c;
  float shadowEnv = smoothstep(0.0, 0.05, p) * (1.0 - smoothstep(0.95, 1.0, p));

  // 底层页（被揭露的下一页）：被顶层平展页完全遮挡的区域跳过采样，其余保持 100% 锐利并叠加弧形投射阴影
  if (uRole <= 0.5) {
    if (dx < -0.01) {
      return half4(uBackdrop, half(1.0));
    }
    half3 underCol = sampleRgb(fragCoord, maxCoord);
    float shadowDist = max(dx - radius, 0.0);
    float shadowStrength = uDark > 0.5 ? 0.52 : 0.38;
    float castShadow = exp(-shadowDist * 10.0) * shadowEnv * shadowStrength;
    underCol *= half(1.0 - castShadow);
    return half4(underCol, half(1.0));
  }

  // 顶层页（正在翻走的当前页）
  if (dx > radius) {
    return half4(0.0);
  }

  float aa = clamp(invW * 1.5, 1e-4, min(0.25, aspectH * 0.25));

  if (dx >= 0.0) {
    float uCyl = clamp(dx / max(radius, 1e-4), 0.0, 0.99999);
    float theta = asin(uCyl);

    // 柱面上半弧（翻过来的纸背，更靠近视点）
    float arcBack = radius * (PI - theta);
    float2 pBack = pos + (arcBack - dx) * axisN;
    float backMask = edgeAlpha(pBack, aspectH, aa);

    half3 backCol = half3(0.0);
    if (backMask > 0.001) {
      backCol = stylePaperBack(sampleRgb(pBack * safeRes.x, maxCoord), pBack, aspectH, invW);
      float dSpec = (uCyl - 0.42) * 3.8;
      float specFade = smoothstep(0.0, 0.20, uCyl);
      float spec = exp(-(dSpec * dSpec)) * specFade * (uDark > 0.5 ? 0.16 : 0.14);
      float lit = 0.60 + 0.36 * cos(theta);
      backCol = clamp(backCol * half(lit) + half3(spec), half3(0.0), half3(1.0));
    }

    if (backMask >= 0.999) {
      return half4(backCol, half(1.0));
    }

    // 柱面下半弧（向上弯曲的正面画面，与 dx < 0 平展页共享同一连续 overhangShadow）
    float arcFront = radius * theta;
    float2 pFront = pos + (arcFront - dx) * axisN;
    float frontMask = edgeAlpha(pFront, aspectH, aa);

    half3 frontCol = half3(0.0);
    if (frontMask > 0.001) {
      frontCol = sampleRgb(pFront * safeRes.x, maxCoord);
      float litFront = 0.80 + 0.20 * cos(theta);
      float frontShadow = overhangShadow(pBack, aspectH, shadowEnv);
      frontCol *= half(litFront * (1.0 - frontShadow));
    }

    float outAlpha = backMask + frontMask * (1.0 - backMask);
    if (outAlpha <= 0.0005) {
      return half4(0.0);
    }
    half hAlpha = half(outAlpha);
    half3 premul = backCol * half(backMask) + frontCol * half(frontMask * (1.0 - backMask));
    return half4(clamp(premul, half3(0.0), half3(hAlpha)), hAlpha);
  }

  // 柱面左侧：检查翻折平铺过来的纸背是否覆盖当前像素
  float2 pFlap = pos + (PI * radius - 2.0 * dx) * axisN;
  float flapMask = edgeAlpha(pFlap, aspectH, aa);

  half3 flapCol = half3(0.0);
  if (flapMask > 0.001) {
    flapCol = stylePaperBack(sampleRgb(pFlap * safeRes.x, maxCoord), pFlap, aspectH, invW);
    // 与柱面顶端 dx=0 处 lit=0.96 保持严格 C1 连续
    float flapLit = mix(0.88, 0.96, exp(dx * 5.0));
    flapCol *= half(flapLit);
  }

  if (flapMask >= 0.999) {
    return half4(flapCol, half(1.0));
  }

  // 底层平展正面 + 翻折页背投下的连续柔和阴影（dx=0 处与柱面下弧无缝衔接）
  half3 flatFront = sampleRgb(fragCoord, maxCoord);
  float flatShadow = overhangShadow(pFlap, aspectH, shadowEnv);
  flatFront *= half(1.0 - flatShadow);

  half3 blended = mix(flatFront, flapCol, half(flapMask));
  return half4(blended, half(1.0));
}
"""

    /**
     * 5. 胶片光融（Luma Matte & Anamorphic Light Leak）：
     * 基于入场画面实际像素亮度构建 Luma 遮罩，让下一幅插画的眸光、天光与高光率先显影透出，
     * 同时叠加横向宽银幕胶片漏光与呼吸微缩放；空间下界预检确保顶层未到区零采样 early-out。
     */
    internal const val LUMA_BLOOM_AGSL: String = """
uniform shader content;
uniform float2 uResolution;
uniform float uProgress;
uniform float uRole;
uniform float uPhase;
uniform float uDark;
uniform float3 uBackdrop;

const float PI = 3.14159265359;
const float EDGE = 0.22;
const float SWEEP_WEIGHT = 0.52;

half3 sampleRgb(float2 coord, float2 maxCoord) {
  float2 c = clamp(coord, float2(0.5), maxCoord);
  half4 s = content.eval(c);
  return s.rgb + half3(uBackdrop) * (half(1.0) - s.a);
}

half4 main(float2 fragCoord) {
  float p = clamp(uProgress, 0.0, 1.0);
  float2 safeRes = max(uResolution, float2(1.0));
  float2 maxCoord = max(safeRes - float2(0.5), float2(0.5));
  float2 uv = fragCoord / safeRes;
  float minDim = min(safeRes.x, safeRes.y);

  float sweep = clamp((1.0 - uv.x) + (uv.y - 0.5) * 0.10, 0.0, 1.0);
  float pMapped = mix(-EDGE, 1.0 + EDGE, p);

  // 数学边界预检：
  // 顶层：field >= SWEEP_WEIGHT * sweep，未进入区间直接 early-out；
  // 底层：field <= (1 - SWEEP_WEIGHT) + SWEEP_WEIGHT * sweep，完全被顶层覆盖的区间直接跳过采样。
  if (uRole > 0.5 && pMapped <= SWEEP_WEIGHT * sweep - EDGE) {
    return half4(0.0);
  }
  if (uRole <= 0.5 && pMapped >= (1.0 - SWEEP_WEIGHT) + SWEEP_WEIGHT * sweep + EDGE) {
    return half4(uBackdrop, half(1.0));
  }

  float env = sin(p * PI);
  float waveX = 1.0 - p;
  float dWave = uv.x - waveX;
  float flareCenterY = 0.45 + 0.12 * sin(uPhase);
  float dy = (uv.y - flareCenterY) * 2.8;
  float leakCore = exp(-(dWave * dWave) * 24.0) * env;
  float flareStreak = exp(-(dWave * dWave) * 120.0) * exp(-(dy * dy)) * env;

  // zoom 始终 <= 1.0，保证采样点落在画面内部、杜绝边缘拉伸拖痕
  float zoom = uRole > 0.5 ? (1.0 - 0.048 * (1.0 - p)) : (1.0 - 0.042 * p);
  float driftX = uRole > 0.5 ? (0.024 * (1.0 - p)) : (-0.024 * p);
  float2 samplePos = (uv - 0.5) * zoom * safeRes + 0.5 * safeRes + float2(driftX * safeRes.x, 0.0);

  // 仅在胶片漏光扫过带内施加轻度色散，其余正文区域保持 1 tap 锐利
  float caPx = leakCore * 0.015 * minDim;
  half3 col;
  if (caPx > 0.65) {
    col = half3(
      sampleRgb(samplePos + float2(caPx, 0.0), maxCoord).r,
      sampleRgb(samplePos, maxCoord).g,
      sampleRgb(samplePos - float2(caPx, 0.0), maxCoord).b
    );
  } else {
    col = sampleRgb(samplePos, maxCoord);
  }

  float m = 1.0;
  if (uRole > 0.5) {
    float luma = clamp(dot(float3(col), float3(0.299, 0.587, 0.114)), 0.0, 1.0);
    float field = mix(1.0 - luma, sweep, SWEEP_WEIGHT);
    m = smoothstep(field - EDGE, field + EDGE, pMapped);
    if (m <= 0.0005) {
      return half4(0.0);
    }
  }

  // 宽银幕胶片漏光带（两页按同一空间场叠加，深色模式偏提亮、浅色模式偏暖色染透，避免在浅底裁白不可见）
  half3 warmAmber = half3(1.0, 0.76, 0.46);
  half3 roseEdge = half3(0.98, 0.50, 0.68);
  half3 leakTint = mix(warmAmber, roseEdge, half(clamp(uv.y * 0.85, 0.0, 1.0)));

  if (uDark > 0.5) {
    half3 glow = leakTint * half(leakCore * 0.30) + half3(1.0, 0.92, 0.82) * half(flareStreak * 0.26);
    col = clamp(col + glow, half3(0.0), half3(1.0));
  } else {
    col = mix(col, leakTint, half(leakCore * 0.22));
    col = clamp(col + half3(1.0, 0.90, 0.78) * half(flareStreak * 0.20), half3(0.0), half3(1.0));
  }

  if (uRole > 0.5) {
    float emergeGlow = 4.0 * m * (1.0 - m) * env * (uDark > 0.5 ? 0.14 : 0.08);
    col = clamp(col + warmAmber * half(emergeGlow), half3(0.0), half3(1.0));
    half hm = half(m);
    return half4(col * hm, hm);
  }
  return half4(col, half(1.0));
}
"""
}
