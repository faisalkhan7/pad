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
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Service d'accessibilité qui transforme la manette en gestes tactiles.
 *
 * Commandes :
 *  - Joystick gauche : curseur (rapide) — Croix directionnelle : curseur lent (précision)
 *  - Joystick droit : déplacer le graphique — R2 / L2 : zoom
 *  - A : clic (maintenu = glisser / dessiner) — B : retour
 *  - X, Y : raccourcis
 *  - L1 / R1 (appui court) : timeframe précédent / suivant
 *  - L1 maintenu + A/B/X/Y : timeframes 1 à 4 — R1 maintenu + A/B/X/Y : timeframes 5 à 8
 *  - Select : enregistrer un raccourci (clics avec A, puis le bouton à programmer)
 *  - Start : pause — R3 : recentrer — L3 : curseur précis / rapide
 */
class PadService : AccessibilityService() {

    companion object {
        /** Vrai tant que le service tourne réellement (lu par l'écran de réglages). */
        @Volatile var running = false
    }

    private enum class Mode { NONE, PAN, HOLD }

    private class Job(val at: Long, val make: () -> GestureDescription)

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
    private var lastFocusCheck = 0L
    private var startDownAt = 0L
    private val startLongPress = Runnable {
        startDownAt = 0L
        hardReset()
    }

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
    private var keyUp = false; private var keyDown = false
    private var keyLeft = false; private var keyRight = false
    private var prevDx = 0; private var prevDy = 0
    private var l2Key = false; private var r2Key = false
    private var l1Held = false; private var r1Held = false
    private var l1Combo = false; private var r1Combo = false
    private var holdKey = false

    // Enregistrement de raccourci
    private var recording = false
    private val recorded = mutableListOf<Step>()
    private var recStartX = 0f; private var recStartY = 0f
    private var panStartX = 0f; private var panStartY = 0f
    private var macroStroke: GestureDescription.StrokeDescription? = null

    // Timeframes
    private var tfIndex = -1

