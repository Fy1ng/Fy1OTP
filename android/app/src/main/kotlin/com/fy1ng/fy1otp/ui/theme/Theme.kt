package com.fy1ng.fy1otp.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fy1ng.fy1otp.core.ThemeMode

@Immutable
data class Fy1OtpPalette(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val surfaceSubtle: Color,
    val surfaceElevated: Color,
    val border: Color,
    val borderStrong: Color,
    val ink: Color,
    val inkMuted: Color,
    val inkFaint: Color,
    val primaryBg: Color,
    val primaryFg: Color,
    val accent: Color,
    val accentStrong: Color,
    val accentSoft: Color,
    val accentBorder: Color,
    val success: Color,
    val successBg: Color,
    val successBorder: Color,
    val warn: Color,
    val warnBg: Color,
    val warnBorder: Color,
    val danger: Color,
    val dangerBg: Color,
    val dangerBorder: Color,
)

// Exact 1:1 token alignment with web/src/styles.css & DESIGN.md
val LightFy1OtpPalette = Fy1OtpPalette(
    isDark = false,
    bg = Color(0xFFF3F5F8),
    surface = Color(0xFFFFFFFF),
    surfaceSubtle = Color(0xFFF8FAFC),
    surfaceElevated = Color(0xFFFFFFFF),
    border = Color(0xFFE2E8F0),
    borderStrong = Color(0xFFCBD5E1),
    ink = Color(0xFF0D1017),
    inkMuted = Color(0xFF475569),
    inkFaint = Color(0xFF64748B),
    primaryBg = Color(0xFF121620),
    primaryFg = Color(0xFFFFFFFF),
    accent = Color(0xFF0369A1),
    accentStrong = Color(0xFF0284C7),
    accentSoft = Color(0xFFE0F2FE),
    accentBorder = Color(0xFF7DD3FC),
    success = Color(0xFF15803D),
    successBg = Color(0xFFDCFCE7),
    successBorder = Color(0xFF86EFAC),
    warn = Color(0xFFB45309),
    warnBg = Color(0xFFFEF3C7),
    warnBorder = Color(0xFFFCD34D),
    danger = Color(0xFFB91C1C),
    dangerBg = Color(0xFFFEE2E2),
    dangerBorder = Color(0xFFFCA5A5),
)

val DarkFy1OtpPalette = Fy1OtpPalette(
    isDark = true,
    bg = Color(0xFF0B0E14),
    surface = Color(0xFF121620),
    surfaceSubtle = Color(0xFF171C28),
    surfaceElevated = Color(0xFF181E2C),
    border = Color(0xFF222938),
    borderStrong = Color(0xFF2E374B),
    ink = Color(0xFFF1F5F9),
    inkMuted = Color(0xFF94A3B8),
    inkFaint = Color(0xFF8492A6), // WCAG AA >= 5.38:1 on #121620 / #171C28
    primaryBg = Color(0xFF38BDF8),
    primaryFg = Color(0xFF090D14), // WCAG AA 8.9:1 on #38BDF8
    accent = Color(0xFF38BDF8),
    accentStrong = Color(0xFF38BDF8),
    accentSoft = Color(0x2438BDF8),
    accentBorder = Color(0x5C38BDF8),
    success = Color(0xFF4ADE80),
    successBg = Color(0x2422C55E),
    successBorder = Color(0x524ADE80),
    warn = Color(0xFFFBBF24),
    warnBg = Color(0x24F59E0B),
    warnBorder = Color(0x52FBBF24),
    danger = Color(0xFFF87171),
    dangerBg = Color(0x24EF4444),
    dangerBorder = Color(0x57F87171),
)

val LocalFy1OtpPalette = staticCompositionLocalOf { DarkFy1OtpPalette }

