package app.toque.ui

import android.app.Activity
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.toque.Prefs
import app.toque.ToqueApp
import app.toque.core.i18n.I18n
import app.toque.core.i18n.tr
import app.toque.core.machine.EventType
import app.toque.core.machine.JobSpec
import app.toque.core.machine.MachineEvent
import app.toque.core.machine.PauseReason
import app.toque.core.machine.SafetyPolicy
import app.toque.core.machine.Snapshot
import app.toque.core.machine.Verdict
import app.toque.recipes.LidlSync
import app.toque.recipes.SyncService
import app.toque.ui.screens.HomeScreen
import app.toque.ui.screens.RecipeScreen
import app.toque.ui.screens.SettingsScreen
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Écran d'accueil du robot (lanceur) : une seule activité, des écrans empilés. */
class MainActivity : Activity() {
    lateinit var app: ToqueApp
        private set
    private lateinit var root: FrameLayout
    private lateinit var content: FrameLayout
    private lateinit var overlay: FrameLayout
    private lateinit var topBar: TopBar
    private lateinit var machineBar: MachineBar
    private val stack = ArrayList<Screen>()
    private val main = Handler(Looper.getMainLooper())
    private var unsubscribe: (() -> Unit)? = null
    private var unsubscribeEvents: (() -> Unit)? = null
    private var tone: ToneGenerator? = null
    private var toastView: TextView? = null
    private var lastKnobMs = 0L
    var knobListener: ((KeyEvent) -> Unit)? = null

