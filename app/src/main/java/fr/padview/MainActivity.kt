package fr.padview

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

/** Écran de réglages : activation, vitesses, raccourcis et aide. */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var slots: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        fun header(t: String) = TextView(this).apply {
            text = t; textSize = 18f; setTypeface(typeface, Typeface.BOLD)
            setPadding(0, pad, 0, pad / 3)
        }.also { root.addView(it) }

        fun text(t: String) = TextView(this).apply {
            text = t; textSize = 15f
        }.also { root.addView(it) }

        fun button(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t; isAllCaps = false; setOnClickListener { onClick() }
        }.also { root.addView(it) }

        fun slider(label: String, value: Int, onChange: (Int) -> Unit) {
            val tv = text("$label : $value")
            SeekBar(this).apply {
                max = 9; progress = value - 1
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                        tv.text = "$label : ${p + 1}"; onChange(p + 1)
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }.also { root.addView(it) }
        }

        TextView(this).apply {
            text = "PadView"; textSize = 26f; setTypeface(typeface, Typeface.BOLD)
        }.also { root.addView(it) }
        text("Ta manette pour TradingView. Aucune connexion Internet, aucune donnée collectée.")

        header("1. Activation")
        status = text("")
        button("Ouvrir les réglages d'accessibilité") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        text("Dans Accessibilité → Applications téléchargées → PadView → activer. Si c'est grisé : Infos de l'appli → ⋮ → « Autoriser les paramètres restreints ».")
        button("Lancer TradingView") {
            val i = packageManager.getLaunchIntentForPackage(Prefs.TRADINGVIEW)
            if (i != null) startActivity(i)
            else Toast.makeText(this, "TradingView n'est pas installé", Toast.LENGTH_SHORT).show()
        }

        header("2. Commandes (DualSense)")
        text(
            """
            Joystick gauche : déplacer le graphique
            Joystick droit : déplacer le curseur
            R2 / L2 : zoom avant / arrière
            Croix ✕ : toucher sous le curseur
            Carré ▢ (maintenu) : doigt posé — réticule, dessin, glisser
            Triangle △ : double-toucher
            Rond ○ : retour
            L3 : curseur précis / rapide
            R3 : recentrer le curseur
            Options : pause (pour taper au clavier)
            L1, R1, croix directionnelle : raccourcis
            """.trimIndent()
        )

        header("3. Raccourcis")
        text("Place le curseur sur un bouton de TradingView (unité de temps, liste d'actifs, indicateurs…), maintiens Create et appuie sur L1, R1 ou une direction de la croix. Ensuite, ce bouton touche directement cet endroit.")
        slots = text("")
        button("Effacer tous les raccourcis") {
            prefs.clearSlots(); refresh()
            Toast.makeText(this, "Raccourcis effacés", Toast.LENGTH_SHORT).show()
        }

        header("4. Réglages")
        slider("Vitesse du curseur", prefs.cursorSpeed) { prefs.cursorSpeed = it }
        slider("Vitesse de défilement", prefs.panSpeed) { prefs.panSpeed = it }
        slider("Force du zoom", prefs.zoomStrength) { prefs.zoomStrength = it }
        CheckBox(this).apply {
            text = "Inverser le sens du défilement"; isChecked = prefs.invertPan
            setOnCheckedChangeListener { _, c -> prefs.invertPan = c }
        }.also { root.addView(it) }
        CheckBox(this).apply {
            text = "Fonctionner dans toutes les applis (pas seulement TradingView)"
            isChecked = prefs.allApps
            setOnCheckedChangeListener { _, c -> prefs.allApps = c }
        }.also { root.addView(it) }

        root.addView(View(this).apply { minimumHeight = pad * 2 })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val on = serviceEnabled()
        status.text = if (on) "✅ Service activé" else "❌ Service désactivé"
        slots.text = "Raccourcis enregistrés : ${prefs.savedSlotCount()} / ${Prefs.SLOTS.size}"
    }

    private fun serviceEnabled(): Boolean {
        val list = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val me = ComponentName(this, PadService::class.java)
        return list.split(':').any {
            ComponentName.unflattenFromString(it) == me
        }
    }
}
