package dev.brantley.agentbridge.voice

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val JarvisBg = Color(0xFF050D1A)
private val JarvisCyan = Color(0xFF19C3E6)
private val JarvisBright = Color(0xFF7FE7FF)
private val JarvisDeep = Color(0xFF0A2E4A)
private val JarvisDim = Color(0xFF1B4A6B)
private val JarvisText = Color(0xFFE8F6FF)

/**
 * The JARVIS overlay: full-screen pulsing rings that react to the mic.
 *
 * This is the face of Arya — it must be striking, not a plain screen.
 * Everything is drawn in ONE Canvas (no recomposition storms): the pulse
 * rings, the rotating HUD tick dial, the audio-reactive waveform ring and
 * the glowing core. [amplitude] is the live mic level 0..1, read from
 * the audio engine; it drives the core glow and the waveform deflection.
 * When the mic is silent the rings still breathe on their own so the
 * screen never looks dead.
 */
@Composable
fun JarvisOverlay(
    state: VoiceState,
    amplitude: Float,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "jarvis")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(animation = tween(1800, easing = LinearEasing), repeatMode = RepeatMode.Restart),
        label = "pulse",
    )
    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(animation = tween(24000, easing = LinearEasing), repeatMode = RepeatMode.Restart),
        label = "rotation",
    )
    val breathe by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(animation = tween(2600, easing = LinearEasing), repeatMode = RepeatMode.Restart),
        label = "breathe",
    )
    // Hoisted out of the draw lambda: no per-frame allocation. The path
    // is reset and rebuilt each frame; the glow is faked with concentric
    // circles (no per-frame gradient brush, no blur) so the overlay
    // holds 60 fps on a mid-range phone.
    val wavePath = remember { Path() }

    Box(
        modifier = modifier.fillMaxSize().background(JarvisBg),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val baseR = size.minDimension * 0.22f
            val amp = amplitude.coerceIn(0f, 1f)

            // --- 3 staggered pulse rings: expand + fade, one after another.
            for (i in 0 until 3) {
                val phase = ((pulse + i / 3f) % 1f)
                val radius = baseR * (1f + phase * 0.9f)
                val alpha = (1f - phase) * 0.55f
                drawCircle(
                    color = JarvisCyan.copy(alpha = alpha),
                    radius = radius,
                    center = center,
                    style = Stroke(width = 3f),
                )
            }

            // --- Rotating HUD tick dial.
            val dialR = baseR * 1.55f
            for (tick in 0 until 60) {
                val angle = Math.toRadians(rotation.toDouble() + tick * 6.0)
                val long = tick % 5 == 0
                val r1 = dialR + if (long) 0f else 6f
                val r2 = dialR + if (long) 22f else 12f
                drawLine(
                    color = (if (long) JarvisBright else JarvisDim).copy(alpha = if (long) 0.9f else 0.5f),
                    start = Offset(center.x + (r1 * cos(angle)).toFloat(), center.y + (r1 * sin(angle)).toFloat()),
                    end = Offset(center.x + (r2 * cos(angle)).toFloat(), center.y + (r2 * sin(angle)).toFloat()),
                    strokeWidth = if (long) 4f else 2f,
                    cap = StrokeCap.Round,
                )
            }

            // --- Audio-reactive waveform ring: radius wobbles with the mic.
            wavePath.reset()
            val points = 96
            val breatheAmp = 0.06f + 0.10f * sin(breathe * 2f * PI.toFloat())
            for (i in 0..points) {
                val angle = (i.toFloat() / points) * 2f * PI.toFloat()
                val wobble = sin(angle * 5f + pulse * 2f * PI.toFloat()) * 0.5f +
                    sin(angle * 11f - pulse * 4f * PI.toFloat()) * 0.5f
                val r = baseR * 1.18f * (1f + breatheAmp + amp * 0.22f * wobble)
                val point = Offset(center.x + (r * cos(angle)), center.y + (r * sin(angle)))
                if (i == 0) wavePath.moveTo(point.x, point.y) else wavePath.lineTo(point.x, point.y)
            }
            wavePath.close()
            drawPath(
                path = wavePath,
                color = JarvisBright.copy(alpha = 0.55f + amp * 0.45f),
                style = Stroke(width = 3f),
            )

            // --- Glowing core: concentric circles of decreasing alpha
            // (fake glow — cheaper than a radial gradient per frame).
            val coreR = baseR * (0.42f + amp * 0.18f + 0.03f * sin(breathe * 2f * PI.toFloat()))
            drawCircle(color = JarvisDeep.copy(alpha = 0.35f), radius = coreR * 1.6f, center = center)
            drawCircle(color = JarvisCyan.copy(alpha = 0.45f), radius = coreR * 1.15f, center = center)
            drawCircle(color = JarvisCyan.copy(alpha = 0.8f), radius = coreR * 0.7f, center = center)
            drawCircle(color = JarvisBright.copy(alpha = 0.9f), radius = coreR * 0.28f, center = center)
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "ARYA",
                color = JarvisBright,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 8.sp,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = statusLine(state),
                color = JarvisText.copy(alpha = 0.85f),
                fontSize = 16.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.weight(1f))
            val shown = state.partialTranscript.ifBlank { state.transcript }
            if (shown.isNotBlank()) {
                Text(
                    text = "\u201C$shown\u201D",
                    color = JarvisText,
                    fontSize = 20.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(24.dp))
            }
            if (state.error != null) {
                Text(
                    text = state.error,
                    color = Color(0xFFFF9A8A),
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                )
            }
            if (state.notice != null) {
                Text(
                    text = state.notice,
                    color = JarvisBright,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                )
            }
        }

        // Dismiss: tap the corner dot to cancel the command.
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(20.dp)
                .size(44.dp)
                .clip(CircleShape)
                .background(JarvisDeep)
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = "\u2715", color = JarvisBright, fontSize = 20.sp)
        }
    }
}

private fun statusLine(state: VoiceState): String =
    when (state.phase) {
        VoicePhase.VERIFYING -> "Checking your voice…"
        VoicePhase.COMMAND -> "Listening… speak your command"
        VoicePhase.EXECUTING -> "Working on it…"
        VoicePhase.RESPONDING -> "Done"
        VoicePhase.FOLLOW_UP -> "Listening… say your next command (no “Arya” needed)"
        VoicePhase.LISTENING -> "Say “Arya”"
        VoicePhase.IDLE -> "Arya is off"
    }