    val prefs: Prefs get() = app.prefs
    val machine get() = app.machine
    val snapshot: Snapshot get() = app.machine.snapshot

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = ToqueApp.of(this)
        val dm = resources.displayMetrics
        Ui.init(dm.widthPixels, dm.heightPixels)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Ui.BG))

        root = FrameLayout(this)
        root.setBackgroundColor(Ui.BG)
        val column = Ui.vertical(this)
        topBar = TopBar(this)
        column.addView(topBar, Ui.lp(Ui.MATCH, Ui.u(60)))
        content = FrameLayout(this)
        column.addView(content, Ui.lp(Ui.MATCH, 0, 1f))
        machineBar = MachineBar(this)
        column.addView(machineBar, Ui.lp(Ui.MATCH, Ui.WRAP))
        root.addView(column, Ui.flp())
        overlay = FrameLayout(this)
        overlay.visibility = View.GONE
        root.addView(overlay, Ui.flp())
        // Veille : un écran noir par-dessus tout, rétroéclairage coupé (voir [sleep]).
        sleepView = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK); visibility = View.GONE }
        root.addView(sleepView, Ui.flp())
        setContentView(root)
        // Les versions 1.2.5 à 1.2.11 coupaient le rétroéclairage elles-mêmes : s'il est resté à 0, on le rallume.
        if (hardware) Backlight.repair()
        // Le noyau allume l'anneau en bleu à chaque démarrage : on l'éteint tant qu'aucun programme ne tourne.
        if (hardware) Backlight.ring(false)

        try {
            tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
        } catch (_: RuntimeException) {
        }

        app.machine.connect()
        app.recipes.load()
        SyncService.schedule(this)
        push(HomeScreen(this))
        if (reopenSettings) {
            reopenSettings = false
            push(SettingsScreen(this))
        }
        openFromPhone(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        openFromPhone(intent)
    }

    /** Recette envoyée depuis le téléphone (interface web) : ouverte par-dessus l'accueil, jamais pendant un programme. */
    private fun openFromPhone(intent: Intent?) {
        val id = intent?.getStringExtra(EXTRA_OPEN_RECIPE) ?: return
        intent.removeExtra(EXTRA_OPEN_RECIPE)
        val servings = intent.getIntExtra(EXTRA_SERVINGS, 0)
        val recipe = app.recipes.get(id) ?: return
        wake("recette envoyée du téléphone")
        if (snapshot.busy) {
            toast(tr("Recette « %s » reçue du téléphone : terminez d'abord le programme en cours", recipe.title), Ui.WARN)
            return
        }
        closeOverlay()
        home()
        push(RecipeScreen(this, recipe, servings))
        toast(tr("Ouverte depuis le téléphone"))
        chime()
    }

    /** Applique la langue choisie dans les réglages : l'interface est reconstruite, on revient aux réglages. */
    fun applyLanguage() {
        I18n.select(I18n.resolve(prefs.language, Locale.getDefault().language).code)
        reopenSettings = true
        recreate()
    }

    override fun onStart() {
        super.onStart()
        unsubscribe = app.machine.onSnapshot { s ->
            // Anneau lumineux : allumé pendant un programme, éteint sinon (voir [Backlight.ring]).
            if (hardware) Backlight.ring(s.busy)
            // Programme en cours ou vrai poids posé (on pèse) : l'écran reste allumé. La balance oscille
            // au repos (−15 ↔ −20 g) : on compare à une référence, avec 20 g d'écart au moins.
            if (s.busy) wake("programme en cours")
            else if (weightRef == Int.MIN_VALUE || Math.abs(s.weightG - weightRef) >= 20) {
                if (weightRef != Int.MIN_VALUE && !knobRecently()) wake("poids ${weightRef} g → ${s.weightG} g")
                weightRef = s.weightG
            }
            topBar.update(s)
            machineBar.update(s)
            stack.lastOrNull()?.onSnapshot(s)
        }
        unsubscribeEvents = app.machine.onEvent { e -> onMachineEvent(e) }
        topBar.startClock()
    }

    override fun onResume() {
        super.onResume()
        wake("retour à Toque")
        if (!snapshot.ready && prefs.mode == Prefs.Mode.HARDWARE) machine.reconnect()
        immersive()
        prefs.returnBubble = false
        ReturnBubble.stop(this)
        if (prefs.vendorSession) endVendorSession()
    }

    override fun onPause() {
        main.removeCallbacks(sleepTimer)
        main.removeCallbacks(longPress)
        // Sans le robot : Toque passe en arrière-plan pendant sa veille, l'écran doit se rallumer pour l'autre appli.
        // Sur le robot, la pause vient en général de la veille d'Android elle-même : rien à rallumer.
        if (asleep && !hardware) wake()
        super.onPause()
    }

    // ------------------------------------------------------------------ veille de l'écran

    /*
     * Veille sur le robot : Toque met vraiment Android en veille (touche Marche/Arrêt simulée), comme
     * l'appli d'origine. Le pilote du bouton (« mtk-kpd ») envoie lui-même la touche Marche/Arrêt
     * quand on appuie sur le bouton pendant la veille d'Android, ce qui la rallume. Le processeur dort.
     *
     * Mesuré sur le robot (journal 22/11/2026) : si l'on coupe seulement le rétroéclairage (0) sans
     * mettre Android en veille, le pilote envoie Marche/Arrêt au relâchement du bouton et Android
     * s'endort au lieu de se rallumer ; et si Android dort avec le rétroéclairage à 0, le bouton ne
     * le rallume plus du tout. On ne touche donc plus au rétroéclairage.
     *
     * Sans le robot (simulateur), l'ancienne veille reste : écran noir par-dessus, luminosité à 0.
     */
    private lateinit var sleepView: FrameLayout
    private var asleep = false
    private var swallowTouch = false
    private val hardware get() = prefs.mode == Prefs.Mode.HARDWARE
    /** Poids de référence pour la balance (voir [onStart]). */
    private var weightRef = Int.MIN_VALUE
    /** Dernier évènement du bouton : appuyer dessus pèse sur la balance (jusqu'à 2 kg mesurés). */
    private var knobAtMs = 0L
    private fun knobRecently() = System.currentTimeMillis() - knobAtMs < 3_000
    private val sleepTimer = Runnable { sleep("délai écoulé") }

    /*
     * Appui long sur le bouton (1 s) : veille au relâchement. Au relâchement, pas pendant l'appui : si
     * Android dormait déjà, le pilote enverrait Marche/Arrêt au relâchement et le rallumerait aussitôt.
     */
    private var pressDown = false
    private var longPressDone = false
    private val longPress = Runnable {
        longPressDone = true
        brightness(0.05f)  // signe que l'appui long est pris en compte
    }

    /** Rallume l'écran si besoin et relance le délai de veille. [reason] : noté au journal si l'écran était éteint. */
    fun wake(reason: String = "écran ou bouton") {
        if (asleep) {
            app.log.write("écran", "réveil : $reason")
            if (!snapshot.ready) machine.reconnect()
            asleep = false
            sleepView.visibility = View.GONE
        }
        brightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        main.removeCallbacks(sleepTimer)
        val minutes = prefs.sleepMinutes
        if (minutes > 0) main.postDelayed(sleepTimer, minutes * 60_000L)
    }

    private fun sleep(reason: String) {
        if (snapshot.busy) { wake(); return }
        hideKeyboard()
        app.log.write("écran", "veille : $reason")
        asleep = true
        main.removeCallbacks(sleepTimer)
        if (hardware) {
            brightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
            Backlight.androidSleep()
        } else {
            sleepView.visibility = View.VISIBLE
            sleepView.bringToFront()
            brightness(0f)
        }
    }

    private fun brightness(v: Float) {
        val lp = window.attributes
        if (lp.screenBrightness == v) return
        lp.screenBrightness = v
        window.attributes = lp
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (asleep) {
            // Le toucher qui réveille ne doit rien déclencher dessous.
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) { wake("toucher"); swallowTouch = true }
            return true
        }
        if (swallowTouch) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) swallowTouch = false
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) wake()
        return super.dispatchTouchEvent(ev)
    }

    override fun onStop() {
        unsubscribe?.invoke()
        unsubscribeEvents?.invoke()
        topBar.stopClock()
        super.onStop()
    }

    override fun onDestroy() {
        tone?.release()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    // ------------------------------------------------------------------ navigation

    val current: Screen? get() = stack.lastOrNull()
    val depth: Int get() = stack.size

    fun push(s: Screen) {
        hideKeyboard()
        stack.lastOrNull()?.onHide()
        stack += s
        show(s)
    }

    /** Remplace l'écran courant (pas de retour vers lui). */
    fun replace(s: Screen) {
        hideKeyboard()
        stack.removeLastOrNull()?.onHide()
        stack += s
        show(s)
    }

    fun back() {
        if (stack.size <= 1) return
        val top = stack.last()
        if (!top.canLeave()) return
        hideKeyboard()
        top.onHide()
        stack.removeAt(stack.size - 1)
        show(stack.last())
    }

    fun home() {
        hideKeyboard()
        while (stack.size > 1) stack.removeAt(stack.size - 1).onHide()
        show(stack.first())
    }

    private fun show(s: Screen) {
        content.removeAllViews()
        val v = s.view
        (v.parent as? FrameLayout)?.removeView(v)
        content.addView(v, Ui.flp())
        topBar.setTitle(s.title, stack.size > 1)
        s.onShow()
        s.onSnapshot(snapshot)
    }

    fun refreshTitle() {
        current?.let { topBar.setTitle(it.title, stack.size > 1) }
    }

    override fun onBackPressed() {
        if (overlay.visibility == View.VISIBLE) {
            closeOverlay()
            return
        }
        back()
    }

    // ------------------------------------------------------------------ bouton rotatif

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        knobAtMs = System.currentTimeMillis()
        if (asleep) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) wake("bouton (touche ${event.keyCode})")
            pressDown = false
            return true
        }
        // Les répétitions d'une touche tenue ne relancent rien (elles annuleraient l'assombrissement de l'appui long).
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) wake()
        if (event.repeatCount > 0 && isKnobPress(event.keyCode)) return true
        if (knobListener == null && isKnobPress(event.keyCode)) {
            when {
                event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 -> {
                    pressDown = true
                    longPressDone = false
                    main.removeCallbacks(longPress)
                    main.postDelayed(longPress, 1_000)
                }
                // Un relâchement sans appui vu : c'est l'appui qui a réveillé Android, il ne fait rien d'autre.
                event.action == KeyEvent.ACTION_UP && pressDown -> {
                    pressDown = false
                    main.removeCallbacks(longPress)
                    if (longPressDone) { longPressDone = false; sleep("appui long") }
                    else if (overlay.visibility != View.VISIBLE) current?.onKnobPress()
                }
            }
            return true
        }
        knobListener?.let { l ->
            if (event.action == KeyEvent.ACTION_DOWN) l(event)
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && overlay.visibility != View.VISIBLE) {
            val k = event.keyCode
            // Par défaut : flèches, ou F7/F6/F5 envoyées par le bouton du Monsieur Cuisine Connect (clavier « mtk-kpd »).
            val left = prefs.knobLeft.let { if (it >= 0) it == k else k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_F7 }
            val right = prefs.knobRight.let { if (it >= 0) it == k else k == KeyEvent.KEYCODE_DPAD_RIGHT || k == KeyEvent.KEYCODE_F6 }
            val press = prefs.knobPress.let {
                if (it >= 0) it == k else k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_F5
            }
            val s = current
            // Les flèches déplacent le curseur d'un champ de texte ; F5/F6/F7 (le bouton du robot) jamais :
            // sinon le bouton ne fait rien dans la liste des recettes, dont le champ de recherche a le focus.
            val arrow = k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT ||
                k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER
            if (s != null && (!arrow || currentFocus !is android.widget.EditText)) {
                if (left && s.onKnob(-1)) return true
                if (right && s.onKnob(1)) return true
                if (press && s.onKnobPress()) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Appui du bouton du robot (F5 ou la touche apprise) ; pas les touches Entrée/centre d'un clavier. */
    private fun isKnobPress(k: Int): Boolean =
        prefs.knobPress.let { if (it >= 0) it == k && k != KeyEvent.KEYCODE_ENTER && k != KeyEvent.KEYCODE_DPAD_CENTER else k == KeyEvent.KEYCODE_F5 }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (asleep) {
            if (event.action == MotionEvent.ACTION_SCROLL) wake("bouton tourné")
            return true
        }
        if (event.action == MotionEvent.ACTION_SCROLL) wake()
        if (event.action == MotionEvent.ACTION_SCROLL) {
            // Encodeur rotatif (AXIS_SCROLL) ou molette (AXIS_VSCROLL)
            val v = event.getAxisValue(AXIS_SCROLL).let { if (it == 0f) -event.getAxisValue(MotionEvent.AXIS_VSCROLL) else it }
            val now = System.currentTimeMillis()
            if (v != 0f && now - lastKnobMs > 40) {
                lastKnobMs = now
                if (current?.onKnob(if (v > 0) 1 else -1) == true) return true
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    // ------------------------------------------------------------------ évènements machine

    private fun onMachineEvent(e: MachineEvent) {
        wake("robot : ${e.type}")
        current?.onEvent(e)
        when (e.type) {
            EventType.JOB_FINISHED -> chime(2)
            EventType.FAULT -> { chime(3); toast(e.message, Ui.DANGER) }
            EventType.LID_OPENED -> if (snapshot.busy || snapshot.state != null) toast(tr("Couvercle ouvert : pause"), Ui.WARN)
            EventType.JOB_PAUSED -> if (e.message != PauseReason.USER.label) toast(e.message, Ui.WARN)
            EventType.TURBO_END -> toast(e.message, Ui.TEXT2)
            else -> Unit
        }
    }

    fun chime(times: Int = 1) {
        if (!prefs.sound) return
        val t = tone ?: return
        for (i in 0 until times) main.postDelayed({
            try {
                t.startTone(if (times >= 3) ToneGenerator.TONE_PROP_NACK else ToneGenerator.TONE_PROP_ACK, 180)
            } catch (_: RuntimeException) {
            }
        }, i * 260L)
    }

    // ------------------------------------------------------------------ dialogues et messages

    fun toast(message: String, color: Int = Ui.TEXT) {
        toastView?.let { root.removeView(it) }
        val t = Ui.text(this, message, 19f, color, Ui.MEDIUM)
        t.setPadding(Ui.u(24), Ui.u(14), Ui.u(24), Ui.u(14))
        t.background = Ui.round(Ui.SURFACE3, 40f, Ui.STROKE, 1f)
        t.gravity = Gravity.CENTER
        t.maxWidth = Ui.u(820)
        val lp = Ui.flp(Ui.WRAP, Ui.WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        lp.bottomMargin = Ui.u(110)
        root.addView(t, lp)
        toastView = t
        t.alpha = 0f
        t.animate().alpha(1f).setDuration(150).start()
        main.postDelayed({
            if (toastView === t) {
                t.animate().alpha(0f).setDuration(200).withEndAction { root.removeView(t); if (toastView === t) toastView = null }.start()
            }
        }, 3_200)
    }

    fun refusal(v: Verdict) {
        if (!v.ok) toast(v.message, Ui.WARN)
    }

    /** Affiche une carte modale au centre de l'écran. */
    fun showOverlay(card: View, width: Int = 640, dismissOnScrim: Boolean = true) {
        hideKeyboard()
        overlay.removeAllViews()
        overlay.setBackgroundColor(Ui.SCRIM)
        overlay.isClickable = true
        overlay.setOnClickListener { if (dismissOnScrim) closeOverlay() }
        card.isClickable = true
        overlay.addView(card, Ui.flp(Ui.u(width), Ui.WRAP, Gravity.CENTER))
        overlay.visibility = View.VISIBLE
        overlay.alpha = 0f
        overlay.animate().alpha(1f).setDuration(120).start()
    }

    fun closeOverlay() {
        overlay.visibility = View.GONE
        overlay.removeAllViews()
    }

    /** Dialogue de confirmation. */
    fun confirm(title: String, message: String, yes: String, no: String = tr("Annuler"),
                danger: Boolean = false, icon: Icon.Kind = Icon.Kind.WARNING, onYes: () -> Unit) {
        val card = Ui.card(this, 28f, Ui.SURFACE2)
        card.setPadding(Ui.u(32), Ui.u(28), Ui.u(32), Ui.u(26))
        val head = Ui.horizontal(this)
        head.addView(Icon(this, icon, if (danger) Ui.DANGER else Ui.ACCENT), LinearLayout.LayoutParams(Ui.u(34), Ui.u(34)).apply { rightMargin = Ui.u(14) })
        head.addView(Ui.text(this, title, 26f, Ui.TEXT, Ui.MEDIUM))
        card.addView(head)
        card.addView(Ui.text(this, message, 19f, Ui.TEXT2).apply { setLineSpacing(0f, 1.2f) }, Ui.lp(t = 16, b = 26))
        val row = Ui.horizontal(this, Gravity.END or Gravity.CENTER_VERTICAL)
        row.addView(Ui.button(this, no, Ui.Style.GHOST, height = 60) { closeOverlay() })
        row.addView(Ui.spacer(this, w = 14))
        row.addView(Ui.button(this, yes, if (danger) Ui.Style.DANGER else Ui.Style.PRIMARY, height = 60) {
            closeOverlay()
            onYes()
        })
        card.addView(row)
        showOverlay(card, 680)
    }

    /**
     * Démarre un programme ; si le contenu est chaud, demande d'abord la confirmation
     * de mixage (comme l'appli d'origine, mais avant tout mouvement).
     */
    fun startJob(spec: JobSpec, onHotConfirmed: () -> Unit = {}, done: (Verdict) -> Unit = {}) {
        machine.start(spec) { v ->
            if (!v.ok && v.has(SafetyPolicy.HOT_BLEND) && v.violations.size == 1) {
                confirm(
                    tr("Contenu chaud"),
                    tr("Le bol est à %d °C. Mixer chaud peut provoquer des projections.\n\n" +
                        "Vérifiez que le couvercle est verrouillé, que le gobelet est en place et que le bol n'est pas trop rempli.", snapshot.actualTempC) +
                        if (prefs.hotRamp) " " + tr("La vitesse montera progressivement.") else "",
                    tr("Mixer quand même"), icon = Icon.Kind.THERMO,
                ) {
                    onHotConfirmed()
                    machine.start(spec.copy(hotBlendConfirmed = true)) { v2 -> refusal(v2); done(v2) }
                }
            } else {
                refusal(v)
                done(v)
            }
        }
    }

    fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        currentFocus?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    // ------------------------------------------------------------------ appli d'origine

    /** Retour depuis l'appli d'origine : on la coupe du moteur, on reprend la main, on importe. */
    private fun endVendorSession() {
        prefs.vendorSession = false
        toast(tr("Reprise de la main sur le robot…"))
        Thread {
            val sync = LidlSync(this, prefs, app.recipes, app.log)
            sync.forceStop()
            sync.setVendorHardware(false)
            main.post { machine.resumePort() }
            val r = sync.importNow()
            main.post { toast(r.message, if (r.ok) Ui.OK else Ui.WARN) }
        }.start()
    }

    fun openVendorApp() {
        if (snapshot.busy) {
            toast(tr("Arrêtez d'abord le programme en cours"), Ui.WARN)
            return
        }
        confirm(
            tr("Ouvrir l'appli d'origine"),
            tr("Toque libère le moteur et lance l'appli Monsieur Cuisine d'origine, qui se synchronise avec les serveurs Lidl comme d'habitude.\n\n" +
                "Revenez ensuite à Toque avec le bouton « Retour à Toque » affiché par-dessus (vous pouvez le déplacer) : les recettes seront importées automatiquement."),
            tr("Ouvrir"), icon = Icon.Kind.SYNC,
        ) {
            machine.suspendPort { v ->
                if (!v.ok) { refusal(v); return@suspendPort }
                Thread {
                    // Sans bouton de retour, impossible de revenir à Toque : on n'ouvre pas.
                    if (!ReturnBubble.ensurePermission(this)) {
                        main.post {
                            toast(tr("Impossible d'afficher le bouton « Retour à Toque » (root ?) : ouverture annulée"), Ui.WARN)
                            machine.resumePort()
                        }
                        return@Thread
                    }
                    val sync = LidlSync(this, prefs, app.recipes, app.log)
                    val enabled = sync.setVendorHardware(true)
                    val launch = sync.components().launch
                    main.post {
                        if (!enabled || launch == null) {
                            toast(tr("Appli d'origine indisponible (root ?)"), Ui.WARN)
                            machine.resumePort()
                        } else {
                            prefs.vendorSession = true
                            prefs.returnBubble = true
                            ReturnBubble.start(this)
                            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                }.start()
            }
        }
    }

    /** Paramètres Android (accès caché), avec le bouton « Retour à Toque » pour en revenir. */
    fun openAndroidSettings() {
        Thread {
            val ok = ReturnBubble.ensurePermission(this)
            main.post {
                if (!ok) {
                    toast(tr("Impossible d'afficher le bouton « Retour à Toque » (root ?) : ouverture annulée"), Ui.WARN)
                    return@post
                }
                prefs.returnBubble = true
                ReturnBubble.start(this)
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                    prefs.returnBubble = false
                    ReturnBubble.stop(this)
                }
            }
        }.start()
    }

    companion object {
        private var reopenSettings = false
        const val EXTRA_OPEN_RECIPE = "app.toque.OPEN_RECIPE"
        const val EXTRA_SERVINGS = "app.toque.SERVINGS"

        /** MotionEvent.AXIS_SCROLL (API 26), valeur fixe pour Android 6. */
        private const val AXIS_SCROLL = 26
        private val clockFormat = SimpleDateFormat("HH:mm", Locale.FRANCE)

        /** Heure affichée ; le fuseau peut changer en cours de route (réglage automatique). */
        fun now(): String {
            clockFormat.timeZone = java.util.TimeZone.getDefault()
            return clockFormat.format(Date())
        }
    }
}
