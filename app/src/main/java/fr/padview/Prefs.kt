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
     * Un raccourci = une suite de clics (positions en fraction de l'écran, 0..1).
     * Ex. : ouvrir le menu des timeframes puis choisir « 5m ».
     */
    fun macro(name: String): List<Pair<Float, Float>>? {
        val s = sp.getString("macro_$name", null)
        if (s != null) {
            val pts = s.split(';').mapNotNull { p ->
                val xy = p.split(',')
                if (xy.size != 2) null
                else {
                    val x = xy[0].toFloatOrNull(); val y = xy[1].toFloatOrNull()
                    if (x == null || y == null) null else x to y
                }
            }
            return pts.ifEmpty { null }
        }
        // Compatibilité avec les raccourcis d'un seul clic des versions précédentes
        if (sp.contains("slot_${name}_x")) {
            return listOf(sp.getFloat("slot_${name}_x", 0.5f) to sp.getFloat("slot_${name}_y", 0.5f))
        }
        return null
    }

    fun saveMacro(name: String, pts: List<Pair<Float, Float>>) {
        val s = pts.joinToString(";") { "${it.first},${it.second}" }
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
