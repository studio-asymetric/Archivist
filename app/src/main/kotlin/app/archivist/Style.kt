package app.archivist

import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** A white area with a thin edge, the building block of every page. */
@Composable
fun Panel(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val colours = MaterialTheme.colorScheme
    val edge = BorderStroke(1.dp, colours.outlineVariant)
    val inside: @Composable () -> Unit = { Column(Modifier.animateContentSize(), content = content) }
    if (onClick == null) {
        Surface(modifier.fillMaxWidth(), MaterialTheme.shapes.medium, colours.surfaceContainer, border = edge, content = inside)
    } else {
        Surface(onClick, modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = colours.surfaceContainer, border = edge, content = inside)
    }
}

/** A faint grid of dots behind numbers. */
@Composable
fun Modifier.dots(): Modifier {
    val colour = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isSystemInDarkTheme()) 0.09f else 0.14f)
    return drawBehind {
        val step = 8.dp.toPx()
        val area = size
        val points = buildList {
            var y = step / 2
            while (y < area.height) {
                var x = step / 2
                while (x < area.width) {
                    add(Offset(x, y))
                    x += step
                }
                y += step
            }
        }
        drawPoints(points, androidx.compose.ui.graphics.PointMode.Points, colour, 1.5.dp.toPx(), androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

/**
 * Slow grainy waves of light: the sign that the phone is working on something. After the "light
 * field" of Studio Asymetric's apps, in this app's purple. Older Android versions get a still
 * gradient. [seed] gives every video its own. Draws only while the screen is in front, and only
 * once when [moving] is false.
 */
@Composable
fun WorkingField(modifier: Modifier = Modifier, seed: Float = 17.8f, moving: Boolean = true) {
    val colours = if (isSystemInDarkTheme()) {
        listOf(Color(0xFF000000), Color(0xFF08041A), Color(0xFF1D0E48), Color(0xFF4520A0), Color(0xFF9468F5))
    } else {
        listOf(Color(0xFFF7F5FC), Color(0xFFEDE7FB), Color(0xFFD2C1F7), Color(0xFFA582F0), Color(0xFF6A2BE0))
    }
    if (Build.VERSION.SDK_INT >= 33) Waves(modifier, seed, moving, colours)
    else Box(modifier.background(Brush.linearGradient(colours.drop(1))))
}

/** Seconds of movement, about 30 times a second, and none when the person turned animations off. */
@Composable
private fun clock(): State<Float> {
    val owner = LocalLifecycleOwner.current
    return produceState(0f, owner) {
        owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var last = 0L
            while (true) {
                withInfiniteAnimationFrameMillis { now ->
                    if (now - last >= 32) {
                        // Speeds up and slows down a little, so it does not look like a loop.
                        val t = now / 1000.0
                        value += ((if (last == 0L) 0L else minOf(now - last, 100L)) / 1000.0 * (1.1 + 0.45 * sin(t * 2 * PI / 9.7))).toFloat()
                        last = now
                    }
                }
            }
        }
    }
}

@RequiresApi(33)
@Composable
private fun Waves(modifier: Modifier, seed: Float, moving: Boolean, colours: List<Color>) {
    val shader = remember { RuntimeShader(FIELD) }
    val brush = remember { ShaderBrush(shader) }
    // Still ones never start the clock.
    val time = if (moving) clock() else null
    Canvas(modifier) {
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("time", time?.value ?: 3f)
        shader.setFloatUniform("seed", seed)
        colours.forEachIndexed { i, c -> shader.setFloatUniform("c$i", c.red, c.green, c.blue) }
        drawRect(brush)
    }
}

private const val FIELD = """
uniform float2 size;
uniform float time, seed;
uniform float3 c0, c1, c2, c3, c4;

float hash(float3 p) { p = fract(p * 0.3183099 + 0.1); p *= 17.0; return fract(p.x * p.y * p.z * (p.x + p.y + p.z)); }

float noise(float3 x) {
    float3 i = floor(x);
    float3 f = fract(x);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(mix(hash(i), hash(i + float3(1, 0, 0)), f.x), mix(hash(i + float3(0, 1, 0)), hash(i + float3(1, 1, 0)), f.x), f.y),
               mix(mix(hash(i + float3(0, 0, 1)), hash(i + float3(1, 0, 1)), f.x), mix(hash(i + float3(0, 1, 1)), hash(i + float3(1, 1, 1)), f.x), f.y), f.z);
}

float fbm(float3 p) {
    float a = 0.5;
    float s = 0.0;
    for (int i = 0; i < 4; i++) { s += a * noise(p); p = p * 2.03 + float3(1.7, 9.2, 3.1); a *= 0.5; }
    return s;
}

float blob(float2 p, float2 c, float2 r) { float2 d = (p - c) / r; return exp(-dot(d, d)); }

half4 main(float2 at) {
    float2 uv = float2(at.x / size.x, 1.0 - at.y / size.y);
    float wide = size.x / size.y;
    float2 p = float2(uv.x * wide, uv.y);
    float t = time;

    float3 n = float3(p * 1.35, t * 0.06 + seed);
    float2 q = float2(fbm(n), fbm(n + float3(5.2, 1.3, 2.7)));
    float2 r = float2(fbm(n + float3(q * 2.2, 0.0) + float3(1.7, 9.2, t * 0.03)),
                      fbm(n + float3(q * 2.2, 0.0) + float3(8.3, 2.8, -t * 0.02)));
    float2 w = p + 1.15 * (r - 0.5);

    float spread = max(1.0, wide / 1.6);
    float2 light = float2(wide * 0.49, 0.75) + 0.10 * float2(sin(t * 0.21 + seed), cos(t * 0.17));
    float l = 1.55 * blob(w, light, float2(0.95 * spread, 0.55) * 1.78);
    l += 0.75 * smoothstep(0.45, 1.25, w.y + 0.08 * sin(w.x * 1.3 + t * 0.15));
    l += 2.5 * blob(w, float2(-0.07 + 0.03 * sin(t * 0.19), 0.62 + 0.10 * sin(t * 0.11)), float2(0.13, 0.75) * 1.78);
    l += 1.5 * blob(w, float2(wide + 0.04, 0.46 + 0.12 * sin(t * 0.13 + 1.0)), float2(0.20, 0.24) * 1.78);
    l *= 1.0 - 0.55 * blob(w, float2(wide * 0.33 + 0.08 * sin(t * 0.09), 0.02), float2(0.85 * spread, 0.42) * 1.78);
    float v = pow(clamp(1.0 - exp(-l * 0.95), 0.0, 1.0), 1.25) * 4.0;

    float3 col = mix(c0, c1, smoothstep(0.0, 1.0, v));
    col = mix(col, c2, smoothstep(1.0, 2.0, v));
    col = mix(col, c3, smoothstep(2.0, 3.0, v));
    col = mix(col, c4, smoothstep(3.0, 4.0, v));

    float3 g = fract(float3(floor(at / 2.0).xyx + floor(time * 27.0) * 17.13) * 0.1031);
    g += dot(g, g.yzx + 33.33);
    col += (fract((g.x + g.y) * g.z) - 0.5) * 0.045;
    return half4(col, 1.0);
}
"""

/**
 * Glowing dots, one leading and a few smaller ones, that wander over the picture and uncover where each block of it moved from,
 * as the encoder finds out. [seed] gives every video its own path.
 */
@Composable
fun WorkingDots(modifier: Modifier = Modifier, seed: Float = 17f) {
    if (Build.VERSION.SDK_INT >= 33) Movement(modifier, seed) else PlainDots(modifier)
}

@RequiresApi(33)
@Composable
private fun Movement(modifier: Modifier, seed: Float) {
    val shader = remember { RuntimeShader(MOVEMENT) }
    val brush = remember { ShaderBrush(shader) }
    val time by clock()
    // Dots and motion lines are dark on the light background and white on the dark one.
    val dark = isSystemInDarkTheme()
    val lines = if (dark) Color.White else Color(0xFF1C0E4A)
    val halo = if (dark) Color(0xFFCCADFF) else Color(0xFF380F8C)
    Canvas(modifier) {
        shader.setFloatUniform("lines", lines.red, lines.green, lines.blue)
        shader.setFloatUniform("halo", halo.red, halo.green, halo.blue)
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("time", time * 0.935f + seed * 0.7f)
        shader.setFloatUniform("seed", seed)
        shader.setFloatUniform("cell", (if (size.height < 100.dp.toPx()) 7.dp else 9.dp).toPx())
        // Small previews, such as thumbnails, have room for one dot only.
        shader.setFloatUniform("count", if (size.width < 240.dp.toPx()) 1f else 6f)
        drawRect(brush)
    }
}

/** Only the arrows and dots; everything else lets the background through. */
private const val MOVEMENT = """
uniform float2 size;
uniform float time, seed, cell, count;
uniform float3 lines, halo;

float seg(float2 p, float2 a, float2 b) {
    float2 pa = p - a, ba = b - a;
    float h = clamp(dot(pa, ba) / max(dot(ba, ba), 0.0001), 0.0, 1.0);
    return length(pa - ba * h);
}
float2 path(float t, float own, float2 grid) {
    return grid * (0.5 + float2(0.40 * sin(t * 0.55 + own), 0.32 * sin(t * 0.83 + own * 2.0)));
}

half4 main(float2 at) {
    float2 p = at / cell, grid = size / cell;
    float2 c = floor(p), f = fract(p);
    float reach = max(2.4, min(grid.x, grid.y) * 0.28) * 1.4;
    float lit = 0.0, shade = 0.0, ink = 0.0;
    // One leading dot and smaller ones, each with its own way, pace and weaker effect.
    for (int j = 0; j < 6; j++) {
        float n = float(j);
        if (n >= count) continue;
        float big = j == 0 ? 1.0 : max(0.3, 0.62 - 0.07 * n);
        float own = seed + n * 2.39, t = time * (1.0 + 0.17 * n) + n * 3.1;
        // The trail is one unbroken stroke, so no block flickers as the dot moves past.
        float2 q = c + 0.5;
        float2 before = path(t, own, grid);
        for (int i = 1; i <= 8; i++) {
            float2 after = path(t - float(i) * 0.25, own, grid);
            float2 qa = q - before, ba = after - before;
            float h = clamp(dot(qa, ba) / max(dot(ba, ba), 0.0001), 0.0, 1.0);
            float k = (float(i - 1) + h) / 8.0;
            float d = length(qa - ba * h);
            lit = max(lit, (1.0 - smoothstep(0.0, reach * big * (1.0 - 0.5 * k), d)) * (1.0 - k) * (0.45 + 0.55 * big));
            before = after;
        }
        float near = length(p - path(t, own, grid));
        float radius = 0.28 * big;
        shade = max(shade, (1.0 - smoothstep(radius, radius * 3.2, near)) * 0.35 * big);
        ink = max(ink, (1.0 - smoothstep(radius - 0.05, radius + 0.05, near)) * (0.55 + 0.45 * big));
    }
    float angle = sin(c.x * 0.23 + seed) + cos(c.y * 0.31 + seed * 1.7) + time * 0.15;
    float2 way = float2(cos(angle), sin(angle));
    float2 from = 0.5 - way * 0.45 * lit, to = 0.5 + way * 0.45 * lit;
    float seen = smoothstep(0.0, 0.6, lit);
    // One screen pixel, in blocks: edges softer than this do not shimmer as the lines turn.
    float px = 1.0 / cell;
    float stroke = seg(f, from, to);
    float line = clamp((0.016 + px - stroke) / (2.0 * px), 0.0, 1.0) * seen * 0.85;
    // Where each block moved from: a small, faint dot.
    float start = clamp((px - length(f - from)) / (2.0 * px), 0.0, 1.0) * seen * 0.6;
    line = max(line, start);
    // The glow, then the lines on it, then the dots.
    float3 col = halo * shade;
    float alpha = shade;
    col = lines * line + col * (1.0 - line);
    alpha = line + alpha * (1.0 - line);
    col = lines * ink + col * (1.0 - ink);
    alpha = ink + alpha * (1.0 - ink);
    return half4(col, alpha);
}
"""

/** The same dots standing still in one spot, for Android before 13. */
@Composable
private fun PlainDots(modifier: Modifier) {
    val loop = rememberInfiniteTransition(label = "dots")
    val turn by loop.animateFloat(0f, 360f, infiniteRepeatable(tween(12_000, easing = LinearEasing)), label = "turn")
    val step by loop.animateFloat(0f, 1f, infiniteRepeatable(tween(3_600, easing = LinearEasing)), label = "step")
    Canvas(modifier.wrapContentSize().size(32.dp)) {
        val triangle = listOf(Offset(0f, -7f), Offset(6f, 4f), Offset(-6f, 4f))
        val row = listOf(Offset(0f, 0f), Offset(9f, 0f), Offset(-9f, 0f))
        val huddle = triangle.map { it * 0.35f }
        fun ease(x: Float) = x.coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }
        val angle = turn * PI.toFloat() / 180
        for (i in 0 until 3) {
            var at = when {
                step < 0.18f -> triangle[i]
                step < 0.52f -> triangle[i] + (row[i] - triangle[i]) * ease((step - 0.18f) / 0.16f)
                step < 0.76f -> row[i] + (huddle[i] - row[i]) * ease((step - 0.52f) / 0.14f)
                else -> huddle[i] + (triangle[i] - huddle[i]) * ease((step - 0.76f) / 0.24f)
            }
            at = Offset(at.x * cos(angle) - at.y * sin(angle), at.x * sin(angle) + at.y * cos(angle))
            val middle = center + Offset(at.x.dp.toPx(), at.y.dp.toPx())
            drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.8f), Color.Transparent), middle, 6.dp.toPx()), 6.dp.toPx(), middle)
            drawCircle(Color.White, 2.5.dp.toPx(), middle)
        }
    }
}