    // Gestes
    private var inFlight = false
    private var fingerDown = false
    private var fingerMode = Mode.NONE
    private var fingerStroke: GestureDescription.StrokeDescription? = null
    private var fx = 0f; private var fy = 0f
    private var panTx = 0f; private var panTy = 0f
    private var nudge = 1f
    private val queue = ArrayDeque<Job>()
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
        running = true
        lastTick = SystemClock.uptimeMillis()
        handler.post(tick)
        updateState()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        running = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        running = false
        handler.removeCallbacksAndMessages(null)
        removeOverlays()
        super.onDestroy()
    }

    private fun removeOverlays() {
        try { cursorView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { inputView?.let { wm.removeView(it) } } catch (_: Exception) {}
        cursorView = null; cursorLp = null; inputView = null; inputLp = null
    }

    /** Remet tout à zéro sans réinstaller (Start maintenu 2 secondes). */
    private fun hardReset() {
        removeOverlays()
        resetFinger()
        inFlight = false
        resetPad()
        stopRecording()
        paused = false
        inTarget = true
        val (w, h) = screen()
        cx = w / 2f; cy = h / 2f
        try { addOverlays() } catch (_: Exception) {}
        updateState()
        toast("PadView réinitialisé")
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try { handleWindowEvent(event) } catch (_: Exception) {}
    }

    private val activityCache = HashMap<String, Boolean>()

    /**
     * Ne compte que les vrais changements d'appli (une Activity au premier plan).
     * Les popups, notifications flottantes, barres d'outils de jeu HyperOS, etc.
     * ne font plus disparaître le curseur.
     */
    private fun isActivity(pkg: String, cls: String?): Boolean {
        if (cls.isNullOrEmpty()) return false
        val key = "$pkg/$cls"
        return activityCache.getOrPut(key) {
            try {
                packageManager.getActivityInfo(android.content.ComponentName(pkg, cls), 0)
                true
            } catch (_: Exception) { false }
        }
    }

    private fun handleWindowEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName || pkg == "com.android.systemui" || pkg in imePackages) return
        // Tout événement venant de TradingView le rend actif ; pour quitter, il faut une vraie autre appli.
        if (pkg != Prefs.TRADINGVIEW && !isActivity(pkg, event.className?.toString())) return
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

    /** Si une autre fenêtre a pris le focus manette, on le reprend (vérifié chaque seconde). */
    private fun refocus() {
        val v = inputView ?: return
        val lp = inputLp ?: return
        if (v.hasWindowFocus()) return
        try {
            lp.flags = inputFlags(focusable = false)
            wm.updateViewLayout(v, lp)
            lp.flags = inputFlags(focusable = true)
            wm.updateViewLayout(v, lp)
        } catch (_: Exception) {}
        v.requestFocus()
    }

    private fun resetPad() {
        lx = 0f; ly = 0f; rx = 0f; ry = 0f; lt = 0f; rt = 0f
        hatX = 0; hatY = 0
        keyUp = false; keyDown = false; keyLeft = false; keyRight = false
        l2Key = false; r2Key = false
        l1Held = false; r1Held = false; l1Combo = false; r1Combo = false
        holdKey = false
        cursorView?.setPressedState(false)
        queue.clear()
    }

    // ------------------------------------------------------------------ boutons

    override fun onKeyEvent(event: KeyEvent): Boolean {
        return try { handleKey(event) } catch (_: Exception) { false }
    }

    private fun handleKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (!isPadKey(event)) return false
        if (!connected || !inScope()) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        val first = down && event.repeatCount == 0

        if (code == KeyEvent.KEYCODE_BUTTON_START) {
            if (first) {
                startDownAt = SystemClock.uptimeMillis()
                handler.postDelayed(startLongPress, 2000)
            } else if (!down) {
                handler.removeCallbacks(startLongPress)
                if (startDownAt != 0L) togglePause()
                startDownAt = 0L
            }
            return true
        }
        if (paused) return false

        // L1 / R1 maintenus + A/B/X/Y = timeframe direct
        val face = code == KeyEvent.KEYCODE_BUTTON_A || code == KeyEvent.KEYCODE_BUTTON_B ||
            code == KeyEvent.KEYCODE_BUTTON_X || code == KeyEvent.KEYCODE_BUTTON_Y
        if (face && (l1Held || r1Held)) {
            if (first) {
                val n = when (code) {
                    KeyEvent.KEYCODE_BUTTON_A -> 1
                    KeyEvent.KEYCODE_BUTTON_B -> 2
                    KeyEvent.KEYCODE_BUTTON_X -> 3
                    else -> 4
                }
                val tf = if (l1Held) { l1Combo = true; n } else { r1Combo = true; n + 4 }
                slotPress("TF$tf")
            }
            return true
        }

        when (code) {
            // A : clic. Maintenu + curseur = glisser / dessiner.
            KeyEvent.KEYCODE_BUTTON_A -> {
                if (down != holdKey) {
                    holdKey = down
                    cursorView?.setPressedState(down)
                    if (recording) {
                        if (down) { recStartX = cx; recStartY = cy }
                        else recordStep(recStartX, recStartY, cx, cy)
                    }
                    if (!down && !fingerDown) enqueue(0) { tap(cx, cy) }
                }
            }
            KeyEvent.KEYCODE_BUTTON_B -> if (first) performGlobalAction(GLOBAL_ACTION_BACK)
            KeyEvent.KEYCODE_BUTTON_X -> if (first) slotPress("X")
            KeyEvent.KEYCODE_BUTTON_Y -> if (first) slotPress("Y")
            KeyEvent.KEYCODE_BUTTON_L2 -> l2Key = down
            KeyEvent.KEYCODE_BUTTON_R2 -> r2Key = down
            KeyEvent.KEYCODE_BUTTON_L1 -> {
                if (first) { l1Held = true; l1Combo = false }
                else if (!down) {
                    l1Held = false
                    if (!l1Combo) cycleTimeframe(-1)
                }
            }
            KeyEvent.KEYCODE_BUTTON_R1 -> {
                if (first) { r1Held = true; r1Combo = false }
                else if (!down) {
                    r1Held = false
                    if (!r1Combo) cycleTimeframe(+1)
                }
            }
            KeyEvent.KEYCODE_BUTTON_SELECT -> if (first) toggleRecording()
            KeyEvent.KEYCODE_BUTTON_THUMBR -> if (first) centerCursor()
            KeyEvent.KEYCODE_BUTTON_THUMBL -> if (first) toggleFine()
            KeyEvent.KEYCODE_DPAD_UP -> keyUp = down
            KeyEvent.KEYCODE_DPAD_DOWN -> keyDown = down
            KeyEvent.KEYCODE_DPAD_LEFT -> keyLeft = down
            KeyEvent.KEYCODE_DPAD_RIGHT -> keyRight = down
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

    private fun label(name: String) = if (name.startsWith("TF")) "Timeframe ${name.drop(2)}" else "Raccourci $name"

    /** Joue un raccourci, ou l'enregistre si on est en mode enregistrement. */
    private fun slotPress(name: String) {
        if (recording) {
            if (recorded.isEmpty()) {
                toast("Fais d'abord au moins un clic avec A (ou un défilement), puis appuie sur le bouton à programmer")
                return
            }
            prefs.saveMacro(name, recorded.toList())
            toast("${label(name)} enregistré (${recorded.size} étape${if (recorded.size > 1) "s" else ""})")
            stopRecording()
            return
        }
        val pts = prefs.macro(name)
        if (pts == null) {
            toast("${label(name)} vide : appuie sur Select pour l'enregistrer")
            return
        }
        playMacro(pts)
        if (name.startsWith("TF")) tfIndex = Prefs.TIMEFRAMES.indexOf(name)
    }

    /** Enregistre un clic, ou un défilement si le doigt a bougé de plus de 2 % de l'écran. */
    private fun recordStep(x1: Float, y1: Float, x2: Float, y2: Float, scrollOnly: Boolean = false) {
        val (w, h) = screen()
        val moved = abs(x2 - x1) > w * 0.02f || abs(y2 - y1) > h * 0.02f
        if (moved) {
            recorded.add(Step(x1 / w, y1 / h, x2 / w, y2 / h))
            toast("Étape ${recorded.size} : défilement enregistré")
        } else if (!scrollOnly) {
            recorded.add(Step(x1 / w, y1 / h))
            toast("Étape ${recorded.size} : clic enregistré — continue ou appuie sur le bouton à programmer")
        }
    }

    /**
     * Rejoue les étapes dans l'ordre. Un défilement est rejoué lentement puis le
     * doigt reste posé un instant avant d'être relevé : la liste ne « glisse » pas
     * plus loin et s'arrête au même endroit qu'à l'enregistrement.
     */
    private fun playMacro(steps: List<Step>) {
        val (w, h) = screen()
        val delay = 150L + prefs.macroDelay * 70L
        var t = 0L
        for (st in steps) {
            if (!st.isSwipe) {
                val x = st.x * w; val y = st.y * h
                enqueue(t) { tap(x, y) }
                t += delay
            } else {
                val x1 = st.x * w; val y1 = st.y * h
                val x2 = st.x2 * w; val y2 = st.y2 * h
                enqueue(t) {
                    val p = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
                    val s = GestureDescription.StrokeDescription(p, 0, 450, true)
                    macroStroke = s
                    GestureDescription.Builder().addStroke(s).build()
                }
                enqueue(t) {
                    val p = Path().apply { moveTo(x2, y2); lineTo(x2 + 1f, y2) }
                    val s = macroStroke!!.continueStroke(p, 0, 200, false)
                    macroStroke = null
                    GestureDescription.Builder().addStroke(s).build()
                }
                t += 450 + 200 + delay + 250
            }
        }
    }

    /** L1 / R1 : passe au timeframe enregistré précédent / suivant (en boucle). */
    private fun cycleTimeframe(dir: Int) {
        if (recording) { toast("Maintiens L1 ou R1 et appuie sur A/B/X/Y pour enregistrer un timeframe"); return }
        val saved = Prefs.TIMEFRAMES.indices.filter { prefs.macro(Prefs.TIMEFRAMES[it]) != null }
        if (saved.isEmpty()) {
            toast("Aucun timeframe : Select, clics avec A, puis L1 + A pour le timeframe 1")
            return
        }
        val pos = saved.indexOf(tfIndex)
        val next = if (pos < 0) {
            if (dir > 0) saved.first() else saved.last()
        } else saved[(pos + dir + saved.size) % saved.size]
        tfIndex = next
        val name = Prefs.TIMEFRAMES[next]
        playMacro(prefs.macro(name)!!)
        toast("TF ${next + 1}")
    }

    private fun toggleRecording() {
        if (recording) {
            stopRecording()
            toast("Enregistrement annulé")
        } else {
            recording = true
            recorded.clear()
            cursorView?.setRecording(true)
            toast("● Enregistrement : clics avec A, défilement avec le joystick droit ou A maintenu. Puis appuie sur X, Y ou L1/R1 + A/B/X/Y. Select pour annuler.")
        }
    }

    private fun stopRecording() {
        recording = false
        recorded.clear()
        cursorView?.setRecording(false)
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
        return try { readJoystick(e) } catch (_: Exception) { false }
    }

    private fun readJoystick(e: MotionEvent): Boolean {
        if (!active()) return false
        val dev = e.device
        fun has(axis: Int) = dev?.getMotionRange(axis, e.source) != null

        lx = e.getAxisValue(MotionEvent.AXIS_X)
        ly = e.getAxisValue(MotionEvent.AXIS_Y)
        rx = if (has(MotionEvent.AXIS_Z)) e.getAxisValue(MotionEvent.AXIS_Z) else e.getAxisValue(MotionEvent.AXIS_RX)
        ry = if (has(MotionEvent.AXIS_RZ)) e.getAxisValue(MotionEvent.AXIS_RZ) else e.getAxisValue(MotionEvent.AXIS_RY)
        lt = max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE))
        rt = max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS))
        // Croix directionnelle sous forme d'axes "hat" : on garde l'état (maintenu ou non).
        hatX = e.getAxisValue(MotionEvent.AXIS_HAT_X).roundToInt()
        hatY = e.getAxisValue(MotionEvent.AXIS_HAT_Y).roundToInt()
        return true
    }

    private fun dz(v: Float): Float {
        val d = 0.10f
        return if (abs(v) < d) 0f else sign(v) * (abs(v) - d) / (1f - d)
    }

    /** Courbe de réponse : plus réactive qu'avant (exposant 1,5 au lieu de 2). */
    private fun curve(v: Float) = sign(v) * abs(v).pow(1.5f)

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
        if (now - lastFocusCheck > 1000) {
            lastFocusCheck = now
            val cv = cursorView; val iv = inputView
            if (cv == null || iv == null || !cv.isAttachedToWindow || !iv.isAttachedToWindow) {
                // Une fenêtre de PadView a été retirée par le système : on la recrée.
                removeOverlays()
                try { addOverlays() } catch (_: Exception) {}
                updateState()
            }
            if (cursorView?.visibility != View.VISIBLE) cursorView?.visibility = View.VISIBLE
            refocus()
        }
        val (w, h) = screen()
        var moved = false

        // 1. Curseur rapide (joystick gauche)
        val ax = dz(lx); val ay = dz(ly)
        if (ax != 0f || ay != 0f) {
            val speed = (700f + prefs.cursorSpeed * 350f) * (if (fine) 0.3f else 1f)
            cx += curve(ax) * speed * dt
            cy += curve(ay) * speed * dt
            moved = true
        }

        // 2. Curseur lent (croix directionnelle) pour la précision
        val dx = (hatX + (if (keyRight) 1 else 0) - (if (keyLeft) 1 else 0)).coerceIn(-1, 1)
        val dy = (hatY + (if (keyDown) 1 else 0) - (if (keyUp) 1 else 0)).coerceIn(-1, 1)
        if (dx != 0 || dy != 0) {
            // Premier appui : petit pas de 2 px ; maintenu : déplacement lent et régulier
            if (dx != prevDx || dy != prevDy) { cx += dx * 2f; cy += dy * 2f }
            val slow = 25f + prefs.dpadSpeed * 25f
            cx += dx * slow * dt
            cy += dy * slow * dt
            moved = true
        }
        prevDx = dx; prevDy = dy

        if (moved) {
            cx = cx.coerceIn(0f, w - 1f)
            cy = cy.coerceIn(0f, h - 1f)
            moveCursorView()
        }

        // 3. Défilement du graphique (joystick droit)
        val px = dz(rx); val py = dz(ry)
        val panning = px != 0f || py != 0f
        if (panning && fingerDown && fingerMode == Mode.PAN) {
            val s = (if (prefs.invertPan) 1f else -1f) * (400f + prefs.panSpeed * 300f) * dt
            panTx += curve(px) * s
            panTy += curve(py) * s
        }

        val wanted = when {
            holdKey -> Mode.HOLD
            panning -> Mode.PAN
            else -> Mode.NONE
        }

        if (inFlight) return

        // 4. Clics et raccourcis en priorité
        if (queue.isNotEmpty()) {
            if (fingerDown) { endFinger(); return }
            if (now >= queue.first().at) dispatch(queue.removeFirst().make(), false)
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
                    endFinger()
                } else {
                    moveFinger(Mode.PAN, panTx, panTy)
                }
            }
            Mode.NONE -> {
                if (fingerDown) { endFinger(); return }
                // 5. Zoom (gâchettes)
                val zin = max(rt, if (r2Key) 1f else 0f)
                val zout = max(lt, if (l2Key) 1f else 0f)
                if (zin > 0.2f) dispatch(pinch(w, h, true, zin), false)
                else if (zout > 0.2f) dispatch(pinch(w, h, false, zout), false)
            }
        }
    }

    private fun enqueue(delayMs: Long, make: () -> GestureDescription) {
        queue.add(Job(SystemClock.uptimeMillis() + delayMs, make))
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

    private fun moveFinger(mode: Mode, tx: Float, ty: Float) {
        val prev = fingerStroke
        if (!fingerDown || prev == null) {
            val p = Path().apply { moveTo(tx, ty); lineTo(tx + 1f, ty) }
            val s = GestureDescription.StrokeDescription(p, 0, 40, true)
            fx = tx + 1f; fy = ty
            panStartX = tx; panStartY = ty
            fingerStroke = s; fingerDown = true; fingerMode = mode
            dispatch(GestureDescription.Builder().addStroke(s).build(), true)
            return
        }
        var nx = tx; val ny = ty
        if (abs(nx - fx) < 1f && abs(ny - fy) < 1f) {
            nudge = -nudge
            nx = fx + nudge
        }
        val p = Path().apply { moveTo(fx, fy); lineTo(nx, ny) }
        val s = prev.continueStroke(p, 0, 32, true)
        fx = nx; fy = ny
        fingerStroke = s
        dispatch(GestureDescription.Builder().addStroke(s).build(), true)
    }

    private fun endFinger() {
        val prev = fingerStroke
        if (!fingerDown || prev == null) { resetFinger(); return }
        if (recording && fingerMode == Mode.PAN) recordStep(panStartX, panStartY, fx, fy, scrollOnly = true)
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

    private var lastToast: Toast? = null
    private fun toast(msg: String) {
        handler.post {
            lastToast?.cancel()
            lastToast = Toast.makeText(this, msg, Toast.LENGTH_SHORT).also { it.show() }
        }
    }

    // ------------------------------------------------------------------ vues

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

    /** Curseur rond : bleu normalement, rouge pendant l'enregistrement d'un raccourci. */
    private class CursorView(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private var pressed = false
        private var rec = false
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

        fun setRecording(r: Boolean) {
            if (r != rec) {
                rec = r
                ring.color = if (r) 0xFFFF3B30.toInt() else 0xFFFFFFFF.toInt()
                dot.color = if (r) 0xFFFF3B30.toInt() else 0xFF2962FF.toInt()
                invalidate()
            }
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
