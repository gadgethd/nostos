package dev.nostos.ui

import android.animation.ValueAnimator
import android.content.*
import android.database.ContentObserver
import android.graphics.BlendMode
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.nostos.R
import dev.nostos.voice.Phase
import dev.nostos.voice.VoiceUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.*

@Composable
fun Mark(size: Dp = 36.dp) {
    Box(Modifier.size(size).clip(CircleShape).background(Ink), contentAlignment = Alignment.Center) {
        Image(painterResource(R.drawable.mark), null, modifier = Modifier.requiredSize(size * 1.18f))
    }
}

@Composable
internal fun motionAllowed(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(PowerManager::class.java) }
    fun enabled(): Boolean {
        // The settings notification can arrive before ValueAnimator updates its
        // process-local scale. Read the value that actually caused the change.
        val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE,
            if (ValueAnimator.areAnimatorsEnabled()) 1f else 0f)
        return scale > 0f && manager?.isPowerSaveMode != true
    }
    var moving by remember { mutableStateOf(enabled()) }
    DisposableEffect(context) {
        val changes = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { moving = enabled() }
        }
        val animations = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { moving = enabled() }
        }
        ContextCompat.registerReceiver(context, changes, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        context.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, animations)
        moving = enabled()
        onDispose {
            context.unregisterReceiver(changes)
            context.contentResolver.unregisterContentObserver(animations)
        }
    }
    return moving
}

private enum class Weave(val breadth: Float, val speed: Float) {
    Rest(1f, .09f), Listen(1.17f, .21f), Work(.63f, .92f), Speak(.96f, .38f), Quiet(.8f, 0f)
}

private fun VoiceUi.weave() = when {
    phase == Phase.Speaking -> Weave.Speak
    muted || needsMicrophonePermission || failure != null -> Weave.Quiet
    phase == Phase.Connecting || phase == Phase.Transcribing || phase == Phase.Thinking ||
        phase == Phase.Rendering || phase == Phase.Tool -> Weave.Work
    hasMic -> Weave.Listen
    else -> Weave.Rest
}

/** The animation clock drives geometry alone. Only captured and rendered PCM drive amplitude. */
@Composable
fun Beacon(
    modifier: Modifier,
    state: VoiceUi? = null,
    live: Boolean = true,
    launch: Boolean = false,
    arrive: Boolean = false,
) {
    val weave = state?.weave() ?: Weave.Rest
    val moving = live && motionAllowed()
    val angle = remember { Strands() }
    val latest by rememberUpdatedState(state)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val entering = remember { moving && (launch || arrive) }
    val reveal = remember { Animatable(if (entering) 0f else 1f) }
    LaunchedEffect(entering) {
        if (entering) reveal.animateTo(1f, tween(if (launch) 820 else 440, easing = FastOutSlowInEasing))
    }
    LaunchedEffect(moving, lifecycle, weave) {
        if (!moving) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var previous = 0L
            while (isActive) {
                val frame = withInfiniteAnimationFrameNanos { it }
                if (previous == 0L) previous = frame
                val dt = (frame - previous) / 1_000_000_000f
                val idle = weave == Weave.Rest || weave == Weave.Quiet
                if (dt < if (idle) .04f else .022f) continue
                previous = frame
                val volume = when (weave) {
                    Weave.Listen -> latest?.level
                    Weave.Speak -> latest?.playbackLevel
                    else -> null
                } ?: 0f
                angle.advance(dt.coerceAtMost(.1f), weave, volume)
                if (weave == Weave.Quiet && angle.settled) break
                if (idle) delay(30)
            }
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().graphicsLayer {
            // Keep additive copper highlights inside the symbol, even on a white background.
            compositingStrategy = CompositingStrategy.Offscreen
            val progress = reveal.value
            alpha = (if (launch) progress else .85f + .15f * progress) * if (weave == Weave.Quiet) .64f else 1f
            rotationZ = if (moving) angle.rotation else 0f
            scaleX = (.11f + .89f * progress) * if (moving) angle.breath else 1f
            scaleY = scaleX
        }) {
            angle.render(drawContext.canvas.nativeCanvas, size.width, size.height, weave, moving)
        }
        if (entering && launch && reveal.value < 1f) {
            Box(Modifier.fillMaxSize(.53f).graphicsLayer {
                alpha = (1f - reveal.value * 1.65f).coerceAtLeast(0f)
                scaleX = 1f - .85f * reveal.value
                scaleY = scaleX
            }.clip(CircleShape).background(Ink), contentAlignment = Alignment.Center) {
                Image(painterResource(R.drawable.mark), null, Modifier.fillMaxSize())
            }
        }
    }
}

