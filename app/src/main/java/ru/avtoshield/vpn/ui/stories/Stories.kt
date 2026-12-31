package ru.avtoshield.vpn.ui.stories

import android.animation.ValueAnimator
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.avtoshield.vpn.engine.News
import ru.avtoshield.vpn.ui.MainViewModel
import ru.avtoshield.vpn.ui.theme.*
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The face of the first screen: it leaves its place to tell the news and comes back. */
object HomeFace {
    /** The middle and the radius of the ring on the screen. Null while the first screen is not shown. */
    var place by mutableStateOf<Triple<Float, Float, Float>?>(null)
    var tint: State<Color>? = null
    var open: State<Float>? = null
    var away by mutableStateOf(false)
    /** The middle of the card of the news: the stories come out of it when they are opened again. */
    var card by mutableStateOf<Triple<Float, Float, Float>?>(null)
    var fromCard by mutableStateOf(false)
}

private const val DONE = 99f
private val Glide = Easing { glide(it) }

/** One point of the release notes: "**Сам чинит связь.** Если VPN завис, он перезапустится." */
internal data class NewsLine(val title: String, val text: String, val scene: Scene) {
    companion object {
        fun of(change: String): NewsLine {
            val end = change.indexOf(". ").takeIf { it in 1..44 }
            val title = if (end == null) change.trimEnd('.') else change.substring(0, end)
            val text = if (end == null) "" else change.substring(end + 2).trim()
            return NewsLine(title, text, Scene.of(title, text))
        }
    }
}

/** The size of letters for a narrow place: they follow the phone up to [limit] times. */
@Composable
internal fun capped(size: Float, limit: Float) = LocalDensity.current.fontScale.let { (size * minOf(it, limit) / it).sp }

/** What this version has brought, once after an update. */
@Composable
fun NewsStories(vm: MainViewModel, news: News) {
    val points by news.fresh.collectAsStateWithLifecycle()
    val offered by vm.offered.collectAsStateWithLifecycle()
    if (points.isEmpty() || offered != null) return
    Stories(vm, remember(points) { points.map(NewsLine::of) }, news::read)
}

