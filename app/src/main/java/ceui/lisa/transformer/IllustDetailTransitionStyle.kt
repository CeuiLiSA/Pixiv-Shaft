package ceui.lisa.transformer

import androidx.annotation.StringRes
import ceui.lisa.R

/**
 * 插画一级详情页（[ceui.lisa.activities.VActivity]）左右翻页转场风格。
 *
 * 除 [NONE] 外，其余风格均基于 Android 13+ AGSL [android.graphics.RuntimeShader] 实时绘制，
 * 单帧严格控制纹素采样（常规 1 tap、过渡带最多 3 taps）与顶层 early-out，确保 120Hz 满帧且静止零开销；
 * Android 12 自动降级为微模糊融解，Android 7–11 与系统「减少动态效果」自动降级为原位平滑交叉融解。
 */
enum class IllustDetailTransitionStyle(
    val id: Int,
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int,
    val leftOnTop: Boolean,
    val usesShader: Boolean,
) {
    /** 液态溶变（原 MorphSlider melt 模式，作为默认值兼容老版本设置）。 */
    MELT(
        id = 0,
        titleRes = R.string.detail_page_transform_melt,
        subtitleRes = R.string.detail_page_transform_melt_desc,
        leftOnTop = false,
        usesShader = true,
    ),

    /** 棱镜折光：斜向柱面光学玻璃百叶、波浪式错峰折射与光谱色散。 */
    PRISM(
        id = 1,
        titleRes = R.string.detail_page_transform_prism,
        subtitleRes = R.string.detail_page_transform_prism_desc,
        leftOnTop = false,
        usesShader = true,
    ),

    /** 水波涟漪：随手势扩展的圆形液面波阵、阻尼同心涟漪与波峰焦散光环。 */
    RIPPLE(
        id = 2,
        titleRes = R.string.detail_page_transform_ripple,
        subtitleRes = R.string.detail_page_transform_ripple_desc,
        leftOnTop = false,
        usesShader = true,
    ),

    /** 仿真卷页：GPU 实时 3D 柱面书页卷曲、半透纸背反面与弧形投射阴影。 */
    PAGE_CURL(
        id = 3,
        titleRes = R.string.detail_page_transform_page_curl,
        subtitleRes = R.string.detail_page_transform_page_curl_desc,
        leftOnTop = true,
        usesShader = true,
    ),

    /** 胶片光融：画面亮度感知溶变（高光区域率先透出）叠加宽银幕胶片漏光带。 */
    LUMA_BLOOM(
        id = 4,
        titleRes = R.string.detail_page_transform_luma_bloom,
        subtitleRes = R.string.detail_page_transform_luma_bloom_desc,
        leftOnTop = false,
        usesShader = true,
    ),

    /** 默认平移：原生 ViewPager 左右滑动，零着色器、零额外离屏层。 */
    NONE(
        id = 5,
        titleRes = R.string.detail_page_transform_none,
        subtitleRes = R.string.detail_page_transform_none_desc,
        leftOnTop = false,
        usesShader = false,
    ),
    ;

    fun next(): IllustDetailTransitionStyle = entries[(ordinal + 1) % entries.size]

    companion object {
        @JvmField
        val DEFAULT: IllustDetailTransitionStyle = MELT

        @JvmStatic
        fun fromId(id: Int): IllustDetailTransitionStyle =
            entries.firstOrNull { it.id == id } ?: DEFAULT

        @JvmStatic
        fun indexOfId(id: Int): Int {
            val resolved = fromId(id)
            return entries.indexOf(resolved).coerceAtLeast(0)
        }

        @JvmStatic
        fun fromIndex(index: Int): IllustDetailTransitionStyle =
            entries.getOrNull(index) ?: DEFAULT

        @JvmStatic
        fun allEntries(): List<IllustDetailTransitionStyle> = entries
    }
}
