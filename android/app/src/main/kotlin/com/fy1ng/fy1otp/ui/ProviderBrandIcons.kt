package com.fy1ng.fy1otp.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fy1ng.fy1otp.R
import com.fy1ng.fy1otp.imap.ImapProviderPresets

/**
 * Pure-light brand marks for all 13 canonical Fy1OTP email providers, matching
 * `web/src/components/ProviderLogos.tsx` 1:1 (official QQ Mail PNG asset + crisp Compose vectors).
 */
@Composable
fun ProviderBrandIcon(
    providerId: String,
    size: Dp = 32.dp,
    modifier: Modifier = Modifier,
) {
    val canonical = ImapProviderPresets.normalizeProviderId(providerId)

    if (canonical == ImapProviderPresets.QQ.id) {
        val radius = (size * 0.265f).coerceAtLeast(5.dp)
        Image(
            painter = painterResource(id = R.drawable.ic_provider_qq),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier
                .size(size)
                .clip(RoundedCornerShape(radius)),
        )
        return
    }

    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val r = w * 0.25f

        when (canonical) {
            "163" -> {
                drawRoundRect(
                    color = Color(0xFFFC1E1E),
                    cornerRadius = CornerRadius(r, r),
                )
                // NetEase stylized slanted vertical bars matching PC vector
                val barW = w * 0.105f
                val bars = listOf(
                    Triple(0.18f, 0.34f, 0.67f),
                    Triple(0.32f, 0.22f, 0.67f),
                    Triple(0.46f, 0.34f, 0.67f),
                    Triple(0.60f, 0.34f, 0.78f),
                    Triple(0.74f, 0.34f, 0.67f),
                )
                for ((xFrac, topFrac, botFrac) in bars) {
                    val path = Path().apply {
                        val slant = w * 0.045f
                        moveTo(w * xFrac + slant, h * topFrac)
                        lineTo(w * xFrac + slant + barW, h * topFrac)
                        lineTo(w * xFrac + barW, h * botFrac)
                        lineTo(w * xFrac, h * botFrac)
                        close()
                    }
                    drawPath(path, Color.White)
                }
            }

            "gmail" -> {
                // Soft white card backing for clean edge separation on pure-light surface
                drawRoundRect(
                    color = Color(0xFFFFFFFF),
                    cornerRadius = CornerRadius(r, r),
                )
                drawRoundRect(
                    color = Color(0xFFE5E7EB),
                    cornerRadius = CornerRadius(r, r),
                    style = Stroke(width = w * 0.03f),
                )
                val padX = w * 0.14f
                val topY = h * 0.26f
                val botY = h * 0.76f
                val pillarW = w * 0.15f
                // Left red pillar
                drawRoundRect(
                    color = Color(0xFFFC413D),
                    topLeft = Offset(padX, topY),
                    size = Size(pillarW, botY - topY),
                    cornerRadius = CornerRadius(w * 0.06f, w * 0.06f),
                )
                // Right green-to-blue gradient pillar
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(Color(0xFF42C868), Color(0xFF00A9BB), Color(0xFF3186FF)),
                        startY = topY,
                        endY = botY,
                    ),
                    topLeft = Offset(w - padX - pillarW, topY),
                    size = Size(pillarW, botY - topY),
                    cornerRadius = CornerRadius(w * 0.06f, w * 0.06f),
                )
                // Multicolor M chevron
                val chevron = Path().apply {
                    moveTo(padX + pillarW * 0.45f, topY + h * 0.06f)
                    lineTo(w * 0.50f, h * 0.54f)
                    lineTo(w - padX - pillarW * 0.45f, topY + h * 0.06f)
                }
                drawPath(
                    path = chevron,
                    brush = Brush.horizontalGradient(
                        colors = listOf(Color(0xFFFC413D), Color(0xFFFC413D), Color(0xFFFEB10C), Color(0xFFFEC700)),
                    ),
                    style = Stroke(
                        width = w * 0.145f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            }

            "outlook" -> {
                // Back envelope body
                drawRoundRect(
                    brush = Brush.linearGradient(
                        colors = listOf(Color(0xFF29C3FF), Color(0xFF0078D4)),
                        start = Offset(w * 0.25f, h * 0.10f),
                        end = Offset(w * 0.95f, h * 0.92f),
                    ),
                    topLeft = Offset(w * 0.24f, h * 0.24f),
                    size = Size(w * 0.68f, h * 0.64f),
                    cornerRadius = CornerRadius(w * 0.14f, w * 0.14f),
                )
                // Upper envelope flap triangle
                val flap = Path().apply {
                    moveTo(w * 0.28f, h * 0.30f)
                    lineTo(w * 0.58f, h * 0.12f)
                    lineTo(w * 0.88f, h * 0.30f)
                    lineTo(w * 0.58f, h * 0.56f)
                    close()
                }
                drawPath(
                    path = flap,
                    brush = Brush.linearGradient(
                        colors = listOf(Color(0xFF50E6FF), Color(0xFF1880E5)),
                    ),
                )
                // Front-left royal blue Outlook badge with white 'O'
                val badgeSize = w * 0.50f
                val badgeTop = h * 0.38f
                val badgeLeft = w * 0.08f
                drawRoundRect(
                    brush = Brush.linearGradient(
                        colors = listOf(Color(0xFF0091FF), Color(0xFF183DAD)),
                        start = Offset(badgeLeft, badgeTop),
                        end = Offset(badgeLeft + badgeSize, badgeTop + badgeSize),
                    ),
                    topLeft = Offset(badgeLeft, badgeTop),
                    size = Size(badgeSize, badgeSize),
                    cornerRadius = CornerRadius(w * 0.13f, w * 0.13f),
                )
                drawCircle(
                    color = Color.White,
                    radius = badgeSize * 0.26f,
                    center = Offset(badgeLeft + badgeSize / 2f, badgeTop + badgeSize / 2f),
                    style = Stroke(width = w * 0.075f),
                )
            }

            "m365_edu" -> {
                // Microsoft 365 interlocking hexagonal ribbon
                drawRoundRect(
                    color = Color(0xFFF0F6FF),
                    cornerRadius = CornerRadius(r, r),
                )
                val leftRibbon = Path().apply {
                    moveTo(w * 0.50f, h * 0.12f)
                    lineTo(w * 0.17f, h * 0.32f)
                    lineTo(w * 0.17f, h * 0.68f)
                    lineTo(w * 0.37f, h * 0.78f)
                    lineTo(w * 0.37f, h * 0.43f)
                    lineTo(w * 0.58f, h * 0.29f)
                    close()
                }
                drawPath(
                    path = leftRibbon,
                    brush = Brush.linearGradient(listOf(Color(0xFFAE7FE2), Color(0xFF0078D4))),
                )
                val rightRibbon = Path().apply {
                    moveTo(w * 0.50f, h * 0.12f)
                    lineTo(w * 0.83f, h * 0.32f)
                    lineTo(w * 0.83f, h * 0.60f)
                    lineTo(w * 0.63f, h * 0.48f)
                    lineTo(w * 0.63f, h * 0.39f)
                    lineTo(w * 0.42f, h * 0.26f)
                    close()
                }
                drawPath(
                    path = rightRibbon,
                    brush = Brush.linearGradient(listOf(Color(0xFF50E6FF), Color(0xFF436DCD))),
                )
                val bottomRibbon = Path().apply {
                    moveTo(w * 0.83f, h * 0.56f)
                    lineTo(w * 0.83f, h * 0.68f)
                    lineTo(w * 0.50f, h * 0.88f)
                    lineTo(w * 0.22f, h * 0.72f)
                    lineTo(w * 0.46f, h * 0.64f)
                    lineTo(w * 0.66f, h * 0.52f)
                    close()
                }
                drawPath(
                    path = bottomRibbon,
                    brush = Brush.linearGradient(listOf(Color(0xFFD59DFF), Color(0xFF5E438F))),
                )
            }

            "icloud" -> {
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(Color(0xFF38BDF8), Color(0xFF0284C7)),
                    ),
                    cornerRadius = CornerRadius(r, r),
                )
                // Clean white cloud silhouette
                drawCircle(color = Color.White, radius = w * 0.19f, center = Offset(w * 0.51f, h * 0.46f))
                drawCircle(color = Color.White, radius = w * 0.145f, center = Offset(w * 0.33f, h * 0.56f))
                drawCircle(color = Color.White, radius = w * 0.135f, center = Offset(w * 0.67f, h * 0.57f))
                drawRoundRect(
                    color = Color.White,
                    topLeft = Offset(w * 0.25f, h * 0.52f),
                    size = Size(w * 0.51f, h * 0.185f),
                    cornerRadius = CornerRadius(w * 0.09f, w * 0.09f),
                )
            }

            "aliyun" -> {
                drawRoundRect(
                    brush = Brush.linearGradient(
                        colors = listOf(Color(0xFFFF8A00), Color(0xFFFF5500)),
                    ),
                    cornerRadius = CornerRadius(r, r),
                )
                val stroke = Stroke(width = w * 0.085f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                // Left bracket
                val left = Path().apply {
                    moveTo(w * 0.35f, h * 0.34f)
                    lineTo(w * 0.23f, h * 0.34f)
                    lineTo(w * 0.23f, h * 0.66f)
                    lineTo(w * 0.35f, h * 0.66f)
                }
                // Right bracket
                val right = Path().apply {
                    moveTo(w * 0.65f, h * 0.34f)
                    lineTo(w * 0.77f, h * 0.34f)
                    lineTo(w * 0.77f, h * 0.66f)
                    lineTo(w * 0.65f, h * 0.66f)
                }
                drawPath(left, Color.White, style = stroke)
                drawPath(right, Color.White, style = stroke)
                drawLine(
                    color = Color.White,
                    start = Offset(w * 0.38f, h * 0.50f),
                    end = Offset(w * 0.62f, h * 0.50f),
                    strokeWidth = w * 0.085f,
                    cap = StrokeCap.Round,
                )
            }

            "exmail_qq" -> {
                drawRoundRect(
                    brush = Brush.linearGradient(
                        colors = listOf(Color(0xFF2563EB), Color(0xFF1D4ED8)),
                    ),
                    cornerRadius = CornerRadius(r, r),
                )
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.96f),
                    topLeft = Offset(w * 0.19f, h * 0.29f),
                    size = Size(w * 0.62f, h * 0.42f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                )
                val v = Path().apply {
                    moveTo(w * 0.24f, h * 0.34f)
                    lineTo(w * 0.50f, h * 0.53f)
                    lineTo(w * 0.76f, h * 0.34f)
                }
                drawPath(
                    path = v,
                    color = Color(0xFF1D4ED8),
                    style = Stroke(width = w * 0.065f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
                drawCircle(color = Color(0xFF1D4ED8), radius = w * 0.145f, center = Offset(w * 0.75f, h * 0.70f))
                drawCircle(color = Color(0xFF38BDF8), radius = w * 0.11f, center = Offset(w * 0.75f, h * 0.70f))
            }

            "feishu" -> {
                drawRoundRect(
                    color = Color(0xFFECFEFF),
                    cornerRadius = CornerRadius(r, r),
                )
                val topWing = Path().apply {
                    moveTo(w * 0.26f, h * 0.31f)
                    lineTo(w * 0.75f, h * 0.24f)
                    lineTo(w * 0.55f, h * 0.51f)
                    close()
                }
                drawPath(topWing, Color(0xFF00D6B9))
                val leftWing = Path().apply {
                    moveTo(w * 0.26f, h * 0.31f)
                    lineTo(w * 0.55f, h * 0.51f)
                    lineTo(w * 0.41f, h * 0.75f)
                    close()
                }
                drawPath(leftWing, Color(0xFF14B8A6))
                val rightWing = Path().apply {
                    moveTo(w * 0.55f, h * 0.51f)
                    lineTo(w * 0.75f, h * 0.24f)
                    lineTo(w * 0.66f, h * 0.65f)
                    lineTo(w * 0.41f, h * 0.75f)
                    close()
                }
                drawPath(rightWing, Color(0xFF2563EB))
            }

            "sina" -> {
                drawRoundRect(
                    color = Color(0xFFE6162D),
                    cornerRadius = CornerRadius(r, r),
                )
                drawOval(
                    color = Color.White,
                    topLeft = Offset(w * 0.22f, h * 0.36f),
                    size = Size(w * 0.56f, h * 0.38f),
                )
                drawCircle(color = Color(0xFF0D1017), radius = w * 0.105f, center = Offset(w * 0.50f, h * 0.55f))
                drawCircle(color = Color.White, radius = w * 0.032f, center = Offset(w * 0.53f, h * 0.51f))
                drawArc(
                    color = Color(0xFFFDE047),
                    startAngle = -80f,
                    sweepAngle = 72f,
                    useCenter = false,
                    topLeft = Offset(w * 0.52f, h * 0.26f),
                    size = Size(w * 0.26f, h * 0.26f),
                    style = Stroke(width = w * 0.055f, cap = StrokeCap.Round),
                )
                drawArc(
                    color = Color(0xFFFDE047).copy(alpha = 0.85f),
                    startAngle = -80f,
                    sweepAngle = 72f,
                    useCenter = false,
                    topLeft = Offset(w * 0.50f, h * 0.17f),
                    size = Size(w * 0.38f, h * 0.38f),
                    style = Stroke(width = w * 0.05f, cap = StrokeCap.Round),
                )
            }

            "carrier" -> {
                drawRoundRect(
                    brush = Brush.linearGradient(
                        colors = listOf(Color(0xFF10B981), Color(0xFF0284C7)),
                    ),
                    cornerRadius = CornerRadius(r, r),
                )
                drawRoundRect(
                    color = Color.White,
                    topLeft = Offset(w * 0.19f, h * 0.29f),
                    size = Size(w * 0.62f, h * 0.42f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                )
                val v = Path().apply {
                    moveTo(w * 0.24f, h * 0.35f)
                    lineTo(w * 0.50f, h * 0.53f)
                    lineTo(w * 0.76f, h * 0.35f)
                }
                drawPath(
                    path = v,
                    color = Color(0xFF059669),
                    style = Stroke(width = w * 0.065f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }

            "yahoo" -> {
                drawRoundRect(
                    color = Color(0xFF6001D2),
                    cornerRadius = CornerRadius(r, r),
                )
                val yStroke = Stroke(width = w * 0.095f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                val yPath = Path().apply {
                    moveTo(w * 0.28f, h * 0.32f)
                    lineTo(w * 0.46f, h * 0.54f)
                    lineTo(w * 0.62f, h * 0.32f)
                    moveTo(w * 0.46f, h * 0.54f)
                    lineTo(w * 0.46f, h * 0.71f)
                }
                drawPath(yPath, Color.White, style = yStroke)
                // Exclamation mark
                drawLine(
                    color = Color.White,
                    start = Offset(w * 0.73f, h * 0.31f),
                    end = Offset(w * 0.71f, h * 0.55f),
                    strokeWidth = w * 0.08f,
                    cap = StrokeCap.Round,
                )
                drawCircle(
                    color = Color.White,
                    radius = w * 0.052f,
                    center = Offset(w * 0.71f, h * 0.67f),
                )
            }

            else -> {
                // Custom / University IMAP sky-blue envelope matching PC
                drawRoundRect(
                    brush = Brush.linearGradient(
                        colors = listOf(Color(0xFF367AF2), Color(0xFF2764E7)),
                    ),
                    topLeft = Offset(w * 0.08f, h * 0.18f),
                    size = Size(w * 0.84f, h * 0.64f),
                    cornerRadius = CornerRadius(w * 0.15f, w * 0.15f),
                )
                val topFlap = Path().apply {
                    moveTo(w * 0.10f, h * 0.26f)
                    lineTo(w * 0.50f, h * 0.55f)
                    lineTo(w * 0.90f, h * 0.26f)
                    lineTo(w * 0.90f, h * 0.22f)
                    lineTo(w * 0.10f, h * 0.22f)
                    close()
                }
                drawPath(
                    path = topFlap,
                    brush = Brush.linearGradient(
                        colors = listOf(Color(0xFF6CE0FF), Color(0xFF29C3FF), Color(0xFF4894FE)),
                    ),
                )
                val flapLine = Path().apply {
                    moveTo(w * 0.12f, h * 0.28f)
                    lineTo(w * 0.50f, h * 0.55f)
                    lineTo(w * 0.88f, h * 0.28f)
                }
                drawPath(
                    path = flapLine,
                    color = Color.White.copy(alpha = 0.85f),
                    style = Stroke(width = w * 0.055f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}
