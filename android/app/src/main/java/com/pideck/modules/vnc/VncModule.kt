package com.pideck.modules.vnc

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pideck.core.AppContainer
import com.pideck.core.ConnState
import com.pideck.core.DeckModule
import com.pideck.vnc.Keysyms
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class VncModule(app: AppContainer) : DeckModule {
    override val id = "vnc"
    override val title = "Desktop"
    override val icon = Icons.Filled.Star
    override val connState = app.vnc.conn

    @Composable
    override fun Screen(app: AppContainer) = VncScreen(app.vnc, app)
}

/** How the view maps desktop pixels to screen pixels. */
private class ViewXf(val scale: Float, val ox: Float, val oy: Float) {
    fun toRemote(p: Offset) = ((p.x - ox) / scale).roundToInt() to ((p.y - oy) / scale).roundToInt()
    fun toScreen(x: Int, y: Int) = Offset(ox + x * scale, oy + y * scale)
}

// The hidden text field always holds this; whatever the keyboard adds or deletes is sent to the Pi.
private const val SENTINEL = "​​"

@Composable
private fun VncScreen(vnc: VncSession, app: AppContainer) {
    val conn by vnc.conn.collectAsStateWithLifecycle()
    val profile by app.profiles.profile.collectAsStateWithLifecycle()

    LifecycleStartEffect(Unit) {
        vnc.setVisible(true)
        onStopOrDispose { vnc.setVisible(false) }
    }

    Column(Modifier.fillMaxSize()) {
        if (conn == ConnState.Connected) Desktop(vnc)
        else Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.widthIn(max = 560.dp)) {
                Text("Pi desktop", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(8.dp))
                Text("${profile.effectiveVncUser}@${profile.host}:${profile.vncPort}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
                when (val c = conn) {
                    ConnState.Connecting -> CircularProgressIndicator()
                    is ConnState.Error -> Text(c.message, color = MaterialTheme.colorScheme.error)
                    else -> {}
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { vnc.connect() }, enabled = conn != ConnState.Connecting) { Text("Connect") }
                    if (conn != ConnState.Disconnected) OutlinedButton(onClick = { vnc.disconnect() }) { Text("Cancel") }
                }
                Spacer(Modifier.height(24.dp))
                Text(
                    "On the Pi: sudo raspi-config → Interface Options → VNC → Yes. That starts wayvnc, " +
                        "which logs in with your normal Pi username and password (the SSH ones unless you " +
                        "set others in Settings). Running headless? Also set Display Options → VNC Resolution.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun Desktop(vnc: VncSession) {
    val version by vnc.frameVersion.collectAsStateWithLifecycle()
    val cursor by vnc.cursor.collectAsStateWithLifecycle()
    val pointer by vnc.pointerPos.collectAsStateWithLifecycle()
    val info by vnc.info.collectAsStateWithLifecycle()
    val quality by vnc.quality.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var touchpad by remember { mutableStateOf(false) }
    var mods by remember { mutableStateOf(setOf<Int>()) }        // sticky one-shot modifiers
    var keyboardOn by remember { mutableStateOf(false) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var qualityMenu by remember { mutableStateOf(false) }

    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    fun takeMods(extra: List<Int> = emptyList()): List<Int> = (mods.toList() + extra).distinct().also { mods = emptySet() }
    fun tap(sym: Int) = vnc.tap(sym, takeMods())

    fun xf(): ViewXf? {
        val bmp = vnc.bitmap ?: return null
        if (viewSize.width == 0) return null
        val base = min(viewSize.width / bmp.width.toFloat(), viewSize.height / bmp.height.toFloat())
        val s = base * zoom
        return ViewXf(s, (viewSize.width - bmp.width * s) / 2 + pan.x, (viewSize.height - bmp.height * s) / 2 + pan.y)
    }

    fun clampPan(p: Offset, s: Float): Offset {
        val bmp = vnc.bitmap ?: return Offset.Zero
        val mx = max(0f, (bmp.width * s - viewSize.width) / 2); val my = max(0f, (bmp.height * s - viewSize.height) / 2)
        return Offset(p.x.coerceIn(-mx, mx), p.y.coerceIn(-my, my))
    }

    // ---------------------------------------------------------------- toolbar
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant)
            .horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FilterChip(selected = keyboardOn, onClick = {
            keyboardOn = !keyboardOn
            if (keyboardOn) { focus.requestFocus(); keyboard?.show() } else keyboard?.hide()
        }, label = { Text("⌨ Keys") })
        TextButton(onClick = { tap(Keysyms.ESCAPE) }) { Text("Esc") }
        TextButton(onClick = { tap(Keysyms.TAB) }) { Text("Tab") }
        VncSession.MODIFIER_KEYS.forEach { (label, sym) ->
            FilterChip(selected = sym in mods, onClick = { mods = if (sym in mods) mods - sym else mods + sym },
                label = { Text(label) })
        }
        TextButton(onClick = { tap(Keysyms.LEFT) }) { Text("←") }
        TextButton(onClick = { tap(Keysyms.UP) }) { Text("↑") }
        TextButton(onClick = { tap(Keysyms.DOWN) }) { Text("↓") }
        TextButton(onClick = { tap(Keysyms.RIGHT) }) { Text("→") }
        VerticalDivider(Modifier.height(24.dp))
        TextButton(onClick = { vnc.scroll(-3) }) { Text("Scroll ▲") }
        TextButton(onClick = { vnc.scroll(3) }) { Text("Scroll ▼") }
        FilterChip(selected = touchpad, onClick = { touchpad = !touchpad }, label = { Text("Touchpad") })
        TextButton(onClick = {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.let { vnc.type(it) }
        }) { Text("Paste") }
        TextButton(onClick = { zoom = 1f; pan = Offset.Zero }) { Text("Fit") }
        Box {
            TextButton(onClick = { qualityMenu = true }) { Text(quality.label) }
            DropdownMenu(expanded = qualityMenu, onDismissRequest = { qualityMenu = false }) {
                VncQuality.entries.forEach { q ->
                    DropdownMenuItem(text = { Text(q.label) }, onClick = { vnc.setQuality(q); qualityMenu = false })
                }
            }
        }
        TextButton(onClick = { vnc.disconnect() }) { Text("Disconnect") }
        Text(info, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp))
    }

    // ---------------------------------------------------------------- desktop view
    Box(Modifier.fillMaxSize().background(Color.Black).onSizeChanged { viewSize = it }) {
        // Hidden text field: receives the soft keyboard (and a hardware keyboard, e.g. the Tab S2 cover).
        var tfv by remember { mutableStateOf(TextFieldValue(SENTINEL, TextRange(SENTINEL.length))) }
        BasicTextField(
            value = tfv,
            onValueChange = { nv ->
                val common = SENTINEL.commonPrefixWith(nv.text)
                repeat(SENTINEL.length - common.length) { tap(Keysyms.BACKSPACE) }
                val typed = nv.text.substring(common.length).replace("​", "")
                if (typed.isNotEmpty()) vnc.type(typed, takeMods())
                tfv = TextFieldValue(SENTINEL, TextRange(SENTINEL.length))
            },
            // Password-type keyboards don't predict/compose, so every key press arrives immediately.
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            modifier = Modifier.size(1.dp).alpha(0f).focusRequester(focus).onPreviewKeyEvent { e ->
                val sym = Keysyms.forAndroidKey(e.nativeKeyEvent.keyCode)
                val hwMods = buildList {
                    if (e.isCtrlPressed) add(Keysyms.CONTROL_L)
                    if (e.isAltPressed) add(Keysyms.ALT_L)
                    if (e.isMetaPressed) add(Keysyms.SUPER_L)
                }
                when {
                    sym != null -> { if (e.type == KeyEventType.KeyDown) vnc.tap(sym, takeMods(hwMods)); true }
                    hwMods.isNotEmpty() && e.utf16CodePoint != 0 -> {
                        if (e.type == KeyEventType.KeyDown) vnc.type(e.utf16CodePoint.toChar().lowercase(), takeMods(hwMods))
                        true
                    }
                    else -> false
                }
            },
        )

        Canvas(
            Modifier.fillMaxSize().pointerInput(touchpad) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val start = down.position
                    var last = start
                    var state = 0                       // 0 undecided, 1 dragging, 2 zoom/pan, 3 long-pressed
                    val t0 = System.currentTimeMillis()
                    val longPress = viewConfiguration.longPressTimeoutMillis
                    while (true) {
                        val ev = if (state == 0) {
                            val left = longPress - (System.currentTimeMillis() - t0)
                            if (left <= 0) null else withTimeoutOrNull(left) { awaitPointerEvent() }
                        } else awaitPointerEvent()
                        val x = xf() ?: break
                        if (ev == null) {               // held still: right click
                            state = 3
                            if (touchpad) vnc.pointerPos.value.let { (px, py) -> vnc.click(px, py, 4) }
                            else x.toRemote(start).let { (rx, ry) -> vnc.click(rx, ry, 4) }
                            continue
                        }
                        val pressed = ev.changes.filter { it.pressed }
                        if (pressed.isEmpty()) {
                            val pos = ev.changes.first().position
                            when (state) {
                                0 -> if (touchpad) vnc.click(vnc.pointerPos.value.first, vnc.pointerPos.value.second)
                                     else x.toRemote(pos).let { (rx, ry) -> vnc.click(rx, ry) }
                                1 -> if (!touchpad) x.toRemote(pos).let { (rx, ry) -> vnc.pointer(rx, ry, 0) }
                            }
                            break
                        }
                        if (pressed.size >= 2) {
                            if (state == 1 && !touchpad) x.toRemote(last).let { (rx, ry) -> vnc.pointer(rx, ry, 0) }
                            state = 2
                            val c = ev.calculateCentroid()
                            val newZoom = (zoom * ev.calculateZoom()).coerceIn(1f, 6f)
                            val bmp = vnc.bitmap ?: break
                            val base = x.scale / zoom
                            val s2 = base * newZoom
                            // Keep the desktop point under the fingers where it is while zooming.
                            val rx = (c.x - x.ox) / x.scale; val ry = (c.y - x.oy) / x.scale
                            val ox2 = c.x - rx * s2; val oy2 = c.y - ry * s2
                            val p2 = Offset(ox2 - (viewSize.width - bmp.width * s2) / 2, oy2 - (viewSize.height - bmp.height * s2) / 2) +
                                ev.calculatePan()
                            zoom = newZoom
                            pan = clampPan(p2, s2)
                            ev.changes.forEach { it.consume() }
                            continue
                        }
                        if (state >= 2) { ev.changes.forEach { it.consume() }; continue }
                        val p = pressed[0].position
                        if (state == 0 && (p - start).getDistance() > viewConfiguration.touchSlop) {
                            state = 1
                            if (!touchpad) x.toRemote(start).let { (rx, ry) -> vnc.pointer(rx, ry, 1) }
                        }
                        if (state == 1) {
                            if (touchpad) {
                                val d = (p - last) / x.scale * 1.5f
                                val (px, py) = vnc.pointerPos.value
                                vnc.pointer((px + d.x).roundToInt(), (py + d.y).roundToInt(), 0)
                            } else x.toRemote(p).let { (rx, ry) -> vnc.pointer(rx, ry, 1) }
                        }
                        last = p
                        pressed[0].consume()
                    }
                }
            },
        ) {
            version   // read here so a new frame redraws without recomposing
            val bmp = vnc.bitmap ?: return@Canvas
            val x = xf() ?: return@Canvas
            drawImage(
                bmp.asImageBitmap(),
                dstOffset = IntOffset(x.ox.roundToInt(), x.oy.roundToInt()),
                dstSize = IntSize((bmp.width * x.scale).roundToInt(), (bmp.height * x.scale).roundToInt()),
                filterQuality = if (x.scale < 1f) FilterQuality.Low else FilterQuality.None,
            )
            val at = x.toScreen(pointer.first, pointer.second)
            val cur = cursor
            if (cur != null) {
                drawImage(
                    cur.bitmap.asImageBitmap(),
                    dstOffset = IntOffset((at.x - cur.hotX * x.scale).roundToInt(), (at.y - cur.hotY * x.scale).roundToInt()),
                    dstSize = IntSize(max(1, (cur.bitmap.width * x.scale).roundToInt()), max(1, (cur.bitmap.height * x.scale).roundToInt())),
                )
            } else if (touchpad) {
                drawCircle(Color.White, 6.dp.toPx(), at, style = Stroke(2.dp.toPx()))
                drawCircle(Color.Black, 4.dp.toPx(), at, style = Stroke(1.dp.toPx()))
            }
        }
    }
}
