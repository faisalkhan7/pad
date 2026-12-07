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

    var panSpeed: Int
        get() = sp.getInt("pan_speed", 5)
        set(v) = sp.edit().putInt("pan_speed", v).apply()

    var zoomStrength: Int
        get() = sp.getInt("zoom_strength", 5)
        set(v) = sp.edit().putInt("zoom_strength", v).apply()

    var invertPan: Boolean
        get() = sp.getBoolean("invert_pan", false)
        set(v) = sp.edit().putBoolean("invert_pan", v).apply()

    var allApps: Boolean
        get() = sp.getBoolean("all_apps", false)
        set(v) = sp.edit().putBoolean("all_apps", v).apply()

    /** Position enregistrée d'un raccourci, en fraction de l'écran (0..1), ou null. */
    fun slot(name: String): Pair<Float, Float>? {
        if (!sp.contains("slot_${name}_x")) return null
        return sp.getFloat("slot_${name}_x", 0.5f) to sp.getFloat("slot_${name}_y", 0.5f)
    }

    fun saveSlot(name: String, fx: Float, fy: Float) {
        sp.edit().putFloat("slot_${name}_x", fx).putFloat("slot_${name}_y", fy).apply()
    }

    fun clearSlots() {
        val e = sp.edit()
        for (n in SLOTS) {
            e.remove("slot_${n}_x"); e.remove("slot_${n}_y")
        }
        e.apply()
    }

    fun savedSlotCount() = SLOTS.count { slot(it) != null }

    companion object {
        const val TRADINGVIEW = "com.tradingview.tradingviewapp"
        val SLOTS = listOf("L1", "R1", "HAUT", "BAS", "GAUCHE", "DROITE")
    }
}
