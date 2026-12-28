package ceui.pixiv.ui.account

/**
 * 账号切换专属 AGSL（Android 13+ / API 33+）片元着色器集合——「琉璃光瞳跃迁（Luminous Aperture）」。
 *
 * 设计哲学：克制而惊艳（Clean & Flagship-Fancy）。去掉容易把 UI 文字拧花的柱面条纹、双频噪波
 * 与大幅 RGB 错位，只保留一套物理一致、逐像素锁定的光学语言：
 * 1. [CONTENT_WARP_AGSL]：通过 `RenderEffect.createRuntimeShaderEffect` 直接作用于真实视图树——
 *    以 [uOrigin] 为中心、以 CPU 侧精确下发的 [uWaveRadius] 为光学孔径前沿，展开一道纯几何光滑的
 *    凸面琉璃弯月折射带与微幅蓝宝石棱镜边缘色散，同时为离场/入场页面叠加细腻纵深微缩放；
 *    波阵之外保持 100% 锐利原生界面，已遮蔽区零采样 early-out。
 * 2. [PORTAL_AURA_AGSL]：绘制于前景覆盖层的程序化光场着色器，叠加三层柔和的光学质感：
 *    - 随幕布渐显渐隐的双瓣柔光工作室氛围底光（[uStageAlpha]）；
 *    - 紧贴悬浮头像外缘、流淌液态金属光泽的旋转彩虹星环与柔和环境光晕（[uHaloAlpha]）；
 *    - 与 [CONTENT_WARP_AGSL] 共享同一 [uWaveRadius] / [uShockRadius] 的逐像素同步焦散光环（[uShockAlpha]）。
 *
 * 性能与正确性约束（120Hz）：
 * 1. 所有采样坐标经 `clamp(coord, float2(0.5), maxCoord)` 钳制并按 `uVeil` 预合透明边缘；
 * 2. 完全遮蔽区零采样 early-out，静止区 1 tap，仅极窄光学弯月刃内执行 3 taps 细微色散；
 * 3. 所有 `smoothstep(edge0, edge1, x)` 严格满足 `edge0 < edge1`；
 * 4. `uProgress = 0` 与 `uProgress = 1` 零位移、零色散、零闪切，与卸载 `RenderEffect` 严丝合缝。
 */
internal object AccountSwitchShaders {

    internal val CONTENT_WARP_UNIFORMS: List<String> = listOf(
        "uniform shader content;",
        "uniform float2 uResolution;",
        "uniform float2 uOrigin;",
        "uniform float uWaveRadius;",
        "uniform float uProgress;",
        "uniform float uMode;",
        "uniform float uTime;",
        "uniform float uDark;",
        "uniform float3 uAccent;",
        "uniform float3 uVeil;",
    )

    internal val PORTAL_AURA_UNIFORMS: List<String> = listOf(
        "uniform float2 uResolution;",
        "uniform float2 uCenter;",
        "uniform float2 uShockOrigin;",
        "uniform float uAvatarRadius;",
        "uniform float uShockRadius;",
        "uniform float uHaloAlpha;",
        "uniform float uShockAlpha;",
        "uniform float uStageAlpha;",
        "uniform float uTime;",
        "uniform float uDark;",
        "uniform float3 uAccent;",
    )

