package ceui.pixiv.ui.account

/**
 * 账号切换专属 AGSL（Android 13+ / API 33+）片元着色器集合——「量子棱镜涟漪跃迁（Prism-Ripple Portal）」。
 *
 * 创作根源来自插画一级详情页左右翻页全套着色器（[ceui.lisa.transformer.IllustDetailShaders]）：
 * - 继承 `RIPPLE_AGSL` 的各向同性径向液面波阵、阻尼同心涟漪与径向色散；
 * - 继承 `PRISM_AGSL` 的柱面光学玻璃棱镜折射、光谱 RGB 色散与玻璃镜面高光；
 * - 继承 `MELT_AGSL` 的有机 FBM 液态边缘扰动，打破生硬的几何圆形边界；
 * - 继承 `LUMA_BLOOM_AGSL` 的亮度感知高光透出、呼吸微缩放与宽银幕光晕。
 *
 * 并将其融合成面向「身份跃迁」的两段式对称着色器：
 * 1. [CONTENT_WARP_AGSL]：通过 `RenderEffect.createRuntimeShaderEffect` 直接作用于真实视图树——
 *    - 离场段（`uMode < 0.5`）：以被点击账号头像坐标 `uOrigin` 为震源，液态棱镜波阵将当前账号管理页
 *      折射、色散并溶入主题色跃迁幕布 `uVeil`；
 *    - 入场段（`uMode >= 0.5`）：重启进入新账号主页后，以屏幕中央的新账号徽章 `uOrigin` 为圆心反向绽放，
 *      高光与棱镜波纹引领新主页从光核中锐利显影。
 * 2. [PORTAL_AURA_AGSL]：绘制于前景覆盖层的程序化光环着色器，呈现环绕悬浮头像的旋转棱镜光谱光环、
 *    宽银幕柔光束以及与 [CONTENT_WARP_AGSL] 逐像素同步的焦散冲击波环。
 *
 * 性能与正确性约束（对齐 `IllustDetailShaders` 120Hz 规范）：
 * 1. 所有采样坐标经 `clamp(coord, float2(0.5), maxCoord)` 钳制并按 `uVeil` 预合透明边缘；
 * 2. 已被幕布完全遮蔽的区域零采样 early-out，静止区 1 tap，仅极窄波峰色散带内执行 3 taps；
 * 3. 所有 `smoothstep(edge0, edge1, x)` 严格满足 `edge0 < edge1`；
 * 4. `uProgress = 0` 与 `uProgress = 1` 零位移、零色散、零闪切，与卸载 `RenderEffect` 严丝合缝。
 */
internal object AccountSwitchShaders {

    internal val CONTENT_WARP_UNIFORMS: List<String> = listOf(
        "uniform shader content;",
        "uniform float2 uResolution;",
        "uniform float2 uOrigin;",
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
        "uniform float uTime;",
        "uniform float uDark;",
        "uniform float3 uAccent;",
    )