private val Fy1OtpTypography = Typography(
    headlineSmall = TextStyle(
        fontSize = 20.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    titleMedium = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodySmall = TextStyle(
        fontSize = 12.5.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Normal,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    ),
)

val TabularMonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 13.sp,
    lineHeight = 19.sp,
    fontFeatureSettings = "tnum",
)

@Composable
fun resolveIsDarkTheme(themeMode: ThemeMode): Boolean = when (themeMode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

@Composable
fun Fy1OtpTheme(
    themeMode: ThemeMode,
    content: @Composable () -> Unit,
) {
    val isDark = resolveIsDarkTheme(themeMode)
    val palette = if (isDark) DarkFy1OtpPalette else LightFy1OtpPalette

    val m3Scheme = if (isDark) {
        darkColorScheme(
            primary = palette.primaryBg,
            onPrimary = palette.primaryFg,
            background = palette.bg,
            onBackground = palette.ink,
            surface = palette.surface,
            onSurface = palette.ink,
            surfaceVariant = palette.surfaceSubtle,
            onSurfaceVariant = palette.inkMuted,
            outline = palette.border,
            error = palette.danger,
            onError = Color(0xFF090D14),
        )
    } else {
        lightColorScheme(
            primary = palette.primaryBg,
            onPrimary = palette.primaryFg,
            background = palette.bg,
            onBackground = palette.ink,
            surface = palette.surface,
            onSurface = palette.ink,
            surfaceVariant = palette.surfaceSubtle,
            onSurfaceVariant = palette.inkMuted,
            outline = palette.border,
            error = palette.danger,
            onError = Color.White,
        )
    }

    CompositionLocalProvider(LocalFy1OtpPalette provides palette) {
        MaterialTheme(
            colorScheme = m3Scheme,
            typography = Fy1OtpTypography,
            content = content,
        )
    }
}

/**
 * 1:1 vector reproduction of assets/brand/logo.svg (`瞬达折光`, zero outer frame).
 */
@Composable
fun Fy1OtpBrandLogo(
    size: Dp = 32.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension / 128f

        fun squirclePath(): Path = Path().apply {
            moveTo(38f * s, 0f)
            lineTo(90f * s, 0f)
            cubicTo(118f * s, 0f, 128f * s, 10f * s, 128f * s, 38f * s)
            lineTo(128f * s, 90f * s)
            cubicTo(128f * s, 118f * s, 118f * s, 128f * s, 90f * s, 128f * s)
            lineTo(38f * s, 128f * s)
            cubicTo(10f * s, 128f * s, 0f, 118f * s, 0f, 90f * s)
            lineTo(0f, 38f * s)
            cubicTo(0f, 10f * s, 10f * s, 0f, 38f * s, 0f)
            close()
        }

        val squircle = squirclePath()
        drawPath(
            path = squircle,
            brush = Brush.verticalGradient(
                colors = listOf(Color(0xFF1E2330), Color(0xFF0D1017)),
                startY = 0f,
                endY = 128f * s,
            ),
        )
        drawPath(
            path = squircle,
            color = Color.White.copy(alpha = 0.16f),
            style = Stroke(width = 2f * s),
        )

        val upperBar = Path().apply {
            moveTo(32f * s, 45f * s)
            cubicTo(32f * s, 39f * s, 36.8f * s, 34f * s, 43f * s, 34f * s)
            lineTo(88f * s, 34f * s)
            cubicTo(93f * s, 34f * s, 95.8f * s, 39.8f * s, 92.6f * s, 43.7f * s)
            lineTo(83.2f * s, 55f * s)
            lineTo(43f * s, 55f * s)
            cubicTo(36.8f * s, 55f * s, 32f * s, 50.6f * s, 32f * s, 45f * s)
            close()
        }
        drawPath(path = upperBar, color = Color(0xFFF8FAFC))

        val lowerBar = Path().apply {
            moveTo(32f * s, 72f * s)
            cubicTo(32f * s, 66.5f * s, 36.5f * s, 62f * s, 42f * s, 62f * s)
            lineTo(75.5f * s, 62f * s)
            cubicTo(80.3f * s, 62f * s, 83f * s, 67.5f * s, 80f * s, 71.4f * s)
            lineTo(68.5f * s, 86f * s)
            cubicTo(66.6f * s, 88.4f * s, 63.7f * s, 89.8f * s, 60.6f * s, 89.8f * s)
            lineTo(42f * s, 89.8f * s)
            cubicTo(36.5f * s, 89.8f * s, 32f * s, 85.3f * s, 32f * s, 79.8f * s)
            lineTo(32f * s, 72f * s)
            close()
        }
        drawPath(path = lowerBar, color = Color(0xFFF8FAFC).copy(alpha = 0.88f))

        drawCircle(
            color = Color(0xFF38BDF8),
            radius = 12.5f * s,
            center = Offset(88f * s, 84f * s),
        )
    }
}

