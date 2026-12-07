package fr.padview

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Service d'accessibilité qui transforme la manette en gestes tactiles.
 *
 * - Boutons : reçus via onKeyEvent (filtre de touches d'accessibilité).
 * - Joysticks / gâchettes / croix directionnelle (axes) : reçus par une
 *   minuscule fenêtre invisible qui prend le focus clavier/manette.
 * - Gestes : injectés avec dispatchGesture (taps, glisser continu, pincer).
 */
class PadService : AccessibilityService() {

    private enum class Mode { NONE, PAN, HOLD }

    private lateinit var prefs: Prefs
    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var cursorView: CursorView? = null
    private var cursorLp: WindowManager.LayoutParams? = null
    private var inputView: InputView? = null
    private var inputLp: WindowManager.LayoutParams? = null
    private var imePackages: Set<String> = emptySet()

    // État général
    private var paused = false
    private var inTarget = false
    private var connected = false

    // Curseur virtuel (coordonnées écran)
    private var cx = 0f
    private var cy = 0f
    private var fine = false
    private val cursorSizePx get() = (resources.displayMetrics.density * 44).roundToInt()

    // État de la manette
    private var lx = 0f; private var ly = 0f
    private var rx = 0f; private var ry = 0f
    private var lt = 0f; private var rt = 0f
    private var hatX = 0; private var hatY = 0
    private var l2Key = false; private var r2Key = false
    private var l1Held = false; private var r1Held = false
    private var holdKey = false
    private var createHeld = false

    // Gestes
    private var inFlight = false
    private var fingerDown = false
    private var fingerMode = Mode.NONE
    private var fingerStroke: GestureDescription.StrokeDescription? = null
    private var fx = 0f; private var fy = 0f
    private var panTx = 0f; private var panTy = 0f
    private var nudge = 1f
    private val queue = ArrayDeque<() -> GestureDescription>()
    private var lastTick = 0L

    // ------------------------------------------------------------------ cycle de vie

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = Prefs(this)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        imePackages = try {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .inputMethodList.map { it.packageName }.toSet()
        } catch (_: Exception) { emptySet() }

        val (w, h) = screen()
        cx = w / 2f; cy = h / 2f
        addOverlays()
        connected = true
        lastTick = SystemClock.uptimeMillis()
        handler.post(tick)
        updateState()
    }

    override fun onDestroy() {
        connected = false
        handler.removeCallbacksAndMessages(null)
        try { cursorView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { inputView?.let { wm.removeView(it) } } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // On ignore nos propres fenêtres, la barre système et les claviers.
        if (pkg == packageName || pkg == "com.android.systemui" || pkg in imePackages) return
        val now = pkg == Prefs.TRADINGVIEW
        if (now != inTarget) {
            inTarget = now
            updateState()
        }
    }

    private fun inScope() = inTarget || prefs.allApps
    private fun active() = connected && !paused && inScope()

    // ------------------------------------------------------------------ fenêtres

    @SuppressLint("RtlHardcoded")
    private fun addOverlays() {
        val size = cursorSizePx
        val cv = CursorView(this)
        val clp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = (cx - size / 2).toInt(); y = (cy - size / 2).toInt()
            fitScreen(this)
        }
        wm.addView(cv, clp)
        cursorView = cv; cursorLp = clp

        val iv = InputView(this) { onJoystick(it) }
        val ilp = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            inputFlags(focusable = false),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = 0; y = 0
        }
        wm.addView(iv, ilp)
        inputView = iv; inputLp = ilp
    }

    private fun fitScreen(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= 30) {
            lp.fitInsetsTypes = 0
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun inputFlags(focusable: Boolean): Int {
        var f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!focusable) f = f or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        return f
    }

    /** Affiche/masque le curseur et donne/retire le focus manette selon le contexte. */
    private fun updateState() {
        if (!connected) return
        val a = active()
        cursorView?.visibility = if (a) View.VISIBLE else View.GONE
        inputLp?.let { lp ->
            val wanted = inputFlags(focusable = a)
            if (lp.flags != wanted) {
                lp.flags = wanted
                try { wm.updateViewLayout(inputView, lp) } catch (_: Exception) {}
            }
        }
        if (a) inputView?.requestFocus() else resetPad()
    }

    private fun resetPad() {
        lx = 0f; ly = 0f; rx = 0f; ry = 0f; lt = 0f; rt = 0f
        hatX = 0; hatY = 0
        l2Key = false; r2Key = false
        l1Held = false; r1Held = false
        holdKey = false; createHeld = false
        cursorView?.setPressedState(false)
        queue.clear()
    }

    // ------------------------------------------------------------------ boutons

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (!isPadKey(event)) return false
        if (!connected || !inScope()) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        val first = down && event.repeatCount == 0

        if (code == KeyEvent.KEYCODE_BUTTON_START) { // Start
            if (first) togglePause()
            return true
        }
        if (paused) return false

        when (code) {
            // A : clic. Maintenu + curseur = glisser / dessiner.
            KeyEvent.KEYCODE_BUTTON_A -> {
                if (down != holdKey) {
                    holdKey = down
                    cursorView?.setPressedState(down)
                    if (!down && !fingerDown) queue.add { tap(cx, cy) }
                }
            }
            KeyEvent.KEYCODE_BUTTON_B -> if (first) performGlobalAction(GLOBAL_ACTION_BACK)
            KeyEvent.KEYCODE_BUTTON_X -> if (first) slotPress("X")
            KeyEvent.KEYCODE_BUTTON_Y -> if (first) queue.add { doubleTap(cx, cy) }
            KeyEvent.KEYCODE_BUTTON_L2 -> l2Key = down
            KeyEvent.KEYCODE_BUTTON_R2 -> r2Key = down
            KeyEvent.KEYCODE_BUTTON_L1 -> l1Held = down
            KeyEvent.KEYCODE_BUTTON_R1 -> r1Held = down
            KeyEvent.KEYCODE_BUTTON_SELECT -> createHeld = down                        // Back / Select
            KeyEvent.KEYCODE_BUTTON_THUMBR -> if (first) centerCursor()                // R3
            KeyEvent.KEYCODE_BUTTON_THUMBL -> if (first) toggleFine()                  // L3
            KeyEvent.KEYCODE_DPAD_UP -> if (first) slotPress("HAUT")
            KeyEvent.KEYCODE_DPAD_DOWN -> if (first) slotPress("BAS")
            KeyEvent.KEYCODE_DPAD_LEFT -> if (first) slotPress("GAUCHE")
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (first) slotPress("DROITE")
            else -> return false
        }
        return true
    }

    private fun isPadKey(e: KeyEvent): Boolean {
        if (KeyEvent.isGamepadButton(e.keyCode)) return true
        val dpad = e.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT
        if (!dpad) return false
        val src = InputDevice.getDevice(e.deviceId)?.sources ?: return false
        return (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
    }

    private fun slotPress(name: String) {
        val (w, h) = screen()
        if (createHeld) {
            prefs.saveSlot(name, cx / w, cy / h)
            toast("Raccourci $name enregistré à la position du curseur")
            return
        }
        val s = prefs.slot(name)
        if (s == null) {
            toast("Raccourci $name vide : place le curseur, maintiens Back/Select et appuie sur $name")
            return
        }
        val x = s.first * w; val y = s.second * h
        queue.add { tap(x, y) }
    }

    private fun togglePause() {
        paused = !paused
        toast(if (paused) "PadView en pause (Start pour reprendre)" else "PadView actif")
        updateState()
    }

    private fun toggleFine() {
        fine = !fine
        toast(if (fine) "Curseur : mode précis" else "Curseur : mode rapide")
    }

    private fun centerCursor() {
        val (w, h) = screen()
        cx = w / 2f; cy = h / 2f
        moveCursorView()
    }

    // ------------------------------------------------------------------ joysticks

    private fun onJoystick(e: MotionEvent): Boolean {
        if (!active()) return false
        val dev = e.device
        fun has(axis: Int) = dev?.getMotionRange(axis, e.source) != null

        lx = e.getAxisValue(MotionEvent.AXIS_X)
        ly = e.getAxisValue(MotionEvent.AXIS_Y)
        rx = if (has(MotionEvent.AXIS_Z)) e.getAxisValue(MotionEvent.AXIS_Z) else e.getAxisValue(MotionEvent.AXIS_RX)
        ry = if (has(MotionEvent.AXIS_RZ)) e.getAxisValue(MotionEvent.AXIS_RZ) else e.getAxisValue(MotionEvent.AXIS_RY)
        lt = max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE))
        rt = max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS))

        // Croix directionnelle = axes "hat" : on détecte les appuis.
        val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X).roundToInt()
        val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y).roundToInt()
        if (hx != hatX) {
            if (hx < 0) slotPress("GAUCHE") else if (hx > 0) slotPress("DROITE")
            hatX = hx
        }
        if (hy != hatY) {
            if (hy < 0) slotPress("HAUT") else if (hy > 0) slotPress("BAS")
            hatY = hy
        }
        return true
    }

    private fun dz(v: Float): Float {
        val d = 0.15f
        return if (abs(v) < d) 0f else sign(v) * (abs(v) - d) / (1f - d)
    }

    // ------------------------------------------------------------------ boucle (~60 Hz)

    private val tick = object : Runnable {
        override fun run() {
            if (!connected) return
            try { step() } catch (_: Exception) { resetFinger() }
            handler.postDelayed(this, 16)
        }
    }

    private fun step() {
        val now = SystemClock.uptimeMillis()
        val dt = min(0.05f, (now - lastTick) / 1000f)
        lastTick = now
        if (!active()) {
            if (fingerDown && !inFlight) endFinger()
            return
        }
        val (w, h) = screen()

        // 1. Curseur (joystick GAUCHE) — courbe quadratique pour la précision
        val ax = dz(lx); val ay = dz(ly)
        if (ax != 0f || ay != 0f) {
            val speed = (300f + prefs.cursorSpeed * 180f) * (if (fine) 0.35f else 1f)
            cx = (cx + ax * abs(ax) * speed * dt).coerceIn(0f, w - 1f)
            cy = (cy + ay * abs(ay) * speed * dt).coerceIn(0f, h - 1f)
            moveCursorView()
        }

        // 2. Défilement du graphique (joystick DROIT)
        val px = dz(rx); val py = dz(ry)
        val panning = px != 0f || py != 0f
        if (panning && fingerDown && fingerMode == Mode.PAN) {
            val s = (if (prefs.invertPan) 1f else -1f) * (200f + prefs.panSpeed * 160f) * dt
            panTx += px * abs(px) * s
            panTy += py * abs(py) * s
        }

        val wanted = when {
            holdKey -> Mode.HOLD
            panning -> Mode.PAN
            else -> Mode.NONE
        }

        if (inFlight) return

        // 3. Actions ponctuelles (taps) en priorité
        if (queue.isNotEmpty()) {
            if (fingerDown) endFinger() else dispatch(queue.removeFirst().invoke(), false)
            return
        }

        when (wanted) {
            Mode.HOLD -> {
                if (fingerDown && fingerMode != Mode.HOLD) endFinger()
                else moveFinger(Mode.HOLD, cx, cy)
            }
            Mode.PAN -> {
                if (fingerDown && fingerMode != Mode.PAN) { endFinger(); return }
                if (!fingerDown) {
                    panTx = w / 2f; panTy = h / 2f
                    moveFinger(Mode.PAN, panTx, panTy)
                    return
                }
                val mx = w * 0.08f; val my = h * 0.08f
                if (panTx < mx || panTx > w - mx || panTy < my || panTy > h - my) {
                    endFinger() // le doigt arrive au bord : on relève et on recommence au centre
                } else {
                    moveFinger(Mode.PAN, panTx, panTy)
                }
            }
            Mode.NONE -> {
                if (fingerDown) { endFinger(); return }
                // 4. Avancer / reculer dans le temps (R1 / L1)
                if (r1Held != l1Held) {
                    dispatch(swipeTime(w, h, r1Held), false)
                    return
                }
                // 5. Zoom (gâchettes)
                val zin = max(rt, if (r2Key) 1f else 0f)
                val zout = max(lt, if (l2Key) 1f else 0f)
                if (zin > 0.2f) dispatch(pinch(w, h, true, zin), false)
                else if (zout > 0.2f) dispatch(pinch(w, h, false, zout), false)
            }
        }
    }

    // ------------------------------------------------------------------ gestes

    private fun dispatch(g: GestureDescription, finger: Boolean) {
        inFlight = true
        val ok = try {
            dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { inFlight = false }
                override fun onCancelled(d: GestureDescription?) {
                    inFlight = false
                    resetFinger()
                }
            }, handler)
        } catch (_: Exception) { false }
        if (!ok) {
            inFlight = false
            if (finger) resetFinger()
        }
    }

    private fun resetFinger() {
        fingerDown = false
        fingerStroke = null
        fingerMode = Mode.NONE
    }

    /** Pose le doigt ou le déplace vers (tx, ty), en gardant le contact. */
    private fun moveFinger(mode: Mode, tx: Float, ty: Float) {
        val prev = fingerStroke
        if (!fingerDown || prev == null) {
            val p = Path().apply { moveTo(tx, ty); lineTo(tx + 1f, ty) }
            val s = GestureDescription.StrokeDescription(p, 0, 40, true)
            fx = tx + 1f; fy = ty
            fingerStroke = s; fingerDown = true; fingerMode = mode
            dispatch(GestureDescription.Builder().addStroke(s).build(), true)
            return
        }
        var nx = tx; val ny = ty
        if (abs(nx - fx) < 1f && abs(ny - fy) < 1f) {
            // Immobile : micro-déplacement de 1 px (sous le seuil tactile) pour garder le doigt posé
            nudge = -nudge
            nx = fx + nudge
        }
        val p = Path().apply { moveTo(fx, fy); lineTo(nx, ny) }
        val s = prev.continueStroke(p, 0, 32, true)
        fx = nx; fy = ny
        fingerStroke = s
        dispatch(GestureDescription.Builder().addStroke(s).build(), true)
    }

    /** Relève le doigt. */
    private fun endFinger() {
        val prev = fingerStroke
        if (!fingerDown || prev == null) { resetFinger(); return }
        nudge = -nudge
        val p = Path().apply { moveTo(fx, fy); lineTo(fx + nudge, fy) }
        val s = prev.continueStroke(p, 0, 20, false)
        resetFinger()
        dispatch(GestureDescription.Builder().addStroke(s).build(), true)
    }

    private fun tap(x: Float, y: Float): GestureDescription {
        val p = Path().apply { moveTo(x, y); lineTo(x + 1f, y) }
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 40))
            .build()
    }

    private fun doubleTap(x: Float, y: Float): GestureDescription {
        val p1 = Path().apply { moveTo(x, y); lineTo(x + 1f, y) }
        val p2 = Path().apply { moveTo(x, y); lineTo(x + 1f, y) }
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0, 40))
            .addStroke(GestureDescription.StrokeDescription(p2, 130, 40))
            .build()
    }

    /** Pincer horizontal au centre (zoom sur l'axe du temps dans TradingView). */
    private fun pinch(w: Float, h: Float, zoomIn: Boolean, force: Float): GestureDescription {
        val c = w / 2f; val y = h / 2f
        val near = 90f
        val far = near + (40f + prefs.zoomStrength * 22f) * force.coerceIn(0.3f, 1f)
        val (a, b) = if (zoomIn) near to far else far to near
        val left = Path().apply { moveTo(c - a, y); lineTo(c - b, y) }
        val right = Path().apply { moveTo(c + a, y); lineTo(c + b, y) }
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(left, 0, 110))
            .addStroke(GestureDescription.StrokeDescription(right, 0, 110))
            .build()
    }

    /** Glissement horizontal court pour avancer (forward) ou reculer dans le temps. */
    private fun swipeTime(w: Float, h: Float, forward: Boolean): GestureDescription {
        val y = h * 0.45f
        val from = if (forward) w * 0.66f else w * 0.34f
        val to = if (forward) w * 0.44f else w * 0.56f
        val p = Path().apply { moveTo(from, y); lineTo(to, y) }
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 220))
            .build()
    }

    // ------------------------------------------------------------------ utilitaires

    private fun moveCursorView() {
        val lp = cursorLp ?: return
        val half = cursorSizePx / 2
        lp.x = cx.toInt() - half
        lp.y = cy.toInt() - half
        try { wm.updateViewLayout(cursorView, lp) } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun screen(): Pair<Float, Float> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width().toFloat() to b.height().toFloat()
        } else {
            val m = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(m)
            m.widthPixels.toFloat() to m.heightPixels.toFloat()
        }
    }

    private fun toast(msg: String) {
        handler.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    // ------------------------------------------------------------------ vues

    /** Fenêtre invisible 1×1 px qui reçoit les axes de la manette. */
    private class InputView(ctx: Context, val onMotion: (MotionEvent) -> Boolean) : View(ctx) {
        init {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun onGenericMotionEvent(event: MotionEvent): Boolean {
            if (event.isFromSource(InputDevice.SOURCE_JOYSTICK) &&
                event.action == MotionEvent.ACTION_MOVE
            ) return onMotion(event)
            return super.onGenericMotionEvent(event)
        }
    }

    /** Le curseur rond affiché par-dessus TradingView. */
    private class CursorView(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private var pressed = false
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 3f * d; color = 0xFFFFFFFF.toInt()
        }
        private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 6f * d; color = 0x99000000.toInt()
        }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2962FF.toInt() }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x552962FF }

        fun setPressedState(p: Boolean) {
            if (p != pressed) { pressed = p; invalidate() }
        }

        override fun onDraw(canvas: Canvas) {
            val c = width / 2f
            val r = c - 5f * d
            if (pressed) canvas.drawCircle(c, c, r, fill)
            canvas.drawCircle(c, c, r, shadow)
            canvas.drawCircle(c, c, r, ring)
            canvas.drawCircle(c, c, 3.5f * d, dot)
        }
    }
}
