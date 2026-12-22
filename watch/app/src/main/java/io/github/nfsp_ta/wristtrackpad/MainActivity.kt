package io.github.nfsp_ta.wristtrackpad

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.wear.compose.foundation.lazy.AutoCenteringParams
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.*
import kotlinx.coroutines.delay
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.math.abs

private enum class Screen { FIND, CODE, PAD, MENU }

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("pairing", Context.MODE_PRIVATE) }

    private var screen by mutableStateOf(Screen.FIND)
    private var route by mutableStateOf(Route.WIFI)
    private var doubleTapMs by mutableIntStateOf(Gestures.DOUBLE_TAP_MS.toInt())
    private var networkUp by mutableStateOf(false)
    private var found by mutableStateOf(mapOf<String, String>())
    private var message by mutableStateOf<String?>(null)
    private var pairing by mutableStateOf<Pairing?>(null)
    private var confirming by mutableStateOf(false)

    private var routeNetwork: RouteNetwork? = null
    private var discovery: Discovery? = null
    private var client: TrackpadClient? = null
    private var pairingHost = ""
    private var pairAttempt = 0
    private var started = false
    private var lastTouch = 0L
    private var wheelTick = 0f

    private val computer get() = prefs.getString("computer", null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        route = Route.entries.firstOrNull { it.name == prefs.getString("route", null) } ?: Route.WIFI
        doubleTapMs = prefs.getInt("doubleTapMs", doubleTapMs)
        if (computer != null) screen = Screen.PAD
        setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    when (screen) {
                        Screen.FIND -> FindScreen()
                        Screen.CODE -> CodeScreen()
                        Screen.PAD -> PadScreen()
                        Screen.MENU -> MenuScreen()
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        touched()
        restart()
    }

    override fun onStop() {
        started = false
        cancelPairing()
        teardown()
        super.onStop()
    }

    // ------------------------------------------------------------ connection

    private fun teardown() {
        client?.close(); client = null
        discovery?.close(); discovery = null
        routeNetwork?.close(); routeNetwork = null
        networkUp = false
    }

    /** (Re)builds everything network-related for the current screen and route. */
    private fun restart() {
        teardown()
        if (!started) return
        val finding = screen == Screen.FIND || screen == Screen.CODE
        // Pairing and discovery only work on the local network itself.
        val want = if (finding) Route.WIFI else route
        lateinit var rn: RouteNetwork
        rn = RouteNetwork(this, want) { network ->
            runOnUiThread {
                if (routeNetwork !== rn) return@runOnUiThread
                networkUp = network != null
                discovery?.close(); discovery = null
                if (network != null && want == Route.WIFI) {
                    discovery = Discovery(this, network) { name, host ->
                        found = found + (name to host)
                        // The computer's address may have changed since last time.
                        if (name == computer) prefs.edit().putString("host", host).apply()
                    }
                }
            }
        }
        routeNetwork = rn
        if (!finding) {
            val device = prefs.getString("device", "")!!.unhex()
            val key = prefs.getString("key", "")!!.unhex()
            client = TrackpadClient(device, key) { rn.open(prefs.getString("host", "")!!) }
        }
    }

    private fun startPairing(host: String) {
        val network = routeNetwork?.network ?: run { message = "Waiting for Wi-Fi"; return }
        message = "Connecting…"
        pairingHost = host
        val attempt = ++pairAttempt
        thread {
            val socket = Socket()
            val result = runCatching {
                network.bindSocket(socket)
                Pairing(socket, InetSocketAddress(host, Protocol.PAIR_PORT), Build.MODEL)
            }.onFailure { runCatching { socket.close() } }
            runOnUiThread {
                if (attempt != pairAttempt) {
                    thread { result.getOrNull()?.close() }
                    return@runOnUiThread
                }
                result.onSuccess { pairing = it; confirming = false; message = null; screen = Screen.CODE }
                    .onFailure { message = "No answer. Run the pair command on the computer first." }
            }
        }
    }

    private fun confirmPairing() {
        val p = pairing ?: return
        val attempt = pairAttempt
        confirming = true
        thread {
            val result = runCatching { p.use { it.confirm() } }
            runOnUiThread {
                if (attempt != pairAttempt) return@runOnUiThread
                pairing = null
                result.onSuccess {
                    prefs.edit().putString("device", it.device.hex()).putString("key", it.key.hex())
                        .putString("computer", it.computer).putString("host", pairingHost).apply()
                    screen = Screen.PAD
                }.onFailure {
                    message = "Pairing was not completed"
                    screen = Screen.FIND
                }
                restart()
            }
        }
    }

    private fun cancelPairing() {
        pairAttempt++
        pairing?.let { p -> thread { runCatching { p.close() } } }
        pairing = null
        if (screen == Screen.CODE) screen = Screen.FIND
    }

    // ------------------------------------------------------------ input

    private fun touched() {
        lastTouch = SystemClock.elapsedRealtime()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (screen == Screen.PAD && ev.action == MotionEvent.ACTION_SCROLL &&
            ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)
        ) {
            touched()
            val amount = ev.getAxisValue(MotionEvent.AXIS_SCROLL) * CROWN_GAIN
            client?.scroll(amount)
            wheelTick += amount
            if (abs(wheelTick) >= 120) {
                wheelTick %= 120
                window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun padView(context: Context) = object : View(context) {
        private val density = resources.displayMetrics.density
        private var finger = -1
        private val timers = Handler(Looper.getMainLooper())
        private val gestures = Gestures(
            object : Gestures.Output {
                override fun move(dx: Float, dy: Float) { client?.move(dx, dy) }
                override fun click() { client?.click() }
                override fun rightClick() {
                    client?.rightClick()
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                }
                override fun hold(down: Boolean) {
                    client?.hold(down)
                    performHapticFeedback(if (down) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.VIRTUAL_KEY)
                }
                override fun interceptTap(x: Float, y: Float): Boolean {
                    if (y * density >= height * MENU_ZONE) return false
                    screen = Screen.MENU
                    return true
                }
                override fun tapFeedback() { performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }
            },
            object : OneShot {
                override fun set(ms: Long, block: () -> Unit) {
                    cancel()
                    timers.postDelayed(block, ms)
                }
                override fun cancel() = timers.removeCallbacksAndMessages(null)
            },
        ).also { it.doubleTapMs = doubleTapMs.toLong() }

        override fun onDetachedFromWindow() {
            gestures.cancel()
            super.onDetachedFromWindow()
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            touched()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    finger = e.getPointerId(0)
                    requestUnbufferedDispatch(e) // do not wait for the next frame
                    gestures.down(e.x / density, e.y / density, e.eventTime)
                }
                MotionEvent.ACTION_MOVE -> {
                    val i = e.findPointerIndex(finger)
                    if (i >= 0) {
                        for (h in 0 until e.historySize) {
                            gestures.move(e.getHistoricalX(i, h) / density, e.getHistoricalY(i, h) / density, e.getHistoricalEventTime(h))
                        }
                        gestures.move(e.getX(i) / density, e.getY(i) / density, e.eventTime)
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> gestures.secondFingerDown()
                MotionEvent.ACTION_POINTER_UP -> if (e.getPointerId(e.actionIndex) == finger) finger = -1
                MotionEvent.ACTION_UP -> gestures.up(e.eventTime)
                MotionEvent.ACTION_CANCEL -> gestures.cancel()
            }
            return true
        }
    }

    // ------------------------------------------------------------ screens

    @Composable
    private fun PadScreen() {
        var stats by remember { mutableStateOf(LinkStats()) }
        LaunchedEffect(Unit) {
            while (true) {
                stats = client?.stats ?: LinkStats()
                if (SystemClock.elapsedRealtime() - lastTouch > SCREEN_ON_MS) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                delay(500)
            }
        }
        BackHandler { screen = Screen.MENU }
        AndroidView(::padView, Modifier.fillMaxSize())
        Column(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("☰", fontSize = 14.sp, color = Color.Gray)
            Text(
                when {
                    stats.connected -> "%.0f ms ±%.0f".format(stats.rttMs, stats.jitterMs)
                    !networkUp && route == Route.WIFI -> "Waiting for Wi-Fi"
                    !networkUp -> "Phone not connected"
                    else -> "Looking for $computer"
                },
                fontSize = 12.sp,
                color = if (stats.connected) Color(0xFF7BC67E) else Color(0xFFE0A050),
            )
        }
    }

    @Composable
    private fun MenuScreen() {
        BackHandler { screen = Screen.PAD }
        TopList {
            item { ListHeader { Text(computer ?: "") } }
            item { Choice("Back to trackpad") { screen = Screen.PAD } }
            item {
                Choice(route.label, "Tap to switch route") {
                    route = if (route == Route.WIFI) Route.PHONE else Route.WIFI
                    prefs.edit().putString("route", route.name).apply()
                    restart()
                }
            }
            item { Text("Double-tap time: $doubleTapMs ms", fontSize = 12.sp) }
            item {
                InlineSlider(
                    value = doubleTapMs,
                    onValueChange = {
                        doubleTapMs = it
                        prefs.edit().putInt("doubleTapMs", it).apply()
                    },
                    valueProgression = 60..500 step 10,
                    segmented = false,
                    decreaseIcon = { Icon(InlineSliderDefaults.Decrease, "Shorter") },
                    increaseIcon = { Icon(InlineSliderDefaults.Increase, "Longer") },
                )
            }
            item { Choice("Pair again") { found = emptyMap(); screen = Screen.FIND; restart() } }
            item { Choice("Close app") { finish() } }
        }
    }

    @Composable
    private fun FindScreen() {
        var typed by remember { mutableStateOf("") }
        BackHandler { if (computer != null) { screen = Screen.PAD; restart() } else finish() }
        TopList {
            item { ListHeader { Text("Choose computer") } }
            item {
                Text(
                    message ?: if (!networkUp) "Waiting for Wi-Fi" else if (found.isEmpty()) "Searching…" else "Run the pair command first",
                    Modifier.padding(horizontal = 16.dp), fontSize = 12.sp, textAlign = TextAlign.Center,
                )
            }
            found.forEach { (name, host) -> item { Choice(name, host) { startPairing(host) } } }
            item { Text("or type its IP address", fontSize = 12.sp, color = Color.Gray) }
            item {
                BasicTextField(
                    typed, { typed = it.trim() },
                    Modifier.fillMaxWidth(0.8f).background(Color(0xFF303030), RoundedCornerShape(16.dp)).padding(12.dp),
                    singleLine = true,
                    textStyle = TextStyle(Color.White, 14.sp, textAlign = TextAlign.Center),
                    cursorBrush = SolidColor(Color.White),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { if (typed.isNotEmpty()) startPairing(typed) }),
                )
            }
            if (typed.isNotEmpty()) item { Choice("Connect", typed) { startPairing(typed) } }
            if (computer != null) item { Choice("Cancel") { screen = Screen.PAD; restart() } }
        }
    }

    @Composable
    private fun CodeScreen() {
        val code = pairing?.code ?: ""
        BackHandler { cancelPairing() }
        Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
            Text(code.take(3) + " " + code.drop(3), fontSize = 32.sp)
            Text(
                if (confirming) "Now answer on the computer" else "Same code on the computer?",
                Modifier.padding(8.dp), fontSize = 12.sp, textAlign = TextAlign.Center,
            )
            if (!confirming) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button({ cancelPairing() }, colors = ButtonDefaults.secondaryButtonColors()) { Text("No") }
                    Button({ confirmPairing() }) { Text("Yes") }
                }
            }
        }
    }

    /** A list that opens with its heading on screen. */
    @Composable
    private fun TopList(content: ScalingLazyListScope.() -> Unit) = ScalingLazyColumn(
        Modifier.fillMaxSize(),
        state = rememberScalingLazyListState(initialCenterItemIndex = 0),
        autoCentering = AutoCenteringParams(itemIndex = 0),
        content = content,
    )

    @Composable
    private fun Choice(label: String, detail: String? = null, onClick: () -> Unit) = Chip(
        onClick = onClick,
        label = { Text(label, maxLines = 1) },
        secondaryLabel = detail?.let { { Text(it, maxLines = 1) } },
        colors = ChipDefaults.secondaryChipColors(),
        modifier = Modifier.fillMaxWidth(),
    )

    private companion object {
        const val MENU_ZONE = 0.22f
        const val SCREEN_ON_MS = 120_000L

        /** Wheel units (120 = one notch) per unit of crown rotation. Tune on a real watch. */
        const val CROWN_GAIN = 120f
    }
}