@Composable
private fun Stories(vm: MainViewModel, lines: List<NewsLine>, read: () -> Unit) {
    val still = remember { !ValueAnimator.areAnimatorsEnabled() }
    val look = Look.Night // Look.Day is ready for a light theme
    val hat = vm.settings.collectAsStateWithLifecycle().value.festiveHat
    val pager = rememberPagerState { lines.size }
    val last = lines.lastIndex
    val open = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val owner = LocalLifecycleOwner.current
    val times = remember { FloatArray(lines.size) }
    var idle by remember { mutableFloatStateOf(0f) }
    var closing by remember { mutableStateOf(false) }
    // Where the pictures are: under the bars and above the highest of the texts.
    var field by remember { mutableStateOf(0f to 0f) }
    val heights = remember { mutableStateListOf<Int>().apply { repeat(lines.size) { add(0) } } }
    fun page() = pager.currentPage + pager.currentPageOffsetFraction
    fun show(i: Int) { if (i in 0..last) scope.launch { if (still) pager.scrollToPage(i) else pager.animateScrollToPage(i, animationSpec = spring(1f, 260f)) } }
    fun leave() {
        if (closing) return
        closing = true
        scope.launch { open.animateTo(0f, tween(if (still) 180 else 480, easing = Glide)); read() }
    }

    DisposableEffect(Unit) { onDispose { HomeFace.away = false; HomeFace.fromCard = false } }
    LaunchedEffect(Unit) {
        if (!HomeFace.fromCard) delay(if (still) 0 else 450) // the first screen is seen first, or there is nowhere to fly from
        HomeFace.away = true
        open.animateTo(1f, tween(if (still) 180 else 620, easing = Glide))
    }
    LaunchedEffect(owner) {
        var shown = 0
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var before = withFrameNanos { it }
            while (true) {
                val now = withFrameNanos { it }
                val step = min(.05f, (now - before) / 1e9f)
                before = now
                val near = page().roundToInt().coerceIn(0, last)
                if (near != shown) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    times[shown] = if (shown < near) DONE else 0f
                    if (times[near] < DONE) times[near] = 0f
                    shown = near
                }
                if (open.value > .8f && abs(page() - shown) < .25f) times[shown] += step
                if (!still) idle += step
                // The story is over, only small things move: half of the frames is enough for them.
                if (still) delay(80) else if (times[shown] > lines[shown].scene.length && !pager.isScrollInProgress && open.value == 1f) delay(20)
            }
        }
    }
    BackHandler { leave() }

    // The strip with the clock belongs to the system and is painted separately.
    val window = LocalActivity.current?.window
    fun sky(p: Float): Int {
        val i = p.toInt().coerceIn(0, last)
        return blend(look.sky.getValue(lines[i].scene), look.sky.getValue(lines[min(last, i + 1)].scene), (p - i).coerceIn(0f, 1f))
    }
    LaunchedEffect(window, look) {
        window ?: return@LaunchedEffect
        @Suppress("DEPRECATION")
        val before = window.statusBarColor
        try {
            @Suppress("DEPRECATION")
            snapshotFlow { blend(look.ground, sky(page()), open.value) }.collect { window.statusBarColor = it }
        } finally {
            @Suppress("DEPRECATION")
            window.statusBarColor = before
        }
    }

    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }.pointerInput(Unit) { }) {
        Canvas(Modifier.fillMaxSize()) {
            val o = open.value
            if (o <= 0f && !HomeFace.away) return@Canvas
            val p = page().coerceIn(-.4f, last + .4f)
            val clock = idle
            drawIntoCanvas { target ->
                val pen = CanvasPen(target.nativeCanvas)
                val card = HomeFace.card?.takeIf { HomeFace.fromCard }
                val sheet = Linear(0f, 0f, 0f, size.height * .64f, sky(p), look.ground)
                // Opened from the card, the story spreads out of it as a circle.
                if (card != null && !still) pen.pale(part(o, 0f, .12f)) { pen.fill(circle(card.first - origin.x, card.second - origin.y, mix(card.third, hypot(size.width, size.height), o * sqrt(o))), sheet) }
                else pen.pale(o) { pen.fill(ru.avtoshield.vpn.ui.stories.card(0f, 0f, size.width, size.height, 0f), sheet) }
                val (top, height) = field
                val s = min(size.width / Scene.WIDTH, height / Scene.HEIGHT)
                val roomy = height > 120.dp.toPx() && heights.all { it > 0 }
                val x0 = (size.width - Scene.WIDTH * s) / 2
                val y0 = top - origin.y + (height - Scene.HEIGHT * s) / 2
                fun pose(i: Int) = lines[i].scene.pose(if (still) DONE else times[i], look).let { it.copy(x = x0 + it.x * s, y = y0 + it.y * s, r = it.r * s) }
                val a = p.toInt().coerceIn(0, last)
                val b = min(last, a + 1)
                val there = if (roomy) pose(a).to(pose(b), glide((p - a).coerceIn(0f, 1f))) else null
                val home = if (card != null) Pose(card.first - origin.x, card.second - origin.y, card.third, look.good, joy = 1f) else HomeFace.place?.let { (x, y, r) ->
                    Pose(x - origin.x, y - origin.y, r, HomeFace.tint?.value?.toArgb() ?: look.good, shut = 1 - (HomeFace.open?.value ?: 1f))
                }
                var hero = when { there == null -> home; home == null -> there; else -> home.to(there, o) } ?: return@drawIntoCanvas
                val blink = clock % 4.6f
                if (!still && blink < .16f && hero.joy < .02f) hero = hero.copy(shut = maxOf(hero.shut, hump(blink / .16f)))
                pen.pale(o) {
                    pen.glow(hero.x, hero.y, size.width * .8f, hero.color, .085f)
                    pen.size(density, density); pen.dust(size.width / density, size.height / density, clock, p, look)
                }
                if (roomy) for (i in lines.indices) {
                    val d = i - p
                    val shownPart = (1 - abs(d) * if (still) 2.2f else 1.35f) * part(o, if (card != null) .6f else .35f, 1f)
                    if (shownPart > 0) pen.pale(shownPart) {
                        pen.move(x0 + if (still) 0f else d * size.width * .72f, y0)
                        pen.size(s, s)
                        lines[i].scene.draw(pen, if (still) DONE else times[i], clock, look)
                    }
                }
                pen.pale((if (card != null) (if (there == null) 0f else part(o, .02f, .22f)) else if (there == null) 1 - o else if (home == null) o else 1f)) { pen.face(hero, look, hat, clock, if (card != null) 1f else o) }
            }
        }

        val shownWords = { part(open.value, .55f, 1f) }
        Column(Modifier.fillMaxSize().graphicsLayer { alpha = shownWords() }) {
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).padding(end = 12.dp), Arrangement.spacedBy(6.dp)) {
                    for (i in 0..last) Box(Modifier.weight(1f).height(4.dp).clip(CircleShape).background(TextPrimary.copy(alpha = .16f))) {
                        Box(Modifier.fillMaxSize().graphicsLayer { scaleX = (page() - i + 1).coerceIn(0f, 1f); transformOrigin = TransformOrigin(0f, .5f) }.background(Emerald, CircleShape))
                    }
                }
                IconButton({ leave() }) { Icon(Icons.Rounded.Close, "Закрыть", tint = TextSecondary) }
            }
            var room by remember { mutableIntStateOf(0) }
            HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth().onGloballyPositioned {
                room = it.size.height
                field = it.positionInRoot().y to (it.size.height - (heights.maxOrNull() ?: 0)).toFloat()
            }, beyondViewportPageCount = lines.size, userScrollEnabled = !closing) { i ->
                Column(Modifier.fillMaxSize().pointerInput(i) {
                    detectTapGestures { if (it.x < size.width / 3f) show(i - 1) else show(i + 1) }
                }, Arrangement.Bottom) {
                    val line = lines[i]
                    Column(Modifier.fillMaxWidth().heightIn(max = with(LocalDensity.current) { (room * .6f).toDp() }.coerceAtLeast(80.dp))
                        .onSizeChanged { heights[i] = it.height; field = field.first to (room - heights.max()).toFloat() }
                        .verticalScroll(rememberScrollState()).padding(horizontal = 26.dp).padding(top = 12.dp, bottom = 28.dp)) {
                        fun Modifier.follow(order: Int) = graphicsLayer {
                            val d = i - page()
                            alpha = (1 - abs(d) * 2.2f).coerceIn(0f, 1f)
                            if (!still) {
                                translationX = d * size.width * .22f * order
                                translationY = (1 - ease(part(open.value, .45f + order * .1f, .85f + order * .07f))) * 30.dp.toPx()
                            }
                        }
                        Text(line.title, Modifier.follow(0), fontSize = capped(31f, 1.15f), lineHeight = capped(37f, 1.15f), fontWeight = FontWeight.Bold, letterSpacing = (-.5).sp, color = TextPrimary)
                        if (line.text.isNotBlank()) Text(line.text, Modifier.follow(1).padding(top = 10.dp),
                            fontSize = 17.sp, lineHeight = 25.sp, color = TextSecondary)
                    }
                }
            }
            val end = pager.currentPage == last
            Column(Modifier.fillMaxWidth().padding(horizontal = 26.dp).padding(bottom = 16.dp)) {
                Button({
                    if (pager.currentPage != last) show(pager.currentPage + 1)
                    else leave()
                }, Modifier.fillMaxWidth().heightIn(min = 56.dp), shape = CircleShape) {
                    AnimatedContent(if (end) "Понятно" else "Дальше", label = "button") {
                        Text(it, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}