    internal const val CONTENT_WARP_AGSL: String = """
uniform shader content;
uniform float2 uResolution;
uniform float2 uOrigin;
uniform float uWaveRadius;
uniform float uProgress;
uniform float uMode;
uniform float uTime;
uniform float uDark;
uniform float3 uAccent;
uniform float3 uVeil;

const float PI = 3.14159265359;

half3 sampleRgb(float2 coord, float2 maxCoord) {
  float2 c = clamp(coord, float2(0.5), maxCoord);
  half4 s = content.eval(c);
  return s.rgb + half3(uVeil) * (half(1.0) - s.a);
}

half4 main(float2 fragCoord) {
  float p = clamp(uProgress, 0.0, 1.0);
  float isReveal = step(0.5, uMode);
  float2 safeRes = max(uResolution, float2(1.0));
  float2 maxCoord = max(safeRes - float2(0.5), float2(0.5));
  float minDim = max(min(safeRes.x, safeRes.y), 1.0);

  if (p <= 0.0001) {
    if (isReveal > 0.5) {
      return half4(half3(uVeil), half(1.0));
    }
    return half4(sampleRgb(fragCoord, maxCoord), half(1.0));
  }
  if (p >= 0.9999) {
    if (isReveal > 0.5) {
      return half4(sampleRgb(fragCoord, maxCoord), half(1.0));
    }
    return half4(half3(uVeil), half(1.0));
  }

  float2 delta = fragCoord - uOrigin;
  float dist = length(delta);

  // 光学孔径前沿的过渡带宽（约短边 8.2%，与 CPU 侧 waveRadiusPx 外延余量严格匹配）
  float band = max(minDim * 0.082, 24.0);
  float d = (dist - uWaveRadius) / band;

  // 起止软门控：第 0 帧头像边缘零跳变，末帧越过四角后 100% 干净落位
  float insideMask = 1.0 - smoothstep(-1.15, 1.15, d);
  float openGate = smoothstep(0.0, 0.10, p);
  float effectiveInside = insideMask * openGate;
  float veilMix = mix(effectiveInside, 1.0 - effectiveInside, isReveal);

  if (veilMix >= 0.999) {
    return half4(half3(uVeil), half(1.0));
  }

  // 细腻纵深微缩放（zoom <= 1.0，绝不把画面拉出边界产生边缘拖痕）
  float invP = 1.0 - p;
  float zoom = isReveal > 0.5
      ? (1.0 - 0.042 * invP * invP)
      : (1.0 - 0.022 * sin(p * PI));
  float2 baseCoord = (fragCoord - uOrigin) * zoom + uOrigin;

  float env = smoothstep(0.0, 0.12, p) * (1.0 - smoothstep(0.86, 1.0, p));
  float lens = exp(-(d * d) * 1.65) * env;

  if (lens <= 0.004 && veilMix <= 0.001) {
    return half4(sampleRgb(baseCoord, maxCoord), half(1.0));
  }

  // 原点处显式守卫 atan(0, 0) 与 0/0，杜绝 GPU NaN 噪点
  float2 dir = dist > 1e-4 ? (delta / dist) : float2(1.0, 0.0);
  float angle = dist > 1e-4 ? atan(delta.y, delta.x) : 0.0;
  float signDir = isReveal > 0.5 ? -1.0 : 1.0;

  // 纯净凸面琉璃弯月折射：无条纹、无噪点，仅在光瞳前沿呈现丝滑玻璃弧面感
  float meniscus = (d * 0.82 + signDir * 0.42) * lens;
  float2 samplePos = baseCoord + dir * (meniscus * minDim * 0.024);

  // 仅在极窄光瞳刃口执行 3-tap 细微蓝宝石棱镜色散（峰值约 2.8~3.2px，克制通透不糊字）
  float caPx = lens * lens * minDim * 0.0085;
  half3 col;
  if (caPx > 0.45) {
    float2 caStep = dir * caPx;
    col = half3(
      sampleRgb(samplePos + caStep, maxCoord).r,
      sampleRgb(samplePos, maxCoord).g,
      sampleRgb(samplePos - caStep, maxCoord).b
    );
  } else {
    col = sampleRgb(samplePos, maxCoord);
  }

  // 光瞳边缘的一缕晶莹棱镜高光
  half3 hAccent = half3(uAccent);
  half3 coolSpec = mix(hAccent, half3(0.62, 0.90, 1.0), half(0.48));
  half3 warmSpec = mix(hAccent, half3(1.0, 0.72, 0.94), half(0.42));
  half3 specColor = mix(coolSpec, warmSpec, half(0.5 + 0.5 * sin(angle * 2.0 - uTime * 2.2)));

  float crest = exp(-(d * d) * 8.5) * env;
  if (uDark > 0.5) {
    col = clamp(
      col + mix(specColor, half3(1.0, 0.99, 1.0), half(0.35)) * half(crest * 0.28),
      half3(0.0),
      half3(1.0)
    );
  } else {
    col = mix(col, mix(specColor, half3(1.0, 0.99, 1.0), half(0.55)), half(crest * 0.22));
  }

  half3 outRgb = mix(col, half3(uVeil), half(veilMix));
  return half4(outRgb, half(1.0));
}
"""