    internal const val CONTENT_WARP_AGSL: String = """
uniform shader content;
uniform float2 uResolution;
uniform float2 uOrigin;
uniform float uProgress;
uniform float uMode;
uniform float uTime;
uniform float uDark;
uniform float3 uAccent;
uniform float3 uVeil;

const float PI = 3.14159265359;
const float WAVE_SOFT = 0.115;
const float FLUTES = 13.0;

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

float fbm2(float2 p) {
  float v = 0.64 * noise(p);
  v += 0.36 * noise(p * 2.07 + float2(5.2, 1.3));
  return v;
}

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

  float2 iso = fragCoord / minDim;
  float2 isoRes = safeRes / minDim;
  float2 originIso = uOrigin / minDim;

  // 精确覆盖四个屏幕角点，兼容任意震源位置、折叠屏与平板横竖屏
  float r0 = length(originIso);
  float r1 = length(originIso - float2(isoRes.x, 0.0));
  float r2 = length(originIso - float2(0.0, isoRes.y));
  float r3 = length(originIso - isoRes);
  float maxR = max(max(r0, r1), max(r2, r3));

  float2 delta = iso - originIso;
  float dist = length(delta);
  float env = sin(p * PI);

  // MELT 有机液态噪声 + 轻微角向谐波，让波阵边缘呈流光液态玻璃感
  // 原点处 delta == (0, 0) 时显式避开 atan(0, 0) 与 0/0，杜绝 Mali/Adreno GPU NaN 噪点
  float angle = dist > 1e-4 ? atan(delta.y, delta.x) : 0.0;
  float organic = (fbm2(iso * 3.1 + float2(uTime * 0.45, -uTime * 0.32)) - 0.5) * 0.088;
  float harmonic = sin(angle * 6.0 - uTime * 2.2) * 0.014;
  float perturb = (organic + harmonic) * env;

  float margin = WAVE_SOFT + 0.09;
  float waveR = mix(-margin, maxR + margin, p);
  float d = dist - waveR + perturb;

  // m = 1 表示波阵已扫过的内部区域，m = 0 表示波阵尚未到达的外部区域
  float m = 1.0 - smoothstep(-WAVE_SOFT, WAVE_SOFT, d);
  float veilMix = mix(m, 1.0 - m, isReveal);

  if (veilMix >= 0.9995) {
    return half4(half3(uVeil), half(1.0));
  }

  float ring = exp(-abs(d) * 6.6) * env;
  if (ring <= 0.004 && veilMix <= 0.0005) {
    return half4(sampleRgb(fragCoord, maxCoord), half(1.0));
  }

  float2 dir = dist > 1e-4 ? (delta / dist) : float2(1.0, 0.0);
  float2 tang = float2(-dir.y, dir.x);

  // RIPPLE 阻尼同心水波 + PRISM 斜向柱面玻璃棱镜折射 + 跃迁旋涡微扭
  float ripple = sin(d * 29.0 - uTime * 6.5) * ring + 0.34 * sin(d * 54.0 + uTime * 9.5) * ring * ring;

  float2 prismAxis = normalize(float2(0.92, 0.38));
  float fluteCoord = (dot(iso, prismAxis) + angle * 0.065) * FLUTES;
  float fluteU = fract(fluteCoord);
  float signedU = fluteU * 2.0 - 1.0;
  float lensCurve = sin(signedU * (PI * 0.85));

  float pushSign = isReveal > 0.5 ? -1.0 : 1.0;
  float swirl = (isReveal > 0.5 ? -0.022 : 0.024) * ring * ring;
  float radialDisp = (ripple * 0.046 + lensCurve * 0.026 * ring + pushSign * 0.022 * ring) * minDim;

  // LUMA_BLOOM 呼吸微缩放（zoom <= 1.0，杜绝画面边缘拉伸拖痕）
  float zoom = 1.0 - 0.036 * ring;
  float2 zoomedCoord = (fragCoord - uOrigin) * zoom + uOrigin;
  float2 samplePos = zoomedCoord + dir * radialDisp + tang * (swirl * minDim);

  // 仅在活跃棱镜波峰环带内执行 3-tap 光谱色散（径向 + 棱镜微偏角）
  float caPx = ring * ring * 0.032 * minDim * (0.55 + 0.45 * abs(signedU));
  half3 col;
  if (caPx > 0.65) {
    float2 caDir = normalize(dir + tang * (0.28 * signedU));
    float2 caStep = caDir * caPx;
    col = half3(
      sampleRgb(samplePos + caStep, maxCoord).r,
      sampleRgb(samplePos, maxCoord).g,
      sampleRgb(samplePos - caStep, maxCoord).b
    );
  } else {
    col = sampleRgb(samplePos, maxCoord);
  }

  // LUMA_BLOOM 亮度感知波阵边缘：高光先跃出 / 后隐去，赋予画面胶片通透感
  float luma = clamp(dot(float3(col), float3(0.299, 0.587, 0.114)), 0.0, 1.0);
  float lumaShift = (luma - 0.5) * 0.075 * env * (isReveal > 0.5 ? -1.0 : 1.0);
  float mLuma = 1.0 - smoothstep(-WAVE_SOFT, WAVE_SOFT, d + lumaShift);
  float finalVeil = mix(mLuma, 1.0 - mLuma, isReveal);

  // 焦散波峰高光 + 棱镜面镜面微闪 + 折光阴影谷
  float crest = exp(-(d * d) * 230.0) * env;
  float troughPos = d + (isReveal > 0.5 ? -0.048 : 0.048);
  float trough = exp(-(troughPos * troughPos) * 145.0) * env;
  float glintOffset = (fluteU - (0.5 + 0.24 * sin(uTime * 3.1 + dist * 6.0))) * 4.6;
  float prismGlint = exp(-(glintOffset * glintOffset)) * ring * ring;

  half3 hAccent = half3(uAccent);
  half3 prismCyan = mix(hAccent, half3(0.66, 0.88, 1.0), half(0.45));
  half3 prismRose = mix(hAccent, half3(1.0, 0.68, 0.88), half(0.42));
  half3 iridescent = mix(prismCyan, prismRose, half(0.5 + 0.5 * sin(angle * 2.0 + uTime * 2.5)));
  half3 crestGlowColor = mix(iridescent, half3(1.0, 0.99, 1.0), half(uDark > 0.5 ? 0.34 : 0.22));

  half troughShade = uDark > 0.5 ? half(trough * 0.24) : half(trough * 0.12);
  col *= (half(1.0) - troughShade);

  if (uDark > 0.5) {
    col = clamp(
      col + crestGlowColor * half(crest * 0.42 + prismGlint * 0.26),
      half3(0.0),
      half3(1.0)
    );
  } else {
    col = mix(col, iridescent, half(crest * 0.26));
    col = clamp(
      col + half3(1.0, 0.98, 1.0) * half(crest * 0.18 + prismGlint * 0.20),
      half3(0.0),
      half3(1.0)
    );
  }

  half3 outRgb = mix(col, half3(uVeil), half(finalVeil));
  // 过渡幕布边缘残留一层柔和主题色焦散余韵，衔接前景 Portal 光环
  float rimSheen = 4.0 * finalVeil * (1.0 - finalVeil) * env;
  if (uDark > 0.5) {
    outRgb = clamp(outRgb + iridescent * half(rimSheen * 0.22), half3(0.0), half3(1.0));
  } else {
    outRgb = mix(outRgb, hAccent, half(rimSheen * 0.14));
  }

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
uniform float uTime;
uniform float uDark;
uniform float3 uAccent;

const float PI = 3.14159265359;

half4 main(float2 fragCoord) {
  float2 safeRes = max(uResolution, float2(1.0));
  float minDim = max(min(safeRes.x, safeRes.y), 1.0);
  float haloA = clamp(uHaloAlpha, 0.0, 1.0);
  float shockA = clamp(uShockAlpha, 0.0, 1.0);

  if (haloA <= 0.001 && shockA <= 0.001) {
    return half4(0.0);
  }

  half3 hAccent = half3(uAccent);
  half3 cyanTint = mix(hAccent, half3(0.58, 0.88, 1.0), half(0.45));
  half3 roseTint = mix(hAccent, half3(1.0, 0.64, 0.88), half(0.42));

  half3 accumRgb = half3(0.0);
  float accumAlpha = 0.0;

  // 1. 环绕悬浮目标头像的旋转棱镜光环 + 柔和环境氛围晕 + 宽银幕水平光束
  if (haloA > 0.001) {
    float2 dCenter = fragCoord - uCenter;
    float rPx = length(dCenter);
    float baseR = max(uAvatarRadius, 8.0);
    float normR = rPx / baseR;
    float ang = rPx > 1e-4 ? atan(dCenter.y, dCenter.x) : 0.0;

    // 紧贴头像外缘的旋转棱镜主环（带双频光谱旋转呼吸）
    float ringDist = normR - 1.16;
    float tightRing = exp(-(ringDist * ringDist) * 34.0);
    float spinArc = 0.55 + 0.45 * sin(ang * 2.0 - uTime * 3.8);
    float facetPulse = 0.78 + 0.22 * sin(ang * 7.0 + uTime * 2.4);

    // 外圈呼吸星环
    float echoDist = normR - (1.52 + 0.08 * sin(uTime * 3.0));
    float echoRing = exp(-(echoDist * echoDist) * 18.0) * 0.34;

    // 柔和径向氛围光晕
    float softAura = exp(-(normR * normR) * 0.24) * (uDark > 0.5 ? 0.36 : 0.22);

    // LUMA_BLOOM 灵感：穿过头像腰线的细长宽银幕光束
    float flareX = abs(dCenter.x) / (baseR * 3.6);
    float flareY = abs(dCenter.y) / (baseR * 0.24);
    float streak = exp(-(flareX * flareX) * 1.8) * exp(-(flareY * flareY) * 2.8) * (uDark > 0.5 ? 0.36 : 0.22);

    half3 spectrum = mix(cyanTint, roseTint, half(0.5 + 0.5 * sin(ang * 1.5 - uTime * 2.6)));
    half3 coreWhite = uDark > 0.5 ? half3(1.0, 0.99, 1.0) : mix(hAccent, half3(1.0), half(0.55));

    float ringIntensity = tightRing * spinArc * facetPulse;
    float haloEnergy = (ringIntensity * 0.85 + echoRing + softAura + streak) * haloA;
    half3 haloCol = mix(hAccent, spectrum, half(clamp(ringIntensity + 0.25, 0.0, 1.0)));
    haloCol = mix(haloCol, coreWhite, half(clamp(tightRing * spinArc * 0.52 + streak * 0.65, 0.0, 0.85)));

    accumRgb += haloCol * half(haloEnergy);
    accumAlpha += haloEnergy * (uDark > 0.5 ? 0.72 : 0.56);
  }

  // 2. 与 CONTENT_WARP_AGSL 同步的焦散棱镜冲击波环
  if (shockA > 0.001 && uShockRadius > 1.0) {
    float2 dShock = fragCoord - uShockOrigin;
    float sr = length(dShock);
    float angS = sr > 1e-4 ? atan(dShock.y, dShock.x) : 0.0;
    float wobble = sin(angS * 6.0 - uTime * 2.2) * (minDim * 0.012);
    float sd = (sr - (uShockRadius + wobble)) / minDim;

    float mainBand = exp(-(sd * sd) * 320.0);
    float trailPos = sd + 0.042;
    float trailBand = exp(-(trailPos * trailPos) * 140.0) * 0.42;

    float prismShimmer = 0.70 + 0.30 * sin(angS * 10.0 + uTime * 4.5);
    half3 shockSpec = mix(cyanTint, roseTint, half(0.5 + 0.5 * sin(angS * 2.0 + uTime * 2.5)));
    half3 shockCol = mix(shockSpec, half3(1.0), half(mainBand * (uDark > 0.5 ? 0.42 : 0.25)));

    float shockEnergy = (mainBand * prismShimmer + trailBand) * shockA;
    accumRgb += shockCol * half(shockEnergy * (uDark > 0.5 ? 0.85 : 0.65));
    accumAlpha += shockEnergy * (uDark > 0.5 ? 0.68 : 0.46);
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
