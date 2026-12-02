package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.blur.material3.Material3
import dev.chrisbanes.haze.glass.GlassDefaults
import dev.chrisbanes.haze.glass.GlassStyle
import dev.chrisbanes.haze.glass.GlassStyleScope
import dev.chrisbanes.haze.glass.OpticalSizeValue
import dev.chrisbanes.haze.glass.hazeGlass
import dev.chrisbanes.haze.glass.material3.material3
import me.rerere.rikkahub.data.datastore.BackgroundEffectType
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.ui.theme.LocalDarkMode

/**
 * 输入框与顶栏胶囊容器的背景效果（模糊或玻璃，对齐上游 rikkahub Haze 2.1.0），未开启或临界低内存时原样返回。
 *
 * 开启后容器本身需要保持透明，[containerColor] 由效果负责铺底和着色。
 */
@Composable
internal fun Modifier.chatInputHaze(
    hazeState: HazeState,
    displaySetting: DisplaySetting,
    containerColor: Color,
    shape: RoundedCornerShape,
    blurRadius: Dp = 12.dp,
    isMemoryCritical: Boolean = false,
): Modifier {
    if (!ChatBlurPolicy.shouldAttachDualHazeSources(displaySetting.enableBlurEffect, isMemoryCritical)) {
        return this
    }
    val hazeInput = remember(hazeState) { HazeInput.Sources(hazeState) }
    return when (displaySetting.backgroundEffectType) {
        BackgroundEffectType.BLUR -> {
            val baseBlurStyle = HazeBlurStyle.Material3()
            val blurStyle = remember(baseBlurStyle, blurRadius) {
                baseBlurStyle.then {
                    blurRadius(blurRadius)
                }
            }
            hazeBlur(
                input = hazeInput,
                style = blurStyle,
            )
        }

        BackgroundEffectType.GLASS -> {
            val darkMode = LocalDarkMode.current
            val baseStyle = GlassStyle.material3(
                containerColor = containerColor,
                tint = containerColor.copy(alpha = 0.3f),
            )
            // 2.1.0 起样式按实例比较，记住它，避免每次重组都换一个新样式
            val style = remember(baseStyle, darkMode, shape) {
                baseStyle.then {
                    appearanceResponse(dark = darkMode)
                    // Keep background text from competing with the input text.
                    optics {
                        copy(
                            blurRadius = OpticalSizeValue.Fixed(16.dp),
                            depth = OpticalSizeValue.Fixed(0.5f),
                        )
                    }
                    shape(shape)
                }
            }
            hazeGlass(
                input = hazeInput,
                style = style,
            )
        }
    }
}

// Haze 按系统夜间模式选玻璃的明暗预设，应用内单独设置主题时会选错（深色主题下被提亮发白），
// 所以按应用主题显式写入。深色数值对应库里 internal 的 GlassStyle.regularDark。
private fun GlassStyleScope.appearanceResponse(dark: Boolean) {
    if (dark) {
        specularIntensity(0.38f)
        edgeShadow(Color.Black.copy(alpha = 0.32f))
        ambientResponse(0.08f)
        contrast(0.08f)
        whitePoint(-0.22f)
        chromaMultiplier(1.1f)
    } else {
        specularIntensity(GlassDefaults.specularIntensity)
        edgeShadow(GlassDefaults.edgeShadow)
        ambientResponse(GlassDefaults.ambientResponse)
        contrast(GlassDefaults.contrast)
        whitePoint(GlassDefaults.whitePoint)
        chromaMultiplier(GlassDefaults.chromaMultiplier)
    }
}