    internal const val PORTAL_AURA_AGSL: String = """
uniform float2 uResolution;
uniform float2 uCenter;
uniform float2 uShockOrigin;
uniform float uAvatarRadius;
uniform float uShockRadius;
uniform float uHaloAlpha;
uniform float uShockAlpha;
uniform float uStageAlpha;
uniform float uTime;
uniform float uDark;
uniform float3 uAccent;

const float PI = 3.14159265359;

half4 main(float2 fragCoord) {
  float2 safeRes = max(uResolution, float2(1.0));
  float minDim = max(min(safeRes.x, safeRes.y), 1.0);
  float haloA = clamp(uHaloAlpha, 0.0, 1.0);
  float shockA = clamp(uShockAlpha, 0.0, 1.0);
  float stageA = clamp(uStageAlpha, 0.0, 1.0);

  if (haloA <= 0.001 && shockA <= 0.001 && stageA <= 0.001) {
    return half4(0.0);
  }

  half3 hAccent = half3(uAccent);
  half3 coolTint = mix(hAccent, half3(0.54, 0.88, 1.0), half(0.48));
  half3 warmTint = mix(hAccent, half3(0.98, 0.66, 0.92), half(0.44));
  half3 pearlCore = uDark > 0.5
      ? half3(1.0, 0.99, 1.0)
      : mix(hAccent, half3(1.0, 0.99, 1.0), half(0.62));

  half3 accumRgb = half3(0.0);
  float accumAlpha = 0.0;

  // 1. 柔和双瓣工作室氛围流光（让交接幕布拥有通透的光学景深，而非死白/死黑纯色板）
  if (stageA > 0.001) {
    float2 stageRel = (fragCoord - uCenter) / minDim;
    float driftX = 0.22 * cos(uTime * 0.95);
    float driftY = 0.16 * sin(uTime * 0.80);
    float2 lobeA = stageRel - float2(driftX, -driftY - 0.06);
    float2 lobeB = stageRel + float2(driftX * 0.85, driftY - 0.08);
    float glowA = exp(-dot(lobeA, lobeA) * 2.55);
    float glowB = exp(-dot(lobeB, lobeB) * 2.35);
    float stageGain = uDark > 0.5 ? 0.24 : 0.14;
    half3 stageCol = (coolTint * half(glowA) + warmTint * half(glowB)) * half(stageGain * stageA);
    float stageEnergy = (glowA + glowB) * 0.5 * stageGain * stageA;
    accumRgb += stageCol;
    accumAlpha += stageEnergy;
  }

  // 2. 紧贴悬浮头像外缘的液态金属彩虹星环 + 柔和底光晕
  if (haloA > 0.001) {
    float2 dCenter = fragCoord - uCenter;
    float rPx = length(dCenter);
    float baseR = max(uAvatarRadius, 8.0);
    float normR = rPx / baseR;
    float ang = rPx > 1e-4 ? atan(dCenter.y, dCenter.x) : 0.0;

    // 紧致高精主环（液态双弧流光 + 高亮旋转镜面珠光）
    float ringDist = normR - 1.11;
    float tightRing = exp(-(ringDist * ringDist) * 52.0);
    float arcFlow = 0.58 + 0.42 * sin(ang * 2.0 - uTime * 3.6);
    float glintBase = clamp(0.5 + 0.5 * sin(ang - uTime * 4.4), 0.0, 1.0);
    float glint = glintBase * glintBase * glintBase * glintBase;

    // 轻盈外圈共鸣光丝
    float echoDist = normR - (1.40 + 0.035 * sin(uTime * 2.6));
    float echoRing = exp(-(echoDist * echoDist) * 26.0) * 0.24;

    // 柔和径向底光晕（托起头像的悬浮层次感，占位头像也不显扁平）
    float softBloom = exp(-(normR * normR) * 0.44) * (uDark > 0.5 ? 0.36 : 0.22);

    half3 spectrum = mix(coolTint, warmTint, half(0.5 + 0.5 * sin(ang * 1.5 - uTime * 2.5)));
    float ringWeight = tightRing * (arcFlow + glint * 0.55);
    float haloEnergy = (ringWeight * 0.92 + echoRing + softBloom) * haloA;

    half3 haloCol = mix(hAccent, spectrum, half(clamp(tightRing * 0.85 + 0.25, 0.0, 1.0)));
    haloCol = mix(haloCol, pearlCore, half(clamp(tightRing * (glint * 0.82 + 0.20), 0.0, 0.90)));

    accumRgb += haloCol * half(haloEnergy);
    accumAlpha += haloEnergy * (uDark > 0.5 ? 0.78 : 0.62);
  }

  // 3. 与 CONTENT_WARP_AGSL 严格同半径锁定的琉璃光瞳冲击环
  if (shockA > 0.001 && uShockRadius > 1.0) {
    float2 dShock = fragCoord - uShockOrigin;
    float sr = length(dShock);
    float angS = sr > 1e-4 ? atan(dShock.y, dShock.x) : 0.0;
    float sd = (sr - uShockRadius) / minDim;

    float coreRing = exp(-(sd * sd) * 520.0);
    float softSkirt = exp(-(sd * sd) * 68.0) * 0.34;
    float shimmer = 0.78 + 0.22 * sin(angS * 2.0 - uTime * 3.2);

    half3 shockSpec = mix(coolTint, warmTint, half(0.5 + 0.5 * sin(angS * 2.0 - uTime * 2.2)));
    half3 shockCol = mix(shockSpec, pearlCore, half(clamp(coreRing * 0.75, 0.0, 0.85)));

    float shockEnergy = (coreRing * shimmer + softSkirt) * shockA;
    accumRgb += shockCol * half(shockEnergy * (uDark > 0.5 ? 0.90 : 0.72));
    accumAlpha += shockEnergy * (uDark > 0.5 ? 0.74 : 0.52);
  }

  float outA = clamp(accumAlpha, 0.0, 1.0);
  if (outA <= 0.0005) {
    return half4(0.0);
  }
  half ha = half(outA);
  // AGSL 要求返回预乘 Alpha（premultiplied alpha），确保 rgb <= a
  half3 premul = min(accumRgb, half3(ha));
  return half4(premul, ha);
}
"""
}
