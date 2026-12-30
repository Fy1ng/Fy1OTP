package com.fy1ng.fy1otp.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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

val LocalFy1OtpPalette = staticCompositionLocalOf { LightFy1OtpPalette }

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
fun Fy1OtpTheme(
    content: @Composable () -> Unit,
) {
    val palette = LightFy1OtpPalette
    val m3Scheme = lightColorScheme(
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
                colors = listOf(Color(0xFF273043), Color(0xFF111622)),
                startY = 0f,
                endY = 128f * s,
            ),
        )
        drawPath(
            path = squircle,
            color = Color.White.copy(alpha = 0.30f),
            style = Stroke(width = 3.2f * s),
        )

        val gScale = 1.1959f * s
        val gx = -15.23f * s
        val gy = -14.03f * s
        fun mx(x: Float): Float = gx + x * gScale
        fun my(y: Float): Float = gy + y * gScale

        val upperBar = Path().apply {
            moveTo(mx(32f), my(45f))
            cubicTo(mx(32f), my(39f), mx(36.8f), my(34f), mx(43f), my(34f))
            lineTo(mx(88f), my(34f))
            cubicTo(mx(93f), my(34f), mx(95.8f), my(39.8f), mx(92.6f), my(43.7f))
            lineTo(mx(83.2f), my(55f))
            lineTo(mx(43f), my(55f))
            cubicTo(mx(36.8f), my(55f), mx(32f), my(50.6f), mx(32f), my(45f))
            close()
        }
        drawPath(path = upperBar, color = Color(0xFFFFFFFF))

        val lowerBar = Path().apply {
            moveTo(mx(32f), my(72f))
            cubicTo(mx(32f), my(66.5f), mx(36.5f), my(62f), mx(42f), my(62f))
            lineTo(mx(75.5f), my(62f))
            cubicTo(mx(80.3f), my(62f), mx(83f), my(67.5f), mx(80f), my(71.4f))
            lineTo(mx(68.5f), my(86f))
            cubicTo(mx(66.6f), my(88.4f), mx(63.7f), my(89.8f), mx(60.6f), my(89.8f))
            lineTo(mx(42f), my(89.8f))
            cubicTo(mx(36.5f), my(89.8f), mx(32f), my(85.3f), mx(32f), my(79.8f))
            lineTo(mx(32f), my(72f))
            close()
        }
        drawPath(path = lowerBar, color = Color(0xFFF1F5F9).copy(alpha = 0.92f))

        drawCircle(
            color = Color(0xFF38BDF8),
            radius = 12.5f * gScale,
            center = Offset(mx(88f), my(84f)),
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
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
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
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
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
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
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
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