/**
 * Laid over the picture of a video that is on its way: moving, with dots, for the one being
 * compressed, still and fainter for those that follow right after. Videos waiting for the night have none.
 */
@Composable
fun Working(modifier: Modifier = Modifier, now: Boolean = true, seed: Float = 17.8f) = Box(modifier, contentAlignment = Alignment.Center) {
    WorkingField(Modifier.matchParentSize().alpha(if (now) 0.85f else 0.6f), seed, moving = now)
    if (now) WorkingDots(Modifier.matchParentSize(), seed)
}

/** What the page looks like, so the dock can show it blurred behind itself, like frosted glass. */
class Backdrop(val page: GraphicsLayer) {
    var origin by mutableStateOf(Offset.Zero)
}

@Composable
fun rememberBackdrop(): Backdrop {
    val page = rememberGraphicsLayer()
    return remember(page) { Backdrop(page) }
}

/** Put on the page: keeps a picture of it, including its plain [background]. */
fun Modifier.backdrop(backdrop: Backdrop, background: Color) = onGloballyPositioned { backdrop.origin = it.positionInRoot() }
    .drawWithContent {
        backdrop.page.record {
            drawRect(background)
            this@drawWithContent.drawContent()
        }
        drawLayer(backdrop.page)
    }

/** Put on the dock. Before Android 12 there is no blur, and the dock stays solid. */
@Composable
fun Modifier.frosted(backdrop: Backdrop): Modifier {
    if (Build.VERSION.SDK_INT < 31) return this
    val behind = rememberGraphicsLayer()
    var at by remember { mutableStateOf(Offset.Zero) }
    return onGloballyPositioned { at = it.positionInRoot() }.drawBehind {
        val blur = 24.dp.toPx()
        behind.renderEffect = BlurEffect(blur, blur, TileMode.Clamp)
        behind.record { translate(backdrop.origin.x - at.x, backdrop.origin.y - at.y) { drawLayer(backdrop.page) } }
        drawLayer(behind)
    }
}

/** Moves off quickly and settles gently. */
private val EaseOut = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)

/** The app's way of changing from one state to another: short, and easing out. */
fun <T> quick(millis: Int = 180, delay: Int = 0): TweenSpec<T> = tween(millis, delay, EaseOut)
