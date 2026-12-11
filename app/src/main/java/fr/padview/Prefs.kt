package fr.padview

import android.content.Context
import android.content.SharedPreferences

/** Réglages stockés uniquement sur l'appareil. */
class Prefs(context: Context) {
    val sp: SharedPreferences =
        context.getSharedPreferences("padview", Context.MODE_PRIVATE)

    var cursorSpeed: Int
        get() = sp.getInt("cursor_speed", 5)
        set(v) = sp.edit().putInt("cursor_speed", v).apply()

    var dpadSpeed: Int
        get() = sp.getInt("dpad_speed", 4)
        set(v) = sp.edit().putInt("dpad_speed", v).apply()

    var panSpeed: Int
        get() = sp.getInt("pan_speed", 5)
        set(v) = sp.edit().putInt("pan_speed", v).apply()

    var zoomStrength: Int
        get() = sp.getInt("zoom_strength", 5)
        set(v) = sp.edit().putInt("zoom_strength", v).apply()

    /** Délai entre deux clics d'un raccourci (laisse le temps aux menus de s'ouvrir). */
    var macroDelay: Int
        get() = sp.getInt("macro_delay", 5)
        set(v) = sp.edit().putInt("macro_delay", v).apply()

    var invertPan: Boolean
        get() = sp.getBoolean("invert_pan", false)
        set(v) = sp.edit().putBoolean("invert_pan", v).apply()

    var allApps: Boolean
        get() = sp.getBoolean("all_apps", false)
        set(v) = sp.edit().putBoolean("all_apps", v).apply()

    /**
     * Un raccourci = une suite d'étapes : clics et défilements.
     * Positions en fraction de l'écran (0..1).
     * Ex. : ouvrir le menu des timeframes, faire défiler la liste, choisir « 5m ».
     */
    fun macro(name: String): List<Step>? {
        val s = sp.getString("macro_$name", null)
        if (s != null) {
            val steps = s.split(';').mapNotNull { part ->
                val v = part.split(',').mapNotNull { it.toFloatOrNull() }
                when (v.size) {
                    2 -> Step(v[0], v[1])
                    4 -> Step(v[0], v[1], v[2], v[3])
                    else -> null
                }
            }
            return steps.ifEmpty { null }
        }
        // Compatibilité avec les raccourcis d'un seul clic des versions précédentes
        if (sp.contains("slot_${name}_x")) {
            return listOf(Step(sp.getFloat("slot_${name}_x", 0.5f), sp.getFloat("slot_${name}_y", 0.5f)))
        }
        return null
    }

    fun saveMacro(name: String, steps: List<Step>) {
        val s = steps.joinToString(";") {
            if (it.isSwipe) "${it.x},${it.y},${it.x2},${it.y2}" else "${it.x},${it.y}"
        }
        sp.edit().putString("macro_$name", s)
            .remove("slot_${name}_x").remove("slot_${name}_y").apply()
    }

    fun clearSlots() {
        val e = sp.edit()
        for (k in sp.all.keys) {
            if (k.startsWith("macro_") || k.startsWith("slot_")) e.remove(k)
        }
        e.apply()
    }

    fun savedSlotCount() = SLOTS.count { macro(it) != null }

    companion object {
        const val TRADINGVIEW = "com.tradingview.tradingviewapp"
        /** X, Y + 8 timeframes (L1 + A/B/X/Y = TF1-4, R1 + A/B/X/Y = TF5-8). */
        val SLOTS = listOf("X", "Y", "TF1", "TF2", "TF3", "TF4", "TF5", "TF6", "TF7", "TF8")
        val TIMEFRAMES = SLOTS.filter { it.startsWith("TF") }
    }
}

/** Une étape de raccourci : un clic (x, y) ou un défilement de (x, y) vers (x2, y2). */
data class Step(val x: Float, val y: Float, val x2: Float = -1f, val y2: Float = -1f) {
    val isSwipe get() = x2 >= 0f
}