enum class PillTone {
    NEUTRAL,
    ACCENT,
    SUCCESS,
    WARN,
    DANGER,
}

@Composable
fun LinearCard(
    modifier: Modifier = Modifier,
    subtle: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val p = LocalFy1OtpPalette.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(11.dp),
        color = if (subtle) p.surfaceSubtle else p.surface,
        border = BorderStroke(1.dp, p.border),
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content,
        )
    }
}

@Composable
fun StatusPill(
    text: String,
    tone: PillTone = PillTone.NEUTRAL,
    modifier: Modifier = Modifier,
) {
    val p = LocalFy1OtpPalette.current
    val (bg, fg, border) = when (tone) {
        PillTone.NEUTRAL -> Triple(p.surfaceSubtle, p.inkMuted, p.border)
        PillTone.ACCENT -> Triple(p.accentSoft, p.accent, p.accentBorder)
        PillTone.SUCCESS -> Triple(p.successBg, p.success, p.successBorder)
        PillTone.WARN -> Triple(p.warnBg, p.warn, p.warnBorder)
        PillTone.DANGER -> Triple(p.dangerBg, p.danger, p.dangerBorder)
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
        )
    }
}

@Composable
fun PrimaryActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val p = LocalFy1OtpPalette.current
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.defaultMinSize(minHeight = 46.dp),
        shape = RoundedCornerShape(8.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = p.primaryBg,
            contentColor = p.primaryFg,
            disabledContainerColor = p.border,
            disabledContentColor = p.inkFaint,
        ),
    ) {
        if (icon != null) {
            androidx.compose.material3.Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(17.dp),
            )
            Spacer(Modifier.width(7.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        )
    }
}

@Composable
fun SecondaryActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false,
    icon: ImageVector? = null,
) {
    val p = LocalFy1OtpPalette.current
    val fg = if (danger) p.danger else p.ink
    val borderColor = if (danger) p.dangerBorder else p.borderStrong
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.defaultMinSize(minHeight = 46.dp),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, if (enabled) borderColor else p.border),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = p.surface,
            contentColor = fg,
            disabledContentColor = p.inkFaint,
        ),
    ) {
        if (icon != null) {
            androidx.compose.material3.Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.titleSmall,
        )
    }
}

@Composable
fun <T> SegmentedOptionBar(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalFy1OtpPalette.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(p.surfaceSubtle)
            .border(1.dp, p.border, RoundedCornerShape(9.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        for ((value, label) in options) {
            val isSelected = value == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 42.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (isSelected) p.surfaceElevated else Color.Transparent)
                    .then(
                        if (isSelected) {
                            Modifier.border(1.dp, p.borderStrong, RoundedCornerShape(7.dp))
                        } else {
                            Modifier
                        }
                    )
                    .clickable(role = Role.RadioButton) { onSelect(value) }
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = if (isSelected) p.ink else p.inkMuted,
                    // Keep steady Medium font weight across tabs/segments so labels never jitter.
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                    maxLines = 1,
                )
            }
        }
    }
}