/** Unit-space paints are built once per symbol. Frame changes invalidate only the draw node. */
private class Strands {
    private companion object {
        // At 720 px the longest arc deviates from the ellipse by less than .16 px.
        const val SEGMENTS = 104
        val unitX = FloatArray(SEGMENTS) { cos(2 * PI * it / SEGMENTS).toFloat() }
        val unitY = FloatArray(SEGMENTS) { sin(2 * PI * it / SEGMENTS).toFloat() }
    }
    private val outline = FloatArray(4 * SEGMENTS)
    private var time by mutableFloatStateOf(.43f)
    private var clock = time
    var rotation by mutableFloatStateOf(0f)
        private set
    var breath by mutableFloatStateOf(1f)
        private set
    private var breadth = 1f
    private var speed = .09f
    private var energy = 0f
    val settled get() = speed < .003f && energy < .01f
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val copper = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        blendMode = BlendMode.PLUS
        shader = LinearGradient(-76f, -58f, 76f, 58f, intArrayOf(
            0xffffdc9c.toInt(), 0xffde531e.toInt(), 0xffffd78a.toInt(), 0xffff6630.toInt(), 0xff8b1720.toInt()
        ), null, Shader.TileMode.CLAMP)
    }
    private val halo = RadialGradient(0f, 0f, 117f, intArrayOf(
        0xfffff0bb.toInt(), 0x99fb8c3b.toInt(), 0x349a3005, 0x005d1700), null, Shader.TileMode.CLAMP)
    private val flare = RadialGradient(0f, 0f, 3.6f, intArrayOf(
        0xffffe5a0.toInt(), 0x8aff8a2a.toInt(), 0x26e44313, 0x00e44313), null, Shader.TileMode.CLAMP)
    private val core = RadialGradient(-.28f, -.45f, 1.15f, intArrayOf(
        0xfffffcea.toInt(), 0xffffd37f.toInt(), 0xffff752e.toInt()), null, Shader.TileMode.CLAMP)

    fun advance(dt: Float, phase: Weave, volume: Float) {
        val approach = 1f - exp(-dt * 6f)
        val target = ((volume - .035f) / .965f).coerceIn(0f, 1f)
        energy += (target - energy) * (1f - exp(-dt * if (target > energy) 19f else 9f))
        breadth += (phase.breadth - breadth) * approach
        speed += (phase.speed - speed) * approach
        rotation = (rotation + dt * speed * 70f) % 360
        clock += dt
        breath = 1f + .016f * sin(clock * 1.9f)
        // Keep idle rotation and breathing in the cached graphics layer. The
        // slower strand drift only needs new geometry a few times each second.
        if (phase != Weave.Rest || energy > .01f || clock - time >= .16f) time = clock
    }

    /** Keep fragment work near the stroke instead of shading the interiors of 64 overlapping ovals. */
    private fun drawOutline(c: android.graphics.Canvas, x: Float, y: Float) {
        // drawLines takes a start and end for each segment. The first point also closes the last.
        var end = outline.size - 2
        for (i in 0 until SEGMENTS) {
            val start = 4 * i
            val px = x * unitX[i]
            val py = y * unitY[i]
            outline[start] = px
            outline[start + 1] = py
            outline[end] = px
            outline[end + 1] = py
            end = start + 2
        }
        c.drawLines(outline, copper)
    }

    fun render(c: android.graphics.Canvas, width: Float, height: Float, phase: Weave, live: Boolean) {
        val span = min(width, height)
        val t = if (live) time else .43f
        val spread = if (live) breadth else phase.breadth
        val voice = if (live) energy else 0f
        val scale = span / 257f * (1 + voice * .2f)
        val count = when {
            span < 100 -> 28
            span < 200 -> 44
            else -> 64
        }
        c.save()
        c.translate(width * .5f, height * .5f)
        c.scale(scale, scale)
        fill.shader = halo
        c.drawCircle(0f, 0f, 117f, fill)
        fill.shader = null
        fill.color = 0x66311001
        c.drawCircle(0f, 0f, 98f, fill)
        fill.color = android.graphics.Color.WHITE
        c.save()
        val step = 180f / (count - 1)
        val large = span >= 400f && c.isHardwareAccelerated
        copper.strokeWidth = max(1f / scale.coerceAtLeast(.001f), .9f + voice * .18f)
        for (i in 0 until count) {
            val theta = i * PI.toFloat() / (count - 1)
            val glint = cos(theta * 3 + t * .42f)
            copper.alpha = (110 + 97 * glint * glint * glint * glint).roundToInt()
            val wave = sin(theta * 4 - t * if (phase == Weave.Speak) 2.1f else .8f)
            val x = 95 + voice * 4 * cos(theta * 6 - t * 3)
            val y = 50 * spread + 12 * wave + voice * 9 * sin(theta * 6 + t * 3)
            if (large) drawOutline(c, x, y) else c.drawOval(-x, -y, x, y, copper)
            c.rotate(step)
        }
        c.restore()
        val r = 12 + voice * (if (phase == Weave.Speak) 12 else 4) + 1.2f * sin(t * 2)
        c.scale(r, r)
        fill.shader = flare
        c.drawCircle(0f, 0f, 3.6f, fill)
        fill.shader = core
        c.drawCircle(0f, 0f, 1f, fill)
        c.restore()
    }
}
